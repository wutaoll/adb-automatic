package io.github.wutaoll.adbautomatic.adb

sealed interface AdbCommand {
    data class Devices(val long: Boolean) : AdbCommand
    data object WaitForDevice : AdbCommand
    data object GetState : AdbCommand
    data class Shell(val command: String) : AdbCommand
    data class Push(val local: String, val remote: String) : AdbCommand
    data class Pull(val remote: String, val local: String) : AdbCommand
    data class Install(
        val apk: String,
        val replace: Boolean,
        val grantPermissions: Boolean,
    ) : AdbCommand

    data class Uninstall(
        val packageName: String,
        val keepData: Boolean,
    ) : AdbCommand

    data class Reboot(val mode: String? = null) : AdbCommand
}

class AdbParseException(message: String) : IllegalArgumentException(message)

object AdbCommandParser {
    fun parse(line: String): AdbCommand {
        val input = line.trim()
        if (input.isEmpty()) {
            throw AdbParseException("Command is empty")
        }
        if (!input.startsWith("adb") || (input.length > 3 && !input[3].isWhitespace())) {
            throw AdbParseException("Commands must start with 'adb'")
        }

        val remainder = if (input.length == 3) "" else input.substring(3).trimStart()
        if (remainder.isEmpty()) {
            throw AdbParseException("Missing adb command")
        }

        if (isVerb(remainder, "shell")) {
            val command = stripMatchingOuterQuotes(remainder.substring(5).trim())
            if (command.isEmpty()) {
                throw AdbParseException("'adb shell' requires a command")
            }
            return AdbCommand.Shell(command)
        }

        val tokens = tokenize(remainder)
        return parseVerb(tokens.first(), tokens.drop(1))
    }

    fun parseArguments(arguments: List<String>): AdbCommand {
        if (arguments.isEmpty()) {
            throw AdbParseException("Missing adb command")
        }
        val verb = arguments.first()
        val operands = arguments.drop(1)
        if (verb == "shell") {
            val command = operands.joinToString(" ").trim()
            if (command.isEmpty()) {
                throw AdbParseException("'adb shell' requires a command")
            }
            return AdbCommand.Shell(command)
        }
        return parseVerb(verb, operands)
    }

    private fun parseVerb(verb: String, operands: List<String>): AdbCommand {
        return when (verb) {
            "devices" -> parseDevices(operands)
            "wait-for-device" -> requireNoOperands("wait-for-device", operands, AdbCommand.WaitForDevice)
            "get-state" -> requireNoOperands("get-state", operands, AdbCommand.GetState)
            "push" -> parsePush(operands)
            "pull" -> parsePull(operands)
            "install" -> parseInstall(operands)
            "uninstall" -> parseUninstall(operands)
            "reboot" -> parseReboot(operands)
            else -> throw AdbParseException("Unsupported adb command: $verb")
        }
    }

    private fun parseDevices(operands: List<String>): AdbCommand.Devices = when {
        operands.isEmpty() -> AdbCommand.Devices(long = false)
        operands == listOf("-l") -> AdbCommand.Devices(long = true)
        else -> throw AdbParseException("Usage: adb devices [-l]")
    }

    private fun parsePush(operands: List<String>): AdbCommand.Push {
        if (operands.size != 2 || operands.any { it.isEmpty() }) {
            throw AdbParseException("Usage: adb push <local> <remote>")
        }
        return AdbCommand.Push(local = operands[0], remote = operands[1])
    }

    private fun parsePull(operands: List<String>): AdbCommand.Pull {
        if (operands.size != 2 || operands.any { it.isEmpty() }) {
            throw AdbParseException("Usage: adb pull <remote> <local>")
        }
        return AdbCommand.Pull(remote = operands[0], local = operands[1])
    }

    private fun parseInstall(operands: List<String>): AdbCommand.Install {
        var replace = false
        var grantPermissions = false
        var index = 0
        while (index < operands.size && operands[index].startsWith("-")) {
            val flag = operands[index]
            if (flag.length < 2 || flag.startsWith("--")) {
                throw AdbParseException("Unsupported install option: $flag")
            }
            for (shortFlag in flag.drop(1)) {
                when (shortFlag) {
                    'r' -> replace = true
                    'g' -> grantPermissions = true
                    else -> throw AdbParseException("Unsupported install option: -$shortFlag")
                }
            }
            index += 1
        }
        if (index >= operands.size) {
            throw AdbParseException("Usage: adb install [-r] [-g] <apk>")
        }
        if (index != operands.lastIndex) {
            throw AdbParseException("Unexpected argument after APK path")
        }
        return AdbCommand.Install(
            apk = operands[index],
            replace = replace,
            grantPermissions = grantPermissions,
        )
    }

    private fun parseUninstall(operands: List<String>): AdbCommand.Uninstall {
        var keepData = false
        var index = 0
        if (operands.firstOrNull() == "-k") {
            keepData = true
            index = 1
        }
        if (index >= operands.size || index != operands.lastIndex) {
            throw AdbParseException("Usage: adb uninstall [-k] <package>")
        }
        return AdbCommand.Uninstall(packageName = operands[index], keepData = keepData)
    }

    private fun parseReboot(operands: List<String>): AdbCommand.Reboot {
        if (operands.size > 1) {
            throw AdbParseException("Usage: adb reboot [mode]")
        }
        val mode = operands.firstOrNull()?.takeIf { it.isNotBlank() }
        return AdbCommand.Reboot(mode)
    }

    private fun <T : AdbCommand> requireNoOperands(
        verb: String,
        operands: List<String>,
        command: T,
    ): T {
        if (operands.isNotEmpty()) {
            throw AdbParseException("Usage: adb $verb")
        }
        return command
    }

    private fun isVerb(input: String, verb: String): Boolean =
        input == verb || (input.startsWith(verb) && input.getOrNull(verb.length)?.isWhitespace() == true)

    private fun stripMatchingOuterQuotes(input: String): String {
        if (input.length < 2) {
            return input
        }
        val first = input.first()
        val last = input.last()
        if ((first == '\'' || first == '"') && first == last) {
            return input.substring(1, input.length - 1).trim()
        }
        return input
    }

    private fun tokenize(input: String): List<String> {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var quote: Char? = null
        var escaped = false
        var tokenStarted = false

        for (character in input) {
            if (escaped) {
                current.append(character)
                escaped = false
                tokenStarted = true
                continue
            }

            when {
                quote == '\'' -> {
                    if (character == '\'') {
                        quote = null
                    } else {
                        current.append(character)
                        tokenStarted = true
                    }
                }

                quote == '"' -> when (character) {
                    '"' -> quote = null
                    '\\' -> escaped = true
                    else -> {
                        current.append(character)
                        tokenStarted = true
                    }
                }

                character == '\\' -> {
                    escaped = true
                    tokenStarted = true
                }

                character == '\'' || character == '"' -> {
                    quote = character
                    tokenStarted = true
                }

                character.isWhitespace() -> {
                    if (tokenStarted) {
                        tokens += current.toString()
                        current.clear()
                        tokenStarted = false
                    }
                }

                else -> {
                    current.append(character)
                    tokenStarted = true
                }
            }
        }

        if (escaped) {
            throw AdbParseException("Trailing escape character")
        }
        if (quote != null) {
            throw AdbParseException("Unclosed quote")
        }
        if (tokenStarted) {
            tokens += current.toString()
        }
        return tokens
    }
}
