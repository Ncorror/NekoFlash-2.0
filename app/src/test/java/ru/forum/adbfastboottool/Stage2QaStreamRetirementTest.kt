package ru.forum.adbfastboottool

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/** The fake peer deliberately offers both stream kinds to exercise the shared ADB reader. */
class Stage2QaStreamRetirementTest : WirelessDaemonFixture() {
    @Test fun abandonedSideloadOpenIsClosedWhenItsLateAcknowledgementReachesShell() {
        val file = temporary.newFile().also { it.writeBytes(byteArrayOf(42)) }
        val abandonedOpen = CountDownLatch(1)
        val keepPeer = CountDownLatch(1)
        withWirelessServer(banner = "sideload::", serve = { input, out ->
            val abandoned = input.readPacket()
            assertEquals("sideload-host:1:65536\u0000", abandoned.payload)
            abandonedOpen.countDown()
            val fresh = input.readPacket()
            assertEquals("shell:echo live\u0000", fresh.payload)
            assertNotEquals(abandoned.arg0, fresh.arg0)
            out.sendPacket("OKAY", 71, abandoned.arg0)
            out.sendPacket("WRTE", 71, abandoned.arg0, "DONEDONE")
            out.sendPacket("CLSE", 71, abandoned.arg0)
            out.sendPacket("OKAY", 72, fresh.arg0)
            val close = input.readPacket()
            assertEquals("CLSE", close.command)
            assertEquals(abandoned.arg0, close.arg0)
            assertEquals(71, close.arg1)
            out.sendPacket("WRTE", 72, fresh.arg0, "live\n")
            val ack = input.readPacket()
            assertEquals("OKAY", ack.command)
            assertEquals(fresh.arg0, ack.arg0)
            assertEquals(72, ack.arg1)
            out.sendPacket("CLSE", 72, fresh.arg0)
            assertEquals(fresh.arg0, input.readPacket().arg0)
            assertTrue(keepPeer.await(5, TimeUnit.SECONDS))
        }) { host, port ->
            val p = AdbProtocol(AdbKeyStore(temporary.newFolder()) {}, host, port, {}, rawShellLogsDir = temporary.newFolder())
            val worker = Executors.newSingleThreadExecutor()
            try {
                assertTrue(p.connect())
                val first = worker.submit<AdbProtocol.SideloadResult> { p.sideloadZip(file) }
                assertTrue(abandonedOpen.await(5, TimeUnit.SECONDS))
                p.cancel()
                assertEquals(AdbProtocol.SideloadResult.Cancelled, first.get(2, TimeUnit.SECONDS))
                assertTrue(p.isConnected)
                assertEquals("live\n", p.captureShellCommand("echo live").stdout)
                assertTrue(p.isConnected)
            } finally { keepPeer.countDown(); p.disconnect(); worker.shutdownNow() }
        }
    }

    @Test fun abandonedShellOpenCannotPoisonSideloadAndQueuedDoneSurvivesLinkLoss() {
        val bytes = byteArrayOf(1, 2, 3, 4, 5)
        val file = temporary.newFile().also { it.writeBytes(bytes) }
        val abandonedOpen = CountDownLatch(1)
        val coveragePublished = CountDownLatch(1)
        val linkLost = CountDownLatch(1)
        val logs = CopyOnWriteArrayList<String>()
        withWirelessServer(banner = "sideload::", serve = { input, out ->
            val abandoned = input.readPacket()
            assertEquals("shell:abandoned\u0000", abandoned.payload)
            abandonedOpen.countDown()
            val fresh = input.readPacket()
            assertEquals("sideload-host:5:65536\u0000", fresh.payload)
            assertNotEquals(abandoned.arg0, fresh.arg0)
            out.sendPacket("OKAY", 81, abandoned.arg0)
            out.sendPacket("OKAY", 82, fresh.arg0)
            val close = input.readPacket()
            assertEquals("CLSE", close.command)
            assertEquals(abandoned.arg0, close.arg0)
            assertEquals(81, close.arg1)
            out.sendPacket("WRTE", 82, fresh.arg0, "00000000")
            assertEquals(fresh.arg0, input.readPacket().also { assertEquals("OKAY", it.command) }.arg0)
            assertArrayEquals(bytes, input.readPacket().also { assertEquals("WRTE", it.command) }.rawPayload)
            out.sendPacket("OKAY", 82, fresh.arg0)
            // Hold the real consumer at its post-ACK progress callback while both
            // packets enter the dispatcher. It must see EOF before polling them.
            assertTrue(coveragePublished.await(5, TimeUnit.SECONDS))
            out.sendPacket("WRTE", 81, abandoned.arg0, "BAD_DATA")
            out.sendPacket("WRTE", 82, fresh.arg0, "DONEDONE")
            // Close TLS/TCP without awaiting the host ACK. The receipt is already queued.
        }) { host, port ->
            val p = AdbProtocol(AdbKeyStore(temporary.newFolder()) {}, host, port, logs::add,
                onProgress = { percent, _ ->
                    if (percent in 90..99) {
                        coveragePublished.countDown()
                        assertTrue("actual transport failure did not arrive", linkLost.await(5, TimeUnit.SECONDS))
                    }
                }, rawShellLogsDir = temporary.newFolder())
            p.onTransportFailure = { _, _ -> linkLost.countDown() }
            val worker = Executors.newSingleThreadExecutor()
            try {
                assertTrue(p.connect())
                val first = worker.submit<Boolean> { p.runShellCommand("abandoned") }
                assertTrue(abandonedOpen.await(5, TimeUnit.SECONDS))
                p.cancel()
                assertFalse(first.get(2, TimeUnit.SECONDS))
                assertTrue(p.isConnected)
                assertEquals(logs.joinToString("\n"), AdbProtocol.SideloadResult.TransferComplete, p.sideloadZip(file))
                assertFalse(p.isConnected)
                assertTrue(logs.any { "DONEDONE" in it })
            } finally { p.disconnect(); worker.shutdownNow() }
        }
    }
}
