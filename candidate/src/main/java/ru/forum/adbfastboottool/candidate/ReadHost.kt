package ru.forum.adbfastboottool.candidate

import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor
import ru.forum.adbfastboottool.*
import ru.forum.adbfastboottool.device.DeviceSessionOwner
import ru.forum.adbfastboottool.device.FastbootInventoryReader
import ru.forum.adbfastboottool.engine.operation.*

internal typealias Probe = FastbootInventoryReader.Port<String>

internal enum class Phase { RESTORING, IDLE, HISTORY, READING, STOPPING, DONE, CANCELLED, LOST, FAILED }
internal data class ReadState(
    val phase: Phase,
    val id: String = "",
    val detail: String = "",
    val bytes: Long? = null,
) {
    val busy get() = phase in setOf(Phase.RESTORING, Phase.READING, Phase.STOPPING)
}

internal sealed interface Admission {
    data class Accepted(val id: String) : Admission
    data object Busy : Admission
    data object Invalid : Admission
}

/** Single process-local owner. No queue of pending user commands. */
internal class ReadHost(
    private val journal: OperationEventJournal,
    private val io: Executor,
    private val abort: Executor,
    private val port: Probe,
    private val changed: () -> Unit,
) {
    private val ledger = OperationLedger(journal)
    private val inventory = InventoryOperationEvidence(journal, ledger)
    private val hash = LocalFileHashOperation(ledger)
    private val session = UUID.randomUUID().toString()
    private val owner = DeviceSessionOwner<Probe, Unit>()
    private val lock = owner.admissionLock
    private class Run(val lease: DeviceSessionOwner.Lease<Probe>?, val stop: () -> Unit) {
        val id = UUID.randomUUID().toString()
        @Volatile var cancelled = false
        var stopping = false
        var result: ReadState? = null
    }
    private var active: Run? = null
    @Volatile var state = ReadState(Phase.RESTORING)
        private set

    init {
        check(owner.bindFastboot(owner.advance(), port))
        io.execute {
            val restored = try {
                val past = OperationLedger.recover(journal)
                val last = past.snapshot
                when {
                    past.status != OperationJournalStatus.CLEAN -> ReadState(Phase.FAILED, detail = past.status.name)
                    last == null -> ReadState(Phase.IDLE)
                    else -> ReadState(Phase.HISTORY, last.key.operationId,
                        listOfNotNull(last.kind.name, last.outcome.name, last.hashReceipt?.sha256).joinToString("\n"))
                }
            } catch (_: Exception) { ReadState(Phase.FAILED) }
            synchronized(lock) { state = restored }
            changed()
        }
    }

    fun command(line: String): Admission = when (line.trim()) {
        ":inventory", ":inventory refresh" -> inspect()
        else -> Admission.Invalid
    }

    fun inspect(): Admission = synchronized(lock) {
        val lease = owner.captureFastboot() ?: return Admission.Invalid
        val current = active
        if (current != null && current.lease === lease && !current.cancelled) return Admission.Accepted(current.id)
        start(Run(lease) {}) { run ->
            val receipt = inventory.read(run.id, session, lease.generation,
                { owner.isCurrent(lease) && port.transportHealthy() }, { ensure(run) }, lease.handle)
            if (receipt.status != FastbootInventoryReader.Status.COMPLETE) {
                ReadState(if (receipt.status == FastbootInventoryReader.Status.TRANSPORT_LOST) Phase.LOST
                    else Phase.FAILED, run.id, receipt.status.name)
            } else {
                val rows = checkNotNull(receipt.snapshot).entries.joinToString("\n") { it.name + "  " + (it.sizeBytes ?: "—") }
                ReadState(Phase.DONE, run.id, rows)
            }
        }
    }

    fun digest(open: () -> OpenLocalHashFile, stop: () -> Unit): Admission = synchronized(lock) {
        start(Run(null, stop)) { run ->
            val result = hash.run(run.id, session, null, open, { ensure(run) }) { progress ->
                synchronized(lock) {
                    if (active === run && !run.cancelled) state = state.copy(bytes = progress.bytes)
                }
                changed()
            }
            ReadState(Phase.DONE, run.id, result.sha256, result.bytes)
        }
    }

    private fun ensure(run: Run) {
        if (run.cancelled || run.lease?.let { !owner.isCurrent(it) } == true) throw CancellationException()
    }

    private fun start(run: Run, work: (Run) -> ReadState): Admission {
        if (active != null || state.busy) return Admission.Busy
        active = run
        state = ReadState(Phase.READING, run.id)
        changed()
        io.execute {
            val outcome = try {
                ensure(run)
                work(run)
            } catch (_: CancellationException) {
                ReadState(Phase.CANCELLED, run.id)
            } catch (e: LocalFileHashFailure) {
                ReadState(Phase.FAILED, run.id, e.problem.name)
            } catch (e: Exception) {
                ReadState(Phase.FAILED, run.id, e.javaClass.simpleName)
            }
            synchronized(lock) {
                run.result = outcome
                finishIfDrained(run)
            }
        }
        return Admission.Accepted(run.id)
    }

    private fun finishIfDrained(run: Run) {
        val result = run.result ?: return
        if (active !== run || run.stopping) return
        state = when {
            run.lease?.let { !owner.isCurrent(it) } == true -> ReadState(Phase.LOST, run.id)
            run.cancelled && result.phase == Phase.DONE -> ReadState(Phase.HISTORY, run.id, "READ_COMPLETE")
            else -> result
        }
        active = null
        changed()
    }

    fun cancel() = synchronized(lock) {
        val run = active ?: return@synchronized
        if (run.cancelled) return@synchronized
        run.cancelled = true
        run.stopping = true
        state = state.copy(phase = Phase.STOPPING)
        changed()
        abort.execute {
            try { run.stop() } catch (_: Exception) {
                // The worker still owns final close and admission until it exits.
            } finally {
                synchronized(lock) {
                    run.stopping = false
                    finishIfDrained(run)
                }
            }
        }
    }

    // Test transport detachment. Never carry a lease across generations.
    fun disconnect() = synchronized(lock) {
        owner.advance()
        if (active?.lease != null) cancel()
        else if (active == null) {
            state = ReadState(Phase.LOST)
            changed()
        }
    }
}
