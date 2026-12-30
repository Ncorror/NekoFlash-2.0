package ru.forum.adbfastboottool

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AdbPullCursorTest {
    @get:Rule val folder = TemporaryFolder()
    private val unit = 256L * 1024
    private fun cursor(f: File) = AdbPullCursor(f, 80 * unit)

    @Test fun processDeathAfterLegacyAlignedAppendCannotAdvancePreviouslySyncedCursor() {
        val f = folder.newFile()
        val old = 7 * unit
        assertEquals(old, cursor(f).recover(old)) // migrate a legacy part
        // New process after uncommitted appends: aligned and unaligned lengths are both rejected.
        assertEquals(old, cursor(f).recover(12 * unit))
        assertEquals(old, cursor(f).recover(12 * unit + 77))
        cursor(f).persist(16 * unit)
        assertEquals(16 * unit, cursor(f).recover(17 * unit))
        cursor(f).clear()
        assertFalse(cursor(f).file.exists())
    }

    @Test fun badTruncatedCursorOrDataShorterThanCursorNeverCausesSpeculativeResume() {
        val f = folder.newFile()
        val c = cursor(f)
        c.recover(0L)
        c.file.writeBytes(byteArrayOf(0,0,1))
        assertEquals(0, cursor(f).recover(4 * unit))
        c.persist(16 * unit)
        assertEquals(0, cursor(f).recover(4 * unit))
        c.clear()
        assertEquals(0, cursor(f).recover(7 * unit + 12)) // initial invalid legacy checkpoint
    }

    @Test fun failedRealAtomicCursorUpdateKeepsPreviousRecordAndUnownedEntry() {
        val f = folder.newFile()
        val c = cursor(f)
        assertEquals(unit, c.recover(unit))
        val stage = File(f.parentFile, f.name + ".cursor-new")
        assertTrue(stage.mkdir()) // deterministic CREATE_NEW failure even as root
        try {
            c.persist(2 * unit)
            fail("must not replace pre-existing staging path")
        } catch (_: java.io.IOException) { /* expected */ }
        assertTrue(stage.isDirectory)
        assertTrue(stage.delete())
        assertEquals(unit, cursor(f).recover(2 * unit))
    }
}
