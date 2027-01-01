package io.github.wutaoll.adbautomatic.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AdbCommandParserTest {
    @Test
    fun parsesDeviceQueriesAndWait() {
        assertEquals(AdbCommand.Devices(long = false), AdbCommandParser.parse("adb devices"))
        assertEquals(AdbCommand.Devices(long = true), AdbCommandParser.parse("adb devices -l"))
        assertEquals(AdbCommand.WaitForDevice, AdbCommandParser.parse("adb wait-for-device"))
        assertEquals(AdbCommand.GetState, AdbCommandParser.parse("adb get-state"))
    }

    @Test
    fun shellKeepsRemoteShellSyntax() {
        val parsed = AdbCommandParser.parse("adb shell getprop ro.product.model")
        assertEquals(AdbCommand.Shell("getprop ro.product.model"), parsed)

        val quoted = AdbCommandParser.parse("adb shell \"echo hello > /data/local/tmp/a b\"")
        assertEquals(AdbCommand.Shell("echo hello > /data/local/tmp/a b"), quoted)
    }

    @Test
    fun pushAndPullHandleQuotedPaths() {
        val push = AdbCommandParser.parse("adb push \"local dir/app.apk\" '/sdcard/My App/app.apk'")
        assertEquals(
            AdbCommand.Push("local dir/app.apk", "/sdcard/My App/app.apk"),
            push,
        )

        val pull = AdbCommandParser.parse("adb pull /sdcard/log.txt 'local dir/log file.txt'")
        assertEquals(
            AdbCommand.Pull("/sdcard/log.txt", "local dir/log file.txt"),
            pull,
        )
    }

    @Test
    fun installSupportsCombinedFlagsBeforeApk() {
        assertEquals(
            AdbCommand.Install("app.apk", replace = true, grantPermissions = true),
            AdbCommandParser.parse("adb install -rg app.apk"),
        )
        assertEquals(
            AdbCommand.Install("app.apk", replace = true, grantPermissions = false),
            AdbCommandParser.parse("adb install -r app.apk"),
        )
    }

    @Test
    fun uninstallSupportsKeepData() {
        assertEquals(
            AdbCommand.Uninstall("com.example.app", keepData = false),
            AdbCommandParser.parse("adb uninstall com.example.app"),
        )
        assertEquals(
            AdbCommand.Uninstall("com.example.app", keepData = true),
            AdbCommandParser.parse("adb uninstall -k com.example.app"),
        )
    }

    @Test
    fun rebootSupportsOptionalMode() {
        assertEquals(AdbCommand.Reboot(), AdbCommandParser.parse("adb reboot"))
        assertEquals(AdbCommand.Reboot("bootloader"), AdbCommandParser.parse("adb reboot bootloader"))
    }

    @Test
    fun rejectsInvalidCommands() {
        assertThrows(AdbParseException::class.java) { AdbCommandParser.parse("") }
        assertThrows(AdbParseException::class.java) { AdbCommandParser.parse("shell id") }
        assertThrows(AdbParseException::class.java) { AdbCommandParser.parse("adb shell") }
        assertThrows(AdbParseException::class.java) { AdbCommandParser.parse("adb install") }
        assertThrows(AdbParseException::class.java) { AdbCommandParser.parse("adb install -x app.apk") }
        assertThrows(AdbParseException::class.java) { AdbCommandParser.parse("adb push one") }
        assertThrows(AdbParseException::class.java) { AdbCommandParser.parse("adb push 'unterminated x") }
        assertThrows(AdbParseException::class.java) { AdbCommandParser.parse("adb unknown") }
    }
}
