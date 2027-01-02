package ru.forum.adbfastboottool

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.forum.adbfastboottool.engine.operation.*

class RetainedOperationEventJournalTest {
    @Rule @JvmField val folder = TemporaryFolder()
    private val file get() = File(folder.root, "evidence")
    private fun limits(n: Int) = FileOperationEventJournal.Limits(records = n)
    private fun journal(n: Int = 12) = RetainedOperationEventJournal(file, limits(n), keepCompleted = 2)
    private fun begin(i: Int, kind: String = "INVENTORY") = "1|B|o$i|a$i|s|1|0|$kind|1".toByteArray()
    private fun fact(i: Int, seq: Int, f: String) = "1|F|o$i|a$i|s|1|$seq|0|$f".toByteArray()
    private fun done(i: Int) = listOf(begin(i), fact(i, 1, "ITEM_STARTED"), fact(i, 2, "READ_COMPLETE"))
    private fun attempts(j: OperationEventJournal) = j.read().records.map {
        it.toString(Charsets.US_ASCII).split('|')[3]
    }.distinct()

    @Test fun v1AdoptionIsBytePreservingAndDistinguishesWholeJournalLossFromFreshInstall() {
        val j = journal()
        assertEquals(OperationJournalStatus.CLEAN, j.read().status)
        val old = FileOperationEventJournal(file)
        done(1).forEach(old::append)
        val before = file.readBytes()
        assertEquals("a1", OperationLedger.recover(j).snapshot?.key?.attemptId)
        assertArrayEquals(before, file.readBytes())
        assertTrue(file.delete())
        assertEquals(OperationJournalStatus.UNAVAILABLE, journal().read().status)
        assertThrows(OperationJournalException::class.java) { journal().append(begin(2)) }
        assertFalse(file.exists())
    }

    @Test fun onlyCompletedReadsExpireAndHotCrossOwnerCursorDoesNotOutliveReplacement() {
        val a = journal(16)
        val b = journal(16)
        a.append(begin(0)) // orphaned read, never prune
        a.append(begin(1, "CONTROLLED_WRITE"))
        a.append(fact(1, 1, "UNKNOWN"))
        a.append(begin(2))
        a.append(fact(2, 1, "UNKNOWN"))
        for (i in 3..35) done(i).forEach(if (i % 2 == 0) a::append else b::append)
        assertEquals(OperationJournalStatus.CLEAN, OperationLedger.recover(journal(16)).status)
        val ids = attempts(a)
        assertTrue(listOf("a0","a1","a2","a34","a35").all { it in ids })
        assertFalse("a3" in ids)
        assertTrue(a.read().records.size <= 16)
    }

    @Test fun corruptionIsNotTreatedAsEvictableAndNeverErasesSuffix() {
        val j = journal(6)
        (done(1) + done(2)).forEach(j::append)
        RandomAccessFile(file, "rw").use { it.seek(16); it.writeByte(0) }
        val before = file.readBytes()
        assertEquals(OperationJournalStatus.CORRUPT, j.read().status)
        assertThrows(OperationJournalException::class.java) { j.append(begin(3)) }
        assertArrayEquals(before, file.readBytes())
    }

    @Test fun onlyPinnedAttemptsAtCapRejectNewDataWithoutReplacingOrTruncating() {
        val j = journal(6)
        for (i in 1..6) j.append(begin(i, "CONTROLLED_WRITE"))
        val before = file.readBytes()
        assertEquals(OperationJournalFailure.CAPACITY,
            assertThrows(OperationJournalException::class.java) { j.append(begin(7)) }.reason)
        assertArrayEquals(before, file.readBytes())
        assertEquals(6, journal().read().records.size)
    }

    @Test fun fullDiskDuringMaintenanceCannotConsumeOldResults() {
        val j = RetainedOperationEventJournal(file, limits(9), keepCompleted = 1) {
            throw IOException("Injected ENOSPC on replacement force")
        }
        (1..3).forEach { done(it).forEach(j::append) }
        val before = file.readBytes()
        assertEquals(OperationJournalFailure.IO, assertThrows(OperationJournalException::class.java) {
            j.append(begin(4))
        }.reason)
        assertArrayEquals(before, file.readBytes())
        // A killed writer can leave an intact-looking scratch file with another receipt.
        // Simulate this separate crash window; it must never be promoted on recovery.
        val stale = File(folder.root, "evidence.compact")
        val scratch = FileOperationEventJournal(stale)
        done(99).forEach(scratch::append)
        val next = RetainedOperationEventJournal(file, limits(9), keepCompleted = 1)
        assertEquals(listOf("a1","a2","a3"), attempts(next))
        done(4).forEach(next::append)
        assertEquals(listOf("a3","a4"), attempts(next))
        assertEquals(OperationResult.READ_COMPLETE, OperationLedger.recover(next).snapshot!!.outcome)
    }

    @Test fun futureSemanticSchemaAtMaintenanceCannotEraseEvenWellFramedEvidence() {
        val j = journal(6)
        done(1).forEach(j::append)
        repeat(3) { j.append("9|future|unknown".toByteArray()) }
        val before = file.readBytes()
        assertEquals(OperationJournalFailure.UNSUPPORTED_VERSION,
            assertThrows(OperationJournalException::class.java) { j.append(begin(2)) }.reason)
        assertArrayEquals(before, file.readBytes())
    }

    @Test fun headerOnlyAfterAcknowledgedReceiptIsUnavailableAndNotReinitialized() {
        val j = journal()
        done(1).forEach(j::append)
        RandomAccessFile(file, "rw").use { it.setLength(8) }
        val truncated = file.readBytes()
        assertEquals(OperationJournalStatus.UNAVAILABLE, journal().read().status)
        assertThrows(OperationJournalException::class.java) { j.append(begin(2)) }
        assertArrayEquals(truncated, file.readBytes())
    }

    @Test fun nonFileObstructionBeforeMigrationDoesNotPoisonRepairedStorage() {
        assertTrue(file.mkdir())
        val j = journal()
        assertEquals(OperationJournalStatus.UNAVAILABLE, j.read().status)
        assertThrows(OperationJournalException::class.java) { j.append(begin(1)) }
        assertTrue(file.delete())
        done(2).forEach(j::append)
        assertEquals("a2", OperationLedger.recover(j).snapshot?.key?.attemptId)
    }

    @Test fun sameSizedFileCorruptionStillDetectedByFreshRecoveryAfterHotAppend() {
        val j = journal()
        done(1).forEach(j::append)
        val beforeDate = file.lastModified()
        RandomAccessFile(file, "rw").use { it.seek(16); it.writeByte(0) }
        file.setLastModified(beforeDate)
        assertEquals(OperationJournalStatus.CORRUPT, journal().read().status)
        assertEquals(OperationJournalStatus.CORRUPT, j.read().status)
    }

    @Test fun headerOnlyCrashBeforeFirstMarkerIsARecoverableEmptyJournal() {
        val old = FileOperationEventJournal(file)
        done(1).forEach(old::append)
        // Simulate process death after creating and forcing an empty header, before first marker.
        RandomAccessFile(file, "rw").use { it.setLength(8) }
        val fresh = journal()
        assertEquals(OperationJournalStatus.CLEAN, fresh.read().status)
        assertTrue(fresh.read().records.isEmpty())
        done(2).forEach(fresh::append)
        assertEquals(listOf("a2"), attempts(journal()))
    }

    @Test fun markerContentionAndUnknownMarkerAreFailuresNotCleanEmptyHistory() {
        val j = journal()
        done(1).forEach(j::append)
        val marker = File(folder.root, "evidence.owner")
        FileChannel.open(marker.toPath(), StandardOpenOption.WRITE).use { ch ->
            ch.lock().use {
                assertEquals(OperationJournalStatus.UNAVAILABLE, j.read().status)
                assertThrows(OperationJournalException::class.java) { j.append(begin(2)) }
            }
        }
        marker.writeText("new-format")
        assertEquals(OperationJournalStatus.UNAVAILABLE, j.read().status)
        assertThrows(OperationJournalException::class.java) { j.append(begin(2)) }
    }
}
