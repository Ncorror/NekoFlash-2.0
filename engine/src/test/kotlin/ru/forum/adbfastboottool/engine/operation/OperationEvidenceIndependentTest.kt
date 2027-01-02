package ru.forum.adbfastboottool.engine.operation

import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.Assert.*
import org.junit.Test

/** Independent contract oracles: only synthetic event receipts, never a device or write port. */
class OperationEvidenceIndependentTest {
    private class Sink : OperationEventJournal {
        val rows = mutableListOf<ByteArray>()
        var fail: OperationJournalFailure? = null
        @Synchronized override fun append(payload: ByteArray) {
            fail?.let { throw OperationJournalException(it) }
            rows.add(payload.copyOf())
        }
        @Synchronized override fun read() = OperationJournalRead(rows, OperationJournalStatus.CLEAN)
    }
    private fun key(attempt: String, generation: Long = 3L) = AttemptKey("operation", attempt, "session", generation)

    @Test fun concurrentlyAdmitAndCancel_realThreadsOnlyOneAttemptOwnsEvidence() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(32) { iteration ->
                val journal = Sink()
                val ledger = OperationLedger(journal)
                val keys = listOf(key("gui-$iteration"), key("cli-$iteration"))
                val start = CyclicBarrier(3)
                val contenders = keys.map { k -> pool.submit<Boolean> {
                    start.await(5, SECONDS)
                    ledger.begin(k, OperationKind.INVENTORY)
                } }
                start.await(5, SECONDS)
                val won = contenders.map { it.get(5, SECONDS) }
                assertEquals("Only one durable receipt owner", 1, won.count { it })
                val winner = keys[won.indexOf(true)]
                val defeated = keys[won.indexOf(false)]
                val before = journal.rows.size
                assertFalse(ledger.record(defeated, 0, OperationFact.ITEM_STARTED))
                assertFalse(ledger.requestCancel(winner.copy(generation = 4L)))
                assertEquals(before, journal.rows.size)
                val cancel = CyclicBarrier(3)
                val requests = List(2) { pool.submit<Boolean> {
                    cancel.await(5, SECONDS)
                    ledger.requestCancel(winner)
                } }
                cancel.await(5, SECONDS)
                assertEquals(1, requests.count { it.get(5, SECONDS) })
                assertEquals(OperationResult.CANCEL_REQUESTED, ledger.snapshot()?.outcome)
                assertTrue(ledger.record(winner, 0, OperationFact.CANCELLED))
                assertFalse(ledger.record(winner, 0, OperationFact.READ_COMPLETE))
                assertEquals(OperationResult.CANCELLED, OperationLedger.recover(journal).snapshot?.outcome)
            }
        } finally {
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(5, SECONDS))
        }
    }

    @Test fun deniedDurabilityBeforeAdmissionOrVerificationCannotPublishSuccess() {
        val k = key("sync-failure")
        val blocked = Sink().apply { fail = OperationJournalFailure.CAPACITY }
        val never = OperationLedger(blocked)
        assertThrows(OperationJournalException::class.java) { never.begin(k, OperationKind.CONTROLLED_WRITE) }
        assertNull(never.snapshot())
        assertTrue(blocked.rows.isEmpty())

        val journal = Sink()
        val ledger = OperationLedger(journal)
        assertTrue(ledger.begin(k, OperationKind.CONTROLLED_WRITE))
        for (f in listOf(OperationFact.DISPATCH_INTENT, OperationFact.COMMAND_SENT, OperationFact.ACKNOWLEDGED)) {
            assertTrue(ledger.record(k, 0, f))
        }
        val count = journal.rows.size
        journal.fail = OperationJournalFailure.IO
        assertThrows(OperationJournalException::class.java) { ledger.record(k, 0, OperationFact.VERIFIED) }
        assertEquals(OperationResult.UNKNOWN, ledger.snapshot()?.outcome)
        assertEquals(OperationResult.UNKNOWN, OperationLedger.recover(journal).snapshot?.outcome)
        assertTrue(OperationFact.VERIFIED !in requireNotNull(ledger.snapshot()).items.single().facts)
        assertEquals(count, journal.rows.size)
    }

    @Test fun duplicateValidFrameAtWrongSequenceCannotBePublishedAsClean() {
        val sink = Sink()
        val ledger = OperationLedger(sink)
        val k = key("semantic-corruption")
        assertTrue(ledger.begin(k))
        assertTrue(ledger.record(k, 0, OperationFact.ITEM_STARTED))
        assertTrue(ledger.record(k, 0, OperationFact.READ_COMPLETE))
        // Independent corruption case: frame CRC can be valid, meaning is not.
        sink.rows += sink.rows.last().copyOf()
        val before = sink.rows.size
        val recovered = OperationLedger.recover(sink)
        assertEquals(OperationJournalStatus.CORRUPT, recovered.status)
        assertNull("Do not present a clean success on damaged storage", recovered.snapshot)
        assertEquals(OperationResult.READ_COMPLETE, recovered.confirmedPrefix?.outcome)
        assertThrows(OperationJournalException::class.java) { OperationLedger(sink).begin(key("replacement")) }
        assertEquals(before, sink.rows.size)
    }

    @Test fun commandMilestonesAreNotInterchangeableOrRetroactiveVerification() {
        val sink = Sink()
        val ledger = OperationLedger(sink)
        val k = key("model")
        assertTrue(ledger.begin(k, OperationKind.CONTROLLED_WRITE, 2))
        assertFalse(ledger.record(k, 1, OperationFact.DISPATCH_INTENT))
        assertFalse(ledger.record(k, 0, OperationFact.COMMAND_SENT))
        assertTrue(ledger.record(k, 0, OperationFact.TRANSFER_COMPLETE))
        assertEquals(OperationResult.RUNNING, ledger.snapshot()?.outcome)
        assertFalse(ledger.record(k, 0, OperationFact.ACKNOWLEDGED))
        assertTrue(ledger.record(k, 0, OperationFact.DISPATCH_INTENT))
        assertTrue(ledger.record(k, 0, OperationFact.COMMAND_SENT))
        assertFalse(ledger.record(k, 0, OperationFact.VERIFIED))
        assertTrue(ledger.record(k, 0, OperationFact.ACKNOWLEDGED))
        assertTrue(ledger.record(k, 0, OperationFact.FINISH_ACKNOWLEDGED))
        assertEquals(OperationResult.ACKNOWLEDGED, ledger.snapshot()?.items?.first()?.outcome)
        assertFalse(ledger.record(k, 0, OperationFact.VERIFIED))
        assertTrue(ledger.record(k, 1, OperationFact.DISPATCH_INTENT))
        assertTrue(ledger.record(k, 1, OperationFact.COMMAND_SENT))
        assertTrue(ledger.record(k, 1, OperationFact.REJECTED))
        val result = requireNotNull(OperationLedger.recover(sink).snapshot)
        assertEquals(OperationResult.PARTIAL, result.outcome)
        assertEquals(listOf(OperationResult.ACKNOWLEDGED, OperationResult.REJECTED), result.items.map { it.outcome })
        assertTrue(result.items.none { OperationFact.VERIFIED in it.facts })
    }

    @Test fun cancelledAfterIntent_remainsUnknownEvenIfNoReplyAndCannotAdvanceTail() {
        val journal = Sink()
        val ledger = OperationLedger(journal)
        val k = key("cancel-window")
        assertTrue(ledger.begin(k, OperationKind.CONTROLLED_WRITE, 2))
        assertTrue(ledger.record(k, 0, OperationFact.DISPATCH_INTENT))
        assertTrue(ledger.requestCancel(k))
        assertFalse(ledger.record(k, 0, OperationFact.CANCELLED))
        assertFalse(ledger.record(k, 0, OperationFact.FAILED))
        assertTrue(ledger.record(k, 0, OperationFact.UNKNOWN))
        val before = journal.rows.size
        assertFalse(ledger.record(k, 0, OperationFact.ACKNOWLEDGED))
        assertFalse(ledger.record(k, 1, OperationFact.DISPATCH_INTENT))
        val recovery = OperationLedger.recover(journal)
        assertEquals(OperationResult.UNKNOWN, recovery.snapshot?.outcome)
        assertEquals(OperationResult.NOT_STARTED, recovery.snapshot?.items?.get(1)?.outcome)
        assertEquals("Neither recovery nor late callbacks append events", before, journal.rows.size)
    }
}
