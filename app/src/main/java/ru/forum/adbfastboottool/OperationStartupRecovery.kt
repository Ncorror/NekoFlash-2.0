package ru.forum.adbfastboottool

/** Run as one FIFO journal task, before any new PREPARING checkpoint.
 * Never enqueue a second write from the callback: it could overtake a new run. */
internal object OperationStartupRecovery {
    data class Snapshot(val record: PersistedOperation, val newlyInterrupted: Boolean)

    fun read(store: OperationRecoveryStore, hasInventoryReceipt: (String) -> Boolean,
             missingInventoryReceiptDetail: () -> String, interruptedDetail: (String) -> String): Snapshot? {
        val previous = store.readOperation() ?: return null
        // A UI projection is not a protocol receipt. Do not recover a cheerful
        // result from presentation metadata alone, or repopulate live target data.
        val unconfirmed = previous.inventoryPilot && previous.phase == PersistedOperationPhase.SUCCESS &&
            !hasInventoryReceipt(previous.id)
        val terminal = if (unconfirmed) previous.copy(phase = PersistedOperationPhase.INTERRUPTED, percent = -1)
                       else previous.afterProcessRestart()
        if (terminal == previous) return Snapshot(previous, false)
        val interrupted = terminal.copy(detail = if (unconfirmed) missingInventoryReceiptDetail()
            else interruptedDetail(previous.detail))
        store.writeOperation(interrupted)
        return Snapshot(interrupted, true)
    }
}
