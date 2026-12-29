package ru.forum.adbfastboottool

import java.util.concurrent.CancellationException
import java.util.concurrent.Phaser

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
        try {
            closeOffThread { try { runCatching(action) } finally { closes.arriveAndDeregister() } }
        } catch (e: RuntimeException) {
            closes.arriveAndDeregister()
            throw e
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
