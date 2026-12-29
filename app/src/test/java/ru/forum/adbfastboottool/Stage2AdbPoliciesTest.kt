package ru.forum.adbfastboottool

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

class Stage2AdbPoliciesTest {
    @Test fun packedStatV2PreservesFullSizeAndTimestampAt4GiBBoundaries() {
        for (size in listOf(0L, 0xffff_ffffL, 0x1_0000_0000L, 0x1_0100_0000L)) {
            val mtime = 0x1_0000_002aL
            val body = ByteBuffer.allocate(68).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0).putLong(300).putLong(12345).putInt(0x8124)
                .putInt(1).putInt(2000).putInt(2000).putLong(size)
                .putLong(599).putLong(mtime).putLong(999).array()
            val stat = requireNotNull(AdbSyncStatV2.decode(body))
            assertEquals(size, stat.size)
            assertEquals(mtime, stat.mtime)
            assertEquals(0x8124, stat.mode)
            if (size >= 0x1_0000_0000L) {
                val range = requireNotNull(AdbCheckpointedPullPolicy.nextRange(size, size - 17))
                assertEquals(size - 17, range.offset)
                assertEquals(17, range.length)
            }
        }
        assertNull(AdbSyncStatV2.decode(ByteArray(67)))
        assertNull(AdbSyncStatV2.decode(ByteArray(68).apply { this[0] = 2 }))
        assertNull(AdbSyncStatV2.decode(ByteArray(68).apply { this[43] = 0x80.toByte() }))
    }

    @Test fun legacyPackageManagerRequiresOnePositiveStepReceiptAndNoFailure() {
        val marker = "AFT_PM_INSTALL_RC_unique"
        for (ok in listOf("Success", "Success: created install session [42]", "Success: streamed 42 bytes"))
            assertTrue(AdbPmReceipt.accepts("$ok\r\n$marker:0\r\n", "", marker))
        for (bad in listOf("Success", "Failure [INVALID_APK]\n$marker:0", "Success\n$marker:1",
            "$marker:0", "Success\n$marker:0\n$marker:0", "Success\nOTHER:0",
            "Failure [ABORTED]\nSuccess\n$marker:0", "Success\n$marker:0\ntrailing"))
            assertFalse(bad, AdbPmReceipt.accepts(bad, "", marker))
        assertFalse(AdbPmReceipt.accepts("Success\n$marker:0", "Error: cannot commit", marker))
    }

    @Test fun wakingConsumerDoesNotStopReaderOrStealNextPacket() {
        val provide = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val delivered = AtomicBoolean()
        val cancelled = AtomicBoolean()
        val dispatcher = AdbPacketDispatcher(source = {
            if (provide.await(50, TimeUnit.MILLISECONDS) && delivered.compareAndSet(false, true)) {
                AdbPacketDispatcher.ReadResult.PacketReady(AdbPacketDispatcher.Packet(1, 2, 3, 0, 0, byteArrayOf(55)))
            } else AdbPacketDispatcher.ReadResult.Timeout
        }, onFailure = { _, reason -> fail(reason) })
        val worker = Executors.newSingleThreadExecutor()
        try {
            dispatcher.start()
            val wait = worker.submit<AdbPacketDispatcher.Packet?> {
                dispatcher.take(30_000) { entered.countDown(); cancelled.get() }
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            cancelled.set(true)
            dispatcher.wakeConsumer()
            assertNull(wait.get(1, TimeUnit.SECONDS))
            assertTrue(dispatcher.snapshot().running)
            assertNull(dispatcher.take(25)) // real idle timeout still occurs
            provide.countDown()
            assertArrayEquals(byteArrayOf(55), dispatcher.take(1_000)?.payload)
        } finally {
            provide.countDown()
            dispatcher.stop()
            worker.shutdownNow()
        }
    }
}
