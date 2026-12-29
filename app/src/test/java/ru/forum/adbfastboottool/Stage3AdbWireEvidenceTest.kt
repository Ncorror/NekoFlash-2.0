package ru.forum.adbfastboottool

import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/** Two independent channels over a real loopback ADB/TLS session. No physical target is used. */
class Stage3AdbWireEvidenceTest : WirelessDaemonFixture() {
    private val user = CopyOnWriteArrayList<String>()
    private val evidence = CopyOnWriteArrayList<String>()

    private fun protocol(host: String, port: Int) = AdbProtocol(
        AdbKeyStore(temporary.newFolder()) {}, host, port, user::add, rawShellLogsDir = temporary.newFolder()
    ).apply {
        onDiagnostic = evidence::add
        assertTrue(user.toString(), connect())
    }

    private fun startShell(input: DataInputStream, out: OutputStream): Packet {
        val open = input.readPacket()
        assertTrue(open.payload, open.payload.startsWith("shell,v2,raw:"))
        out.sendPacket("OKAY", 2, open.arg0)
        assertArrayEquals(byteArrayOf(4, 0, 0, 0, 0), input.readPacket().rawPayload)
        out.sendPacket("OKAY", 2, open.arg0)
        return open
    }

    @Test fun droppedDataAckProducesFailedBatchReceiptAndPrivateWireEvidence() {
        val notified = CountDownLatch(1)
        val file = AdbProtocol.PushSource("one.bin", 16L, 1) { ByteArray(16).inputStream() }
        withWirelessServer(serve = { input, out ->
            val open = input.readPacket()
            assertEquals("sync:\u0000", open.payload)
            out.sendPacket("OKAY", 1361, open.arg0)
            assertTrue(input.readPacket().payload.startsWith("SEND"))
            out.sendPacket("OKAY", 1361, open.arg0)
            assertTrue(input.readPacket().payload.startsWith("DATA"))
            // Close with no WRTE acknowledgement. No DONE/mv can follow.
        }, banner = "device::features=shell_v2;") { host, port ->
            val proto = protocol(host, port)
            try {
                proto.onTransportFailure = { _, _ -> notified.countDown() }
                val result = proto.observeOperation { proto.pushDocuments(listOf(file, file), "/tmp") {} }
                assertTrue(notified.await(5, TimeUnit.SECONDS))
                assertFalse(result.success)
                assertEquals(AdbPacketDispatcher.FailureCode.DEVICE_DISCONNECTED, result.transportFailure)
                assertEquals(0, result.completedSources)
                assertEquals(2, result.totalSources)
                assertFalse(result.publicationUnconfirmed)
                assertTrue(evidence.toString(), evidence.any { "no ACK for WRTE" in it && "remote=1361" in it })
                assertTrue(evidence.any { "SYNC DATA transfer failed" in it })
                assertTrue(evidence.any { "ADB reader stopped" in it })
                assertTrue(evidence.any { "ADB packet read failed:" in it && "\tat " in it })
                assertFalse(user.toString(), user.any {
                    "no ACK for WRTE" in it || "SYNC DATA transfer failed" in it || "ADB reader stopped" in it
                })
            } finally { proto.disconnect() }
        }
    }

    @Test fun shellStderrThatLooksLikeProtocolEvidenceRemainsUserOutput() {
        val text = "ADB stream: no ACK for WRTE local=1051, remote=1361"
        val hold = CountDownLatch(1)
        withWirelessServer(serve = { input, out ->
            val open = startShell(input, out)
            val bytes = "$text\n".toByteArray()
            val frame = ByteBuffer.allocate(5 + bytes.size + 6).order(ByteOrder.LITTLE_ENDIAN)
                .put(2).putInt(bytes.size).put(bytes).put(3).putInt(1).put(17).array()
            out.sendPacket("WRTE", 2, open.arg0, frame)
            assertEquals("OKAY", input.readPacket().command)
            out.sendPacket("CLSE", 2, open.arg0)
            assertEquals("CLSE", input.readPacket().command)
            assertTrue(hold.await(5, TimeUnit.SECONDS))
        }, banner = "device::features=shell_v2;") { host, port ->
            val proto = protocol(host, port)
            try {
                val result = proto.observeOperation { proto.runShellCommand("example") }
                assertFalse(result.success)
                assertNull(result.transportFailure)
                assertTrue(user.toString(), user.any { text in it })
                assertTrue(user.any { "ADB SHELL EXIT: 17" in it })
            } finally { hold.countDown(); proto.disconnect() }
        }
    }

    @Test fun unrelatedProviderErrorDuringPeerLossIsNotReclassifiedFromGlobalState() {
        val opened = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val source = AdbProtocol.PushSource("local.bin", null, 0) {
            opened.countDown()
            assertTrue(failed.await(5, TimeUnit.SECONDS))
            throw IOException("independent local provider failure")
        }
        withWirelessServer(serve = { _, _ -> assertTrue(opened.await(5, TimeUnit.SECONDS)) },
            banner = "device::features=shell_v2;") { host, port ->
            val proto = protocol(host, port)
            try {
                proto.onTransportFailure = { _, _ -> failed.countDown() }
                val result = proto.observeOperation { proto.pushDocuments(listOf(source), "/tmp") {} }
                assertFalse(result.success)
                assertNull(result.transportFailure)
                assertTrue(user.any { "independent local provider failure" in it })
                assertTrue(evidence.any { "java.io.IOException: independent local provider failure" in it })
            } finally { proto.disconnect() }
        }
    }

    @Test fun redirectedEmptyShellLosingTransportIsNotASuccessfulUserStop() {
        val target = temporary.newFile("existing").apply { writeText("old") }
        withWirelessServer(serve = { input, out ->
            startShell(input, out)
            // No exit receipt and no output before socket loss.
        }, banner = "device::features=shell_v2;") { host, port ->
            val proto = protocol(host, port)
            try {
                val result = proto.observeOperation {
                    proto.runShellCommand("long-operation", redirect = AdbProtocol.ShellRedirect(target, false))
                }
                assertFalse(result.success)
                assertEquals(AdbPacketDispatcher.FailureCode.DEVICE_DISCONNECTED, result.transportFailure)
                assertEquals("old", target.readText())
            } finally { proto.disconnect() }
        }
    }
}
