package io.github.wutaoll.adbautomatic.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import java.util.Locale

data class AdbInterfaceInfo(
    val interfaceId: Int,
    val alternateSetting: Int,
    val endpointIn: Int?,
    val endpointOut: Int?,
) {
    val hasBulkEndpoints: Boolean
        get() = endpointIn != null && endpointOut != null
}

data class UsbTarget(
    val device: UsbDevice,
    val displayName: String,
    val vendorId: Int,
    val productId: Int,
    val manufacturerName: String?,
    val serialNumber: String?,
    val adbInterfaces: List<AdbInterfaceInfo>,
    val hasPermission: Boolean,
) {
    val isAdbCapable: Boolean
        get() = adbInterfaces.isNotEmpty()
}

object UsbDeviceScanner {
    fun scan(usbManager: UsbManager): List<UsbTarget> =
        usbManager.deviceList.values
            .map { inspect(usbManager, it) }
            .sortedWith(
                compareByDescending<UsbTarget> { it.isAdbCapable }
                    .thenBy { it.displayName.lowercase(Locale.ROOT) },
            )

    fun inspect(usbManager: UsbManager, device: UsbDevice): UsbTarget {
        val hasPermission = usbManager.hasPermission(device)
        val adbInterfaces = mutableListOf<AdbInterfaceInfo>()

        for (interfaceIndex in 0 until device.interfaceCount) {
            val usbInterface = device.getInterface(interfaceIndex)
            if (!AdbUsb.isAdbInterface(
                    usbInterface.interfaceClass,
                    usbInterface.interfaceSubclass,
                    usbInterface.interfaceProtocol,
                )
            ) {
                continue
            }

            var endpointIn: Int? = null
            var endpointOut: Int? = null
            for (endpointIndex in 0 until usbInterface.endpointCount) {
                val endpoint = usbInterface.getEndpoint(endpointIndex)
                if (endpoint.type != UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    continue
                }
                when (endpoint.direction) {
                    UsbConstants.USB_DIR_IN -> if (endpointIn == null) endpointIn = endpoint.address
                    UsbConstants.USB_DIR_OUT -> if (endpointOut == null) endpointOut = endpoint.address
                }
            }
            adbInterfaces += AdbInterfaceInfo(
                interfaceId = usbInterface.id,
                alternateSetting = usbInterface.alternateSetting,
                endpointIn = endpointIn,
                endpointOut = endpointOut,
            )
        }

        val vendorId = device.vendorId
        val productId = device.productId
        val productName = runCatching { device.productName }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val displayName = productName
            ?: device.deviceName.takeIf { it.isNotBlank() }
            ?: "USB ${formatUsbId(vendorId)}:${formatUsbId(productId)}"
        val manufacturerName = runCatching { device.manufacturerName }
            .getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val serialNumber = if (hasPermission) {
            runCatching { device.serialNumber }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }

        return UsbTarget(
            device = device,
            displayName = displayName,
            vendorId = vendorId,
            productId = productId,
            manufacturerName = manufacturerName,
            serialNumber = serialNumber,
            adbInterfaces = adbInterfaces,
            hasPermission = hasPermission,
        )
    }

    fun formatUsbId(value: Int): String = String.format(Locale.ROOT, "%04X", value)

    fun formatEndpoint(address: Int): String = String.format(Locale.ROOT, "0x%02X", address)
}
