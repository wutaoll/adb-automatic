package io.github.wutaoll.adbautomatic.module

import android.system.Os
import java.io.File
import java.io.IOException
import java.nio.file.Files

object AdbShimInstaller {
    fun install(nativeLibraryDirectory: File, outputDirectory: File): File {
        val helper = File(nativeLibraryDirectory, NATIVE_HELPER_NAME)
        if (!helper.isFile) {
            throw IOException("Native ADB shim is missing: ${helper.absolutePath}")
        }
        if (!outputDirectory.isDirectory && !outputDirectory.mkdirs()) {
            throw IOException("Unable to create ADB wrapper directory: ${outputDirectory.absolutePath}")
        }

        val link = File(outputDirectory, ModuleRunner.ADB_SHIM_NAME)
        if (Files.isSymbolicLink(link.toPath())) {
            val target = runCatching { Files.readSymbolicLink(link.toPath()) }.getOrNull()
            if (target == helper.toPath()) {
                return link
            }
        }
        runCatching { Files.deleteIfExists(link.toPath()) }
        if (link.exists()) {
            runCatching { link.delete() }
        }

        try {
            Os.symlink(helper.absolutePath, link.absolutePath)
        } catch (_: Throwable) {
            val quotedHelper = helper.absolutePath.replace("'", "'\\''")
            link.writeText(
                "#!/system/bin/sh\nexec '$quotedHelper' \"${'$'}@\"\n",
                Charsets.UTF_8,
            )
            if (!link.setExecutable(true, false)) {
                throw IOException("Unable to mark ADB shim executable")
            }
        }
        if (!link.exists()) {
            throw IOException("Unable to install ADB shim link")
        }
        return link
    }

    private const val NATIVE_HELPER_NAME = "libadb.so"
}
