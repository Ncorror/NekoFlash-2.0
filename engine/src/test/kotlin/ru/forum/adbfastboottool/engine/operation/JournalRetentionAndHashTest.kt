package ru.forum.adbfastboottool.engine.operation

import org.junit.Assert.*
import org.junit.Test

class JournalRetentionAndHashTest {
    private val digest = "aB".repeat(32)
    private fun key(n: Int = 0) = AttemptKey("op-$n", "attempt-$n", "local", 0)
    private class Log : OperationEventJournal {
        val records = mutableListOf<ByteArray>()
        var fail = false
        var unavailable = false
        override fun append(payload: ByteArray) {
            if (fail) throw OperationJournalException(OperationJournalFailure.IO)
            records += payload.copyOf()
        }
        override fun read() = OperationJournalRead(records, if (unavailable) OperationJournalStatus.UNAVAILABLE else OperationJournalStatus.CLEAN)
    }

    @Test fun v1AcceptedWithoutInventedClockAndV2WallClockCanStepBack() {
        val log = Log()
        listOf("1|B|op|attempt|session|0|0|INVENTORY|1", "1|F|op|attempt|session|0|1|0|ITEM_STARTED",
            "1|F|op|attempt|session|0|2|0|READ_COMPLETE").forEach { log.records += it.toByteArray() }
        var time = 381L
        val l = OperationLedger(log) { time-- }
        assertTrue(l.beginRead(key(), OperationKind.FILE_HASH))
        assertTrue(l.record(key(), 0, OperationFact.ITEM_STARTED))
        assertTrue(l.completeHash(key(), 4L shl 30, digest))
        val r = OperationLedger.recover(log)
        assertNull(r.history.single().startedAtEpochMillis)
        val snap = requireNotNull(r.snapshot)
        assertEquals(381L, snap.startedAtEpochMillis)
        assertEquals(379L, snap.lastEventAtEpochMillis)
        assertEquals(OperationResult.READ_COMPLETE, snap.outcome)
        assertEquals(4L shl 30, snap.hashReceipt!!.bytes)
    }

    @Test fun expectedDigestDeterminesTerminalResultNeverOnlyTheRead() {
        for ((expected, outcome) in listOf(null to OperationResult.READ_COMPLETE, digest.lowercase() to OperationResult.VERIFIED,
            "00".repeat(32) to OperationResult.FAILED)) {
            val log = Log()
            val l = OperationLedger(log)
            assertTrue(l.beginRead(key(), OperationKind.FILE_HASH))
            assertFalse(l.completeHash(key(), 12, digest, expected))
            assertTrue(l.record(key(), 0, OperationFact.ITEM_STARTED))
            assertFalse(l.record(key(), 0, OperationFact.READ_COMPLETE))
            assertFalse(l.record(key(), 0, OperationFact.VERIFIED))
            assertFalse(l.completeHash(key(8), 12, digest, expected))
            assertTrue(l.completeHash(key(), 12, digest, expected))
            assertFalse(l.completeHash(key(), 12, digest, expected))
            val restored = OperationLedger.recover(log).snapshot!!
            assertEquals(3, log.records.size)
            assertEquals(outcome, restored.outcome)
            assertEquals(digest.lowercase(), restored.hashReceipt!!.sha256)
            assertEquals(expected, restored.hashReceipt.expectedSha256)
        }
    }

    @Test fun cancelOrUncertainForceBeforeReceiptCannotPublishOrResumeHash() {
        val log = Log()
        val l = OperationLedger(log)
        l.beginRead(key(), OperationKind.FILE_HASH)
        l.record(key(), 0, OperationFact.ITEM_STARTED)
        assertTrue(l.requestCancel(key()))
        assertFalse(l.completeHash(key(), 0, digest, digest))
        assertTrue(l.record(key(), 0, OperationFact.CANCELLED))
        assertNull(OperationLedger.recover(log).snapshot!!.hashReceipt)
        l.beginRead(key(1), OperationKind.FILE_HASH)
        l.record(key(1), 0, OperationFact.ITEM_STARTED)
        log.fail = true
        assertThrows(OperationJournalException::class.java) { l.completeHash(key(1), 3, digest) }
        assertEquals(OperationResult.UNKNOWN, OperationLedger.recover(log).snapshot!!.outcome)
        assertFalse(l.beginRead(key(1), OperationKind.FILE_HASH))
        log.unavailable = true
        assertThrows(OperationJournalException::class.java) { l.beginRead(key(2)) }
        assertNull(OperationLedger.recover(log).snapshot)
        // When the same adapter later confirms clean bytes, an explicitly new ID, not replay.
        log.unavailable = false
        log.fail = false
        assertTrue(l.beginRead(key(3)))
        assertNull(l.snapshot()!!.hashReceipt)
    }

    @Test fun retentionKeepsRawUnfinishedUncertainAndWritesBeyondDisplayWindow() {
        val log = Log()
        val l = OperationLedger(log)
        l.beginRead(key(0)) // Reserved before process death; never completed.
        var writer = OperationLedger(log)
        writer.beginRead(key(1), OperationKind.FILE_HASH)
        writer.record(key(1), 0, OperationFact.ITEM_STARTED) // Interrupted, observed UNKNOWN.
        writer = OperationLedger(log)
        writer.begin(key(2), OperationKind.CONTROLLED_WRITE)
        writer.record(key(2), 0, OperationFact.FAILED) // Even unambiguous simulated writes retained.
        writer.beginRead(key(3))
        writer.record(key(3), 0, OperationFact.UNKNOWN)
        val protectedCount = log.records.size
        repeat(23) { i ->
            writer.beginRead(key(i + 4), OperationKind.FILE_HASH)
            writer.record(key(i + 4), 0, OperationFact.ITEM_STARTED)
            writer.completeHash(key(i + 4), 10, digest)
        }
        val trimmed = OperationLedger.retainedRecords(log.read(), 2)
        assertEquals(protectedCount + 6, trimmed.size)
        val mirror = Log().also { it.records.addAll(trimmed) }
        val r = OperationLedger.recover(mirror)
        assertEquals(OperationJournalStatus.CLEAN, r.status)
        assertEquals(listOf(0, 1, 2, 3, 25).map { key(it) }, r.history.map { it.key })
        assertEquals(key(26), r.snapshot!!.key)
        assertEquals(digest.lowercase(), r.snapshot.hashReceipt!!.sha256)
        assertEquals(protectedCount + 3, OperationLedger.retainedRecords(log.read(), 0).size)
        assertEquals(OperationResult.NOT_STARTED, OperationLedger.findLatest(log, key().operationId, OperationKind.INVENTORY)?.outcome)
    }

    @Test fun claimedCompletionCannotContradictPreviouslyPublishedByteProgress() {
        val log = Log()
        val l = OperationLedger(log)
        val large = 5L shl 30
        l.beginRead(key(), OperationKind.FILE_HASH)
        l.record(key(), 0, OperationFact.ITEM_STARTED)
        assertTrue(l.sample(key(), 0, large - 100, large, 300))
        assertFalse(l.completeHash(key(), large - 101, digest))
        assertFalse(l.completeHash(key(), large + 1, digest))
        assertEquals(2, log.records.size)
        assertTrue(l.completeHash(key(), large, digest))
    }

    @Test fun longRunningWriterRetainsWriteFencesButNotAllHistoricReadIdsForever() {
        val sink = object : OperationEventJournal {
            override fun append(payload: ByteArray) = Unit
            override fun read() = OperationJournalRead(emptyList(), OperationJournalStatus.CLEAN)
        }
        val l = OperationLedger(sink)
        l.begin(key(-1), OperationKind.CONTROLLED_WRITE)
        l.record(key(-1), 0, OperationFact.FAILED)
        l.beginRead(key(-2))
        l.record(key(-2), 0, OperationFact.UNKNOWN)
        for (i in 0..8193) {
            assertTrue(l.beginRead(key(i)))
            assertTrue(l.record(key(i), 0, OperationFact.FAILED))
        }
        assertFalse(l.begin(key(-1).copy(attemptId = "new"), OperationKind.CONTROLLED_WRITE))
        assertFalse(l.beginRead(key(-2)))
        assertFalse(l.beginRead(key(8192)))
        // Read IDs are freshness guards within retained history, not eternal tombstones.
        // Applications mint fresh UUIDs for every explicit read and never execute from a receipt.
        assertTrue(l.beginRead(key(0)))
    }

    @Test fun unresolvedCountsAndSummariesIncludeAttemptsOutsideRecentHistoryAndValidPrefixOnly() {
        val log = Log()
        var l = OperationLedger(log)
        val beginOnlyKey = key(0)
        l.beginRead(beginOnlyKey) // Durable reservation but not confirmed terminal.
        // More unresolved attempts than the summary bound. Old unresolved rows must still count.
        repeat(17) { n ->
            l = OperationLedger(log)
            l.beginRead(key(n + 1), OperationKind.FILE_HASH)
            l.record(key(n + 1), 0, OperationFact.ITEM_STARTED)
        }
        // Terminal UNKNOWN is just as important as interrupted work.
        l = OperationLedger(log)
        l.beginRead(key(18))
        l.record(key(18), 0, OperationFact.UNKNOWN)
        val pendingCount = 19
        repeat(20) { n ->
            l.beginRead(key(n + 19), OperationKind.FILE_HASH)
            l.record(key(n + 19), 0, OperationFact.ITEM_STARTED)
            l.completeHash(key(n + 19), 123, digest)
        }
        val clean = OperationLedger.recover(log)
        assertEquals(pendingCount, clean.unresolvedCount)
        assertEquals((3..18).map { key(it) }, clean.unresolved.map { it.key })
        assertTrue(clean.unresolved.all { it.outcome == OperationResult.UNKNOWN })
        assertTrue(clean.history.none { it.outcome == OperationResult.UNKNOWN })
        val trimmed = Log().also { it.records.addAll(OperationLedger.retainedRecords(log.read(), 2)) }
        val compacted = OperationLedger.recover(trimmed)
        assertEquals(pendingCount, compacted.unresolvedCount)
        assertEquals(clean.unresolved, compacted.unresolved)
        trimmed.records += "broken".toByteArray()
        val damaged = OperationLedger.recover(trimmed)
        assertEquals(OperationJournalStatus.UNSUPPORTED, damaged.status)
        assertNull(damaged.snapshot)
        assertEquals(pendingCount, damaged.unresolvedCount)
        assertEquals(clean.unresolved, damaged.unresolved)
    }

    @Test fun anySemanticDamageOrFutureSchemaBlocksRetentionOfEntireInput() {
        for (bad in listOf("3|B|op|a|q|1|0|FUTURE|1|1", "2|F|op|a|q|1|1|0|VERIFIED|1",
                            "2|H|op|a|q|1|2|2|xxxx|-|1", "2|B|op|a|q|1|0|INVENTORY|1|-1")) {
            val log = Log()
            val l = OperationLedger(log)
            l.beginRead(key()); l.record(key(), 0, OperationFact.FAILED)
            log.records += bad.toByteArray()
            assertThrows(OperationJournalException::class.java) { OperationLedger.retainedRecords(log.read(), 0) }
            assertNull(OperationLedger.findLatest(log, key().operationId, OperationKind.INVENTORY))
        }
    }

    @Test fun maxIdsAndLongByteCountFitAndInvalidDigestDoesNotAlterJournal() {
        val id = "k".repeat(128)
        val k = AttemptKey(id,id,id, Long.MAX_VALUE)
        val log = Log(); val l = OperationLedger(log)
        l.beginRead(k, OperationKind.FILE_HASH); l.record(k, 0, OperationFact.ITEM_STARTED)
        assertThrows(IllegalArgumentException::class.java) { l.completeHash(k, -1, digest) }
        assertThrows(IllegalArgumentException::class.java) { l.completeHash(k, 0, "|".repeat(64)) }
        assertEquals(2, log.records.size)
        assertTrue(l.completeHash(k, Long.MAX_VALUE, digest, digest))
        assertEquals(Long.MAX_VALUE, OperationLedger.recover(log).snapshot!!.hashReceipt!!.bytes)
    }
}
