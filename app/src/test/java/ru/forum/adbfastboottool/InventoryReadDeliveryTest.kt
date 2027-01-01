package ru.forum.adbfastboottool

import java.util.ArrayDeque
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class InventoryReadDeliveryTest {
    private class HeldMain : CoroutineDispatcher() {
        private val waiting = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { waiting.add(block) }
        fun drain() {
            check(waiting.isNotEmpty())
            while (waiting.isNotEmpty()) waiting.removeFirst().run()
        }
    }

    @Test fun queuedReadOrEmptyOrErrorFromADoesNotOverwriteB() = runBlocking {
        for (old in listOf("partial A", null, "error A")) {
            val main = HeldMain()
            var generation = 1
            var shown: String? = "prior"
            val a = InventoryReadDelivery(Job()) { generation == 1 }
            val pending = launch(start = CoroutineStart.UNDISPATCHED) {
                a.publishOn(main) { shown = old }
            }
            generation = 2
            val b = InventoryReadDelivery(Job()) { generation == 2 }
            b.publishOn(Dispatchers.Unconfined) { shown = "new B" }
            main.drain()
            pending.join()
            assertTrue(pending.isCancelled)
            assertFalse(a.readable())
            assertTrue(b.readable())
            assertEquals("new B", shown)
        }
    }

    @Test fun cancellationAfterUsbReadBeforeMainCommitPublishesNothing() = runBlocking {
        val main = HeldMain()
        val owningService = Job()
        val a = InventoryReadDelivery(owningService) { true }
        var deliveries = 0
        val pending = launch(start = CoroutineStart.UNDISPATCHED) {
            a.publishOn(main) { deliveries++ }
        }
        owningService.cancel()
        main.drain()
        pending.join()
        assertTrue(pending.isCancelled)
        assertFalse(a.readable())
        assertEquals(0, deliveries)
    }

    @Test fun caughtOperationFailureDoesNotErasePartialReceiptUntilSessionChanges() = runBlocking {
        // Mirrors the service body: its withContext child throws an application-level
        // abort after receiving a partial list; the service records that outcome and returns.
        var same = true
        var shown: InventoryReadDelivery? = null
        val failure = IllegalStateException("partial inventory")
        val service = launch {
            val receipt = InventoryReadDelivery(requireNotNull(coroutineContext[Job])) { same }
            try {
                withContext(Dispatchers.Default) {
                    receipt.publishOn(Dispatchers.Unconfined) { shown = receipt }
                    throw failure
                }
            } catch (e: IllegalStateException) {
                // Coroutine debug stacktrace recovery may wrap the original in a copy.
                // Verify both semantic identity and provenance without requiring
                // the same outer Throwable object in all runtime modes.
                assertEquals(failure.message, e.message)
                assertTrue(generateSequence<Throwable>(e) { it.cause }.take(8).any { it === failure })
            }
        }
        service.join()
        assertFalse(service.isCancelled)
        assertTrue(requireNotNull(shown).readable())
        same = false
        assertFalse(requireNotNull(shown).readable())
    }
}
