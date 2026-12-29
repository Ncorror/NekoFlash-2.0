package ru.forum.adbfastboottool

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class AdbTransferIntegrityTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun syncShortAndLongHaveNoDoneReceiptAndLeaveOldFileIntact() {
        for (size in listOf(1024, 8192)) {
            val target = byteArrayOf(42)
            val remote = mutableMapOf("/f" to target)
            val frames = mutableListOf<String>()
            val body = ByteArrayOutputStream()
            assertThrows(IOException::class.java) {
                AdbTransferIntegrity.publishPush("/f", false, transfer = { stage ->
                    val sent = AdbTransferIntegrity.copyForSync(ByteArray(size).inputStream(), 4096L, 2048, {}, { data, n ->
                        frames += "DATA"; body.write(data, 0, n); remote[stage] = body.toByteArray(); true
                    }, {})
                    frames += "DONE"
                    sent
                }, publish = { stage, dest -> remote[dest] = remote.getValue(stage); true },
                    clean = { stage -> remote.remove(stage) })
            }
            assertEquals(setOf("/f"), remote.keys)
            assertFalse("DONE" in frames)
            assertArrayEquals(target, remote["/f"])
            assertTrue(body.size() <= 4096)
        }
    }

    @Test fun exactZeroAndUnknownSizeRemainStreamingSyncTransfers() {
        for ((size, expected) in listOf(0 to 0L, 4096 to 4096L, 8193 to null)) {
            val body = ByteArray(size) { (it * 17).toByte() }
            val remote = ByteArrayOutputStream()
            assertEquals(size.toLong(), AdbTransferIntegrity.copyForSync(body.inputStream(), expected, 101, {},
                { data, n -> remote.write(data, 0, n); true }, {}))
            assertArrayEquals(body, remote.toByteArray())
        }
        assertThrows(IOException::class.java) {
            AdbTransferIntegrity.copyForSync(byteArrayOf(1).inputStream(), 0, 1, {}, { _, _ -> fail("excess DATA"); true }, {})
        }
    }

    @Test fun peerFailureOrLostRenameReceiptNeverTriggersFallbackToDirectSend() {
        for (failTransfer in listOf(true, false)) {
            var sends = 0
            var renames = 0
            var cleaned: String? = null
            val result = AdbTransferIntegrity.publishPush("/save", false,
                transfer = { name -> sends++; assertNotEquals("/save", name); if (failTransfer) null else 4096L },
                publish = { _, _ -> renames++; false }, clean = { cleaned = it })
            assertNull(result)
            assertEquals(1, sends)
            assertEquals(if (failTransfer) 0 else 1, renames)
            assertNotNull(cleaned)
            assertNotEquals("/save", cleaned)
        }
    }

    @Test fun stagingIsAdjacentUniqueAndNeverUsesTheDestinationName() {
        listOf("/f", "/sdcard/a b/c'd.img", "relative/file", "file").forEach { path ->
            val stage = AdbTransferIntegrity.stagedSibling(path)
            assertEquals(File(path).parent, File(stage).parent)
            assertNotEquals(path, stage)
            assertNotEquals(stage, AdbTransferIntegrity.stagedSibling(path))
        }
        assertThrows(IllegalArgumentException::class.java) { AdbTransferIntegrity.stagedSibling("folder/") }
    }

    @Test fun cancelledInTheMiddleOfHashDoesNotReplaceOldFileOrDiscardCheckpoint() {
        val checkpoint = folder.newFile("resume.part")
        val data = ByteArray(3 * 256 * 1024) { (it * 13 + 19).toByte() }
        checkpoint.writeBytes(data)
        val target = folder.newFile("published").also { it.writeText("old") }
        val gate = AdbTransferGate()
        val chunk = CountDownLatch(1)
        val go = CountDownLatch(1)
        val thrown = AtomicReference<Throwable?>()
        var polls = 0
        val worker = thread {
            try {
                AdbTransferIntegrity.sha256(checkpoint) {
                    if (++polls == 2) { chunk.countDown(); check(go.await(5, TimeUnit.SECONDS)) }
                    gate.check {}
                }
                gate.commit({}) { FilePublication.replace(checkpoint, target) }
            } catch (e: Throwable) { thrown.set(e) }
        }
        try {
            assertTrue(chunk.await(5, TimeUnit.SECONDS)); gate.cancelled = true
        } finally { go.countDown(); worker.join(6000) }
        assertTrue(thrown.get() is CancellationException)
        assertEquals(2, polls)
        assertEquals("old", target.readText())
        assertArrayEquals(data, checkpoint.readBytes())
    }

    @Test fun cancellationWinsImmediatelyBeforeRenameButCannotUndoACommittedFile() {
        val checkpoint = folder.newFile("complete.part").also { it.writeText("new") }
        val target = folder.newFile("published").also { it.writeText("old") }
        val gate = AdbTransferGate()
        gate.cancelled = true
        assertThrows(CancellationException::class.java) {
            gate.commit({}) { FilePublication.replace(checkpoint, target) }
        }
        assertEquals("old", target.readText())
        assertTrue(checkpoint.exists())
        assertThrows(CancellationException::class.java) {
            gate.commit({ throw CancellationException() }) { fail("external cancellation ignored") }
        }
        gate.cancelled = false
        gate.commit({}) { FilePublication.replace(checkpoint, target) }
        gate.cancelled = true
        assertEquals("new", target.readText())
        assertFalse(checkpoint.exists())
    }
}
