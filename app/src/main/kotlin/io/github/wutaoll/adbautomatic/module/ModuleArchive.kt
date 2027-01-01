package io.github.wutaoll.adbautomatic.module

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

class ModulePackageException(message: String) : IOException(message)

object ModuleArchive {
    fun inspect(zipFile: ZipFile): ModuleManifest {
        val metadata = readCentralDirectory(File(zipFile.name))
        val entries = indexEntries(zipFile, metadata)
        val manifestEntry = entries.regular["manifest.json"]
            ?: fail("manifest.json is missing from the module archive")
        val manifestText = readBoundedText(
            zipFile,
            manifestEntry,
            MAX_MANIFEST_BYTES,
            "manifest.json",
        )
        val manifest = try {
            ModuleManifestParser.parse(manifestText)
        } catch (error: ModuleManifestException) {
            fail(error.message ?: "Invalid manifest.json")
        }

        if (entries.regular[manifest.entry] == null) {
            fail("entry script not found in archive: ${manifest.entry}")
        }

        manifest.payload.forEach { payloadPath ->
            if (entries.regular[payloadPath] == null) {
                fail("payload file not found in archive: $payloadPath")
            }
        }

        val sumsEntry = entries.regular[SHA256SUMS_NAME]
        val sums = if (sumsEntry == null) {
            emptyMap()
        } else {
            parseChecksums(
                readBoundedText(zipFile, sumsEntry, MAX_CHECKSUM_BYTES, SHA256SUMS_NAME),
                entries.regular,
            )
        }

        if (manifest.payload.isNotEmpty() && sumsEntry == null) {
            fail("$SHA256SUMS_NAME is required when payload files are declared")
        }
        manifest.payload.forEach { payloadPath ->
            if (sumsEntry != null && !sums.containsKey(payloadPath)) {
                fail("payload file is not listed in $SHA256SUMS_NAME: $payloadPath")
            }
        }

        val digestCache = HashMap<String, String>()
        sums.forEach { (path, expected) ->
            val entry = entries.regular[path] ?: fail("$SHA256SUMS_NAME references a missing file: $path")
            val actual = digestCache.getOrPut(path) { sha256(zipFile, entry) }
            if (!actual.equals(expected, ignoreCase = true)) {
                fail("SHA-256 mismatch for $path")
            }
        }

        return manifest
    }

    fun extract(zipFile: ZipFile, destination: File) {
        val destinationRoot = destination.canonicalFile
        val metadata = readCentralDirectory(File(zipFile.name))
        if (!destinationRoot.isDirectory && !destinationRoot.mkdirs()) {
            fail("Unable to create module directory: ${destinationRoot.path}")
        }

        var totalBytes = 0L
        for (entry in zipFile.entries()) {
            val entryMetadata = metadata[entry.name]
                ?: fail("archive entry is missing from the central directory: ${entry.name}")
            validateEntryType(entryMetadata)
            val normalized = normalizeEntryName(entry.name)
            if (normalized.isDirectory) {
                continue
            }

            val target = File(destinationRoot, normalized.path)
            val targetCanonical = target.canonicalFile
            if (!targetCanonical.path.startsWith(destinationRoot.path + File.separator)) {
                fail("archive entry escapes the module directory: ${entry.name}")
            }
            if (entry.size > MAX_SINGLE_FILE_BYTES) {
                fail("archive entry is too large: ${normalized.path}")
            }
            val parent = targetCanonical.parentFile
            if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
                fail("Unable to create directory for ${normalized.path}")
            }
            val copied = extractEntry(zipFile, entry, targetCanonical, MAX_SINGLE_FILE_BYTES)
            totalBytes += copied
            if (totalBytes > MAX_TOTAL_BYTES) {
                fail("module archive expands beyond the size limit")
            }
            if (normalized.path.endsWith(".sh", ignoreCase = true)) {
                runCatching { targetCanonical.setExecutable(true, false) }
            }
        }
    }

    private fun indexEntries(
        zipFile: ZipFile,
        metadata: Map<String, CentralEntry>,
    ): EntryIndex {
        val regular = HashMap<String, ZipEntry>()
        val directories = HashSet<String>()
        var fileCount = 0
        var declaredTotal = 0L

        for (entry in zipFile.entries()) {
            val centralEntry = metadata[entry.name]
                ?: fail("archive entry is missing from the central directory: ${entry.name}")
            validateEntryType(centralEntry)
            val normalized = normalizeEntryName(entry.name)
            if (normalized.path != centralEntry.normalizedPath ||
                normalized.isDirectory != centralEntry.isDirectory
            ) {
                fail("archive entry metadata is inconsistent: ${entry.name}")
            }
            if (normalized.isDirectory) {
                if (!directories.add(normalized.path)) {
                    fail("duplicate archive entry: ${entry.name}")
                }
                continue
            }
            if (regular.containsKey(normalized.path) || directories.contains(normalized.path)) {
                fail("duplicate archive entry: ${entry.name}")
            }
            if (entry.size > MAX_SINGLE_FILE_BYTES) {
                fail("archive entry is too large: ${normalized.path}")
            }
            if (entry.size > 0) {
                declaredTotal += entry.size
                if (declaredTotal > MAX_TOTAL_BYTES) {
                    fail("module archive expands beyond the size limit")
                }
            }
            regular[normalized.path] = entry
            fileCount += 1
            if (fileCount > MAX_ENTRY_COUNT) {
                fail("module archive contains too many files")
            }
        }
        return EntryIndex(regular = regular)
    }

    private fun normalizeEntryName(rawName: String): NormalizedEntry {
        val isDirectory = rawName.endsWith("/")
        val withoutSlash = if (isDirectory) rawName.dropLast(1) else rawName
        val path = try {
            ModuleManifestParser.normalizeRelativePath(withoutSlash, "archive entry")
        } catch (error: ModuleManifestException) {
            fail(error.message ?: "Invalid archive entry")
        }
        return NormalizedEntry(path = path, isDirectory = isDirectory)
    }

    private fun validateEntryType(entry: CentralEntry) {
        val fileType = entry.unixFileType
        when (fileType) {
            0, REGULAR_FILE_TYPE -> Unit
            DIRECTORY_FILE_TYPE -> if (!entry.isDirectory) {
                fail("directory entry is malformed: ${entry.rawName}")
            }

            SYMLINK_FILE_TYPE -> fail("symbolic links are not allowed in modules: ${entry.rawName}")
            else -> fail("special files are not allowed in modules: ${entry.rawName}")
        }
    }

    private fun readCentralDirectory(file: File): Map<String, CentralEntry> {
        if (!file.isFile) {
            fail("Module archive not found: ${file.path}")
        }
        try {
            RandomAccessFile(file, "r").use { randomAccess ->
                val fileLength = randomAccess.length()
                if (fileLength < EOCD_MIN_SIZE) {
                    fail("Module archive is truncated")
                }
                val tailLength = minOf(fileLength, EOCD_SEARCH_SIZE.toLong()).toInt()
                val tail = ByteArray(tailLength)
                randomAccess.seek(fileLength - tailLength)
                randomAccess.readFully(tail)
                var eocdOffset = -1
                for (offset in tail.size - EOCD_MIN_SIZE downTo 0) {
                    if (tail.u32(offset) == EOCD_SIGNATURE) {
                        val commentLength = tail.u16(offset + 20)
                        if (offset + EOCD_MIN_SIZE + commentLength == tail.size) {
                            eocdOffset = offset
                            break
                        }
                    }
                }
                if (eocdOffset < 0) {
                    fail("ZIP end-of-central-directory record was not found")
                }

                val diskNumber = tail.u16(eocdOffset + 4)
                val centralDisk = tail.u16(eocdOffset + 6)
                val entriesOnDisk = tail.u16(eocdOffset + 8)
                val totalEntries = tail.u16(eocdOffset + 10)
                val centralSize = tail.u32(eocdOffset + 12)
                val centralOffset = tail.u32(eocdOffset + 16)
                if (diskNumber != 0 || centralDisk != 0 || entriesOnDisk != totalEntries) {
                    fail("multi-disk ZIP archives are not supported")
                }
                if (totalEntries == 0xFFFF || centralSize == 0xFFFFFFFFL ||
                    centralOffset == 0xFFFFFFFFL
                ) {
                    fail("ZIP64 module archives are not supported")
                }
                if (totalEntries > MAX_ENTRY_COUNT) {
                    fail("module archive contains too many files")
                }
                if (centralSize > MAX_CENTRAL_DIRECTORY_BYTES) {
                    fail("module archive central directory is too large")
                }
                if (centralOffset + centralSize > fileLength) {
                    fail("module archive central directory is out of bounds")
                }

                val central = ByteArray(centralSize.toInt())
                randomAccess.seek(centralOffset)
                randomAccess.readFully(central)
                val result = HashMap<String, CentralEntry>()
                var position = 0
                repeat(totalEntries) {
                    if (position + CENTRAL_HEADER_SIZE > central.size ||
                        central.u32(position) != CENTRAL_SIGNATURE
                    ) {
                        fail("Malformed ZIP central directory")
                    }
                    val flags = central.u16(position + 8)
                    if ((flags and 1) != 0) {
                        fail("encrypted module entries are not supported")
                    }
                    val nameLength = central.u16(position + 28)
                    val extraLength = central.u16(position + 30)
                    val commentLength = central.u16(position + 32)
                    val externalAttributes = central.u32(position + 38)
                    val recordLength = CENTRAL_HEADER_SIZE + nameLength + extraLength + commentLength
                    if (position + recordLength > central.size) {
                        fail("Truncated ZIP central directory record")
                    }
                    val rawName = String(
                        central,
                        position + CENTRAL_HEADER_SIZE,
                        nameLength,
                        StandardCharsets.UTF_8,
                    )
                    val normalized = normalizeEntryName(rawName)
                    val unixMode = ((externalAttributes ushr 16) and 0xFFFF).toInt()
                    val unixFileType = unixMode and 0xF000
                    val entry = CentralEntry(
                        rawName = rawName,
                        normalizedPath = normalized.path,
                        isDirectory = normalized.isDirectory,
                        unixFileType = unixFileType,
                    )
                    if (result.put(rawName, entry) != null) {
                        fail("duplicate archive entry: $rawName")
                    }
                    position += recordLength
                }
                if (position != central.size) {
                    fail("Unexpected data at the end of the ZIP central directory")
                }
                return result
            }
        } catch (error: ModulePackageException) {
            throw error
        } catch (error: IOException) {
            fail("Unable to read module archive directory: ${error.message}")
        }
    }

    private fun ByteArray.u16(offset: Int): Int =
        (this[offset].toInt() and 0xFF) or
            ((this[offset + 1].toInt() and 0xFF) shl 8)

    private fun ByteArray.u32(offset: Int): Long =
        (this[offset].toLong() and 0xFF) or
            ((this[offset + 1].toLong() and 0xFF) shl 8) or
            ((this[offset + 2].toLong() and 0xFF) shl 16) or
            ((this[offset + 3].toLong() and 0xFF) shl 24)

    private fun parseChecksums(text: String, regularEntries: Map<String, ZipEntry>): Map<String, String> {
        val sums = HashMap<String, String>()
        text.lineSequence().forEachIndexed { lineIndex, rawLine ->
            val line = rawLine.removeSuffix("\r")
            if (line.isBlank()) {
                return@forEachIndexed
            }
            val match = CHECKSUM_LINE.matchEntire(line)
                ?: fail("Malformed line ${lineIndex + 1} in $SHA256SUMS_NAME")
            val digest = match.groupValues[1]
            val path = try {
                ModuleManifestParser.normalizeRelativePath(match.groupValues[2], "$SHA256SUMS_NAME path")
            } catch (error: ModuleManifestException) {
                fail(error.message ?: "Invalid path in $SHA256SUMS_NAME")
            }
            if (regularEntries[path] == null) {
                fail("$SHA256SUMS_NAME references a missing file: $path")
            }
            if (sums.put(path, digest) != null) {
                fail("duplicate path in $SHA256SUMS_NAME: $path")
            }
        }
        return sums
    }

    private fun readBoundedText(zipFile: ZipFile, entry: ZipEntry, maxBytes: Int, label: String): String {
        val bytes = readBoundedBytes(zipFile, entry, maxBytes.toLong(), label)
        return String(bytes, StandardCharsets.UTF_8)
    }

    private fun readBoundedBytes(
        zipFile: ZipFile,
        entry: ZipEntry,
        maxBytes: Long,
        label: String,
    ): ByteArray {
        if (entry.size > maxBytes) {
            fail("$label is too large")
        }
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        try {
            zipFile.getInputStream(entry).use { input ->
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    if (output.size().toLong() + count > maxBytes) {
                        fail("$label is too large")
                    }
                    output.write(buffer, 0, count)
                }
            }
        } catch (error: ModulePackageException) {
            throw error
        } catch (error: IOException) {
            fail("Unable to read $label: ${error.message}")
        }
        return output.toByteArray()
    }

    private fun sha256(zipFile: ZipFile, entry: ZipEntry): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return try {
            zipFile.getInputStream(entry).use { input ->
                val buffer = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    total += count
                    if (total > MAX_SINGLE_FILE_BYTES) {
                        fail("archive entry is too large: ${entry.name}")
                    }
                    digest.update(buffer, 0, count)
                }
            }
            digest.digest().toHex()
        } catch (error: ModulePackageException) {
            throw error
        } catch (error: IOException) {
            fail("Unable to hash ${entry.name}: ${error.message}")
        }
    }

    private fun extractEntry(
        zipFile: ZipFile,
        entry: ZipEntry,
        target: File,
        maxBytes: Long,
    ): Long {
        var total = 0L
        try {
            zipFile.getInputStream(entry).use { input ->
                FileOutputStream(target).use { output ->
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) continue
                        total += count
                        if (total > maxBytes) {
                            fail("archive entry is too large: ${entry.name}")
                        }
                        output.write(buffer, 0, count)
                    }
                }
            }
        } catch (error: ModulePackageException) {
            runCatching { target.delete() }
            throw error
        } catch (error: IOException) {
            runCatching { target.delete() }
            fail("Unable to extract ${entry.name}: ${error.message}")
        }
        return total
    }

    private fun ByteArray.toHex(): String = joinToString("") {
        String.format(Locale.ROOT, "%02x", it.toInt() and 0xFF)
    }

    private fun fail(message: String): Nothing {
        throw ModulePackageException(message)
    }

    private data class EntryIndex(val regular: Map<String, ZipEntry>)
    private data class NormalizedEntry(val path: String, val isDirectory: Boolean)
    private data class CentralEntry(
        val rawName: String,
        val normalizedPath: String,
        val isDirectory: Boolean,
        val unixFileType: Int,
    )

    private const val SHA256SUMS_NAME = "SHA256SUMS"
    private const val MAX_ENTRY_COUNT = 4096
    private const val EOCD_MIN_SIZE = 22
    private const val EOCD_SEARCH_SIZE = 65_557
    private const val CENTRAL_HEADER_SIZE = 46
    private const val EOCD_SIGNATURE = 0x06054B50L
    private const val CENTRAL_SIGNATURE = 0x02014B50L
    private const val MAX_CENTRAL_DIRECTORY_BYTES = 16L * 1024L * 1024L
    private const val MAX_MANIFEST_BYTES = 256 * 1024
    private const val MAX_CHECKSUM_BYTES = 8 * 1024 * 1024
    private const val MAX_SINGLE_FILE_BYTES = 256L * 1024L * 1024L
    private const val MAX_TOTAL_BYTES = 512L * 1024L * 1024L
    private const val REGULAR_FILE_TYPE = 0x8000
    private const val DIRECTORY_FILE_TYPE = 0x4000
    private const val SYMLINK_FILE_TYPE = 0xA000
    private val CHECKSUM_LINE = Regex("^([0-9a-fA-F]{64})  (.+)$")
}
