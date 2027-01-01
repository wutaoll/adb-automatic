package io.github.wutaoll.adbautomatic.usb

import android.hardware.usb.UsbDevice

data class UsbTargetIdentity(
    val serialNumber: String?,
    val vendorId: Int,
    val productId: Int,
    val displayName: String,
) {
    fun matches(target: UsbTarget): Boolean =
        matchesCandidate(
            candidateSerial = target.serialNumber,
            candidateVendorId = target.vendorId,
            candidateProductId = target.productId,
            candidateDisplayName = target.displayName,
        )

    fun matchesCandidate(
        candidateSerial: String?,
        candidateVendorId: Int,
        candidateProductId: Int,
        candidateDisplayName: String,
    ): Boolean {
        if (candidateVendorId != vendorId || candidateProductId != productId) {
            return false
        }
        val expectedSerial = serialNumber?.trim()?.takeIf { it.isNotEmpty() }
        val actualSerial = candidateSerial?.trim()?.takeIf { it.isNotEmpty() }
        if (expectedSerial != null && actualSerial != null) {
            return expectedSerial == actualSerial
        }
        return displayName.isBlank() || candidateDisplayName.equals(displayName, ignoreCase = true)
    }

    fun matchesUsbDevice(device: UsbDevice, hasPermission: Boolean): Boolean {
        if (device.vendorId != vendorId || device.productId != productId) {
            return false
        }
        val actualSerial = if (hasPermission) {
            runCatching { device.serialNumber }.getOrNull()
        } else {
            null
        }
        val productName = runCatching { device.productName }.getOrNull()
        if (!hasPermission && productName.isNullOrBlank()) {
            return true
        }
        return matchesCandidate(
            candidateSerial = actualSerial,
            candidateVendorId = device.vendorId,
            candidateProductId = device.productId,
            candidateDisplayName = productName?.trim().orEmpty(),
        )
    }

    companion object {
        fun from(target: UsbTarget): UsbTargetIdentity = UsbTargetIdentity(
            serialNumber = target.serialNumber,
            vendorId = target.vendorId,
            productId = target.productId,
            displayName = target.displayName,
        )
    }
}
