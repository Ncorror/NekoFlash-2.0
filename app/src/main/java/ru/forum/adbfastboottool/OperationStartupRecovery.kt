package ru.forum.adbfastboottool

/** Run as one FIFO journal task, before any new PREPARING checkpoint.
 * Never enqueue a second write from the callback: it could overtake a new run. */
internal object OperationStartupRecovery {
    data class Snapshot(val record: PersistedOperation, val newlyInterrupted: Boolean)

    fun read(store: OperationRecoveryStore, interruptedDetail: (String) -> String): Snapshot? {
        val previous = store.readOperation() ?: return null
        val terminal = previous.afterProcessRestart()
        if (terminal == previous) return Snapshot(previous, false)
        val interrupted = terminal.copy(detail = interruptedDetail(previous.detail))
        store.writeOperation(interrupted)
        return Snapshot(interrupted, true)
    }
}
