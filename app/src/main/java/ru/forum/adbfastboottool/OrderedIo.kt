package ru.forum.adbfastboottool

import java.util.concurrent.Callable
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Single FIFO writer. Submission never executes disk work in the caller. The
 * worker retires when idle; an explicit barrier is available to background exporters. */
internal class OrderedIo(name: String) {
    private val worker = ThreadPoolExecutor(0, 1, 30L, TimeUnit.SECONDS, LinkedBlockingQueue()) {
        task -> Thread(task, name).apply { isDaemon = true }
    }
    fun <T> submit(action: () -> T) = worker.submit(Callable { action() })
    fun busy() = worker.queue.size >= 256
    fun barrier() { submit {}.get() }
}
