package ru.forum.adbfastboottool

import android.content.ContentResolver
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import ru.forum.adbfastboottool.engine.operation.OperationJournalException
import ru.forum.adbfastboottool.engine.operation.OperationJournalFailure
import ru.forum.adbfastboottool.engine.operation.OperationLedger
import ru.forum.adbfastboottool.engine.operation.OperationProgressSample
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

/** A local, process-owned SAF reader. Neither its job nor its stop action owns a USB transport.
 * The VM admits it under the same lock as inventory; an Activity is only a projection. */
internal class LocalHashController(
    private val resolver: ContentResolver,
    ledger: OperationLedger,
    private val processSessionId: String,
) {
    enum class Failure { OPEN, READ, LENGTH, HISTORY, CAPACITY, BUSY, CANCELLED }

    sealed interface State {
        data object Idle : State
        data class Running(val id: String, val progress: OperationProgressSample? = null, val cancelling: Boolean = false) : State
        data class Finished(val id: String, val result: LocalFileHashResult? = null, val failure: Failure? = null) : State
    }

    private class Run(val id: String, val source: SafLocalHashSource) {
        lateinit var job: Job
        @Volatile var cancelling = false
        var cancellationDrained: CompletableDeferred<Unit>? = null
        var final: State.Finished? = null
    }

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val operation = LocalFileHashOperation(ledger)
    private val mutableState = MutableStateFlow<State>(State.Idle)
    val state = mutableState.asStateFlow()
    private val generation = AtomicLong()
    val revision get() = generation.get()
    @Volatile private var active: Run? = null
    private var closed = false
    val isBusy: Boolean get() = processSlot.get() != null

    /** Called only while holding VM admission. Opening the document occurs on a worker. */
    fun start(uri: Uri, expectedSha256: String?): Boolean = synchronized(lock) {
        if (closed || active != null || uri.scheme != ContentResolver.SCHEME_CONTENT) return@synchronized false
        val run = Run(UUID.randomUUID().toString(), SafLocalHashSource(resolver, uri))
        if (!processSlot.compareAndSet(null, run)) return@synchronized false
        active = run
        generation.incrementAndGet()
        mutableState.value = State.Running(run.id)
        run.job = scope.launch(start = CoroutineStart.LAZY) {
            val context = coroutineContext
            val result = try {
                val value = operation.run(run.id, processSessionId, expectedSha256, run.source::open,
                    requireCurrent = {
                        context.ensureActive()
                        if (run.cancelling) throw CancellationException("Local hash cancelled")
                    },
                    onProgress = { sample ->
                        synchronized(lock) {
                            if (active === run && !run.cancelling) mutableState.value = State.Running(run.id, sample)
                        }
                    })
                State.Finished(run.id, result = value)
            } catch (_: CancellationException) {
                State.Finished(run.id, failure = Failure.CANCELLED)
            } catch (error: LocalFileHashFailure) {
                State.Finished(run.id, failure = when (error.problem) {
                    LocalFileHashProblem.SOURCE_UNAVAILABLE -> Failure.OPEN
                    LocalFileHashProblem.LENGTH_MISMATCH -> Failure.LENGTH
                    LocalFileHashProblem.JOURNAL -> journalFailure(error.cause as? OperationJournalException)
                    LocalFileHashProblem.BUSY -> Failure.BUSY
                    else -> Failure.READ
                })
            } catch (error: OperationJournalException) {
                State.Finished(run.id, failure = journalFailure(error))
            } catch (_: Exception) {
                // Provider paths and security details stay out of public UI/history.
                State.Finished(run.id, failure = Failure.READ)
            }
            synchronized(lock) {
                if (active === run) {
                    // A Stop arriving after the durable terminal receipt cannot erase that result.
                    run.final = result
                }
            }
        }
        run.job.invokeOnCompletion { cause ->
            synchronized(lock) {
                val drain = run.cancellationDrained
                if (drain == null) completeLocked(run, cause)
                else drain.invokeOnCompletion { synchronized(lock) { completeLocked(run, cause) } }
            }
        }
        run.job.start()
        true
    }

    private fun journalFailure(error: OperationJournalException?): Failure =
        if (error?.reason == OperationJournalFailure.CAPACITY) Failure.CAPACITY else Failure.HISTORY

    private fun completeLocked(run: Run, cause: Throwable?) {
        if (active !== run) return
        val final = run.final ?: State.Finished(run.id,
            failure = if (cause is CancellationException) Failure.CANCELLED else Failure.READ)
        // The worker and any external provider close have both returned. Retain the
        // same token across VM replacement; a retired Activity never owns this release.
        active = null
        processSlot.compareAndSet(run, null)
        mutableState.value = final
    }

    fun cancel() {
        val (run, drain) = synchronized(lock) {
            val current = active ?: return
            if (current.cancelling || current.final != null) return
            current.cancelling = true
            val drain = CompletableDeferred<Unit>()
            current.cancellationDrained = drain
            val prior = mutableState.value as? State.Running
            mutableState.value = State.Running(current.id, prior?.progress, cancelling = true)
            current to drain
        }
        run.job.cancel()
        // Checkpoint the request when possible; a slow history write must not delay
        // asking the provider to stop. The id fences a delayed callback to this attempt.
        scope.launch { runCatching { operation.recordCancelRequest(run.id) } }
        // CancellationSignal and provider descriptor close need not be fast or cooperative.
        // This is scoped to the old source, never to any newly admitted work.
        CoroutineScope(Dispatchers.IO).launch {
            try { run.source.cancel() } catch (_: Exception) {
                // The reader independently checks cancellation and closes its handle.
            } finally { drain.complete(Unit) }
        }
    }

    fun close() {
        synchronized(lock) { closed = true }
        cancel()
        scope.cancel()
    }

    private companion object {
        // VM replacement is normally only a process-test fixture. Even then the next VM
        // may not append a hash/inventory attempt until the old local reader has drained.
        val processSlot = AtomicReference<Run?>()
    }
}
