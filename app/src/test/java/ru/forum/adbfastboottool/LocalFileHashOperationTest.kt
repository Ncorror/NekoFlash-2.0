package ru.forum.adbfastboottool

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import ru.forum.adbfastboottool.engine.operation.OperationEventJournal
import ru.forum.adbfastboottool.engine.operation.OperationFact
import ru.forum.adbfastboottool.engine.operation.OperationJournalException
import ru.forum.adbfastboottool.engine.operation.OperationJournalFailure
import ru.forum.adbfastboottool.engine.operation.OperationJournalRead
import ru.forum.adbfastboottool.engine.operation.OperationJournalStatus
import ru.forum.adbfastboottool.engine.operation.OperationLedger
import ru.forum.adbfastboottool.engine.operation.OperationProgressSample
import ru.forum.adbfastboottool.engine.operation.OperationResult

class LocalFileHashOperationTest {
    private class Journal(var failAt: Int? = null) : OperationEventJournal {
        private val records = mutableListOf<ByteArray>()
        val count get() = synchronized(this) { records.size }
        @Synchronized override fun append(payload: ByteArray) {
            if (records.size == failAt) throw OperationJournalException(OperationJournalFailure.IO)
            records += payload.copyOf()
        }
        @Synchronized override fun read(): OperationJournalRead =
            OperationJournalRead(records, OperationJournalStatus.CLEAN)
    }

    private fun openAbc(bytes: Long? = 3L) = OpenLocalHashFile(ByteArrayInputStream("abc".toByteArray()), bytes)

    @Test fun exactEofComputesWithoutClaimingVerification() {
        val journal = Journal()
        val ledger = OperationLedger(journal)
        val result = LocalFileHashOperation(ledger).run("op", "session", null, { openAbc() }, {})
        assertEquals(3L, result.bytes)
        assertEquals(ABC, result.sha256)
        assertEquals(LocalFileHashResult.Comparison.COMPUTED, result.comparison)
        val restored = requireNotNull(OperationLedger.recover(journal).snapshot)
        assertEquals(OperationResult.READ_COMPLETE, restored.outcome)
        assertEquals(ABC, restored.hashReceipt?.sha256)
        assertEquals(3L, restored.hashReceipt?.bytes)
        assertNull(restored.hashReceipt?.expectedSha256)
        assertEquals(3, journal.count)
    }

    @Test fun expectedDigestMatchAndMismatchRemainDifferentDurableResults() {
        val journal = Journal()
        val ledger = OperationLedger(journal)
        val op = LocalFileHashOperation(ledger)
        assertEquals(LocalFileHashResult.Comparison.MATCH,
            op.run("match", "session", " ${ABC.uppercase()} ", { openAbc() }, {}).comparison)
        assertEquals(OperationResult.VERIFIED, OperationLedger.recover(journal).snapshot?.outcome)
        val mismatch = op.run("mismatch", "session", "1".repeat(64), { openAbc() }, {})
        assertEquals(LocalFileHashResult.Comparison.MISMATCH, mismatch.comparison)
        assertEquals(ABC, mismatch.sha256)
        val latest = requireNotNull(OperationLedger.recover(journal).snapshot)
        assertEquals(OperationResult.FAILED, latest.outcome)
        assertEquals("1".repeat(64), latest.hashReceipt?.expectedSha256)
        assertEquals(ABC, latest.hashReceipt?.sha256)
    }

    @Test fun unknownLengthShortAndZeroBulkReadsAdvanceWithoutSeeking() {
        val journal = Journal()
        val ledger = OperationLedger(journal)
        var tick = 0L
        var position = 0
        var closeCount = 0
        val stream = object : InputStream() {
            private var zero = false
            override fun read(): Int = if (position == 3) -1 else "abc"[position++].code
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (!zero) {
                    zero = true
                    return 0
                }
                val next = read()
                if (next == -1) return -1
                b[off] = next.toByte()
                return 1
            }
            override fun skip(n: Long): Long = error("stream must not seek or skip")
            override fun available(): Int = error("available is not length")
            override fun close() { closeCount++ }
        }
        val samples = mutableListOf<OperationProgressSample>()
        val result = LocalFileHashOperation(ledger) { tick += 300_000_000L; tick }
            .run("pipe", "session", null, { OpenLocalHashFile(stream, null) }, {}) { samples += it }
        assertEquals(ABC, result.sha256)
        assertEquals(1, closeCount)
        assertEquals(listOf(1L, 2L, 3L, 3L), samples.map { it.bytes })
        assertEquals(listOf(null, null, null, 3L), samples.map { it.totalBytes })
        assertEquals(3, journal.count)
    }

    @Test fun shortAndOverlongDeclarationsFailWithNoDigestReceiptAndReleaseAdmission() {
        val journal = Journal()
        val ledger = OperationLedger(journal)
        val op = LocalFileHashOperation(ledger)
        for (declared in listOf(2L, 4L)) {
            val failure = assertThrows(LocalFileHashFailure::class.java) {
                op.run("size-$declared", "session", ABC, { openAbc(declared) }, {})
            }
            assertEquals(LocalFileHashProblem.LENGTH_MISMATCH, failure.problem)
            assertEquals(declared, failure.declaredBytes)
            assertEquals(3L, failure.bytes)
            val snapshot = requireNotNull(ledger.snapshot())
            assertEquals(OperationResult.FAILED, snapshot.outcome)
            assertNull(snapshot.hashReceipt)
        }
        assertEquals(ABC, op.run("retry", "session", null, { openAbc() }, {}).sha256)
    }

    @Test fun openAndCloseErrorsNeverPublishSuccess() {
        val journal = Journal()
        val ledger = OperationLedger(journal)
        val op = LocalFileHashOperation(ledger)
        assertEquals(LocalFileHashProblem.SOURCE_UNAVAILABLE,
            assertThrows(LocalFileHashFailure::class.java) {
                op.run("open-fails", "session", null, { throw IOException("offline document provider") }, {})
            }.problem)
        assertEquals(OperationResult.FAILED, ledger.snapshot()?.outcome)
        var closes = 0
        val input = object : ByteArrayInputStream("abc".toByteArray()) {
            override fun close() { closes++; throw IOException("lost descriptor") }
        }
        assertEquals(LocalFileHashProblem.SOURCE_READ_FAILED,
            assertThrows(LocalFileHashFailure::class.java) {
                op.run("close-fails", "session", ABC, { OpenLocalHashFile(input, 3L) }, {})
            }.problem)
        assertEquals(1, closes)
        assertEquals(OperationResult.FAILED, ledger.snapshot()?.outcome)
        assertNull(ledger.snapshot()?.hashReceipt)
    }

    @Test fun cancellationBeforeOpenAndLateCancellationBeforeReceiptCreateNoDigest() {
        val journal = Journal()
        val ledger = OperationLedger(journal)
        val op = LocalFileHashOperation(ledger)
        var checks = 0
        assertThrows(CancellationException::class.java) {
            op.run("before-open", "session", null, { error("must not open") }, {
                if (++checks >= 2) throw CancellationException("before opening")
            })
        }
        val early = requireNotNull(ledger.snapshot())
        assertEquals(OperationResult.CANCELLED, early.outcome)
        assertFalse(OperationFact.ITEM_STARTED in early.items.single().facts)
        assertThrows(CancellationException::class.java) {
            op.run("late", "session", ABC, { openAbc() }, {}) { progress ->
                if (progress.bytes == 3L) {
                    val current = requireNotNull(ledger.snapshot())
                    assertTrue(ledger.requestCancel(current.key))
                }
            }
        }
        val latest = requireNotNull(OperationLedger.recover(journal).snapshot)
        assertEquals(OperationResult.CANCELLED, latest.outcome)
        assertNull(latest.hashReceipt)
    }

    @Test fun journalFailureDoesNotOpenSourceOrExposeAHashWithoutDurability() {
        for (failureAt in listOf(0, 2)) {
            val journal = Journal(failureAt)
            val ledger = OperationLedger(journal)
            var opens = 0
            val error = assertThrows(LocalFileHashFailure::class.java) {
                LocalFileHashOperation(ledger).run("storage-$failureAt", "session", ABC,
                    { opens++; openAbc() }, {})
            }
            assertEquals(LocalFileHashProblem.JOURNAL, error.problem)
            assertEquals(if (failureAt == 0) 0 else 1, opens)
            assertNull(OperationLedger.recover(journal).snapshot?.hashReceipt)
        }
    }

    @Test fun concurrentExplicitStartCannotOpenASecondStream() {
        val journal = Journal()
        val ledger = OperationLedger(journal)
        val op = LocalFileHashOperation(ledger)
        val pool = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1)
        val opens = AtomicInteger()
        try {
            val first = pool.submit<LocalFileHashResult> {
                op.run("first", "session", ABC, {
                    opens.incrementAndGet()
                    entered.countDown()
                    check(released.await(5, TimeUnit.SECONDS))
                    openAbc()
                }, {})
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val failure = assertThrows(LocalFileHashFailure::class.java) {
                op.run("second", "session", ABC, { opens.incrementAndGet(); openAbc() }, {})
            }
            assertEquals(LocalFileHashProblem.BUSY, failure.problem)
            assertEquals(1, opens.get())
            released.countDown()
            assertEquals(LocalFileHashResult.Comparison.MATCH, first.get(5, TimeUnit.SECONDS).comparison)
            assertEquals(3, journal.count)
        } finally {
            released.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun duplicateCloseWaitsForTheCancellationOwnerToDrain() {
        val pool = Executors.newFixedThreadPool(2)
        val enteredFirst = CountDownLatch(1)
        val enteredSecond = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closes = AtomicInteger()
        val file = OpenLocalHashFile(object : ByteArrayInputStream(byteArrayOf()) {
            override fun close() {
                closes.incrementAndGet()
                enteredFirst.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }, 0L)
        try {
            val first = pool.submit { file.close() }
            assertTrue(enteredFirst.await(5, TimeUnit.SECONDS))
            val second = pool.submit { enteredSecond.countDown(); file.close() }
            assertTrue(enteredSecond.await(5, TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java) { second.get(150, TimeUnit.MILLISECONDS) }
            release.countDown()
            first.get(5, TimeUnit.SECONDS)
            second.get(5, TimeUnit.SECONDS)
            assertEquals(1, closes.get())
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun emptyFileIsAValidExactMatchAndInvalidExpectedNeverOpens() {
        val journal = Journal()
        val op = LocalFileHashOperation(OperationLedger(journal))
        assertThrows(IllegalArgumentException::class.java) {
            op.run("bad", "session", "XYZ", { error("must not open") }, {})
        }
        assertEquals(0, journal.count)
        val empty = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        val result = op.run("empty", "session", empty,
            { OpenLocalHashFile(ByteArrayInputStream(byteArrayOf()), 0L) }, {})
        assertEquals(0L, result.bytes)
        assertEquals(empty, result.sha256)
        assertEquals(LocalFileHashResult.Comparison.MATCH, result.comparison)
    }

    @Test fun uncooperativeProviderDoesNotReleaseAdmissionOrEmitStaleProgress() {
        val journal = Journal()
        val ledger = OperationLedger(journal)
        val op = LocalFileHashOperation(ledger)
        val pool = Executors.newSingleThreadExecutor()
        val readEntered = CountDownLatch(1)
        val readReleased = CountDownLatch(1)
        val cancelled = AtomicBoolean()
        val emitted = AtomicInteger()
        val stream = object : InputStream() {
            override fun read(): Int = error("Expected bulk read")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                readEntered.countDown()
                check(readReleased.await(5, TimeUnit.SECONDS))
                b[off] = 97
                return 1
            }
            override fun close() = Unit // Provider ignores cancellation during the blocked read.
        }
        try {
            val running = pool.submit<LocalFileHashResult> {
                op.run("blocked", "session", null, { OpenLocalHashFile(stream, null) }, {
                    if (cancelled.get()) throw CancellationException("stale worker")
                }) { emitted.incrementAndGet() }
            }
            assertTrue(readEntered.await(5, TimeUnit.SECONDS))
            cancelled.set(true)
            assertFalse(running.isDone)
            assertFalse(op.recordCancelRequest("older"))
            assertTrue(op.recordCancelRequest("blocked"))
            assertEquals(OperationResult.CANCEL_REQUESTED, ledger.snapshot()?.outcome)
            assertThrows(LocalFileHashFailure::class.java) {
                op.run("collision", "session", null, { error("must not open") }, {})
            }.also { assertEquals(LocalFileHashProblem.BUSY, it.problem) }
            readReleased.countDown()
            val error = assertThrows(ExecutionException::class.java) { running.get(5, TimeUnit.SECONDS) }
            assertTrue(error.cause is CancellationException)
            assertEquals(0, emitted.get())
            val latest = requireNotNull(OperationLedger.recover(journal).snapshot)
            assertEquals(OperationResult.CANCELLED, latest.outcome)
            assertNull(latest.hashReceipt)
        } finally {
            readReleased.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun streamsMoreThanFourGibibytesThroughOneBoundedBuffer() {
        val expectedBytes = 4_294_967_299L
        var left = expectedBytes
        var largestRead = 0
        val stream = object : InputStream() {
            override fun read(): Int = error("Bulk read is supported")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                largestRead = maxOf(largestRead, len)
                val count = minOf(left, len.toLong()).toInt()
                if (count == 0) return -1
                b.fill(0, off, off + count)
                left -= count
                return count
            }
        }
        // Independent Linux baseline: truncate -s 4294967299 sparse; openssl dgst -sha256 sparse.
        val expectedHash = "930fa067940ff8d9f427e3a116b7598503c70ce7380d66ff65f8de33d558f7f3"
        val journal = Journal()
        val op = LocalFileHashOperation(OperationLedger(journal))
        var previous = 0L
        var last: OperationProgressSample? = null
        val result = op.run("large", "session", expectedHash, { OpenLocalHashFile(stream, expectedBytes) }, {}) {
            assertTrue(it.bytes >= previous)
            previous = it.bytes
            last = it
        }
        assertEquals(expectedBytes, result.bytes)
        assertEquals(expectedHash, result.sha256)
        assertEquals(LocalFileHashResult.Comparison.MATCH, result.comparison)
        assertEquals(expectedBytes, last?.bytes)
        assertEquals(expectedBytes, last?.totalBytes)
        assertEquals(LocalFileHashOperation.BUFFER_BYTES, largestRead)
        assertEquals(3, journal.count)
    }

    private companion object {
        const val ABC = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    }
}
