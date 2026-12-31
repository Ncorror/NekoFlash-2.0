package ru.forum.adbfastboottool

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test

class AdbPacketDispatcherTest {
    private fun captureReaderUncaught(dispatcher: AdbPacketDispatcher): Pair<Thread, AtomicReference<Throwable?>> {
        val reader = AdbPacketDispatcher::class.java.getDeclaredField("thread").apply {
            isAccessible = true
        }.get(dispatcher) as Thread
        val uncaught = AtomicReference<Throwable?>()
        // Observe this thread only. Never change the application's process-wide crash handler.
        reader.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> uncaught.set(error) }
        return reader to uncaught
    }

    @Test fun stoppingInterruptiblePacketSourceIsNotAnUncaughtException() {
        val entered = CountDownLatch(1)
        val releaseSource = CountDownLatch(1)
        val failure = AtomicReference<AdbPacketDispatcher.FailureCode?>()
        val dispatcher = AdbPacketDispatcher(
            source = {
                entered.countDown()
                releaseSource.await()
                AdbPacketDispatcher.ReadResult.Closed
            },
            onFailure = { code, _ -> failure.set(code) }
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            assertTrue(dispatcher.start())
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val (reader, uncaught) = captureReaderUncaught(dispatcher)
            val consumerEntered = CountDownLatch(1)
            val result = executor.submit<AdbPacketDispatcher.Packet?> {
                dispatcher.take(30_000) { consumerEntered.countDown(); false }
            }
            assertTrue(consumerEntered.await(3, TimeUnit.SECONDS))
            dispatcher.stop()
            assertFalse(reader.isAlive)
            assertNull(result.get(1, TimeUnit.SECONDS))
            assertFalse(dispatcher.snapshot().running)
            assertNull("Normal reader shutdown must not escape to the app's crash handler", uncaught.get())
            assertNull(failure.get())
            assertEquals(0L, dispatcher.snapshot().readFailures)
        } finally {
            releaseSource.countDown()
            dispatcher.stop()
            executor.shutdownNow()
        }
    }

    @Test fun unexpectedPacketSourceInterruptFailsAndReleasesConsumer() {
        val entered = CountDownLatch(1)
        val releaseSource = CountDownLatch(1)
        val failure = AtomicReference<AdbPacketDispatcher.FailureCode?>()
        val dispatcher = AdbPacketDispatcher(
            source = {
                entered.countDown()
                releaseSource.await()
                AdbPacketDispatcher.ReadResult.Closed
            },
            onFailure = { code, _ -> failure.set(code) }
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            assertTrue(dispatcher.start())
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val (reader, uncaught) = captureReaderUncaught(dispatcher)
            val consumerEntered = CountDownLatch(1)
            val result = executor.submit<AdbPacketDispatcher.Packet?> {
                dispatcher.take(30_000) { consumerEntered.countDown(); false }
            }
            assertTrue(consumerEntered.await(3, TimeUnit.SECONDS))
            reader.interrupt() // not a call to dispatcher.stop()
            reader.join(1_000)
            assertFalse(reader.isAlive)
            assertFalse(dispatcher.snapshot().running)
            assertNull(result.get(1, TimeUnit.SECONDS))
            assertNull(uncaught.get())
            assertEquals(AdbPacketDispatcher.FailureCode.DISPATCHER_STOPPED, failure.get())
            assertEquals(1L, dispatcher.snapshot().readFailures)
        } finally {
            releaseSource.countDown()
            dispatcher.stop()
            executor.shutdownNow()
        }
    }

    @Test fun unexpectedSourceErrorStillReachesReaderCrashHandlerAndReleasesConsumer() {
        val entered = CountDownLatch(1)
        val releaseSource = CountDownLatch(1)
        val error = IllegalStateException("test packet source internal error")
        val dispatcher = AdbPacketDispatcher(
            source = {
                entered.countDown()
                releaseSource.await()
                throw error
            },
            onFailure = { _, _ -> fail("Unexpected programming errors must not be reclassified") }
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            assertTrue(dispatcher.start())
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val (reader, uncaught) = captureReaderUncaught(dispatcher)
            val consumerEntered = CountDownLatch(1)
            val result = executor.submit<AdbPacketDispatcher.Packet?> {
                dispatcher.take(30_000) { consumerEntered.countDown(); false }
            }
            assertTrue(consumerEntered.await(3, TimeUnit.SECONDS))
            releaseSource.countDown()
            reader.join(1_000)
            assertFalse(reader.isAlive)
            assertFalse(dispatcher.snapshot().running)
            assertNull(result.get(1, TimeUnit.SECONDS))
            assertSame(error, uncaught.get())
        } finally {
            releaseSource.countDown()
            dispatcher.stop()
            executor.shutdownNow()
        }
    }

    @Test fun readerFailureReleasesConsumerWithoutWaitingForCommandTimeout() {
        val releaseSource = CountDownLatch(1)
        val consumerStarted = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val dispatcher = AdbPacketDispatcher(
            source = {
                releaseSource.await()
                AdbPacketDispatcher.ReadResult.Failed(AdbPacketDispatcher.FailureCode.USB_IN_FAILED, "IN failed")
            },
            onFailure = { _, _ -> failed.countDown() }
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            dispatcher.start()
            val result = executor.submit<AdbPacketDispatcher.Packet?> {
                consumerStarted.countDown()
                dispatcher.take(30_000)
            }
            assertTrue(consumerStarted.await(1, TimeUnit.SECONDS))
            releaseSource.countDown()
            assertTrue(failed.await(1, TimeUnit.SECONDS))
            assertNull(result.get(1, TimeUnit.SECONDS))
            assertEquals(AdbPacketDispatcher.FailureCode.USB_IN_FAILED, dispatcher.snapshot().lastFailureCode)
        } finally {
            releaseSource.countDown()
            dispatcher.stop()
            executor.shutdownNow()
        }
    }

    @Test fun quietLiveReaderHonorsConsumerTimeout() {
        val dispatcher = AdbPacketDispatcher({ AdbPacketDispatcher.ReadResult.Timeout }, { _, _ -> fail() })
        try {
            dispatcher.start()
            val started = System.nanoTime()
            assertNull(dispatcher.take(150))
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) >= 140)
            assertTrue(dispatcher.snapshot().running)
        } finally {
            dispatcher.stop()
        }
    }

    @Test fun orderlyReaderCloseStillDeliversAlreadyQueuedPacket() {
        val packet = AdbPacketDispatcher.Packet(1, 2, 3, 0, 0, byteArrayOf(7))
        var reads = 0
        val dispatcher = AdbPacketDispatcher(
            { if (reads++ == 0) AdbPacketDispatcher.ReadResult.PacketReady(packet) else AdbPacketDispatcher.ReadResult.Closed },
            { _, _ -> fail() }
        )
        try {
            dispatcher.start()
            assertSame(packet, dispatcher.take(1_000))
            assertNull(dispatcher.take(1_000))
        } finally {
            dispatcher.stop()
        }
    }
}
