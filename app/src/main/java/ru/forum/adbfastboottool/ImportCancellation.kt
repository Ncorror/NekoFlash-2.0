package ru.forum.adbfastboottool

import java.util.concurrent.CancellationException
import java.util.concurrent.Phaser
import java.util.concurrent.atomic.AtomicBoolean

/** Cancellation and publication share one ordering point. A published file wins a late cancel. */
internal class ImportCancellation(private val closeOffThread: (() -> Unit) -> Unit = { it() }) {
    private val lock = Any()
    @Volatile private var requested = false
    private var committed = false
    // One import-worker party; each accepted asynchronous provider close is registered
    // under the same lock as its cancellation. The worker drains only after detaching.
    private val closes = Phaser(1)
    private var abortInput: (() -> Unit)? = null
    fun check() { if (requested) throw CancellationException("File import cancelled") }
    fun attachInputAbort(action: () -> Unit) {
        val abortNow = synchronized(lock) {
            abortInput = action
            requested.also { if (it) closes.register() }
        }
        if (abortNow) dispatchClose(action)
        check()
    }
    fun detachInput() { synchronized(lock) { abortInput = null } }
    fun cancel(): Boolean {
        val abort = synchronized(lock) {
            if (committed || requested) return false
            requested = true
            abortInput.also { if (it != null) closes.register() }
        }
        if (abort != null) dispatchClose(abort)
        return true
    }
    private fun dispatchClose(action: () -> Unit) {
        val claimed = AtomicBoolean()
        val close = {
            if (claimed.compareAndSet(false, true)) {
                try { runCatching(action) } finally { closes.arriveAndDeregister() }
            }
            Unit
        }
        try { closeOffThread(close) } catch (rejected: RuntimeException) {
            // If dispatch was rejected there may be a provider read to unblock.
            // Never run its close inline on the cancel UI; never count a close twice.
            if (!claimed.get()) try { Thread(close, "image-input-close").start() } catch (failure: Throwable) {
                if (claimed.compareAndSet(false, true)) closes.arriveAndDeregister()
                failure.addSuppressed(rejected)
                throw failure
            }
        }
    }
    /** IO worker only, after the last open/read/write; never wait inside cancel() or on UI. */
    fun finishInput() {
        detachInput()
        closes.arriveAndAwaitAdvance()
    }
    fun <T> commit(publish: () -> T): T = synchronized(lock) {
        check()
        publish().also { committed = true; abortInput = null }
    }
}
