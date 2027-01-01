package io.github.wutaoll.adbautomatic.usb

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbTargetIdentityTest {
    private val identity = UsbTargetIdentity(
        serialNumber = "ABC123",
        vendorId = 0x12D1,
        productId = 0x107E,
        displayName = "OXF-AN10",
    )

    @Test
    fun matchesSameSerialAndRejectsDifferentSerial() {
        assertTrue(identity.matchesCandidate("ABC123", 0x12D1, 0x107E, "Renamed"))
        assertFalse(identity.matchesCandidate("OTHER", 0x12D1, 0x107E, "OXF-AN10"))
        assertFalse(identity.matchesCandidate("ABC123", 0x18D1, 0x107E, "OXF-AN10"))
    }

    @Test
    fun fallsBackToDisplayNameWhenSerialIsUnavailable() {
        assertTrue(identity.matchesCandidate(null, 0x12D1, 0x107E, "OXF-AN10"))
        assertFalse(identity.matchesCandidate(null, 0x12D1, 0x107E, "Different Device"))
        assertFalse(identity.matchesCandidate(null, 0x12D1, 0x107F, "OXF-AN10"))
    }
}
