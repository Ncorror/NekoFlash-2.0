package ru.forum.adbfastboottool

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class AdbPullCommitWindowTest {
    private val unit = 256L * 1024

    @Test fun wifiKeepsExactSyncedPrefixOnOrdinaryStopAndCapsCrashReplay() {
        val records = mutableListOf<Long>()
        val window = AdbPullCommitWindow(0, 64*unit, true) { records += it }
        for (i in 1..36) {
            val end = i*unit
            window.accept(end) {
                // Even if killed just after data fsync and before cursor advance, <4 MiB to replay.
                assertTrue(end - window.saved <= 15*unit)
            }
        }
        assertEquals(listOf(unit,16*unit,31*unit), records)
        window.retainOnStop()
        assertEquals(36*unit, records.last())
    }

    @Test fun cancelDuringSyncCannotMarkPartialRangeOrLoseSuccessfulSync() {
        val records = mutableListOf<Long>()
        val window = AdbPullCommitWindow(unit, 64*unit, true) { records += it }
        var cancelled = false
        window.accept(2*unit) { cancelled = true; assertEquals(unit, window.synced) }
        assertTrue(cancelled)
        assertEquals(unit, window.saved) // still the old cursor
        window.retainOnStop()
        assertEquals(listOf(2*unit), records)
        try { window.accept(3*unit) { throw IOException("fsync failed") }; fail() } catch (_: IOException) {}
        window.retainOnStop()
        assertEquals(listOf(2*unit), records)
    }

    @Test fun failedMandatoryOrLastChanceCursorWriteDoesNotAdvertiseNewOffset() {
        for (duringStop in listOf(false, true)) {
            var attempts = 0
            val window = AdbPullCommitWindow(unit,64*unit,duringStop) { attempts++; throw IOException("cursor unavailable") }
            try {
                window.accept(2*unit) { }
                window.retainOnStop()
                fail("cursor write should fail")
            } catch (_: IOException) {}
            assertEquals(unit,window.saved)
            window.retainOnStop()
            assertEquals(1,attempts)
        }
    }
}
