package io.github.wutaoll.adbautomatic.relay

import java.io.DataInputStream
import java.net.ConnectException
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.min
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LoopbackBulkRelayTest {
    @Test
    fun writesAdbHeaderAndPayloadAsSeparateUsbTransfers() {
        val transport = FakeBulkTransport()
        val relay = LoopbackBulkRelay(
            transport = transport,
            readTimeoutMillis = 50,
            transferChunkSize = 1_024,
        )
        val port = relay.start()

        try {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 2_000

                val payload = "hello".toByteArray()
                val header = adbHeader(COMMAND_CNXN, payload.size)
                val combined = header + payload
                socket.getOutputStream().write(combined)
                socket.getOutputStream().flush()

                val headerTransfer = pollOutbound(transport.outbound)
                assertArrayEquals(header, headerTransfer)
                assertArrayEquals(payload, receiveExactly(transport.outbound, payload.size))
            }
        } finally {
            relay.close()
        }
    }

    @Test
    fun splitsLargePayloadIntoChunkedUsbTransfers() {
        val transport = FakeBulkTransport()
        val relay = LoopbackBulkRelay(
            transport = transport,
            readTimeoutMillis = 50,
            transferChunkSize = 4,
        )
        val port = relay.start()

        try {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 2_000

                val payload = byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9)
                val header = adbHeader(COMMAND_WRTE, payload.size)
                socket.getOutputStream().write(header + payload)
                socket.getOutputStream().flush()

                assertArrayEquals(header, pollOutbound(transport.outbound))
                val chunks = mutableListOf<Byte>()
                while (chunks.size < payload.size) {
                    val chunk = pollOutbound(transport.outbound)
                    assertTrue("chunk too large: ${chunk.size}", chunk.size <= 4)
                    chunks.addAll(chunk.toList())
                }
                assertArrayEquals(payload, chunks.toByteArray())
            }
        } finally {
            relay.close()
        }
    }

    @Test
    fun handlesHeaderAndPayloadFragmentedAcrossTcpWrites() {
        val transport = FakeBulkTransport()
        val relay = LoopbackBulkRelay(
            transport = transport,
            readTimeoutMillis = 50,
            transferChunkSize = 1_024,
        )
        val port = relay.start()

        try {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 2_000
                val output = socket.getOutputStream()

                val payload = "fragmented".toByteArray()
                val header = adbHeader(COMMAND_WRTE, payload.size)
                output.write(header, 0, 10)
                output.flush()
                output.write(header, 10, header.size - 10)
                output.flush()
                output.write(payload, 0, 3)
                output.flush()
                output.write(payload, 3, payload.size - 3)
                output.flush()

                assertArrayEquals(header, pollOutbound(transport.outbound))
                assertArrayEquals(payload, receiveExactly(transport.outbound, payload.size))
            }
        } finally {
            relay.close()
        }
    }

    @Test
    fun bridgesUsbStreamToHost() {
        val transport = FakeBulkTransport()
        val relay = LoopbackBulkRelay(
            transport = transport,
            readTimeoutMillis = 50,
            transferChunkSize = 8,
        )
        val port = relay.start()

        try {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 2_000

                val first = "hello, ".toByteArray()
                val second = "world".toByteArray()
                transport.inbound.offer(first)
                transport.inbound.offer(second)
                val expected = first + second
                val receivedByHost = ByteArray(expected.size)
                DataInputStream(socket.getInputStream()).readFully(receivedByHost)
                assertArrayEquals(expected, receivedByHost)
            }
        } finally {
            relay.close()
        }
    }

    @Test
    fun rejectsHeaderWithInvalidMagic() {
        val transport = FakeBulkTransport()
        val relay = LoopbackBulkRelay(
            transport = transport,
            readTimeoutMillis = 50,
        )
        val port = relay.start()

        try {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 2_000
                val invalidHeader = ByteArray(ADB_HEADER_SIZE) { 0x7F }
                socket.getOutputStream().write(invalidHeader)
                socket.getOutputStream().flush()

                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (relay.terminalError == null && System.nanoTime() < deadline) {
                    Thread.sleep(10)
                }
                assertNotNull(relay.terminalError)
            }
        } finally {
            relay.close()
        }
    }

    @Test
    fun closesClientWhenUsbDeviceDetaches() {
        val transport = FakeBulkTransport()
        val relay = LoopbackBulkRelay(
            transport = transport,
            readTimeoutMillis = 20,
            transferChunkSize = 1_024,
        )
        val port = relay.start()

        try {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 2_000
                transport.inbound.offer(byteArrayOf(7))
                assertTrue(socket.getInputStream().read() == 7)

                transport.isDevicePresent = false
                val readResult = runCatching { socket.getInputStream().read() }
                assertTrue(readResult.isFailure || readResult.getOrNull() == -1)

                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (relay.terminalError == null && System.nanoTime() < deadline) {
                    Thread.sleep(10)
                }
                assertNotNull(relay.terminalError)
            }
        } finally {
            relay.close()
        }
    }

    @Test
    fun rejectsDesyncedInitialInboundPacketWhenValidationEnabled() {
        val transport = FakeBulkTransport()
        val relay = LoopbackBulkRelay(
            transport = transport,
            readTimeoutMillis = 50,
            validateInitialInboundHeader = true,
        )
        val port = relay.start()

        try {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 2_000
                // Simulate a 20-byte AUTH token arriving without its 24-byte ADB header.
                transport.inbound.offer(ByteArray(20) { it.toByte() })

                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (relay.terminalError == null && System.nanoTime() < deadline) {
                    Thread.sleep(10)
                }
                assertTrue(relay.terminalError is UsbProtocolSyncException)
            }
        } finally {
            relay.close()
        }
    }

    @Test
    fun acceptsValidInitialInboundHeaderWhenValidationEnabled() {
        val transport = FakeBulkTransport()
        val relay = LoopbackBulkRelay(
            transport = transport,
            readTimeoutMillis = 50,
            validateInitialInboundHeader = true,
        )
        val port = relay.start()

        try {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 2_000
                val authHeader = adbHeader(COMMAND_AUTH, 20)
                val token = ByteArray(20) { (it + 1).toByte() }
                transport.inbound.offer(authHeader)
                transport.inbound.offer(token)

                val received = ByteArray(authHeader.size + token.size)
                DataInputStream(socket.getInputStream()).readFully(received)
                assertArrayEquals(authHeader + token, received)
            }
        } finally {
            relay.close()
        }
    }

    @Test
    fun closeStopsListening() {
        val relay = LoopbackBulkRelay(
            transport = FakeBulkTransport(),
            readTimeoutMillis = 20,
        )
        val port = relay.start()
        relay.close()

        assertThrows(ConnectException::class.java) {
            Socket("127.0.0.1", port).use { }
        }
    }

    private fun receiveExactly(
        queue: LinkedBlockingQueue<ByteArray>,
        expectedBytes: Int,
    ): ByteArray {
        val result = ByteArray(expectedBytes)
        var offset = 0
        while (offset < expectedBytes) {
            val chunk = queue.poll(2, TimeUnit.SECONDS)
                ?: throw AssertionError("Timed out receiving USB output")
            val count = min(chunk.size, expectedBytes - offset)
            System.arraycopy(chunk, 0, result, offset, count)
            offset += count
        }
        return result
    }

    private fun pollOutbound(queue: LinkedBlockingQueue<ByteArray>): ByteArray =
        queue.poll(2, TimeUnit.SECONDS)
            ?: throw AssertionError("Timed out receiving USB output")

    private fun adbHeader(command: Int, payloadLength: Int): ByteArray {
        val header = ByteArray(ADB_HEADER_SIZE)
        writeIntLe(header, 0, command)
        writeIntLe(header, 4, 0)
        writeIntLe(header, 8, 0)
        writeIntLe(header, 12, payloadLength)
        writeIntLe(header, 16, 0)
        writeIntLe(header, 20, command.inv())
        return header
    }

    private fun writeIntLe(buffer: ByteArray, offset: Int, value: Int) {
        buffer[offset] = (value and 0xFF).toByte()
        buffer[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        buffer[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        buffer[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private class FakeBulkTransport : AdbBulkTransport {
        @Volatile
        override var isDevicePresent: Boolean = true

        val inbound = LinkedBlockingQueue<ByteArray>()
        val outbound = LinkedBlockingQueue<ByteArray>()

        override fun read(
            buffer: ByteArray,
            offset: Int,
            length: Int,
            timeoutMillis: Int,
        ): Int {
            val chunk = inbound.poll(timeoutMillis.toLong(), TimeUnit.MILLISECONDS) ?: return -1
            val count = min(chunk.size, length)
            System.arraycopy(chunk, 0, buffer, offset, count)
            if (count < chunk.size) {
                inbound.offer(chunk.copyOfRange(count, chunk.size))
            }
            return count
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int): Int {
            outbound.offer(buffer.copyOfRange(offset, offset + length))
            return length
        }
    }

    private companion object {
        const val ADB_HEADER_SIZE = 24
        const val COMMAND_CNXN = 0x4E584E43
        const val COMMAND_AUTH = 0x48545541
        const val COMMAND_WRTE = 0x45545257
    }
}
