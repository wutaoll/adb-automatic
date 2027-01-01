package io.github.wutaoll.adbautomatic.adb

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class AdbCommandServer(
    private val dispatcher: AdbCommandDispatcher,
    private val token: String,
    private val host: String = LOOPBACK_ADDRESS,
    private val maxRequestBytes: Int = MAX_REQUEST_BYTES,
) : Closeable {
    private val running = AtomicBoolean(false)
    private val sockets = Collections.synchronizedSet(mutableSetOf<Socket>())
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val workers: ExecutorService = Executors.newFixedThreadPool(
        WORKER_COUNT,
        daemonThreadFactory("AdbCommandWorker"),
    )

    fun start(): Int {
        check(running.compareAndSet(false, true)) { "ADB command server is already running" }
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName(host), 0), MAX_PENDING_CONNECTIONS)
        } catch (error: Throwable) {
            running.set(false)
            runCatching { socket.close() }
            throw IOException("Unable to bind ADB command server: ${error.message}", error)
        }
        serverSocket = socket
        acceptThread = Thread({ acceptLoop(socket) }, "AdbCommandAccept").apply {
            isDaemon = true
            start()
        }
        return socket.localPort
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) {
            return
        }
        runCatching { serverSocket?.close() }
        serverSocket = null
        val snapshot = synchronized(sockets) { sockets.toList() }
        snapshot.forEach { socket -> runCatching { socket.close() } }
        sockets.clear()
        workers.shutdownNow()
        runCatching { workers.awaitTermination(2, TimeUnit.SECONDS) }
        acceptThread?.let { thread ->
            runCatching { thread.join(1_000L) }
        }
        acceptThread = null
    }

    private fun acceptLoop(server: ServerSocket) {
        while (running.get()) {
            val socket = try {
                server.accept()
            } catch (error: IOException) {
                if (running.get()) {
                    continue
                }
                break
            }
            sockets += socket
            try {
                workers.execute { handleClient(socket) }
            } catch (error: Throwable) {
                sockets -= socket
                runCatching { socket.close() }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = REQUEST_READ_TIMEOUT_MILLIS
            val request = readRequest(socket)
            val parsed = parseRequest(request)
            if (parsed == null) {
                return
            }
            val result = runCatching { dispatcher.executeArguments(parsed) }.getOrElse { error ->
                AdbExecutionResult(
                    exitCode = 1,
                    stderr = error.message ?: error.javaClass.simpleName,
                )
            }
            writeResponse(socket, result)
        } catch (_: Throwable) {
            // The native shim reports a closed connection if the request is malformed or aborted.
        } finally {
            sockets -= socket
            runCatching { socket.close() }
        }
    }

    private fun readRequest(socket: Socket): ByteArray {
        val input = socket.getInputStream()
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) {
                break
            }
            if (count == 0) {
                continue
            }
            if (output.size() + count > maxRequestBytes) {
                throw IOException("ADB command request is too large")
            }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun parseRequest(request: ByteArray): List<String>? {
        if (request.isEmpty() || request.last() != 0.toByte()) {
            return null
        }

        val fields = mutableListOf<String>()
        var fieldStart = 0
        for (index in request.indices) {
            if (request[index] != 0.toByte()) {
                continue
            }
            fields += String(request, fieldStart, index - fieldStart, StandardCharsets.UTF_8)
            fieldStart = index + 1
        }

        if (fields.size < 3 || fields[0] != PROTOCOL_MAGIC) {
            return null
        }
        if (!MessageDigest.isEqual(
                fields[1].toByteArray(StandardCharsets.UTF_8),
                token.toByteArray(StandardCharsets.UTF_8),
            )
        ) {
            return null
        }
        val argumentCount = fields[2].toIntOrNull() ?: return null
        if (argumentCount < 0 || fields.size != argumentCount + 3) {
            return null
        }
        return fields.drop(3)
    }

    private fun writeResponse(socket: Socket, result: AdbExecutionResult) {
        val stdout = result.stdout.toByteArray(StandardCharsets.UTF_8)
        val stderr = result.stderr.toByteArray(StandardCharsets.UTF_8)
        val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
        output.writeInt(result.exitCode)
        output.writeLong(stdout.size.toLong())
        output.writeLong(stderr.size.toLong())
        output.write(stdout)
        output.write(stderr)
        output.flush()
    }

    private fun daemonThreadFactory(prefix: String): ThreadFactory {
        val sequence = AtomicInteger(1)
        return ThreadFactory { runnable ->
            Thread(runnable, "$prefix-${sequence.getAndIncrement()}").apply {
                isDaemon = true
            }
        }
    }

    private companion object {
        const val LOOPBACK_ADDRESS = "127.0.0.1"
        const val PROTOCOL_MAGIC = "ADB-AUTOMATIC/1"
        const val WORKER_COUNT = 4
        const val MAX_PENDING_CONNECTIONS = 8
        const val MAX_REQUEST_BYTES = 4 * 1024 * 1024
        const val REQUEST_READ_TIMEOUT_MILLIS = 30_000
    }
}
