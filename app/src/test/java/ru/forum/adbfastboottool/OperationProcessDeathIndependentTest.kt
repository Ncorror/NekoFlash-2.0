package ru.forum.adbfastboottool

import ru.forum.adbfastboottool.engine.operation.AttemptKey
import ru.forum.adbfastboottool.engine.operation.OperationFact
import ru.forum.adbfastboottool.engine.operation.OperationJournalException
import ru.forum.adbfastboottool.engine.operation.OperationJournalFailure
import ru.forum.adbfastboottool.engine.operation.OperationJournalStatus
import ru.forum.adbfastboottool.engine.operation.OperationKind
import ru.forum.adbfastboottool.engine.operation.OperationLedger
import ru.forum.adbfastboottool.engine.operation.OperationResult
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A *real*, forcibly terminated host JVM, not an Activity recreation or an Android device. */
class OperationProcessDeathIndependentTest {
    @get:Rule val folder = TemporaryFolder()

    private fun withBarrierChild(file: File, mode: String, whileHeld: () -> Unit = {}) {
        val ready = File(folder.root, "confirmed")
        val log = File(folder.root, "child.log")
        // Gradle may isolate test classes in a worker classloader; java.class.path alone is wrong.
        val classpath = listOf(OperationCrashChild::class.java, OperationLedger::class.java,
            FileOperationEventJournal::class.java, Unit::class.java)
            .map { File(it.protectionDomain.codeSource.location.toURI()).absolutePath }
            .distinct().joinToString(File.pathSeparator)
        val child = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").absolutePath,
            "-Xmx48m", "-cp", classpath, OperationCrashChild::class.java.name,
            file.absolutePath, ready.absolutePath, mode)
            .redirectErrorStream(true).redirectOutput(log).start()
        try {
            // Marker only after durable appends OR acquisition of the exclusive lock.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
            while (!ready.isFile && child.isAlive && System.nanoTime() < deadline) {
                child.waitFor(10, TimeUnit.MILLISECONDS)
            }
            assertTrue("Child failed before the barrier: ${log.readText()}", ready.isFile && child.isAlive)
            whileHeld()
            assertTrue("Child left the barrier unexpectedly", child.isAlive)
        } finally {
            child.destroyForcibly()
            assertTrue("Child JVM did not die", child.waitFor(10, TimeUnit.SECONDS))
            child.outputStream.close()
        }
        assertNotEquals("Not a simulated orderly shutdown", 0, child.exitValue())
    }

    @Test fun liveForeignOwnerNeverStallsRecoveryOrRecordAppend() {
        val file = File(folder.root, "ledger")
        val journal = FileOperationEventJournal(file)
        journal.append(byteArrayOf(1))
        val before = file.readBytes()
        val worker = Executors.newSingleThreadExecutor()
        try {
            withBarrierChild(file, "lock") {
                // Bound the *test*, not production locking; child still owns lock on both calls.
                val results = worker.submit<Pair<OperationJournalStatus, OperationJournalFailure>> {
                    val status = journal.read().status
                    val denied = assertThrows(OperationJournalException::class.java) { journal.append(byteArrayOf(2)) }
                    status to denied.reason
                }.get(5, TimeUnit.SECONDS)
                assertEquals(OperationJournalStatus.UNAVAILABLE to OperationJournalFailure.IO, results)
            }
        } finally {
            worker.shutdownNow()
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
        }
        assertArrayEquals(before, file.readBytes())
        assertEquals(OperationJournalStatus.CLEAN, journal.read().status)
    }

    @Test fun killedAfterCommand_keepsExactConfirmedPrefix_withoutReplay() {
        val file = File(folder.root, "ledger")
        withBarrierChild(file, "receipt")
        val bytes = file.readBytes()
        val journal = FileOperationEventJournal(file)
        assertEquals(OperationJournalStatus.CLEAN, journal.read().status)
        assertTrue("A single item was verified and another command sent", bytes.isNotEmpty())
        repeat(2) {
            val recovery = OperationLedger.recover(journal)
            val recovered = requireNotNull(recovery.snapshot)
            assertEquals(OperationResult.UNKNOWN, recovered.outcome)
            assertEquals(listOf(OperationResult.VERIFIED, OperationResult.UNKNOWN, OperationResult.NOT_STARTED),
                recovered.items.map { it.outcome })
            assertTrue(OperationFact.ACKNOWLEDGED in recovered.items[0].facts)
            assertTrue(OperationFact.COMMAND_SENT in recovered.items[1].facts)
            assertFalse(OperationFact.ACKNOWLEDGED in recovered.items[1].facts)
            assertFalse(OperationFact.DISPATCH_INTENT in recovered.items[2].facts)
            // Recovery is a read of durable evidence, never admission of a replacement attempt.
            assertArrayEquals(bytes, file.readBytes())
            // Explicit API misuse must also fail closed: same logical write, even on a new session.
            val replacement = recovered.key.copy(attemptId = "new-attempt", sessionId = "reconnected", generation = 13L)
            assertFalse(OperationLedger(journal).begin(replacement, OperationKind.CONTROLLED_WRITE, 3))
            assertArrayEquals(bytes, file.readBytes())
        }
    }
}

/** No transport exists in this process. Events represent a controlled synthetic model only. */
object OperationCrashChild {
    @JvmStatic fun main(args: Array<String>) {
        fun waitAtBarrier() {
            Files.createFile(File(args[1]).toPath())
            check(System.`in`.read() != -1) { "Parent exited before killing child" }
        }
        val file = File(args[0])
        if (args[2] == "lock") {
            FileChannel.open(file.toPath(), StandardOpenOption.WRITE).use { channel ->
                channel.lock().use { waitAtBarrier() }
            }
            return
        }
        check(args[2] == "receipt")
        val ledger = OperationLedger(FileOperationEventJournal(file))
        val key = AttemptKey("a31e5786-a132-4100-a82c-776f94d595fe", "f1faad14-d5f8-4800-9e90-02bda561cc43",
            "cf5cb435-4cf5-44bc-92ac-78f3856bac4f", 12L)
        check(ledger.begin(key, OperationKind.CONTROLLED_WRITE, 3))
        check(ledger.record(key, 0, OperationFact.DISPATCH_INTENT))
        check(ledger.record(key, 0, OperationFact.COMMAND_SENT))
        check(ledger.record(key, 0, OperationFact.ACKNOWLEDGED))
        check(ledger.record(key, 0, OperationFact.VERIFIED))
        check(ledger.record(key, 1, OperationFact.DISPATCH_INTENT))
        check(ledger.record(key, 1, OperationFact.COMMAND_SENT))
        waitAtBarrier()
    }
}
