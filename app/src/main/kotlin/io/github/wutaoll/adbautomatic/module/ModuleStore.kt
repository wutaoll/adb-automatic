package io.github.wutaoll.adbautomatic.module

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipFile

data class InstalledModule(
    val manifest: ModuleManifest,
    val directory: File,
    val installedAtMillis: Long,
    val archiveSha256: String? = null,
) {
    val entryFile: File
        get() = File(directory, manifest.entry)

    val payloadDirectory: File
        get() = File(directory, PAYLOAD_DIRECTORY)

    companion object {
        const val PAYLOAD_DIRECTORY = "payload"
    }
}

class ModuleStore(private val modulesRoot: File) {
    fun importStream(
        input: InputStream,
        maxArchiveBytes: Long = MAX_ARCHIVE_BYTES,
    ): InstalledModule {
        ensureRoot()
        val temporaryFile = File(modulesRoot, ".import-${UUID.randomUUID()}.adbmod")
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        try {
            FileOutputStream(temporaryFile).use { output ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    total += count
                    if (total > maxArchiveBytes) {
                        throw ModulePackageException("Module archive is too large")
                    }
                    digest.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                }
            }
            return importArchive(temporaryFile, digest.digest().toHex())
        } catch (error: ModulePackageException) {
            throw error
        } catch (error: IOException) {
            throw ModulePackageException("Unable to read module archive: ${error.message}")
        } finally {
            runCatching { temporaryFile.delete() }
        }
    }

    fun importArchive(archiveFile: File, archiveSha256: String? = null): InstalledModule {
        ensureRoot()
        if (!archiveFile.isFile) {
            throw ModulePackageException("Module archive not found: ${archiveFile.path}")
        }
        if (archiveFile.length() > MAX_ARCHIVE_BYTES) {
            throw ModulePackageException("Module archive is too large")
        }

        val stagingDirectory = File(modulesRoot, ".staging-${UUID.randomUUID()}")
        var finalDirectory: File? = null
        var backupDirectory: File? = null
        try {
            val manifest = try {
                ZipFile(archiveFile).use { zipFile ->
                    val inspected = ModuleArchive.inspect(zipFile)
                    ModuleArchive.extract(zipFile, stagingDirectory)
                    inspected
                }
            } catch (error: ModulePackageException) {
                throw error
            } catch (error: IOException) {
                throw ModulePackageException("Invalid module archive: ${error.message}")
            }

            if (!File(stagingDirectory, manifest.entry).isFile) {
                throw ModulePackageException("Extracted entry script is missing: ${manifest.entry}")
            }

            finalDirectory = File(modulesRoot, manifest.id)
            val rootCanonical = modulesRoot.canonicalFile
            val finalCanonical = finalDirectory.canonicalFile
            if (finalCanonical.parentFile != rootCanonical) {
                throw ModulePackageException("Invalid module id path: ${manifest.id}")
            }

            if (finalCanonical.exists()) {
                backupDirectory = File(modulesRoot, ".backup-${manifest.id}-${UUID.randomUUID()}")
                if (!finalCanonical.renameTo(backupDirectory)) {
                    throw ModulePackageException("Unable to replace installed module ${manifest.id}")
                }
            }
            if (!stagingDirectory.renameTo(finalCanonical)) {
                if (backupDirectory?.exists() == true) {
                    runCatching { backupDirectory?.renameTo(finalCanonical) }
                }
                throw ModulePackageException("Unable to store module ${manifest.id}")
            }
            backupDirectory?.let { deleteRecursively(it) }

            return InstalledModule(
                manifest = manifest,
                directory = finalCanonical,
                installedAtMillis = File(finalCanonical, "manifest.json").lastModified(),
                archiveSha256 = archiveSha256,
            )
        } finally {
            if (stagingDirectory.exists()) {
                deleteRecursively(stagingDirectory)
            }
        }
    }

    fun listInstalled(): List<InstalledModule> {
        if (!modulesRoot.isDirectory) {
            return emptyList()
        }
        val result = mutableListOf<InstalledModule>()
        modulesRoot.listFiles().orEmpty().forEach { directory ->
            if (!directory.isDirectory || directory.name.startsWith(".")) {
                return@forEach
            }
            val manifestFile = File(directory, "manifest.json")
            if (!manifestFile.isFile) {
                return@forEach
            }
            val manifest = runCatching {
                ModuleManifestParser.parse(manifestFile.readText(Charsets.UTF_8))
            }.getOrNull() ?: return@forEach
            if (manifest.id != directory.name) {
                return@forEach
            }
            val module = InstalledModule(
                manifest = manifest,
                directory = directory,
                installedAtMillis = manifestFile.lastModified(),
            )
            if (module.entryFile.isFile) {
                result += module
            }
        }
        return result.sortedWith(
            compareBy<InstalledModule> { it.manifest.name.lowercase(Locale.ROOT) }
                .thenBy { it.manifest.id },
        )
    }

    fun findInstalled(moduleId: String): InstalledModule? =
        listInstalled().firstOrNull { it.manifest.id == moduleId }

    fun delete(moduleId: String): Boolean {
        if (!MODULE_ID_PATTERN.matches(moduleId)) {
            return false
        }
        val rootCanonical = modulesRoot.canonicalFile
        val target = File(modulesRoot, moduleId).canonicalFile
        if (target.parentFile != rootCanonical || !target.isDirectory) {
            return false
        }
        return deleteRecursively(target)
    }

    private fun ensureRoot() {
        if (!modulesRoot.isDirectory && !modulesRoot.mkdirs()) {
            throw ModulePackageException("Unable to create module directory: ${modulesRoot.path}")
        }
    }

    private fun deleteRecursively(file: File): Boolean {
        var success = true
        if (file.isDirectory) {
            file.listFiles()?.forEach { child ->
                success = deleteRecursively(child) && success
            }
        }
        return file.delete() && success
    }

    private fun ByteArray.toHex(): String = joinToString("") {
        String.format(Locale.ROOT, "%02x", it.toInt() and 0xFF)
    }

    private companion object {
        const val MAX_ARCHIVE_BYTES = 128L * 1024L * 1024L
        val MODULE_ID_PATTERN = Regex("^[a-z0-9]+(?:-[a-z0-9]+)*$")
    }
}
