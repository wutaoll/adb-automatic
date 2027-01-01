package io.github.wutaoll.adbautomatic.adb

import android.hardware.usb.UsbManager
import io.github.wutaoll.adbautomatic.usb.AdbKeyStore
import io.github.wutaoll.adbautomatic.usb.UsbTarget
import io.github.wutaoll.adbautomatic.usb.UsbTargetIdentity
import io.github.wutaoll.adbautomatic.usb.UsbTargetLocator
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.min

class ReconnectingAdbClient(
    private val usbManager: UsbManager,
    val targetIdentity: UsbTargetIdentity,
    private val keyStore: AdbKeyStore,
    private val permissionRequester: (UsbTarget) -> Unit = {},
    private val retryDelayMillis: Long = DEFAULT_RETRY_DELAY_MILLIS,
    private val connectTimeoutMillis: Int = DEFAULT_CONNECT_TIMEOUT_MILLIS,
    private val socketTimeoutMillis: Int = DEFAULT_SOCKET_TIMEOUT_MILLIS,
) : AdbClient {
    private val locator = UsbTargetLocator(usbManager)
    private var delegate: DadbAdbClient? = null
    private var delegateTarget: UsbTarget? = null
    private var closed = false
    private var pendingInterfaceReset = false
    private var firstUnpermittedKey: String? = null
    private var firstUnpermittedNanos: Long = 0L
    private var lastPermissionKey: String? = null
    private var lastPermissionRequestNanos: Long = 0L

    fun findTarget(): UsbTarget? = locator.find(targetIdentity)

    @Synchronized
    override fun shell(command: String): AdbShellResult =
        withDelegate("shell") { client -> client.shell(command) }

    @Synchronized
    override fun push(localFile: File, remotePath: String): AdbOperationResult =
        withDelegate("push") { client -> client.push(localFile, remotePath) }

    @Synchronized
    override fun pull(remotePath: String, localFile: File): AdbOperationResult =
        withDelegate("pull") { client -> client.pull(remotePath, localFile) }

    @Synchronized
    override fun install(
        apkFile: File,
        replace: Boolean,
        grantPermissions: Boolean,
    ): AdbOperationResult =
        withDelegate("install") { client ->
            client.install(apkFile, replace, grantPermissions)
        }

    @Synchronized
    override fun uninstall(packageName: String, keepData: Boolean): AdbOperationResult =
        withDelegate("uninstall") { client -> client.uninstall(packageName, keepData) }

    @Synchronized
    override fun reboot(mode: String?) {
        withDelegate("reboot") { client -> client.reboot(mode) }
    }

    override fun waitForDevice(timeoutMillis: Long) {
        val timeout = timeoutMillis.coerceAtLeast(0L)
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout)
        var firstAttempt = true
        var lastError: String? = null

        while (firstAttempt || System.nanoTime() < deadlineNanos) {
            firstAttempt = false
            val attemptError = attemptWaitForDevice()
            if (attemptError == null) {
                return
            }
            lastError = attemptError

            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0L) {
                break
            }
            val remainingMillis = TimeUnit.NANOSECONDS.toMillis(remainingNanos)
            val sleepMillis = min(retryDelayMillis, remainingMillis).coerceAtLeast(1L)
            try {
                Thread.sleep(sleepMillis)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw AdbClientException("Interrupted while waiting for the ADB device", error)
            }
        }

        val detail = lastError?.takeIf { it.isNotBlank() }
        val message = if (detail == null) {
            "Timed out waiting for the ADB device"
        } else {
            "Timed out waiting for the ADB device: $detail"
        }
        throw AdbClientException(message)
    }

    @Synchronized
    fun invalidate() {
        pendingInterfaceReset = false
        firstUnpermittedKey = null
        closeDelegate()
    }

    @Synchronized
    override fun close() {
        if (closed) {
            return
        }
        closed = true
        closeDelegate()
    }

    private fun attemptWaitForDevice(): String? {
        synchronized(this) {
            check(!closed) { "ADB client is closed" }

            val target = findTarget() ?: return "Target USB device is not attached"
            if (!target.hasPermission) {
                maybeRequestPermission(target)
                return "USB permission is required for ${target.displayName}"
            }
            firstUnpermittedKey = null
            if (target.adbInterfaces.none { it.hasBulkEndpoints }) {
                return "No ADB interface with bulk endpoints was found"
            }

            val hadExistingDelegate = delegate != null
            val client = try {
                ensureDelegate(target)
            } catch (error: AdbClientException) {
                return error.message ?: "Unable to open the ADB target"
            }

            try {
                client.waitForDevice(0L)
                pendingInterfaceReset = false
                return null
            } catch (error: AdbClientException) {
                if (client.needsInterfaceReset) {
                    pendingInterfaceReset = true
                }
                closeDelegate()
                if (error.message?.contains("unauthorized", ignoreCase = true) == true) {
                    throw error
                }
                if (!hadExistingDelegate) {
                    return error.message ?: "ADB readiness check failed"
                }
            }

            // Cached delegate failed; retry once immediately on a fresh transport.
            val freshClient = try {
                ensureDelegate(target)
            } catch (error: AdbClientException) {
                return error.message ?: "Unable to open the ADB target"
            }
            return try {
                freshClient.waitForDevice(0L)
                pendingInterfaceReset = false
                null
            } catch (error: AdbClientException) {
                if (freshClient.needsInterfaceReset) {
                    pendingInterfaceReset = true
                }
                closeDelegate()
                if (error.message?.contains("unauthorized", ignoreCase = true) == true) {
                    throw error
                }
                error.message ?: "ADB readiness check failed"
            }
        }
    }

    private fun ensureDelegate(target: UsbTarget): DadbAdbClient {
        val existing = delegate
        val existingTarget = delegateTarget
        if (
            existing != null &&
            existingTarget != null &&
            existingTarget.device.deviceName == target.device.deviceName &&
            existingTarget.device.deviceId == target.device.deviceId &&
            existingTarget.serialNumber == target.serialNumber
        ) {
            return existing
        }

        closeDelegate()
        val shouldReset = pendingInterfaceReset
        pendingInterfaceReset = false
        val created = DadbAdbClient(
            usbManager = usbManager,
            target = target,
            keyStore = keyStore,
            connectTimeoutMillis = connectTimeoutMillis,
            socketTimeoutMillis = socketTimeoutMillis,
            resetInterfaceOnFirstConnect = shouldReset,
        )
        delegate = created
        delegateTarget = target
        return created
    }

    private fun ensureDelegateForCurrentTarget(): DadbAdbClient {
        check(!closed) { "ADB client is closed" }
        val target = findTarget() ?: throw AdbClientException("Target USB device is not attached")
        if (!target.hasPermission) {
            maybeRequestPermission(target)
            throw AdbClientException("USB permission is required for ${target.displayName}")
        }
        if (target.adbInterfaces.none { it.hasBulkEndpoints }) {
            throw AdbClientException("No ADB interface with bulk endpoints was found")
        }
        return ensureDelegate(target)
    }

    private fun <T> withDelegate(operation: String, block: (DadbAdbClient) -> T): T {
        val client = ensureDelegateForCurrentTarget()
        return try {
            block(client)
        } catch (error: AdbClientException) {
            if (client.needsInterfaceReset) {
                pendingInterfaceReset = true
            }
            closeDelegate()
            throw error
        } catch (error: IOException) {
            if (client.needsInterfaceReset) {
                pendingInterfaceReset = true
            }
            closeDelegate()
            throw AdbClientException("$operation failed: ${error.message ?: "I/O error"}", error)
        }
    }

    private fun maybeRequestPermission(target: UsbTarget) {
        val now = System.nanoTime()
        val key = "${target.device.deviceName}#${target.device.deviceId}"
        if (key != firstUnpermittedKey) {
            firstUnpermittedKey = key
            firstUnpermittedNanos = now
            return
        }
        val graceElapsed = now - firstUnpermittedNanos
        if (graceElapsed in 0 until TimeUnit.MILLISECONDS.toNanos(AUTO_PERMISSION_GRACE_MILLIS)) {
            return
        }
        val elapsed = now - lastPermissionRequestNanos
        if (
            key == lastPermissionKey &&
            elapsed in 0 until TimeUnit.MILLISECONDS.toNanos(PERMISSION_REQUEST_INTERVAL_MILLIS)
        ) {
            return
        }
        lastPermissionKey = key
        lastPermissionRequestNanos = now
        permissionRequester(target)
    }

    private fun closeDelegate() {
        val current = delegate
        delegate = null
        delegateTarget = null
        runCatching { current?.close() }
    }

    private companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MILLIS = 10_000
        const val DEFAULT_SOCKET_TIMEOUT_MILLIS = 30_000
        const val DEFAULT_RETRY_DELAY_MILLIS = 300L
        const val AUTO_PERMISSION_GRACE_MILLIS = 3_000L
        const val PERMISSION_REQUEST_INTERVAL_MILLIS = 5_000L
    }
}
