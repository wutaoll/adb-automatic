package io.github.wutaoll.adbautomatic.usb

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AdbKeyStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun generatesAndReusesTheSameKeyPair() {
        val keyDirectory = temporaryFolder.newFolder("keys")
        val store = AdbKeyStore(keyDirectory)

        store.loadOrCreate()
        val privateKey = File(keyDirectory, "adbkey")
        val publicKey = File(keyDirectory, "adbkey.pub")
        assertTrue(privateKey.isFile)
        assertTrue(publicKey.isFile)
        val originalPrivateBytes = privateKey.readBytes()
        val originalPublicBytes = publicKey.readBytes()

        store.loadOrCreate()

        assertArrayEquals(originalPrivateBytes, privateKey.readBytes())
        assertArrayEquals(originalPublicBytes, publicKey.readBytes())
        assertFalse(File(keyDirectory, "adbkey.tmp").exists())
        assertFalse(File(keyDirectory, "adbkey.pub.tmp").exists())
    }

    @Test
    fun replacesInvalidPublicKey() {
        val keyDirectory = temporaryFolder.newFolder("keys")
        val store = AdbKeyStore(keyDirectory)
        store.loadOrCreate()
        val publicKey = File(keyDirectory, "adbkey.pub")
        publicKey.writeText("not-a-valid-adb-key")

        store.loadOrCreate()

        assertTrue(publicKey.isFile)
        val token = publicKey.readText().trim().substringBefore(' ')
        assertTrue(token.length > 100)
        assertFalse(publicKey.readText().contains("not-a-valid-adb-key"))
    }
}
