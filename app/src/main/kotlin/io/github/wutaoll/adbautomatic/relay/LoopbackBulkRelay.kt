package io.github.wutaoll.adbautomatic.relay

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.math.min
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal interface AdbBulkTransport {
    val isDevicePresent: Boolean

    fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMillis: Int): Int

    fun write(buffer: ByteArray, offset: Int, length: Int): Int
}

internal class UsbProtocolSyncException(message: String) : IOException(message)

internal class LoopbackBulkRelay(
    private val transport: AdbBulkTransport,
    private val readTimeoutMillis: Int = DEFAULT_READ_TIMEOUT_MILLIS,
    private val transferChunkSize: Int = DEFAULT_TRANSFER_CHUNK_SIZE,
    private val validateInitialInboundHeader: Boolean = false,
) : Closeable {
    private val closing = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val terminalErrorRef = AtomicReference<Throwable?>(null)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var clientSocket: Socket? = null

    @Volatile
    private var serverThread: Thread? = null

    val terminalError: Throwable?
        get() = terminalErrorRef.get()

    fun start(): Int {
        require(readTimeoutMillis > 0) { "Read timeout must be positive" }
        require(transferChunkSize > 0) { "Transfer chunk size must be positive" }
        check(started.compareAndSet(false, true)) { "Relay already started" }

        val server = ServerSocket()
        try {
            server.reuseAddress = true
            server.bind(InetSocketAddress(InetAddress.getByName(LOOPBACK_ADDRESS), 0))
        } catch (error: Throwable) {
            runCatching { server.close() }
            started.set(false)
            throw error
        }

        serverSocket = server
        serverThread = Thread(::runServer, "AdbUsbRelay").apply {
            isDaemon = true
            start()
        }
        return server.localPort
    }

    override fun close() {
        if (!closing.compareAndSet(false, true)) {
            joinServerThread()
            return
        }
        closeQuietly(clientSocket)
        closeQuietly(serverSocket)
        joinServerThread()
    }

    private fun joinServerThread() {
        val thread = serverThread
        if (thread == null || thread === Thread.currentThread()) {
            return
        }
        try {
            thread.join(SHUTDOWN_JOIN_TIMEOUT_MILLIS)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun runServer() {
        var failure: Throwable? = null
        try {
            val server = serverSocket ?: return
            val socket = server.accept()
            if (closing.get()) {
                closeQuietly(socket)
                return
            }
            clientSocket = socket
            socket.tcpNoDelay = true
            runSession(socket)
        } catch (error: Throwable) {
            if (!closing.get() && !isExpectedSocketClose(error)) {
                failure = error
            }
        } finally {
            terminalErrorRef.compareAndSet(null, failure)
            closeQuietly(clientSocket)
            closeQuietly(serverSocket)
        }
    }

    private fun runSession(socket: Socket) {
        val failure = AtomicReference<Throwable?>(null)
        val locallyStopping = AtomicBoolean(false)
        val workersDone = CountDownLatch(2)

        fun stopSession(cause: Throwable?) {
            if (cause != null && !closing.get() && locallyStopping.compareAndSet(false, true)) {
                failure.compareAndSet(null, cause)
            } else {
                locallyStopping.set(true)
            }
            closeQuietly(socket)
        }

        val hostToUsb = Thread(
            {
                var cause: Throwable? = null
                try {
                    pumpHostToUsb(socket, locallyStopping)
                } catch (error: Throwable) {
                    cause = error
                } finally {
                    stopSession(cause)
                    workersDone.countDown()
                }
            },
            "AdbUsbRelay-HostToUsb",
        )
        val usbToHost = Thread(
            {
                var cause: Throwable? = null
                try {
                    pumpUsbToHost(socket, locallyStopping)
                } catch (error: Throwable) {
                    cause = error
                } finally {
                    stopSession(cause)
                    workersDone.countDown()
                }
            },
            "AdbUsbRelay-UsbToHost",
        )
        hostToUsb.isDaemon = true
        usbToHost.isDaemon = true
        hostToUsb.start()
        usbToHost.start()

        try {
            workersDone.await()
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            stopSession(IOException("Relay interrupted", error))
        }
        failure.get()?.let { throw it }
    }

    private fun pumpHostToUsb(socket: Socket, locallyStopping: AtomicBoolean) {
        val input = socket.getInputStream()
        val header = ByteArray(ADB_PACKET_HEADER_SIZE)
        val payloadBuffer = ByteArray(transferChunkSize)
        while (!closing.get() && !locallyStopping.get() && !socket.isClosed) {
            if (!readHeader(input, header, locallyStopping)) {
                return
            }
            val payloadLength = readLittleEndianInt(header, ADB_DATA_LENGTH_OFFSET)
            if (payloadLength < 0 || payloadLength > MAX_ADB_PAYLOAD_BYTES) {
                throw IOException("Invalid ADB payload length: $payloadLength")
            }
            val command = readLittleEndianInt(header, ADB_COMMAND_OFFSET)
            val magic = readLittleEndianInt(header, ADB_MAGIC_OFFSET)
            if (magic != command.inv()) {
                throw IOException("Invalid ADB packet header magic")
            }
            writeUsbHeader(header, locallyStopping)

            var remaining = payloadLength
            while (remaining > 0) {
                if (closing.get() || locallyStopping.get()) {
                    return
                }
                val count = input.read(payloadBuffer, 0, min(remaining, payloadBuffer.size))
                if (count < 0) {
                    throw IOException("ADB packet stream ended before payload completed")
                }
                if (count == 0) {
                    continue
                }
                writeUsbPayload(payloadBuffer, count, locallyStopping)
                remaining -= count
            }
        }
    }

    private fun readHeader(
        input: InputStream,
        header: ByteArray,
        locallyStopping: AtomicBoolean,
    ): Boolean {
        var offset = 0
        while (offset < header.size) {
            if (closing.get() || locallyStopping.get()) {
                return false
            }
            val count = input.read(header, offset, header.size - offset)
            if (count < 0) {
                if (offset == 0) {
                    return false
                }
                throw IOException("ADB packet stream ended mid-header")
            }
            offset += count
        }
        return true
    }

    private fun writeUsbHeader(header: ByteArray, locallyStopping: AtomicBoolean) {
        if (closing.get() || locallyStopping.get()) {
            throw IOException("Relay closing")
        }
        val written = transport.write(header, 0, header.size)
        if (written != header.size) {
            throw IOException("USB bulk OUT header transfer failed: $written")
        }
    }

    private fun writeUsbPayload(
        payload: ByteArray,
        length: Int,
        locallyStopping: AtomicBoolean,
    ) {
        var offset = 0
        while (offset < length) {
            if (closing.get() || locallyStopping.get()) {
                throw IOException("Relay closing")
            }
            val written = transport.write(payload, offset, length - offset)
            if (written <= 0) {
                throw IOException("USB bulk OUT transfer failed: $written")
            }
            offset += written
        }
    }

    private fun readLittleEndianInt(buffer: ByteArray, offset: Int): Int =
        (buffer[offset].toInt() and 0xFF) or
            ((buffer[offset + 1].toInt() and 0xFF) shl 8) or
            ((buffer[offset + 2].toInt() and 0xFF) shl 16) or
            ((buffer[offset + 3].toInt() and 0xFF) shl 24)

    private fun pumpUsbToHost(socket: Socket, locallyStopping: AtomicBoolean) {
        val output = socket.getOutputStream()
        val buffer = ByteArray(transferChunkSize)
        var awaitingInitialHeader = validateInitialInboundHeader
        while (!closing.get() && !locallyStopping.get() && !socket.isClosed) {
            val count = transport.read(buffer, 0, buffer.size, readTimeoutMillis)
            when {
                count > 0 -> {
                    if (awaitingInitialHeader) {
                        if (!isValidAdbHeader(buffer, count)) {
                            throw UsbProtocolSyncException(
                                "Unexpected initial USB ADB packet ($count bytes); endpoint toggle may be out of sync",
                            )
                        }
                        awaitingInitialHeader = false
                    }
                    output.write(buffer, 0, count)
                    output.flush()
                }

                count == 0 -> Unit
                closing.get() || locallyStopping.get() -> return
                !transport.isDevicePresent -> throw IOException("USB device detached")
                else -> Unit
            }
        }
    }

    private fun isValidAdbHeader(buffer: ByteArray, length: Int): Boolean {
        if (length < ADB_PACKET_HEADER_SIZE) {
            return false
        }
        val command = readLittleEndianInt(buffer, ADB_COMMAND_OFFSET)
        val payloadLength = readLittleEndianInt(buffer, ADB_DATA_LENGTH_OFFSET)
        val magic = readLittleEndianInt(buffer, ADB_MAGIC_OFFSET)
        return magic == command.inv() && payloadLength in 0..MAX_ADB_PAYLOAD_BYTES
    }

    private fun isExpectedSocketClose(error: Throwable): Boolean =
        error is java.net.SocketException && error.message?.contains("Socket closed") == true

    private fun closeQuietly(closeable: Closeable?) {
        if (closeable != null) {
            runCatching { closeable.close() }
        }
    }

    companion object {
        private const val LOOPBACK_ADDRESS = "127.0.0.1"
        private const val DEFAULT_READ_TIMEOUT_MILLIS = 500
        private const val DEFAULT_TRANSFER_CHUNK_SIZE = 16 * 1024
        private const val SHUTDOWN_JOIN_TIMEOUT_MILLIS = 5_000L
        private const val ADB_PACKET_HEADER_SIZE = 24
        private const val ADB_COMMAND_OFFSET = 0
        private const val ADB_DATA_LENGTH_OFFSET = 12
        private const val ADB_MAGIC_OFFSET = 20
        private const val MAX_ADB_PAYLOAD_BYTES = 16 * 1024 * 1024
    }
}
