package io.github.wutaoll.adbautomatic.adb

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AdbCommandDispatcherTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun shellPreservesExitCodeAndStreams() {
        val client = FakeAdbClient().apply {
            shellResult = AdbShellResult("hello\n", "warning\n", 7)
        }
        val dispatcher = AdbCommandDispatcher(client)

        val result = dispatcher.executeLine("adb shell echo hello")

        assertEquals(7, result.exitCode)
        assertEquals("hello\n", result.stdout)
        assertEquals("warning\n", result.stderr)
        assertEquals("echo hello", client.lastShellCommand)
    }

    @Test
    fun invalidCommandReturnsFailure() {
        val result = AdbCommandDispatcher(FakeAdbClient()).executeLine("shell id")

        assertEquals(1, result.exitCode)
        assertTrue(result.stderr.contains("adb"))
    }

    @Test
    fun pushResolvesRelativeLocalFile() {
        val client = FakeAdbClient()
        val localFolder = temporaryFolder.newFolder("files")
        val apk = File(localFolder, "sample.apk").apply { writeText("apk") }
        val dispatcher = AdbCommandDispatcher(client, localBaseDirectory = localFolder)

        val result = dispatcher.executeLine("adb push sample.apk /data/local/tmp/sample.apk")

        assertTrue(result.isSuccess)
        assertEquals(apk.absoluteFile, client.lastPushedFile?.absoluteFile)
        assertEquals("/data/local/tmp/sample.apk", client.lastPushedRemote)
    }

    @Test
    fun pullIntoExistingDirectoryUsesRemoteFileName() {
        val client = FakeAdbClient()
        val localFolder = temporaryFolder.newFolder("downloads")
        val dispatcher = AdbCommandDispatcher(client, localBaseDirectory = localFolder)

        val result = dispatcher.executeLine("adb pull /sdcard/logs/boot.log .")

        assertTrue(result.isSuccess)
        assertEquals(File(localFolder, "boot.log"), client.lastPulledFile)
        assertEquals("/sdcard/logs/boot.log", client.lastPulledRemote)
    }

    @Test
    fun installPassesCombinedFlags() {
        val client = FakeAdbClient()
        val localFolder = temporaryFolder.newFolder("apks")
        File(localFolder, "app.apk").writeText("apk")
        val dispatcher = AdbCommandDispatcher(client, localBaseDirectory = localFolder)

        val result = dispatcher.executeLine("adb install -rg app.apk")

        assertTrue(result.isSuccess)
        assertTrue(client.lastInstallReplace)
        assertTrue(client.lastInstallGrantPermissions)
    }

    @Test
    fun deviceQueriesAndRebootUseSessionState() {
        val client = FakeAdbClient()
        val dispatcher = AdbCommandDispatcher(client, serialProvider = { "V30PRO001" })

        val devices = dispatcher.executeLine("adb devices -l")
        val state = dispatcher.executeLine("adb get-state")
        val reboot = dispatcher.executeLine("adb reboot bootloader")

        assertTrue(devices.isSuccess)
        assertTrue(devices.stdout.contains("V30PRO001\tdevice"))
        assertEquals("device\n", state.stdout)
        assertEquals("bootloader", client.lastRebootMode)
        assertTrue(reboot.isSuccess)
    }

    @Test
    fun failedOperationMapsToStderr() {
        val client = FakeAdbClient().apply {
            operationResult = AdbOperationResult(false, "INSTALL_FAILED_TEST")
        }
        val dispatcher = AdbCommandDispatcher(client)

        val result = dispatcher.executeLine("adb uninstall com.example.app")

        assertFalse(result.isSuccess)
        assertEquals("INSTALL_FAILED_TEST", result.stderr)
    }

    @Test
    fun clientExceptionMarksConnectionFailure() {
        val client = FakeAdbClient().apply {
            shellFailure = AdbClientException("transport closed")
        }
        val dispatcher = AdbCommandDispatcher(client)

        val result = dispatcher.executeLine("adb shell id")

        assertFalse(result.isSuccess)
        assertTrue(result.connectionFailed)
        assertEquals("transport closed", result.stderr)
    }

    private class FakeAdbClient : AdbClient {
        var shellResult = AdbShellResult("", "", 0)
        var shellFailure: AdbClientException? = null
        var operationResult = AdbOperationResult(true, "Success")
        var lastShellCommand: String? = null
        var lastPushedFile: File? = null
        var lastPushedRemote: String? = null
        var lastPulledFile: File? = null
        var lastPulledRemote: String? = null
        var lastInstallReplace = false
        var lastInstallGrantPermissions = false
        var lastRebootMode: String? = null

        override fun shell(command: String): AdbShellResult {
            lastShellCommand = command
            shellFailure?.let { throw it }
            return shellResult
        }

        override fun push(localFile: File, remotePath: String): AdbOperationResult {
            lastPushedFile = localFile
            lastPushedRemote = remotePath
            return operationResult
        }

        override fun pull(remotePath: String, localFile: File): AdbOperationResult {
            lastPulledRemote = remotePath
            lastPulledFile = localFile
            return operationResult
        }

        override fun install(
            apkFile: File,
            replace: Boolean,
            grantPermissions: Boolean,
        ): AdbOperationResult {
            lastInstallReplace = replace
            lastInstallGrantPermissions = grantPermissions
            return operationResult
        }

        override fun uninstall(packageName: String, keepData: Boolean): AdbOperationResult =
            operationResult

        override fun reboot(mode: String?) {
            lastRebootMode = mode
        }

        override fun waitForDevice(timeoutMillis: Long) = Unit

        override fun close() = Unit
    }
}
