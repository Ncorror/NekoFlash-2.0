package ru.forum.adbfastboottool

import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class P1IndependentBridgeDrainTest {
    @Test fun serviceDoesNotCompleteOrReleaseAdmissionUntilCallbackReturns() {
        val registry = ServiceOperationRegistry()
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1)
        val cleanupStarted = CountDownLatch(1)
        val callbackExited = AtomicBoolean(false)
        val callbackExitedAtFinish = AtomicBoolean(false)
        val ready = CountDownLatch(1)
        val bridge = FastbootShellBridge { _, _, _ ->
            entered.countDown()
            while (true) {
                try { released.await(); break } catch (_: InterruptedException) {
                    // Simulate a USB read that only ends when the underlying transfer wakes.
                }
            }
            callbackExited.set(true)
            FastbootShellBridge.Result(0)
        }
        val finished = CountDownLatch(1)
        val task = ServiceOwnedOperation("qa", "getvar", "loopback", false, {}, { done, _ ->
            callbackExitedAtFinish.set(callbackExited.get())
            registry.remove(done.id)
            finished.countDown()
        }) {
            try { ready.countDown(); awaitCancellation() } finally { cleanupStarted.countDown(); bridge.closeAndAwait() }
        }
        try {
            assertTrue(registry.register(task)); assertTrue(task.acknowledgeForeground())
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            Socket("127.0.0.1", bridge.port).use { peer ->
                peer.soTimeout = 4000
                peer.getOutputStream().write((bridge.authToken + "\n.\ngetvar\nproduct\n").toByteArray())
                peer.shutdownOutput()
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                task.cancel("user stop")
                assertTrue(cleanupStarted.await(5, TimeUnit.SECONDS))
                assertEquals(-1, peer.getInputStream().read())  // close has actually reached the bridge
                assertFalse("service callback fired while transfer was blocked", finished.await(300, TimeUnit.MILLISECONDS))
                assertFalse(task.finished.isCompleted)
                assertSame(task, registry.find("qa"))
            }
        } finally {
            released.countDown()
            task.cancel("cleanup")
            runBlocking { withTimeout(5000) { task.finished.await() } }
            bridge.close()
        }
        assertTrue("completion must observe completed callback", callbackExitedAtFinish.get())
        assertTrue(registry.isEmpty())
    }
}
