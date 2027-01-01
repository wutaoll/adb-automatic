package io.github.wutaoll.adbautomatic.relay

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.util.Log
import io.github.wutaoll.adbautomatic.usb.AdbInterfaceInfo
import io.github.wutaoll.adbautomatic.usb.UsbTarget
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

class UsbRelayException(message: String, cause: Throwable? = null) : IOException(message, cause)

class UsbAdbRelay(
    private val usbManager: UsbManager,
    private val target: UsbTarget,
    private val interfaceInfo: AdbInterfaceInfo,
) : Closeable {
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private var connection: UsbDeviceConnection? = null
    private var claimedInterface: UsbInterface? = null
    private var loopbackRelay: LoopbackBulkRelay? = null

    val hasProtocolSyncError: Boolean
        get() = loopbackRelay?.terminalError is UsbProtocolSyncException

    fun start(resetInterface: Boolean = false): Int {
        check(!closed.get()) { "Relay is already closed" }
        check(started.compareAndSet(false, true)) { "Relay already started" }

        if (!usbManager.hasPermission(target.device)) {
            throw UsbRelayException("USB permission is required before starting the ADB relay")
        }

        val usbInterface = findInterface(target.device)
        val inputEndpoint = findEndpoint(usbInterface, interfaceInfo.endpointIn, UsbConstants.USB_DIR_IN)
        val outputEndpoint = findEndpoint(usbInterface, interfaceInfo.endpointOut, UsbConstants.USB_DIR_OUT)
        val deviceConnection = usbManager.openDevice(target.device)
            ?: throw UsbRelayException("Unable to open USB device ${target.device.deviceName}")

        var interfaceClaimed = false
        try {
            if (!deviceConnection.claimInterface(usbInterface, true)) {
                throw UsbRelayException("Unable to claim ADB interface ${interfaceInfo.interfaceId}")
            }
            interfaceClaimed = true

            if (resetInterface || usbInterface.alternateSetting != 0) {
                val setOk = deviceConnection.setInterface(usbInterface)
                if (usbInterface.alternateSetting != 0 && !setOk) {
                    throw UsbRelayException(
                        "Unable to select alternate setting ${usbInterface.alternateSetting} " +
                            "for ADB interface ${interfaceInfo.interfaceId}",
                    )
                }
                if (resetInterface) {
                    Log.w(LOG_TAG, "Resetting USB ADB interface ${usbInterface.id} to resynchronize bulk data toggle (ok=$setOk)")
                    val probe = byteArrayOf(0)
                    repeat(2) {
                        deviceConnection.bulkTransfer(outputEndpoint, probe, 1, INTERFACE_RESET_PROBE_TIMEOUT_MILLIS)
                    }
                    try {
                        Thread.sleep(INTERFACE_RESET_SETTLE_MILLIS)
                    } catch (error: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw UsbRelayException("Interrupted while resetting USB ADB interface", error)
                    }
                    deviceConnection.setInterface(usbInterface)
                }
            }

            val transport = UsbConnectionBulkTransport(
                connection = deviceConnection,
                inputEndpoint = inputEndpoint,
                outputEndpoint = outputEndpoint,
                deviceName = target.device.deviceName,
                deviceListProvider = { usbManager.deviceList },
            )
            val relay = LoopbackBulkRelay(
                transport = transport,
                validateInitialInboundHeader = true,
            )
            val port = relay.start()

            connection = deviceConnection
            claimedInterface = usbInterface
            loopbackRelay = relay
            return port
        } catch (error: Throwable) {
            if (interfaceClaimed) {
                runCatching { deviceConnection.releaseInterface(usbInterface) }
            }
            runCatching { deviceConnection.close() }
            throw if (error is UsbRelayException) {
                error
            } else {
                UsbRelayException("Failed to start USB ADB relay: ${error.message}", error)
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) {
            return
        }
        runCatching { loopbackRelay?.close() }

        val usbConnection = connection
        val usbInterface = claimedInterface
        loopbackRelay = null
        claimedInterface = null
        connection = null

        if (usbConnection != null) {
            if (usbInterface != null) {
                runCatching { usbConnection.releaseInterface(usbInterface) }
            }
            runCatching { usbConnection.close() }
        }
    }

    private fun findInterface(device: UsbDevice): UsbInterface {
        for (index in 0 until device.interfaceCount) {
            val candidate = device.getInterface(index)
            if (
                candidate.id == interfaceInfo.interfaceId &&
                candidate.alternateSetting == interfaceInfo.alternateSetting
            ) {
                return candidate
            }
        }
        throw UsbRelayException(
            "ADB interface ${interfaceInfo.interfaceId}/${interfaceInfo.alternateSetting} was not found",
        )
    }

    private fun findEndpoint(
        usbInterface: UsbInterface,
        address: Int?,
        direction: Int,
    ): UsbEndpoint {
        if (address == null) {
            throw UsbRelayException(
                "ADB interface ${usbInterface.id} is missing a bulk ${directionName(direction)} endpoint",
            )
        }
        for (index in 0 until usbInterface.endpointCount) {
            val endpoint = usbInterface.getEndpoint(index)
            if (
                endpoint.address == address &&
                endpoint.direction == direction &&
                endpoint.type == UsbConstants.USB_ENDPOINT_XFER_BULK
            ) {
                return endpoint
            }
        }
        throw UsbRelayException(
            "Bulk ${directionName(direction)} endpoint 0x${address.toString(16)} was not found",
        )
    }

    private fun directionName(direction: Int): String =
        if (direction == UsbConstants.USB_DIR_IN) "IN" else "OUT"

    private class UsbConnectionBulkTransport(
        private val connection: UsbDeviceConnection,
        private val inputEndpoint: UsbEndpoint,
        private val outputEndpoint: UsbEndpoint,
        private val deviceName: String,
        private val deviceListProvider: () -> Map<String, UsbDevice>,
    ) : AdbBulkTransport {
        override val isDevicePresent: Boolean
            get() = runCatching { deviceListProvider().containsKey(deviceName) }.getOrDefault(false)

        override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMillis: Int): Int =
            connection.bulkTransfer(inputEndpoint, buffer, offset, length, timeoutMillis)

        override fun write(buffer: ByteArray, offset: Int, length: Int): Int =
            connection.bulkTransfer(outputEndpoint, buffer, offset, length, USB_WRITE_TIMEOUT_MILLIS)
    }

    companion object {
        private const val LOG_TAG = "AdbAutomaticRelay"
        private const val USB_WRITE_TIMEOUT_MILLIS = 1_000
        private const val INTERFACE_RESET_PROBE_TIMEOUT_MILLIS = 100
        private const val INTERFACE_RESET_SETTLE_MILLIS = 1_000L
    }
}
