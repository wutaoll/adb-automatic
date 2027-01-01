package io.github.wutaoll.adbautomatic.usb

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbUsbTest {
    @Test
    fun recognizesAdbInterfaceTriple() {
        assertTrue(AdbUsb.isAdbInterface(255, 66, 1))
        assertFalse(AdbUsb.isAdbInterface(255, 66, 0))
        assertFalse(AdbUsb.isAdbInterface(255, 67, 1))
        assertFalse(AdbUsb.isAdbInterface(254, 66, 1))
    }
}
