package io.github.wutaoll.adbautomatic.usb

import dadb.AdbKeyPair
import java.io.File
import java.io.IOException
import java.util.Base64

class AdbKeyStore(private val keyDirectory: File) {
    @Synchronized
    fun loadOrCreate(): AdbKeyPair {
        if (!keyDirectory.isDirectory && !keyDirectory.mkdirs()) {
            throw IOException("Unable to create ADB key directory: ${keyDirectory.absolutePath}")
        }

        val privateKeyFile = File(keyDirectory, PRIVATE_KEY_NAME)
        val publicKeyFile = File(keyDirectory, PUBLIC_KEY_NAME)
        if (privateKeyFile.isFile && publicKeyFile.isFile && isValidPublicKeyFile(publicKeyFile)) {
            runCatching { return AdbKeyPair.read(privateKeyFile, publicKeyFile) }
        }

        val temporaryPrivateKey = File(keyDirectory, "$PRIVATE_KEY_NAME.tmp")
        val temporaryPublicKey = File(keyDirectory, "$PUBLIC_KEY_NAME.tmp")
        temporaryPrivateKey.delete()
        temporaryPublicKey.delete()

        try {
            AdbKeyPair.generate(temporaryPrivateKey, temporaryPublicKey)
            replaceFile(temporaryPrivateKey, privateKeyFile)
            replaceFile(temporaryPublicKey, publicKeyFile)
            return AdbKeyPair.read(privateKeyFile, publicKeyFile)
        } finally {
            temporaryPrivateKey.delete()
            temporaryPublicKey.delete()
        }
    }

    private fun replaceFile(source: File, target: File) {
        if (target.exists() && !target.delete()) {
            throw IOException("Unable to replace ADB key file: ${target.absolutePath}")
        }
        if (!source.renameTo(target)) {
            throw IOException("Unable to write ADB key file: ${target.absolutePath}")
        }
    }

    private fun isValidPublicKeyFile(publicKeyFile: File): Boolean {
        val encodedKey = runCatching {
            publicKeyFile.readText().trim().substringBefore(' ')
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return false
        return runCatching {
            Base64.getDecoder().decode(encodedKey).size == ADB_RSA_PUBLIC_KEY_BYTES
        }.getOrDefault(false)
    }

    private companion object {
        const val PRIVATE_KEY_NAME = "adbkey"
        const val PUBLIC_KEY_NAME = "adbkey.pub"
        const val ADB_RSA_PUBLIC_KEY_BYTES = 524
    }
}
