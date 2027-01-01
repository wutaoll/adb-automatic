package io.github.wutaoll.adbautomatic.module

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ModuleManifestTest {
    @Test
    fun parsesCompleteManifest() {
        val manifest = ModuleManifestParser.parse(
            """
            {
              "moduleApi": 1,
              "id": "sample-device-info",
              "name": "Sample Device Info",
              "version": "1.2.0",
              "description": "Read properties.",
              "entry": "scripts/main.sh",
              "targets": {
                "model": ["OXF-AN10"],
                "buildContains": ["4.2.0.125"]
              },
              "runtime": {
                "shell": "posix-sh",
                "autoReconnect": false
              },
              "payload": ["payload/bin/tool", "payload/data.txt"]
            }
            """.trimIndent(),
        )

        assertEquals(1, manifest.moduleApi)
        assertEquals("sample-device-info", manifest.id)
        assertEquals("1.2.0", manifest.version)
        assertEquals(listOf("OXF-AN10"), manifest.targets.models)
        assertEquals(listOf("4.2.0.125"), manifest.targets.buildContains)
        assertFalse(manifest.autoReconnect)
        assertEquals(listOf("payload/bin/tool", "payload/data.txt"), manifest.payload)
        assertTrue(manifest.targets.matches("OXF-AN10", "OXF-AN10 4.2.0.125(C00)"))
        assertFalse(manifest.targets.matches("OXF-AN10", "OXF-AN10 4.2.0.121"))
        assertFalse(manifest.targets.matches("ELSA-AN00", "OXF-AN10 4.2.0.125"))
    }

    @Test
    fun rejectsUnsupportedApiAndUnsafePaths() {
        assertThrows(ModuleManifestException::class.java) {
            ModuleManifestParser.parse(
                baseManifest(api = 2),
            )
        }
        assertThrows(ModuleManifestException::class.java) {
            ModuleManifestParser.parse(
                baseManifest(entry = "../escape.sh"),
            )
        }
        assertThrows(ModuleManifestException::class.java) {
            ModuleManifestParser.parse(
                baseManifest(payload = """["payload/a.txt", "payload/../b.txt"]"""),
            )
        }
        assertThrows(ModuleManifestException::class.java) {
            ModuleManifestParser.parse(
                baseManifest(runtime = """{"shell":"bash"}"""),
            )
        }
    }

    @Test
    fun emptyTargetsMatchAnyDevice() {
        val manifest = ModuleManifestParser.parse(baseManifest())
        assertTrue(manifest.targets.matchesAny)
        assertTrue(manifest.targets.matches("anything", "anything"))
    }

    private fun baseManifest(
        api: Int = 1,
        entry: String = "scripts/main.sh",
        runtime: String = """{"shell":"posix-sh","autoReconnect":true}""",
        payload: String = """["payload/a.txt"]""",
    ): String = """
        {
          "moduleApi": $api,
          "id": "sample-module",
          "name": "Sample Module",
          "version": "1.0.0",
          "entry": "$entry",
          "runtime": $runtime,
          "payload": $payload
        }
    """.trimIndent()
}
