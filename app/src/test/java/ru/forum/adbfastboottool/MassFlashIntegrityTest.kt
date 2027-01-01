package ru.forum.adbfastboottool

import org.junit.Assert.*
import org.junit.Test
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import java.util.zip.CRC32

class MassFlashIntegrityTest {
    private class Bytes(val content: ByteArray) : FirmwareSource.Opened {
        override val sizeBytes = content.size.toLong()
        var closed = false
        override fun readFullyAt(offset: Long, target: ByteArray) {
            check(!closed)
            content.copyInto(target, 0, offset.toInt(), offset.toInt() + target.size)
        }
        override fun close() { closed = true }
    }
    private fun sparse(crcMismatch: Boolean): ByteArray {
        val raw = byteArrayOf(3, 5, 6, 9)
        val crc = CRC32().also { it.update(raw) }.value.toInt()
        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0xed26ff3a.toInt()).putShort(1).putShort(0).putShort(28).putShort(12)
            .putInt(4).putInt(1).putInt(1).putInt(if (crcMismatch) crc xor 8 else crc)
            .putShort(0xcac1.toShort()).putShort(0).putInt(1).putInt(16).put(raw).array()
    }

    @Test fun laterBadSparseCrcSendsNothingAndClosesAllEarlierSnapshots() {
        val rows = listOf("boot", "vendor")
        val sources = mutableListOf<Bytes>()
        val wire = mutableListOf<String>()
        assertThrows(IllegalArgumentException::class.java) {
            PreparedFlashBatch<String, Bytes>().use { batch ->
                batch.execute(rows, { it }, prepare = { _, key ->
                    val bytes = Bytes(sparse(key == "vendor")).also(sources::add)
                    try { FastbootFlashImage.prepare(bytes, null); bytes }
                    catch (e: Exception) { bytes.close(); throw e }
                }, preflight = { _, _, _ -> }, write = { _, key, _ -> wire += "flash:$key" })
            }
        }
        assertTrue(wire.isEmpty())
        assertEquals(2, sources.size)
        assertTrue(sources.all { it.closed })
    }

    @Test fun sourceSharedByTwoSlotsIsPreparedOnceAndValidatedBeforeEitherWrite() {
        val calls = mutableListOf<String>()
        val source = Bytes(sparse(false))
        PreparedFlashBatch<String, Bytes>().use { batch ->
            batch.execute(listOf("boot_a", "boot_b"), { "image" }, { _, _ ->
                calls += "prepare"; source
            }, { _, target, _ -> calls += "verify:$target" }, { _, target, image ->
                assertSame(source, image); assertFalse(image.closed); calls += "write:$target"
            })
        }
        assertEquals(listOf("prepare", "verify:boot_a", "verify:boot_b", "write:boot_a", "write:boot_b"), calls)
        assertTrue(source.closed)
    }

    @Test fun insufficientWorkspaceAfterSecondSnapshotSendsNothing() {
        val wire = mutableListOf<String>()
        assertThrows(IOException::class.java) {
            PreparedFlashBatch<String, Closeable>().use { batch ->
                batch.execute(listOf("one", "two"), { it }, { _, _ -> Closeable {} },
                    { i, _, _ -> if (i == 1) throw IOException("no sparse packet space") },
                    { _, key, _ -> wire += key })
            }
        }
        assertTrue(wire.isEmpty())
    }

    @Test fun cancelBetweenPacketsReportsReceiptsAndDoesNotAttemptLaterRows() {
        val rows = (1..3).map { OperationStep(it, 3, "row $it") }.toMutableList()
        val calls = mutableListOf<String>()
        assertThrows(CancellationException::class.java) {
            PreparedFlashBatch<Int, Closeable>().use { batch ->
                batch.execute(rows.indices.toList(), { it }, { _, _ -> Closeable {} }, { _, _, _ -> },
                    { i, _, _ ->
                        val total = if (i == 1) 3L else 1L
                        rows[i] = rows[i].copy(status = OperationStepStatus.RUNNING, totalParts = total)
                        calls += "ack:${i+1}/1"
                        rows[i] = rows[i].copy(confirmedParts = 1)
                        if (i == 1) throw CancellationException()
                        rows[i] = rows[i].copy(status = OperationStepStatus.OK)
                    })
            }
        }
        val finished = rows.map { it.finalizeQueueStep({ "not started" }) { done, total -> "unconfirmed; $done/$total" } }
        assertEquals(listOf("ack:1/1", "ack:2/1"), calls)
        assertEquals(listOf(OperationStepStatus.OK, OperationStepStatus.INTERRUPTED, OperationStepStatus.SKIPPED), finished.map { it.status })
        assertEquals("unconfirmed; 1/3", finished[1].subtitle)
        assertEquals(1, finished[1].confirmedParts)
        val lostFinal = OperationStep(1, 1, "flash", status = OperationStepStatus.RUNNING, totalParts = 1)
        assertEquals(OperationStepStatus.INTERRUPTED, lostFinal.finalizeQueueStep({ "skip" }) { _, _ -> "unknown" }.status)
    }
}
