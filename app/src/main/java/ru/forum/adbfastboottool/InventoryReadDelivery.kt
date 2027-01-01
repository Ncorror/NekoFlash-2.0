package ru.forum.adbfastboottool

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** A read belongs to an existing service operation and transport generation. No job or queue is created here. */
internal class InventoryReadDelivery(
    private val serviceJob: Job,
    private val sameSession: () -> Boolean,
) {
    // A completed read, including a partial reply, may remain visible after the service returns.
    // A cancelled read never becomes evidence, even if an observer is delivered late.
    fun readable(): Boolean = !serviceJob.isCancelled && sameSession()

    fun requireCurrent() {
        serviceJob.ensureActive()
        if (!sameSession()) throw CancellationException("Fastboot inventory owner changed")
    }

    suspend fun publishOn(dispatcher: CoroutineDispatcher, publish: () -> Unit) =
        withContext(dispatcher) {
            requireCurrent()
            publish()
        }
}
