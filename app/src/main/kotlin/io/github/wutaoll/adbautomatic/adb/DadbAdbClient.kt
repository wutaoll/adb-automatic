package io.github.wutaoll.adbautomatic.adb

import android.hardware.usb.UsbManager
import dadb.AdbAuthException
import dadb.AdbException
import dadb.AdbStreamOpenException
import dadb.Dadb
import dadb.InstallResult
import dadb.SyncResult
import dadb.UninstallResult
import io.github.wutaoll.adbautomatic.relay.UsbAdbRelay
import io.github.wutaoll.adbautomatic.usb.AdbKeyStore
import io.github.wutaoll.adbautomatic.usb.UsbTarget
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.min

class DadbAdbClient(
    private val usbManager: UsbManager,
    private val target: UsbTarget,
    private val keyStore: AdbKeyStore,
    private val connectTimeoutMillis: Int = DEFAULT_CONNECT_TIMEOUT_MILLIS,
    private val socketTimeoutMillis: Int = DEFAULT_SOCKET_TIMEOUT_MILLIS,
    resetInterfaceOnFirstConnect: Boolean = false,
) : AdbClient {
    private var relay: UsbAdbRelay? = null
    private var dadb: Dadb? = null
    private var closed = false
    private var resetInterfaceOnNextConnect = resetInterfaceOnFirstConnect

    val needsInterfaceReset: Boolean
        @Synchronized
        get() = resetInterfaceOnNextConnect || relay?.hasProtocolSyncError == true

    @Synchronized
    override fun shell(command: String): AdbShellResult =
        withConnection("shell") { client ->
            val response = client.shell(command)
            AdbShellResult(
                stdout = response.output,
                stderr = response.errorOutput,
                exitCode = response.exitCode,
            )
        }

    @Synchronized
    override fun push(localFile: File, remotePath: String): AdbOperationResult {
        if (!localFile.isFile) {
            return AdbOperationResult(false, "Local file not found: ${localFile.path}")
        }
        return withConnection("push") { client ->
            when (
                val result = client.push(
                    src = localFile,
                    remotePath = remotePath,
                    mode = DEFAULT_REMOTE_FILE_MODE,
                    lastModifiedMs = localFile.lastModified(),
                )
            ) {
                is SyncResult.Success -> AdbOperationResult(
                    success = true,
                    message = "Pushed ${localFile.name} to $remotePath",
                )

                is SyncResult.Failure -> AdbOperationResult(false, result.reason)
            }
        }
    }

    @Synchronized
    override fun pull(remotePath: String, localFile: File): AdbOperationResult {
        val parent = localFile.absoluteFile.parentFile
        if (parent != null && !parent.isDirectory) {
            return AdbOperationResult(false, "Local directory not found: ${parent.path}")
        }
        return withConnection("pull") { client ->
            when (val result = client.pull(localFile, remotePath)) {
                is SyncResult.Success -> AdbOperationResult(
                    success = true,
                    message = "Pulled $remotePath to ${localFile.name}",
                )

                is SyncResult.Failure -> AdbOperationResult(false, result.reason)
            }
        }
    }

    @Synchronized
    override fun install(
        apkFile: File,
        replace: Boolean,
        grantPermissions: Boolean,
    ): AdbOperationResult {
        if (!apkFile.isFile) {
            return AdbOperationResult(false, "APK not found: ${apkFile.path}")
        }
        val options = buildList {
            if (replace) add("-r")
            if (grantPermissions) add("-g")
        }
        return withConnection("install") { client ->
            when (val result = client.install(apkFile, *options.toTypedArray())) {
                is InstallResult.Success -> AdbOperationResult(true, "Success")
                is InstallResult.Failure -> AdbOperationResult(false, result.reason)
            }
        }
    }

    @Synchronized
    override fun uninstall(packageName: String, keepData: Boolean): AdbOperationResult =
        withConnection("uninstall") { client ->
            if (keepData) {
                val response = client.shell("pm uninstall -k ${shellQuote(packageName)}")
                AdbOperationResult(
                    success = response.exitCode == 0,
                    message = response.allOutput.trim(),
                )
            } else {
                when (val result = client.uninstall(packageName)) {
                    is UninstallResult.Success -> AdbOperationResult(true, "Success")
                    is UninstallResult.Failure -> AdbOperationResult(false, result.reason)
                }
            }
        }

    @Synchronized
    override fun reboot(mode: String?) {
        try {
            withConnection("reboot") { client ->
                val destination = if (mode.isNullOrBlank()) "reboot:" else "reboot:$mode"
                val stream = client.open(destination)
                runCatching { stream.close() }
            }
        } catch (error: AdbClientException) {
            val message = error.message.orEmpty()
            if (
                message.contains("Connection lost", ignoreCase = true) ||
                message.contains("Connection closed", ignoreCase = true) ||
                message.contains("detached", ignoreCase = true) ||
                message.contains("EOF", ignoreCase = true)
            ) {
                resetTransport()
                return
            }
            throw error
        }
        resetTransport()
    }

    @Synchronized
    override fun waitForDevice(timeoutMillis: Long) {
        val timeout = timeoutMillis.coerceAtLeast(0L)
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout)
        var lastError: Throwable? = null
        var firstAttempt = true

        while (firstAttempt || System.nanoTime() < deadlineNanos) {
            firstAttempt = false
            try {
                val client = ensureConnected()
                val response = client.shell(READINESS_COMMAND)
                if (response.exitCode == 0) {
                    return
                }
                lastError = AdbClientException(
                    "ADB readiness check failed with exit code ${response.exitCode}",
                )
                resetTransport()
            } catch (error: AdbAuthException) {
                resetTransport()
                throw AdbClientException(DEVICE_UNAUTHORIZED_MESSAGE, error)
            } catch (error: Throwable) {
                resetTransport()
                lastError = error
            }

            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0L) {
                break
            }
            val remainingMillis = TimeUnit.NANOSECONDS.toMillis(remainingNanos)
            val sleepMillis = min(RETRY_DELAY_MILLIS, remainingMillis).coerceAtLeast(1L)
            try {
                Thread.sleep(sleepMillis)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw AdbClientException("Interrupted while waiting for the ADB device", error)
            }
        }

        val detail = lastError?.message?.takeIf { it.isNotBlank() }
        val message = if (detail == null) {
            "Timed out waiting for the ADB device"
        } else {
            "Timed out waiting for the ADB device: $detail"
        }
        throw AdbClientException(message, lastError)
    }

    @Synchronized
    override fun close() {
        if (closed) {
            return
        }
        closed = true
        resetTransport()
    }

    private fun ensureConnected(): Dadb {
        check(!closed) { "ADB client is closed" }
        dadb?.let { return it }

        val adbInterface = target.adbInterfaces.firstOrNull { it.hasBulkEndpoints }
            ?: throw AdbClientException("No ADB interface with bulk endpoints was found")
        val shouldResetInterface = resetInterfaceOnNextConnect
        resetInterfaceOnNextConnect = false
        val newRelay = UsbAdbRelay(usbManager, target, adbInterface)
        val port = try {
            newRelay.start(resetInterface = shouldResetInterface)
        } catch (error: Throwable) {
            throw AdbClientException(
                "Unable to start the USB ADB relay: ${error.message}",
                error,
            )
        }

        val keyPair = try {
            keyStore.loadOrCreate()
        } catch (error: Throwable) {
            newRelay.close()
            throw AdbClientException("Unable to load the ADB key pair: ${error.message}", error)
        }

        val client = try {
            Dadb.create(
                host = RELAY_HOST,
                port = port,
                keyPair = keyPair,
                connectTimeout = connectTimeoutMillis,
                socketTimeout = socketTimeoutMillis,
                keepAlive = true,
            )
        } catch (error: Throwable) {
            newRelay.close()
            throw AdbClientException("Unable to create the dadb client: ${error.message}", error)
        }

        relay = newRelay
        dadb = client
        return client
    }

    private fun <T> withConnection(operation: String, block: (Dadb) -> T): T {
        val client = ensureConnected()
        try {
            return block(client)
        } catch (error: AdbStreamOpenException) {
            // Stream was refused before the command started; retry once on the same connection,
            // then fall back to a fresh transport if it is no longer healthy.
            try {
                Thread.sleep(STREAM_RETRY_DELAY_MILLIS)
                return block(client)
            } catch (_: Throwable) {
                resetTransport()
            }
            repeat(2) { attempt ->
                try {
                    return block(ensureConnected())
                } catch (retryError: AdbAuthException) {
                    resetTransport()
                    throw AdbClientException(DEVICE_UNAUTHORIZED_MESSAGE, retryError)
                } catch (retryError: AdbException) {
                    val syncError = relay?.hasProtocolSyncError == true
                    resetTransport()
                    if (!syncError || attempt == 1) {
                        throw AdbClientException(
                            "$operation failed: ${retryError.message ?: retryError.javaClass.simpleName}",
                            retryError,
                        )
                    }
                } catch (retryError: IOException) {
                    val syncError = relay?.hasProtocolSyncError == true
                    resetTransport()
                    if (!syncError || attempt == 1) {
                        throw AdbClientException(
                            "$operation failed: ${retryError.message ?: "I/O error"}",
                            retryError,
                        )
                    }
                }
            }
            throw AdbClientException("$operation failed: USB protocol sync retry exhausted")
        } catch (error: AdbAuthException) {
            resetTransport()
            throw AdbClientException(DEVICE_UNAUTHORIZED_MESSAGE, error)
        } catch (error: AdbException) {
            resetTransport()
            throw AdbClientException("$operation failed: ${error.message ?: error.javaClass.simpleName}", error)
        } catch (error: IOException) {
            resetTransport()
            throw AdbClientException("$operation failed: ${error.message ?: "I/O error"}", error)
        }
    }

    private fun resetTransport() {
        val currentDadb = dadb
        val currentRelay = relay
        if (currentRelay?.hasProtocolSyncError == true) {
            resetInterfaceOnNextConnect = true
        }
        dadb = null
        relay = null
        runCatching { currentDadb?.close() }
        runCatching { currentRelay?.close() }
    }

    private fun shellQuote(value: String): String = "'${value.replace("'", "'\\''")}'"

    private companion object {
        const val RELAY_HOST = "127.0.0.1"
        const val READINESS_COMMAND = "true"
        const val DEFAULT_REMOTE_FILE_MODE = 420
        const val DEFAULT_CONNECT_TIMEOUT_MILLIS = 10_000
        const val DEFAULT_SOCKET_TIMEOUT_MILLIS = 30_000
        const val RETRY_DELAY_MILLIS = 250L
        const val STREAM_RETRY_DELAY_MILLIS = 100L
        const val DEVICE_UNAUTHORIZED_MESSAGE =
            "ADB device is unauthorized. Approve the USB debugging key on the target."
    }
}
