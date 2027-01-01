package io.github.wutaoll.adbautomatic.module

data class ModuleTargets(
    val models: List<String> = emptyList(),
    val buildContains: List<String> = emptyList(),
) {
    val matchesAny: Boolean
        get() = models.isEmpty() && buildContains.isEmpty()

    fun matches(model: String, build: String): Boolean =
        (models.isEmpty() || models.contains(model)) &&
            (buildContains.isEmpty() || buildContains.any { build.contains(it) })
}

data class ModuleManifest(
    val moduleApi: Int,
    val id: String,
    val name: String,
    val version: String,
    val description: String,
    val entry: String,
    val targets: ModuleTargets = ModuleTargets(),
    val shell: String = "posix-sh",
    val autoReconnect: Boolean = true,
    val payload: List<String> = emptyList(),
)

class ModuleManifestException(message: String) : IllegalArgumentException(message)

object ModuleManifestParser {
    fun parse(jsonText: String): ModuleManifest {
        val root = try {
            ModuleJson.parse(jsonText)
        } catch (error: ModuleJsonException) {
            throw ModuleManifestException("Invalid manifest.json: ${error.message}")
        }
        return parseValue(root)
    }

    fun parseValue(value: ModuleJsonValue): ModuleManifest {
        val root = requireObject(value, "manifest")
        val moduleApi = when (val apiValue = root.values["moduleApi"]) {
            is ModuleJsonValue.NumberValue -> apiValue.intValueOrNull()
            else -> null
        } ?: fail("moduleApi must be 1")
        if (moduleApi != SUPPORTED_MODULE_API) {
            fail("moduleApi must be $SUPPORTED_MODULE_API")
        }

        val id = requireString(root, "id")
        if (!MODULE_ID_PATTERN.matches(id) || id.length > MAX_ID_LENGTH) {
            fail("id must use lowercase letters, digits and single hyphens")
        }
        val name = requireString(root, "name")
        if (name.length > MAX_NAME_LENGTH) {
            fail("name is too long")
        }
        val version = requireString(root, "version")
        if (!VERSION_PATTERN.matches(version) || version.length > MAX_VERSION_LENGTH) {
            fail("version contains unsupported characters")
        }
        val entry = normalizeRequiredPath(requireString(root, "entry"), "entry")

        val description = when (val rawDescription = root.values["description"]) {
            null -> ""
            is ModuleJsonValue.StringValue -> rawDescription.value.trim()
            else -> fail("description must be a string")
        }

        val targets = parseTargets(root.values["targets"])
        val runtime = parseRuntime(root.values["runtime"])
        val payload = parsePayload(root.values["payload"])

        return ModuleManifest(
            moduleApi = moduleApi,
            id = id,
            name = name,
            version = version,
            description = description,
            entry = entry,
            targets = targets,
            shell = runtime.shell,
            autoReconnect = runtime.autoReconnect,
            payload = payload,
        )
    }

    fun normalizeRelativePath(rawPath: String, field: String): String {
        if (rawPath.isEmpty() || rawPath.any { it == '\u0000' }) {
            fail("$field must be a non-empty relative path")
        }
        if (rawPath.startsWith('/') || rawPath.contains('\\')) {
            fail("$field must be a relative POSIX path: $rawPath")
        }
        if (rawPath.length >= 2 && rawPath[1] == ':') {
            fail("$field must not contain a drive prefix: $rawPath")
        }
        val parts = rawPath.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) {
            fail("$field escapes the module directory: $rawPath")
        }
        return parts.joinToString("/")
    }

    private fun parseTargets(value: ModuleJsonValue?): ModuleTargets {
        if (value == null) {
            return ModuleTargets()
        }
        val targets = requireObject(value, "targets")
        return ModuleTargets(
            models = readStringArray(targets.values["model"], "targets.model"),
            buildContains = readStringArray(targets.values["buildContains"], "targets.buildContains"),
        )
    }

    private fun parseRuntime(value: ModuleJsonValue?): RuntimeConfig {
        if (value == null) {
            return RuntimeConfig()
        }
        val runtime = requireObject(value, "runtime")
        val shell = when (val rawShell = runtime.values["shell"]) {
            null -> "posix-sh"
            is ModuleJsonValue.StringValue -> rawShell.value.trim()
            else -> fail("runtime.shell must be a string")
        }
        if (shell != "posix-sh") {
            fail("runtime.shell must be 'posix-sh'")
        }
        val autoReconnect = when (val rawAutoReconnect = runtime.values["autoReconnect"]) {
            null -> true
            is ModuleJsonValue.BooleanValue -> rawAutoReconnect.value
            else -> fail("runtime.autoReconnect must be a boolean")
        }
        return RuntimeConfig(shell = shell, autoReconnect = autoReconnect)
    }

    private fun parsePayload(value: ModuleJsonValue?): List<String> {
        val values = readStringArray(value, "payload")
        val normalized = mutableListOf<String>()
        val seen = HashSet<String>()
        values.forEachIndexed { index, raw ->
            val path = normalizeRequiredPath(raw, "payload[$index]")
            if (!seen.add(path)) {
                fail("duplicate payload entry: $path")
            }
            normalized += path
        }
        return normalized
    }

    private fun readStringArray(value: ModuleJsonValue?, field: String): List<String> {
        if (value == null) {
            return emptyList()
        }
        val array = value as? ModuleJsonValue.ArrayValue ?: fail("$field must be an array")
        return array.values.mapIndexed { index, item ->
            val text = (item as? ModuleJsonValue.StringValue)?.value
                ?: fail("$field[$index] must be a string")
            if (text.isBlank()) {
                fail("$field[$index] must not be empty")
            }
            text.trim()
        }
    }

    private fun normalizeRequiredPath(rawPath: String, field: String): String {
        val normalized = normalizeRelativePath(rawPath, field)
        if (normalized.isEmpty()) {
            fail("$field must not be empty")
        }
        return normalized
    }

    private fun requireString(obj: ModuleJsonValue.ObjectValue, field: String): String {
        val value = (obj.values[field] as? ModuleJsonValue.StringValue)?.value
            ?: fail("manifest field '$field' must be a non-empty string")
        val trimmed = value.trim()
        if (trimmed.isEmpty()) {
            fail("manifest field '$field' must be a non-empty string")
        }
        return trimmed
    }

    private fun requireObject(value: ModuleJsonValue, field: String): ModuleJsonValue.ObjectValue =
        value as? ModuleJsonValue.ObjectValue ?: fail("$field must be an object")

    private fun fail(message: String): Nothing {
        throw ModuleManifestException(message)
    }

    private data class RuntimeConfig(
        val shell: String = "posix-sh",
        val autoReconnect: Boolean = true,
    )

    private const val SUPPORTED_MODULE_API = 1
    private const val MAX_ID_LENGTH = 80
    private const val MAX_NAME_LENGTH = 160
    private const val MAX_VERSION_LENGTH = 64
    private val MODULE_ID_PATTERN = Regex("^[a-z0-9]+(?:-[a-z0-9]+)*$")
    private val VERSION_PATTERN = Regex("^[0-9A-Za-z][0-9A-Za-z._+-]*$")
}
