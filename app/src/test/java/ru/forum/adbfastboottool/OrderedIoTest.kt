package ru.forum.adbfastboottool

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.FutureTask
import org.junit.Assert.*
import org.junit.Test

class OrderedIoTest {
    @Test fun slowFsyncAndLifecycleFlushNeverBlockAdmissionOrOvertakeWrite() {
        val writer = OrderedIo("slow-fixture")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        val pending = writer.submit {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            events.add("PREPARING")
        }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val flush = writer.submit { events.add("ACTIVITY_BACKGROUND_FLUSH") }
            val run = writer.submit { pending.get(); events.add("RUNNING") }
            assertFalse(flush.isDone)
            assertFalse(run.isDone)
            assertTrue(events.isEmpty())
        } finally { release.countDown() }
        writer.barrier()
        assertEquals(listOf("PREPARING", "ACTIVITY_BACKGROUND_FLUSH", "RUNNING"), events)
    }

    @Test fun stoppingAProducerWaitingOnSlowDiagnosticWritesIsNotAnUncaughtException() {
        val writer = OrderedIo("interrupted-producer-fixture")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pending = writer.submit {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            "durable"
        }
        val producerEntered = CountDownLatch(1)
        val producer = FutureTask {
            producerEntered.countDown()
            writer.yieldToWrites()
            Thread.currentThread().isInterrupted
        }
        val thread = Thread(producer, "reader-teardown-fixture")
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            thread.start()
            assertTrue(producerEntered.await(2, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (thread.state != Thread.State.WAITING && System.nanoTime() < deadline) Thread.yield()
            assertEquals(Thread.State.WAITING, thread.state)
            thread.interrupt()
            assertTrue("transport shutdown interrupt must be preserved", producer.get(2, TimeUnit.SECONDS))
            assertFalse("producer cancellation must not cancel queued writes", pending.isDone)
        } finally {
            release.countDown()
            thread.join(2000)
        }
        writer.barrier()
        assertEquals("durable", pending.get(2, TimeUnit.SECONDS))
    }
}
