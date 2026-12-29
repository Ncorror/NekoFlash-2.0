package ru.forum.adbfastboottool

import org.junit.Assert.*
import org.junit.Test

class TerminalTransferMeterTest {
    @Test fun resumeNeverClaimsSavedCheckpointBytesAsNewThroughput() {
        val meter = TerminalTransferMeter()
        val g = 1L shl 30
        fun event(phase: String, n: Long, ms: Long) =
            meter.accept(AdbTransferProgress("pull", phase, n, 8*g), ms)
        assertNull(meter.sample(0))
        event("remote_sha256", 0, 0)
        assertNull(meter.sample(20_000)!!.rate)
        event("transfer", 4*g, 20_000)
        assertEquals(50, meter.sample(20_000)!!.percent)
        event("transfer", 5*g, 22_000)
        val active = requireNotNull(meter.sample(22_000))
        assertEquals(62, active.percent)
        assertEquals(g/2.0, active.rate!!, 0.001)
        assertEquals(6000L, active.etaMs)
        assertEquals("5.0 GiB", TerminalTransferMeter.size(active.bytes))
        // Repeated snapshots don't reset the stall timer, real pauses have no fake ETA.
        event("transfer", 5*g, 28_000)
        assertEquals(0.0, meter.sample(28_000)!!.rate!!, 0.0)
        assertNull(meter.sample(28_000)!!.etaMs)
        event("local_sha256", 8*g, 30_000)
        assertNull(meter.sample(30_000)!!.percent)
        event("publish", 8*g, 32_000)
        assertEquals("publish", meter.sample(32_000)!!.phase)
    }

    @Test fun unknownAndEmptyFilesHaveByteCountsWithoutFabricatedPercentOrEta() {
        val meter = TerminalTransferMeter()
        meter.accept(AdbTransferProgress("push", "transfer", 0, null), 1)
        meter.accept(AdbTransferProgress("push", "transfer", 1024, null), 1001)
        val unknown = requireNotNull(meter.sample(1001))
        assertNull(unknown.percent)
        assertNull(unknown.etaMs)
        assertEquals(1024.0, unknown.rate!!, 0.0)
        assertEquals("1.0 KiB", TerminalTransferMeter.size(unknown.bytes))
        meter.accept(AdbTransferProgress("push", "preflight", 0, 0), 2000)
        meter.accept(AdbTransferProgress("push", "transfer", 0, 0), 2100)
        assertNull(meter.sample(2100)!!.rate)
        assertNull(meter.sample(2100)!!.percent)
        assertEquals("0 B", TerminalTransferMeter.size(0))
    }
}
