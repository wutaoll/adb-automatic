package io.github.wutaoll.adbautomatic.adb

import java.io.Closeable
import java.io.File
import java.io.IOException

class AdbClientException(message: String, cause: Throwable? = null) : IOException(message, cause)

data class AdbShellResult(
    val stdout: String,
    val stderr: String,
    val exitCode: Int,
)

data class AdbOperationResult(
    val success: Boolean,
    val message: String,
)

data class AdbExecutionResult(
    val exitCode: Int,
    val stdout: String = "",
    val stderr: String = "",
    val connectionFailed: Boolean = false,
) {
    val isSuccess: Boolean
        get() = exitCode == 0
}

interface AdbClient : Closeable {
    fun shell(command: String): AdbShellResult

    fun push(localFile: File, remotePath: String): AdbOperationResult

    fun pull(remotePath: String, localFile: File): AdbOperationResult

    fun install(
        apkFile: File,
        replace: Boolean,
        grantPermissions: Boolean,
    ): AdbOperationResult

    fun uninstall(packageName: String, keepData: Boolean): AdbOperationResult

    fun reboot(mode: String?)

    fun waitForDevice(timeoutMillis: Long)
}
