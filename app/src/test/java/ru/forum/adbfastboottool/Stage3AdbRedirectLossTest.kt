package ru.forum.adbfastboottool

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs

/** Android StatFs and real shell/v2 data: explicit Stop and transport EOF differ at publication. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Stage3AdbRedirectLossTest : WirelessDaemonFixture() {
    private enum class End { PEER_EOF, USER_STOP, TRANSPORT_SHUTDOWN }

    @Test fun interruptedCaptureKeepsPreviousTargetButUserStopCanPublishWithNoReplay() {
        for (end in End.entries) {
            val explicitStop = end == End.USER_STOP
            val folder = temporary.newFolder()
            val target = folder.resolve("existing.txt").apply { writeText("old") }
            ShadowStatFs.registerStats(folder, 4096, 4096, 4096)
            val wroteOutput = CountDownLatch(1)
            val keepAlive = CountDownLatch(1)
            val bytes = "partial capture\n".toByteArray()
            fun frame(id: Int, data: ByteArray) = ByteBuffer.allocate(5 + data.size)
                .order(ByteOrder.LITTLE_ENDIAN).put(id.toByte()).putInt(data.size).put(data).array()
            withWirelessServer(serve = { input, out ->
                val open = input.readPacket()
                assertEquals("shell,v2,raw:one-execution\u0000", open.payload)
                out.sendPacket("OKAY", 2, open.arg0)
                assertEquals("WRTE", input.readPacket().command)
                out.sendPacket("OKAY", 2, open.arg0)
                out.sendPacket("WRTE", 2, open.arg0, frame(1, bytes))
                assertEquals("OKAY", input.readPacket().command)
                // Consuming the following packet proves preceding stdout was processed.
                out.sendPacket("WRTE", 2, open.arg0, frame(2, "err\n".toByteArray()))
                assertEquals("OKAY", input.readPacket().command)
                wroteOutput.countDown()
                if (end != End.PEER_EOF) assertTrue(keepAlive.await(10, TimeUnit.SECONDS))
            }, banner = "device::features=shell_v2;") { host, port ->
                val protocol = AdbProtocol(AdbKeyStore(temporary.newFolder()) {}, host, port, {}, rawShellLogsDir = temporary.newFolder())
                val worker = Executors.newSingleThreadExecutor()
                try {
                    assertTrue(protocol.connect())
                    val task = worker.submit<AdbProtocol.OperationOutcome> {
                        protocol.observeOperation {
                            protocol.runShellCommand("one-execution", redirect = AdbProtocol.ShellRedirect(target, false))
                        }
                    }
                    assertTrue(wroteOutput.await(5, TimeUnit.SECONDS))
                    when (end) {
                        End.USER_STOP -> protocol.cancel()
                        End.TRANSPORT_SHUTDOWN -> {
                            protocol.cancelForTransportShutdown()
                            protocol.cancel() // later generic service hook is not a user decision
                        }
                        End.PEER_EOF -> Unit
                    }
                    val outcome = task.get(10, TimeUnit.SECONDS)
                    assertEquals(explicitStop, outcome.success)
                    if (explicitStop) {
                        assertNull(outcome.transportFailure)
                        assertArrayEquals(bytes, target.readBytes())
                        assertTrue(folder.listFiles().orEmpty().none { it.name.endsWith(".partial") })
                    } else {
                        if (end == End.PEER_EOF) {
                            assertEquals(AdbPacketDispatcher.FailureCode.DEVICE_DISCONNECTED, outcome.transportFailure)
                        } else assertNull(outcome.transportFailure)
                        assertEquals("old", target.readText())
                        val partial = folder.listFiles().orEmpty().single { it.name.endsWith(".partial") }
                        assertArrayEquals(bytes, partial.readBytes())
                    }
                } finally {
                    keepAlive.countDown()
                    protocol.disconnect()
                    worker.shutdownNow()
                    ShadowStatFs.unregisterStats(folder)
                }
            }
        }
    }
}
