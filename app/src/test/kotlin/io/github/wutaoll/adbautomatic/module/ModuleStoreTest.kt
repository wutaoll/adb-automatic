package io.github.wutaoll.adbautomatic.module

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModuleStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun importsValidModuleAndReplacesExistingVersion() {
        val store = ModuleStore(File(temporaryFolder.root, "modules"))
        val firstArchive = validArchive(version = "1.0.0", payload = "first")

        val installed = store.importStream(ByteArrayInputStream(firstArchive))

        assertEquals("sample-module", installed.manifest.id)
        assertEquals("1.0.0", installed.manifest.version)
        assertTrue(installed.entryFile.isFile)
        assertEquals("first", File(installed.directory, "payload/data.txt").readText())
        assertNotNull(installed.archiveSha256)
        assertEquals(1, store.listInstalled().size)

        val secondArchive = validArchive(version = "1.1.0", payload = "second")
        val replaced = store.importStream(ByteArrayInputStream(secondArchive))
        assertEquals("1.1.0", replaced.manifest.version)
        assertEquals("second", File(replaced.directory, "payload/data.txt").readText())
        assertEquals(1, store.listInstalled().size)

        assertTrue(store.delete("sample-module"))
        assertTrue(store.listInstalled().isEmpty())
        assertFalse(store.delete("sample-module"))
    }

    @Test
    fun rejectsChecksumMismatchAndMissingChecksumFile() {
        val store = ModuleStore(File(temporaryFolder.root, "modules"))
        val mismatch = zipOf(
            "manifest.json" to manifestBytes("1.0.0"),
            "scripts/main.sh" to "#!/system/bin/sh\n".toByteArray(),
            "payload/data.txt" to "tampered".toByteArray(),
            "SHA256SUMS" to "${"0".repeat(64)}  payload/data.txt\n".toByteArray(),
        )
        assertThrows(ModulePackageException::class.java) {
            store.importStream(ByteArrayInputStream(mismatch))
        }

        val missingSums = zipOf(
            "manifest.json" to manifestBytes("1.0.0"),
            "scripts/main.sh" to "#!/system/bin/sh\n".toByteArray(),
            "payload/data.txt" to "payload".toByteArray(),
        )
        assertThrows(ModulePackageException::class.java) {
            store.importStream(ByteArrayInputStream(missingSums))
        }
    }

    @Test
    fun rejectsTraversalAndSymbolicLinksWithoutExtracting() {
        val store = ModuleStore(File(temporaryFolder.root, "modules"))
        val traversal = zipOf(
            "manifest.json" to manifestBytes("1.0.0"),
            "scripts/main.sh" to "#!/system/bin/sh\n".toByteArray(),
            "../escape.txt" to "bad".toByteArray(),
            "payload/data.txt" to "payload".toByteArray(),
            "SHA256SUMS" to (sha256("payload".toByteArray()) + "  payload/data.txt\n").toByteArray(),
        )
        assertThrows(ModulePackageException::class.java) {
            store.importStream(ByteArrayInputStream(traversal))
        }
        assertFalse(File(temporaryFolder.root, "escape.txt").exists())

        val symlinkArchive = patchExternalAttributes(
            zip = zipOf(
                "manifest.json" to manifestBytes("1.0.0"),
                "scripts/main.sh" to "#!/system/bin/sh\n".toByteArray(),
                "payload/data.txt" to "payload".toByteArray(),
                "link" to "/system/bin/sh".toByteArray(),
                "SHA256SUMS" to (sha256("payload".toByteArray()) +
                    "  payload/data.txt\n").toByteArray(),
            ),
            entryName = "link",
            externalAttributes = 0xA1FF0000L,
        )
        assertThrows(ModulePackageException::class.java) {
            store.importStream(ByteArrayInputStream(symlinkArchive))
        }
        assertTrue(store.listInstalled().isEmpty())
    }

    @Test
    fun extractsPayloadUnchanged() {
        val store = ModuleStore(File(temporaryFolder.root, "modules"))
        val payload = ByteArray(64 * 1024) { (it % 251).toByte() }
        val archive = zipOf(
            "manifest.json" to manifestBytes("1.0.0"),
            "scripts/main.sh" to "#!/system/bin/sh\n".toByteArray(),
            "payload/data.txt" to payload,
            "SHA256SUMS" to (sha256(payload) + "  payload/data.txt\n").toByteArray(),
        )
        val installed = store.importStream(ByteArrayInputStream(archive))
        assertArrayEquals(payload, File(installed.directory, "payload/data.txt").readBytes())
    }

    private fun validArchive(version: String, payload: String): ByteArray {
        val payloadBytes = payload.toByteArray()
        return zipOf(
            "manifest.json" to manifestBytes(version),
            "scripts/main.sh" to "#!/system/bin/sh\n".toByteArray(),
            "payload/data.txt" to payloadBytes,
            "SHA256SUMS" to (sha256(payloadBytes) + "  payload/data.txt\n").toByteArray(),
        )
    }

    private fun manifestBytes(version: String): ByteArray = """
        {
          "moduleApi": 1,
          "id": "sample-module",
          "name": "Sample Module",
          "version": "$version",
          "entry": "scripts/main.sh",
          "runtime": {"shell": "posix-sh", "autoReconnect": true},
          "payload": ["payload/data.txt"]
        }
    """.trimIndent().toByteArray()

    private fun zipOf(vararg entries: Pair<String, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            entries.forEach { (name, data) ->
                val entry = ZipEntry(name).apply {
                    time = 0L
                }
                zip.putNextEntry(entry)
                zip.write(data)
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun sha256(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") {
            "%02x".format(it.toInt() and 0xFF)
        }

    private fun patchExternalAttributes(
        zip: ByteArray,
        entryName: String,
        externalAttributes: Long,
    ): ByteArray {
        val result = zip.copyOf()
        val nameBytes = entryName.toByteArray()
        var offset = 0
        while (offset + 46 <= result.size) {
            val signature = (result[offset].toInt() and 0xFF) or
                ((result[offset + 1].toInt() and 0xFF) shl 8) or
                ((result[offset + 2].toInt() and 0xFF) shl 16) or
                ((result[offset + 3].toInt() and 0xFF) shl 24)
            if (signature == 0x02014B50) {
                val nameLength = (result[offset + 28].toInt() and 0xFF) or
                    ((result[offset + 29].toInt() and 0xFF) shl 8)
                if (nameLength == nameBytes.size &&
                    result.copyOfRange(offset + 46, offset + 46 + nameLength).contentEquals(nameBytes)
                ) {
                    result[offset + 38] = (externalAttributes and 0xFF).toByte()
                    result[offset + 39] = ((externalAttributes ushr 8) and 0xFF).toByte()
                    result[offset + 40] = ((externalAttributes ushr 16) and 0xFF).toByte()
                    result[offset + 41] = ((externalAttributes ushr 24) and 0xFF).toByte()
                    return result
                }
            }
            offset += 1
        }
        error("Central directory entry not found: $entryName")
    }
}
