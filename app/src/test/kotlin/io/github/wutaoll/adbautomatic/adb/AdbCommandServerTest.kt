package io.github.wutaoll.adbautomatic.adb

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbCommandServerTest {
    @Test
    fun executesArgumentsAndFramesStreamsAndExitCode() {
        val client = RecordingClient().apply {
            shellResult = AdbShellResult("hello\n", "warning\n", 7)
        }
        val dispatcher = AdbCommandDispatcher(client, serialProvider = { "SERIAL-1" })
        val server = AdbCommandServer(dispatcher, TOKEN)
        val port = server.start()
        try {
            val response = request(port, TOKEN, listOf("shell", "echo", "hello"))

            assertEquals(7, response.exitCode)
            assertEquals("hello\n", response.stdout)
            assertEquals("warning\n", response.stderr)
            assertEquals("echo hello", client.lastShellCommand)
        } finally {
            server.close()
        }
    }

    @Test
    fun invalidTokenClosesConnectionWithoutResponse() {
        val server = AdbCommandServer(AdbCommandDispatcher(RecordingClient()), TOKEN)
        val port = server.start()
        try {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 3_000
                socket.getOutputStream().write(encodeRequest("wrong-token", listOf("get-state")))
                socket.shutdownOutput()
                assertEquals(-1, socket.getInputStream().read())
            }
        } finally {
            server.close()
        }
    }

    private fun request(port: Int, token: String, arguments: List<String>): Response {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5_000
            socket.getOutputStream().apply {
                write(encodeRequest(token, arguments))
                flush()
            }
            socket.shutdownOutput()
            val input = DataInputStream(socket.getInputStream().buffered())
            val exitCode = input.readInt()
            val stdoutLength = input.readLong()
            val stderrLength = input.readLong()
            assertTrue(stdoutLength <= 1024 * 1024 && stderrLength <= 1024 * 1024)
            val stdout = ByteArray(stdoutLength.toInt()).also { input.readFully(it) }
            val stderr = ByteArray(stderrLength.toInt()).also { input.readFully(it) }
            return Response(
                exitCode = exitCode,
                stdout = String(stdout, StandardCharsets.UTF_8),
                stderr = String(stderr, StandardCharsets.UTF_8),
            )
        }
    }

    private fun encodeRequest(token: String, arguments: List<String>): ByteArray {
        val output = ByteArrayOutputStream()
        output.write("ADB-AUTOMATIC/1".toByteArray(StandardCharsets.UTF_8))
        output.write(0)
        output.write(token.toByteArray(StandardCharsets.UTF_8))
        output.write(0)
        output.write(arguments.size.toString().toByteArray(StandardCharsets.UTF_8))
        output.write(0)
        arguments.forEach { argument ->
            output.write(argument.toByteArray(StandardCharsets.UTF_8))
            output.write(0)
        }
        return output.toByteArray()
    }

    private data class Response(val exitCode: Int, val stdout: String, val stderr: String)

    private class RecordingClient : AdbClient {
        var shellResult = AdbShellResult("", "", 0)
        var lastShellCommand: String? = null

        override fun shell(command: String): AdbShellResult {
            lastShellCommand = command
            return shellResult
        }

        override fun push(localFile: File, remotePath: String) = AdbOperationResult(true, "Success")
        override fun pull(remotePath: String, localFile: File) = AdbOperationResult(true, "Success")
        override fun install(apkFile: File, replace: Boolean, grantPermissions: Boolean) =
            AdbOperationResult(true, "Success")

        override fun uninstall(packageName: String, keepData: Boolean) = AdbOperationResult(true, "Success")
        override fun reboot(mode: String?) = Unit
        override fun waitForDevice(timeoutMillis: Long) = Unit
        override fun close() = Unit
    }

    private companion object {
        const val TOKEN = "0123456789abcdef0123456789abcdef"
    }
}
