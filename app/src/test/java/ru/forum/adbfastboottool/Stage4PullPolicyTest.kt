package ru.forum.adbfastboottool

import org.junit.Assert.*
import org.junit.Test

class Stage4PullPolicyTest {
    @Test fun fiveGiBRemainsAlignedAcross2GiBAnd4GiBWithBoundedRepeats() {
        val total = 5L * 1024 * 1024 * 1024
        var position = 0L
        var count = 0
        while (position < total) {
            val r = requireNotNull(AdbCheckpointedPullPolicy.nextRange(total, position))
            assertEquals(position, r.offset)
            assertTrue(r.length in 1..4 * 1024 * 1024)
            position += r.length
            assertTrue(AdbCheckpointedPullPolicy.isValidCheckpointLength(total, position))
            count++
        }
        assertEquals(1281, count)
        assertEquals(total, position)
        // These exact older checkpoints came from the Stage 2 physical run.
        for (old in listOf(42467328L, 49020928L, 60817408L)) {
            assertTrue(AdbCheckpointedPullPolicy.isValidCheckpointLength(total, old))
            val resumed = requireNotNull(AdbCheckpointedPullPolicy.nextRange(total, old))
            assertEquals(old, resumed.offset)
            assertEquals(0L, (old + resumed.length) % (4 * 1024 * 1024))
        }
    }

    @Test fun wirelessNeverExpandsItsVerifiedWindowOnHighLatencyPeers() {
        val total = 5L * 1024 * 1024 * 1024
        for (off in listOf(0L, 256L * 1024, 4L * 1024 * 1024, 1L shl 32)) {
            assertEquals(256 * 1024, requireNotNull(AdbCheckpointedPullPolicy.nextRange(total, off, wireless = true)).length)
        }
    }

    @Test fun api26And27RetainLegacyUsbPayloadLimit() {
        assertEquals(16384, AdbCheckpointedPullPolicy.usbInputLimit(26))
        assertEquals(16384, AdbCheckpointedPullPolicy.usbInputLimit(27))
        assertEquals(65536, AdbCheckpointedPullPolicy.usbInputLimit(28))
        assertEquals(65536, AdbCheckpointedPullPolicy.usbInputLimit(34))
    }

    @Test fun throttleIsTimeBasedAndNeverSuppressesCompletion() {
        val p = AdbPullProbe()
        assertTrue(p.meterDue(0L, 100L, 0L))
        assertFalse(p.meterDue(1L, 100L, 249_999_999L))
        assertTrue(p.meterDue(90L, 100L, 250_000_000L))
        assertTrue(p.meterDue(100L, 100L, 250_000_001L))
    }
}
