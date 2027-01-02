package ru.forum.adbfastboottool

import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.forum.adbfastboottool.engine.operation.*

/** Cross-component integration: real OS locks, controlled pre-rename barrier and two adapters.
 * A cold observer must not see pending truth from a replacement that isn't authoritative yet. */
class JournalReplacementAdmissionIndependentTest {
    @Rule @JvmField val folder = TemporaryFolder()

    @Test fun liveReplacementDoesNotExposeHalfHistoryOrAdmitConcurrentCaller() {
        val path = File(folder.root, "history")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val limits = FileOperationEventJournal.Limits(records = 6)
        val writer = RetainedOperationEventJournal(path, limits, keepCompleted = 1) { temporary ->
            temporary.force(true)
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        val observer = RetainedOperationEventJournal(path, limits, keepCompleted = 1)
        val worker = LocalFileHashOperation(OperationLedger(writer))
        fun run(id: String) = worker.run(id, "local", null,
            { OpenLocalHashFile(ByteArrayInputStream(byteArrayOf(42)), 1L) }, {})
        run("one")
        val expected = run("two")
        val previous = path.readBytes()
        val pool = Executors.newSingleThreadExecutor()
        try {
            val result = pool.submit<LocalFileHashResult> { run("three") }
            assertTrue("Real replacement did not reach its pre-rename barrier", entered.await(10, TimeUnit.SECONDS))
            assertArrayEquals(previous, path.readBytes())
            val before = OperationLedger.recover(observer)
            assertEquals(OperationJournalStatus.UNAVAILABLE, before.status)
            assertNull(before.snapshot)
            val attempts = OperationLedger(observer)
            assertThrows(OperationJournalException::class.java) {
                attempts.beginRead(AttemptKey("not-admitted", "observer", "local", 0), OperationKind.FILE_HASH)
            }
            release.countDown()
            assertEquals(expected, result.get(10, TimeUnit.SECONDS))
            val after = OperationLedger.recover(observer)
            assertEquals(OperationJournalStatus.CLEAN, after.status)
            assertEquals(listOf("two"), after.history.map { it.key.operationId })
            val latest = requireNotNull(after.snapshot)
            assertEquals("three", latest.key.operationId)
            assertEquals(expected.sha256, latest.hashReceipt?.sha256)
            assertEquals(6, observer.read().records.size)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }
}
