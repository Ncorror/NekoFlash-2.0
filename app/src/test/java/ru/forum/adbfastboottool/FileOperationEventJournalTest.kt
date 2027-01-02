package ru.forum.adbfastboottool

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.forum.adbfastboottool.engine.operation.OperationJournalException
import ru.forum.adbfastboottool.engine.operation.OperationJournalFailure
import ru.forum.adbfastboottool.engine.operation.OperationJournalStatus

class FileOperationEventJournalTest {
    @Rule @JvmField val folder = TemporaryFolder()

    private fun path(name: String = "journal.bin") = File(folder.root, name)
    private fun payload(text: String) = text.toByteArray(Charsets.UTF_8)
    private fun FileOperationEventJournal.texts() = read().records.map { it.toString(Charsets.UTF_8) }

    @Test fun missingIsCleanAndPayloadsAreDefensivelyCopied() {
        val file = path("new-by-append/journal.bin")
        val journal = FileOperationEventJournal(file)
        assertEquals(OperationJournalStatus.CLEAN, journal.read().status)
        assertFalse(file.exists())
        val original = payload("first event")
        journal.append(original)
        original.fill(0)
        FileOperationEventJournal(file).append(payload("second"))
        val snapshot = journal.read()
        snapshot.records.first().fill(42)
        assertEquals(OperationJournalStatus.CLEAN, snapshot.status)
        assertArrayEquals(payload("first event"), snapshot.records.first())
        assertEquals(listOf("first event", "second"), journal.texts())
    }

    @Test fun incompleteFrameLeavesPrefixAndRejectsFutureAppendWithoutModification() {
        val file = path()
        val journal = FileOperationEventJournal(file)
        journal.append(payload("ready"))
        journal.append(payload("started"))
        RandomAccessFile(file, "rw").use { it.setLength(it.length() - 2) }
        val truncated = file.readBytes()
        assertEquals(OperationJournalStatus.CORRUPT, journal.read().status)
        assertEquals(OperationJournalFailure.TRUNCATED, journal.read().failure)
        assertEquals(listOf("ready"), journal.texts())
        assertEquals(OperationJournalFailure.TRUNCATED,
            assertThrows(OperationJournalException::class.java) { journal.append(payload("later")) }.reason)
        assertArrayEquals(truncated, file.readBytes())
    }

    @Test fun invalidLengthAndChecksumDoNotAttemptToResynchronize() {
        val file = path()
        val journal = FileOperationEventJournal(file)
        journal.append(payload("valid prefix"))
        val nextFrame = file.length()
        journal.append(payload("corrupted"))
        journal.append(payload("valid suffix"))
        val intact = file.readBytes()
        RandomAccessFile(file, "rw").use {
            it.seek(nextFrame + 8)
            it.writeByte(0)
        }
        assertEquals(OperationJournalFailure.CHECKSUM, journal.read().failure)
        assertEquals(listOf("valid prefix"), journal.texts())
        file.writeBytes(intact)
        RandomAccessFile(file, "rw").use {
            it.seek(nextFrame)
            it.writeInt(Int.MAX_VALUE)
        }
        assertEquals(OperationJournalFailure.INVALID_FORMAT, journal.read().failure)
        assertEquals(listOf("valid prefix"), journal.texts())
    }

    @Test fun incompleteHeaderAndNewerSchemaAreExplicitAndNeverOverwritten() {
        val file = path()
        val journal = FileOperationEventJournal(file)
        journal.append(payload("prior"))
        val intact = file.readBytes()
        file.writeBytes(intact.copyOf(6))
        assertEquals(OperationJournalFailure.TRUNCATED, journal.read().failure)
        assertTrue(journal.texts().isEmpty())
        file.writeBytes(intact)
        RandomAccessFile(file, "rw").use { it.seek(4); it.writeInt(2) }
        val future = file.readBytes()
        val outcome = journal.read()
        assertEquals(OperationJournalStatus.UNSUPPORTED, outcome.status)
        assertEquals(OperationJournalFailure.UNSUPPORTED_VERSION, outcome.failure)
        assertTrue(outcome.records.isEmpty())
        assertEquals(OperationJournalFailure.UNSUPPORTED_VERSION,
            assertThrows(OperationJournalException::class.java) { journal.append(payload("later")) }.reason)
        assertArrayEquals(future, file.readBytes())
    }

    @Test fun payloadByteAndRecordCapsAreCheckedBeforeWriting() {
        val file = path()
        val journal = FileOperationEventJournal(file,
            FileOperationEventJournal.Limits(bytes = 41, records = 2, payloadBytes = 10),
            { it.force(true) })
        assertEquals(OperationJournalFailure.INVALID_PAYLOAD,
            assertThrows(OperationJournalException::class.java) { journal.append(ByteArray(11)) }.reason)
        assertFalse(file.exists())
        journal.append(payload("1234567890"))
        val first = file.readBytes()
        assertEquals(OperationJournalFailure.CAPACITY,
            assertThrows(OperationJournalException::class.java) { journal.append(payload("12345678")) }.reason)
        assertArrayEquals(first, file.readBytes())
        journal.append(payload("1234567"))
        val complete = file.readBytes()
        assertEquals(41, complete.size)
        assertEquals(OperationJournalFailure.CAPACITY,
            assertThrows(OperationJournalException::class.java) { journal.append(payload("x")) }.reason)
        assertArrayEquals(complete, file.readBytes())
        assertEquals(listOf("1234567890", "1234567"), journal.texts())
        val recordCapped = FileOperationEventJournal(path("records.bin"),
            FileOperationEventJournal.Limits(bytes = 1024, records = 1),
            { it.force(true) })
        recordCapped.append(payload("a"))
        assertEquals(OperationJournalFailure.CAPACITY,
            assertThrows(OperationJournalException::class.java) { recordCapped.append(payload("b")) }.reason)
        assertEquals(listOf("a"), recordCapped.texts())
    }

    @Test fun forceFailureLatchesUncertaintyAndPreventsFurtherAppends() {
        val file = path()
        FileOperationEventJournal(file).append(payload("prior"))
        val journal = FileOperationEventJournal(file, FileOperationEventJournal.Limits()) {
            throw IOException("Injected fsync error")
        }
        assertEquals(OperationJournalFailure.IO,
            assertThrows(OperationJournalException::class.java) { journal.append(payload("observed")) }.reason)
        assertEquals(OperationJournalStatus.UNAVAILABLE, journal.read().status)
        assertEquals(listOf("prior"), journal.texts())
        val before = file.readBytes()
        assertEquals(OperationJournalFailure.IO,
            assertThrows(OperationJournalException::class.java) { journal.append(payload("later")) }.reason)
        assertArrayEquals(before, file.readBytes())
        // A fresh owner may inspect structurally valid evidence, but it never replays it.
        assertEquals(listOf("prior", "observed"), FileOperationEventJournal(file).texts())
    }

    @Test fun filesystemDenialIsNotAValidEmptyJournal() {
        val parentFile = path().apply { writeText("not a directory") }
        val journal = FileOperationEventJournal(File(parentFile, "state.bin"))
        assertEquals(OperationJournalStatus.UNAVAILABLE, journal.read().status)
        assertEquals(OperationJournalFailure.IO,
            assertThrows(OperationJournalException::class.java) { journal.append(payload("ready")) }.reason)
        assertEquals("not a directory", parentFile.readText())
    }

    @Test fun overlappingIndependentOwnerCannotReadOrAppendUnderAnotherLock() {
        val file = path()
        FileOperationEventJournal(file).append(payload("existing"))
        val journal = FileOperationEventJournal(file)
        val before = file.readBytes()
        FileChannel.open(file.toPath(), StandardOpenOption.WRITE).use { channel ->
            channel.lock().use {
                assertEquals(OperationJournalStatus.UNAVAILABLE, journal.read().status)
                assertEquals(OperationJournalFailure.IO,
                    assertThrows(OperationJournalException::class.java) { journal.append(payload("foreign")) }.reason)
            }
        }
        assertArrayEquals(before, file.readBytes())
        assertEquals(listOf("existing"), journal.texts())
    }

    @Test fun parallelThreadsWithOneOwnerPublishCompleteOrderedFrames() {
        val journal = FileOperationEventJournal(path())
        val ready = CountDownLatch(4)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val tasks = List(4) { thread ->
                pool.submit {
                    ready.countDown()
                    check(start.await(5, TimeUnit.SECONDS))
                    repeat(16) { i -> journal.append(payload("$thread:$i")) }
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            tasks.forEach { it.get(20, TimeUnit.SECONDS) }
            val snapshot = journal.read()
            assertEquals(OperationJournalStatus.CLEAN, snapshot.status)
            val actual = snapshot.records.map { it.toString(Charsets.UTF_8) }
            assertEquals(64, actual.size)
            repeat(4) { thread ->
                assertEquals(List(16) { "$thread:$it" }, actual.filter { it.startsWith("$thread:") })
            }
        } finally {
            start.countDown()
            pool.shutdownNow()
        }
    }
}
