package ru.forum.adbfastboottool

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class ImageCleanupBarrierTest {
    @Test fun endOfProgressPipeDoesNotReleaseStagingWhileTheWriterIsAlive() {
        val waitingForExit = CountDownLatch(1)
        val exit = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val process = object : Process() {
            override fun getOutputStream() = ByteArrayOutputStream()
            override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
            override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
            override fun exitValue() = if (isAlive) throw IllegalThreadStateException() else 143
            override fun isAlive() = exit.count != 0L
            override fun waitFor(): Int { waitingForExit.countDown(); exit.await(); return 143 }
            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
                waitingForExit.countDown()
                return exit.await(timeout, unit)
            }
            override fun destroy() { /* orderly shutdown not yet finished */ }
        }
        val reader = thread { }.apply { join() } // The progress FD already returned EOF.
        val worker = thread {
            finishImageProcess(process, reader)
            finished.countDown()
        }
        try {
            assertTrue(waitingForExit.await(5, TimeUnit.SECONDS))
            assertEquals(1L, finished.count)
        } finally { exit.countDown(); worker.join(5000) }
        assertEquals(0L, finished.count)
    }

    @Test fun cancelReturnsWithoutWaitingButAnAcceptedProviderClosePrecedesTerminalState() {
        val closing = CountDownLatch(1)
        val allowClose = CountDownLatch(1)
        val workerStarted = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val pending = ImportCancellation { action -> thread { action() } }
        pending.attachInputAbort { closing.countDown(); allowClose.await() }
        assertTrue(pending.cancel())
        assertTrue(closing.await(5, TimeUnit.SECONDS))
        // Releasing the active registration must not forget a previously dispatched close.
        pending.detachInput()
        val closedBeforeFinish = java.util.concurrent.atomic.AtomicBoolean()
        val worker = thread {
            workerStarted.countDown()
            pending.finishInput()
            closedBeforeFinish.set(allowClose.count == 0L)
            finished.countDown()
        }
        try {
            assertTrue(workerStarted.await(5, TimeUnit.SECONDS))
            assertFalse(finished.await(100, TimeUnit.MILLISECONDS))
        } finally { allowClose.countDown(); worker.join(5000) }
        assertEquals(0L, finished.count)
        assertTrue(closedBeforeFinish.get())
    }
    @Test fun rejectedCloseDispatcherCannotStrandOrDoubleRunTheClose() {
        for (startThenThrow in listOf(false, true)) {
            val caller = Thread.currentThread()
            val n = java.util.concurrent.atomic.AtomicInteger()
            val actual = java.util.concurrent.atomic.AtomicReference<Thread>()
            val pending = ImportCancellation { action ->
                if (startThenThrow) thread { action() }
                throw java.util.concurrent.RejectedExecutionException("closed fixture dispatcher")
            }
            pending.attachInputAbort { actual.set(Thread.currentThread()); n.incrementAndGet() }
            assertTrue(pending.cancel())
            pending.finishInput()
            assertEquals(1, n.get())
            assertNotSame(caller, actual.get())
        }
    }

}
