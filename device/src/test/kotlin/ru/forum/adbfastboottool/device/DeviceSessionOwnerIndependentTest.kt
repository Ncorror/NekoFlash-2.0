package ru.forum.adbfastboottool.device

import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.Assert.*
import org.junit.Test

/** Tests ownership with real Java threads and deterministic barriers, no device or Android. */
class DeviceSessionOwnerIndependentTest {
    // Value equality is deliberately identical: binding identity must use references, not equals().
    private data class Handle(val advertisedSerial: String)

    @Test fun concurrentFastbootAndAdbBindCanHaveOnlyOneOwner() {
        val owner = DeviceSessionOwner<Handle, Handle>()
        val workers = Executors.newFixedThreadPool(2)
        try {
            repeat(40) {
                val generation = owner.advance()
                val start = CyclicBarrier(3)
                val f = Handle("same-phone")
                val a = Handle("same-phone")
                val fastboot = workers.submit<Boolean> {
                    start.await(5, SECONDS)
                    owner.bindFastboot(generation, f)
                }
                val adb = workers.submit<Boolean> {
                    start.await(5, SECONDS)
                    owner.bindAdb(generation, a)
                }
                start.await(5, SECONDS)
                val wins = listOf(fastboot.get(5, SECONDS), adb.get(5, SECONDS))
                assertEquals("Only one transport may take the current generation", 1, wins.count { it })
                assertEquals(1, listOf(owner.captureFastboot(), owner.captureAdb()).count { it != null })
                val held = owner.heldResources()
                assertEquals(1, listOf(held.fastboot, held.adb).count { it != null })
                if (wins[0]) assertSame(f, owner.fastboot) else assertSame(a, owner.adb)
                assertTrue(owner.clearDrained(held))
                assertFalse("Released epoch cannot accept a delayed second bind", owner.bindFastboot(generation, f))
            }
        } finally {
            workers.shutdownNow()
            assertTrue(workers.awaitTermination(5, SECONDS))
        }
    }

    @Test fun staleReleaseAndDelayedDrainCannotRetireReplacementIncludingSameHandleRebound() {
        val owner = DeviceSessionOwner<Handle, Handle>()
        for (replacementIsSameReference in listOf(false, true)) {
            val original = Handle("same-serial")
            val first = owner.advance()
            assertTrue(owner.bindFastboot(first, original))
            val lease = requireNotNull(owner.captureFastboot())
            val held = owner.heldResources()
            val newGeneration = owner.advance()
            assertFalse(owner.isCurrent(lease))
            assertNull(owner.captureFastboot())
            assertSame("Old transport must remain held for drain", original, owner.fastboot)
            assertFalse(owner.bindAdb(newGeneration, Handle("other")))
            assertFalse(owner.bindFastboot(newGeneration, Handle("other")))
            assertTrue(owner.clearDrained(held))
            val replacement = if (replacementIsSameReference) original else Handle(original.advertisedSerial)
            assertTrue(owner.bindFastboot(newGeneration, replacement))
            val replacementLease = requireNotNull(owner.captureFastboot())
            assertNotSame(lease, replacementLease)
            assertFalse(owner.releaseFastboot(first, original))
            assertFalse(owner.clearDrained(held))
            assertFalse(owner.isCurrent(lease))
            assertTrue(owner.isCurrent(replacementLease))
            assertSame(replacement, owner.fastboot)
            assertTrue(owner.releaseFastboot(newGeneration, replacement))
            assertNull(owner.captureFastboot())
        }
    }

    @Test fun priorOwnerLeaseAndWrongHandleDoNotAuthorizeCallbackEvenWhenIdentitiesAppearEqual() {
        val oldOwner = DeviceSessionOwner<Handle, Handle>()
        val newOwner = DeviceSessionOwner<Handle, Handle>()
        val handle = Handle("same-serial")
        assertTrue(oldOwner.bindAdb(oldOwner.advance(), handle))
        assertTrue(newOwner.bindAdb(newOwner.advance(), handle))
        val old = requireNotNull(oldOwner.captureAdb())
        val newer = requireNotNull(newOwner.captureAdb())
        assertEquals(old.generation, newer.generation)
        assertSame(old.handle, newer.handle)
        assertFalse(newOwner.isCurrent(old))
        assertFalse(newOwner.releaseAdb(newer.generation, handle.copy()))
        assertTrue(newOwner.isCurrent(newer))
        assertTrue(newOwner.releaseAdb(newer.generation, handle))
    }

    @Test fun protocolCallbackCanCheckLeaseWhileAdmissionMonitorIsHeld() {
        val owner = DeviceSessionOwner<Handle, Handle>()
        assertTrue(owner.bindFastboot(owner.advance(), Handle("test")))
        val lease = requireNotNull(owner.captureFastboot())
        val monitorHeld = CountDownLatch(1)
        val checked = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val holder = workers.submit<Boolean> {
                synchronized(owner.admissionLock) {
                    monitorHeld.countDown()
                    checked.await(5, SECONDS)
                }
            }
            val callback = workers.submit<Boolean> {
                check(monitorHeld.await(5, SECONDS))
                try { owner.isCurrent(lease) && owner.captureFastboot() === lease } finally { checked.countDown() }
            }
            assertTrue(callback.get(6, SECONDS))
            assertTrue("Acquiring the admission monitor for callback validation would deadlock against a wire lock", holder.get(6, SECONDS))
        } finally {
            checked.countDown()
            workers.shutdownNow()
            assertTrue(workers.awaitTermination(5, SECONDS))
        }
    }
}
