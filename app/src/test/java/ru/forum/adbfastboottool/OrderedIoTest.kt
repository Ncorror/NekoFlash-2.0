package ru.forum.adbfastboottool

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
}
