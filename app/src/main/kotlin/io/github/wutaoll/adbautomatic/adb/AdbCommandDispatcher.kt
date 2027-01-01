package io.github.wutaoll.adbautomatic.adb

import java.io.File
import java.io.IOException

class AdbCommandDispatcher(
    private val client: AdbClient,
    private val serialProvider: () -> String? = { null },
    private val localBaseDirectory: File = File("."),
    private val waitTimeoutMillis: Long = DEFAULT_WAIT_TIMEOUT_MILLIS,
) {
    fun executeLine(line: String): AdbExecutionResult {
        val command = try {
            AdbCommandParser.parse(line)
        } catch (error: AdbParseException) {
            return failure(error.message ?: "Invalid adb command")
        }
        return execute(command)
    }

    fun executeArguments(arguments: List<String>): AdbExecutionResult {
        val command = try {
            AdbCommandParser.parseArguments(arguments)
        } catch (error: AdbParseException) {
            return failure(error.message ?: "Invalid adb command")
        }
        return execute(command)
    }

    fun execute(command: AdbCommand): AdbExecutionResult {
        return try {
            when (command) {
                is AdbCommand.Devices -> executeDevices(command)
                AdbCommand.WaitForDevice -> executeWaitForDevice()
                AdbCommand.GetState -> executeGetState()
                is AdbCommand.Shell -> executeShell(command)
                is AdbCommand.Push -> executePush(command)
                is AdbCommand.Pull -> executePull(command)
                is AdbCommand.Install -> executeInstall(command)
                is AdbCommand.Uninstall -> executeUninstall(command)
                is AdbCommand.Reboot -> executeReboot(command)
            }
        } catch (error: AdbClientException) {
            failure(error.message ?: "ADB request failed", connectionFailed = true)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            failure("Interrupted")
        } catch (error: IOException) {
            failure(error.message ?: "I/O error", connectionFailed = true)
        }
    }

    private fun executeDevices(command: AdbCommand.Devices): AdbExecutionResult {
        val serial = serialProvider()?.takeIf { it.isNotBlank() } ?: "unknown"
        val output = buildString {
            append("List of devices attached\n")
            append(serial)
            append("\tdevice")
            if (command.long) {
                append("\ttransport_id=usb")
            }
        }
        return success(output)
    }

    private fun executeWaitForDevice(): AdbExecutionResult {
        client.waitForDevice(waitTimeoutMillis)
        return success("")
    }

    private fun executeGetState(): AdbExecutionResult {
        client.waitForDevice(0L)
        return success("device")
    }

    private fun executeShell(command: AdbCommand.Shell): AdbExecutionResult {
        val response = client.shell(command.command)
        return AdbExecutionResult(
            exitCode = response.exitCode,
            stdout = response.stdout,
            stderr = response.stderr,
        )
    }

    private fun executePush(command: AdbCommand.Push): AdbExecutionResult {
        val localFile = resolveLocal(command.local)
        if (!localFile.isFile) {
            return failure("${command.local}: file not found")
        }
        return operationResult(client.push(localFile, command.remote))
    }

    private fun executePull(command: AdbCommand.Pull): AdbExecutionResult {
        val requestedDestination = resolveLocal(command.local)
        val destination = if (
            requestedDestination.isDirectory ||
            command.local.endsWith("/") ||
            command.local.endsWith("\\")
        ) {
            val remoteName = File(command.remote.trimEnd('/')).name
            if (remoteName.isEmpty()) {
                return failure("Remote path does not name a file: ${command.remote}")
            }
            File(requestedDestination, remoteName).normalize()
        } else {
            requestedDestination
        }
        val parent = destination.absoluteFile.parentFile
        if (parent != null && !parent.isDirectory) {
            return failure("${parent.path}: directory not found")
        }
        return operationResult(client.pull(command.remote, destination))
    }

    private fun executeInstall(command: AdbCommand.Install): AdbExecutionResult {
        val apkFile = resolveLocal(command.apk)
        if (!apkFile.isFile) {
            return failure("${command.apk}: APK not found")
        }
        return operationResult(
            client.install(
                apkFile = apkFile,
                replace = command.replace,
                grantPermissions = command.grantPermissions,
            ),
        )
    }

    private fun executeUninstall(command: AdbCommand.Uninstall): AdbExecutionResult =
        operationResult(client.uninstall(command.packageName, command.keepData))

    private fun executeReboot(command: AdbCommand.Reboot): AdbExecutionResult {
        client.reboot(command.mode)
        return success("")
    }

    private fun resolveLocal(path: String): File {
        val file = File(path)
        return if (file.isAbsolute) file.normalize() else File(localBaseDirectory, path).normalize()
    }

    private fun operationResult(result: AdbOperationResult): AdbExecutionResult =
        if (result.success) {
            success(result.message)
        } else {
            failure(result.message.ifBlank { "ADB operation failed" })
        }

    private fun success(output: String): AdbExecutionResult =
        AdbExecutionResult(
            exitCode = 0,
            stdout = if (output.isBlank()) "" else "$output\n",
        )

    private fun failure(
        message: String,
        connectionFailed: Boolean = false,
    ): AdbExecutionResult =
        AdbExecutionResult(
            exitCode = 1,
            stderr = message,
            connectionFailed = connectionFailed,
        )

    private companion object {
        const val DEFAULT_WAIT_TIMEOUT_MILLIS = 30_000L
    }
}
