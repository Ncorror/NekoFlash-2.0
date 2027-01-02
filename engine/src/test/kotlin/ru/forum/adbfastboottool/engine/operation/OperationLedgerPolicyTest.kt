package ru.forum.adbfastboottool.engine.operation

import org.junit.Assert.*
import org.junit.Test

class OperationLedgerPolicyTest {
    private class MemoryLog : OperationEventJournal {
        val records = mutableListOf<ByteArray>()
        var fail = false
        override fun append(payload: ByteArray) {
            if (fail) throw OperationJournalException(OperationJournalFailure.IO)
            records += payload.copyOf()
        }
        override fun read() = OperationJournalRead(records, OperationJournalStatus.CLEAN)
    }

    private fun key(n: Int = 0) = AttemptKey("op-$n", "attempt-$n", "session", 1)

    @Test fun reservationDoesNotClaimReadAndDuplicatesNeverReachDisk() {
        val j = MemoryLog()
        val ledger = OperationLedger(j)
        assertTrue(ledger.begin(key()))
        assertFalse(ledger.record(key(), 0, OperationFact.READ_COMPLETE))
        assertEquals(OperationResult.NOT_STARTED, OperationLedger.recover(j).snapshot!!.outcome)
        assertTrue(ledger.record(key(), 0, OperationFact.ITEM_STARTED))
        assertFalse(ledger.record(key(), 0, OperationFact.ITEM_STARTED))
        assertEquals(OperationResult.UNKNOWN, OperationLedger.recover(j).snapshot!!.outcome)
        assertTrue(ledger.record(key(), 0, OperationFact.READ_COMPLETE))
        assertFalse(ledger.begin(key()))
        assertFalse(ledger.requestCancel(key()))
        assertEquals(3, j.records.size)
    }

    @Test fun boundedReadHistoryDistinguishesPriorInterruptedAttemptAndOmission() {
        val j = MemoryLog()
        val first = OperationLedger(j)
        assertTrue(first.begin(key()))
        assertTrue(first.record(key(), 0, OperationFact.ITEM_STARTED))
        // Recreate coordinator, simulating a clean read of a previously interrupted process.
        val next = OperationLedger(j)
        assertTrue(next.begin(key(1)))
        assertEquals(OperationResult.UNKNOWN, OperationLedger.recover(j).history.single().outcome)
        for (n in 1..18) {
            if (n != 1) assertTrue(next.begin(key(n)))
            assertTrue(next.record(key(n), 0, OperationFact.ITEM_STARTED))
            assertTrue(next.record(key(n), 0, OperationFact.READ_COMPLETE))
        }
        val recovery = OperationLedger.recover(j)
        assertEquals(16, recovery.history.size)
        assertEquals(2, recovery.omittedHistory)
        assertEquals(key(18), recovery.snapshot!!.key)
        assertEquals(56, j.records.size)
    }

    @Test fun semanticCorruptionNeverTurnsConfirmedPrefixIntoCurrentSuccess() {
        val j = MemoryLog()
        val l = OperationLedger(j)
        l.begin(key())
        l.record(key(), 0, OperationFact.ITEM_STARTED)
        l.record(key(), 0, OperationFact.READ_COMPLETE)
        j.records += "1|F|op-0|attempt-0|session|1|3|0|READ_COMPLETE".toByteArray()
        val recovery = OperationLedger.recover(j)
        assertNull(recovery.snapshot)
        assertEquals(OperationJournalStatus.CORRUPT, recovery.status)
        assertEquals(OperationResult.READ_COMPLETE, recovery.confirmedPrefix!!.outcome)
        assertThrows(OperationJournalException::class.java) { OperationLedger(j).begin(key(1)) }
        assertEquals(4, j.records.size)
    }

    @Test fun lostCommitPoisonsLiveWriterWithoutPublishingSuccess() {
        val j = MemoryLog()
        val l = OperationLedger(j)
        l.begin(key())
        l.record(key(), 0, OperationFact.ITEM_STARTED)
        j.fail = true
        assertThrows(OperationJournalException::class.java) { l.record(key(), 0, OperationFact.READ_COMPLETE) }
        assertEquals(OperationResult.UNKNOWN, l.snapshot()!!.outcome)
        assertThrows(OperationJournalException::class.java) { l.begin(key(1)) }
        assertEquals(2, j.records.size)
    }

    @Test fun progressLargeSamplesThrottledNoCheckpointAndCannotFinish() {
        val j = MemoryLog()
        val l = OperationLedger(j)
        val fiveGiB = 5L shl 30
        l.begin(key(), OperationKind.CONTROLLED_WRITE)
        assertFalse(l.sample(key(), 0, fiveGiB, fiveGiB, 1000))
        assertNull(l.progress())
        l.record(key(), 0, OperationFact.ITEM_STARTED)
        assertTrue(l.sample(key(), 0, 0, fiveGiB, 0))
        assertFalse(l.sample(key(), 0, 1, fiveGiB, 249))
        assertTrue(l.sample(key(), 0, fiveGiB / 2, fiveGiB, 1000))
        assertEquals(1000L, l.progress()!!.remainingMillis)
        assertFalse(l.sample(key(), 0, fiveGiB / 3, fiveGiB, 1250))
        assertTrue(l.sample(key(), 0, fiveGiB, fiveGiB, 1251))
        assertEquals(0L, l.progress()!!.remainingMillis)
        assertEquals(OperationResult.RUNNING, l.snapshot()!!.outcome)
        assertEquals(2, j.records.size)
        assertTrue(l.record(key(), 0, OperationFact.TRANSFER_COMPLETE))
        assertNull(l.progress())
        assertFalse(l.sample(key(), 0, fiveGiB, fiveGiB, 1400))
    }

    @Test fun acknowledgementWithoutVerificationCannotUpgradeCompletedBatch() {
        val j = MemoryLog()
        val l = OperationLedger(j)
        l.begin(key(), OperationKind.CONTROLLED_WRITE, items = 2)
        for (i in 0..1) {
            assertTrue(l.record(key(), i, OperationFact.DISPATCH_INTENT))
            assertTrue(l.record(key(), i, OperationFact.COMMAND_SENT))
            assertTrue(l.record(key(), i, OperationFact.ACKNOWLEDGED))
            assertTrue(l.record(key(), i, if (i == 0) OperationFact.FINISH_ACKNOWLEDGED else OperationFact.VERIFIED))
        }
        assertEquals(OperationResult.ACKNOWLEDGED, OperationLedger.recover(j).snapshot!!.outcome)
    }
}
