package io.github.wutaoll.adbautomatic.usb

import android.hardware.usb.UsbManager

class UsbTargetLocator(private val usbManager: UsbManager) {
    fun find(identity: UsbTargetIdentity): UsbTarget? {
        val sameUsbId = UsbDeviceScanner.scan(usbManager).filter { target ->
            target.isAdbCapable &&
                target.vendorId == identity.vendorId &&
                target.productId == identity.productId
        }
        val exactMatches = sameUsbId.filter { target -> identity.matches(target) }
        val candidates = exactMatches.ifEmpty { sameUsbId.filterNot { it.hasPermission } }
        return candidates.firstOrNull { target ->
            target.hasPermission && target.adbInterfaces.any { it.hasBulkEndpoints }
        } ?: candidates.firstOrNull { it.hasPermission } ?: candidates.firstOrNull()
    }
}
