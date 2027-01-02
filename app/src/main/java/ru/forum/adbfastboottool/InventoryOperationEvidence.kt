package ru.forum.adbfastboottool

import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CancellationException
import ru.forum.adbfastboottool.device.FastbootInventoryReader
import ru.forum.adbfastboottool.engine.operation.AttemptKey
import ru.forum.adbfastboottool.engine.operation.OperationEventJournal
import ru.forum.adbfastboottool.engine.operation.OperationFact
import ru.forum.adbfastboottool.engine.operation.OperationJournalException
import ru.forum.adbfastboottool.engine.operation.OperationKind
import ru.forum.adbfastboottool.engine.operation.OperationLedger
import ru.forum.adbfastboottool.engine.operation.OperationResult

/**
 * Connects the service-owned, already admitted inventory refresh to durable evidence.
 * Cannot acquire a transport, schedule work, retry a command, or restore cached targets.
 * The file has no serials, partition names, INFO lines, commands, or payloads.
 */
internal class InventoryOperationEvidence(private val journal: OperationEventJournal) {
    constructor(executionDirectory: File) : this(FileOperationEventJournal(File(executionDirectory, "g2-inventory.events")))

    @Volatile private var ledger = OperationLedger(journal)
    internal class StorageFailure(cause: Exception) : IOException(cause)

    private inline fun persist(block: () -> Boolean) {
        try {
            if (!block()) throw StorageFailure(IllegalStateException("Inventory evidence transition was refused"))
        } catch (error: OperationJournalException) {
            // A *new explicit read* may re-check a repaired filesystem. Keep the
            // original file adapter: an uncertain write stays poisoned in-process.
            ledger = OperationLedger(journal)
            throw StorageFailure(error)
        }
    }

    /** In-memory check for a successful worker return. Never an authorization to write. */
    fun completed(operationId: String): Boolean = ledger.snapshot()?.let {
        it.key.operationId == operationId && it.kind == OperationKind.INVENTORY && it.outcome == OperationResult.READ_COMPLETE
    } == true

    /** Startup checks only the matching presentation record on the serial checkpoint worker. */
    fun hasDurableComplete(operationId: String): Boolean = OperationLedger.recover(journal).snapshot?.let {
        it.key.operationId == operationId && it.kind == OperationKind.INVENTORY && it.outcome == OperationResult.READ_COMPLETE
    } == true

    /** Call on the checkpoint worker, never under the transport/admission lock. */
    fun recordCancelRequest(operationId: String) {
        val key = ledger.snapshot()?.key?.takeIf { it.operationId == operationId } ?: return
        ledger.requestCancel(key) // A completed or superseded read no longer accepts requests.
    }

    /** Blocking IO; the caller checks the exact lease again before publishing on Main. */
    fun <D : Any> read(operationId: String, sessionId: String, generation: Long,
                       healthyOwner: () -> Boolean, requireCurrent: () -> Unit,
                       port: FastbootInventoryReader.Port<D>): FastbootInventoryReader.Receipt<D> {
        val key = AttemptKey(operationId, UUID.randomUUID().toString(), sessionId, generation)
        persist { ledger.begin(key) }
        val receipt = try {
            requireCurrent()
            persist {
                ledger.record(key, 0, OperationFact.ITEM_STARTED) || run {
                    if (ledger.snapshot()?.let { it.key == key && it.cancelRequested } == true)
                        throw CancellationException("Inventory cancelled before first read")
                    false
                }
            }
            FastbootInventoryReader(port).read(requireCurrent)
        } catch (storage: StorageFailure) {
            throw storage // Never retry an append whose durability is uncertain.
        } catch (cancelled: CancellationException) {
            val readCouldStart = ledger.snapshot()?.let {
                it.key == key && OperationFact.ITEM_STARTED in it.items.single().facts
            } == true
            if (!readCouldStart || healthyOwner()) {
                persist { ledger.requestCancel(key) || ledger.snapshot()?.let { it.key == key && it.cancelRequested } == true }
                persist { ledger.record(key, 0, OperationFact.CANCELLED) }
            } else {
                persist { ledger.record(key, 0, OperationFact.UNKNOWN) }
            }
            throw cancelled
        } catch (error: Exception) {
            val fact = if (healthyOwner()) OperationFact.FAILED else OperationFact.UNKNOWN
            try {
                persist { ledger.record(key, 0, fact) }
            } catch (storage: StorageFailure) {
                storage.addSuppressed(error)
                throw storage
            }
            throw error
        }
        // This is a receipt of *the physical read*, not publication or independent
        // verification of a partition. Later cancellation/disconnect can suppress delivery.
        val fact = when (receipt.status) {
            FastbootInventoryReader.Status.COMPLETE -> OperationFact.READ_COMPLETE
            FastbootInventoryReader.Status.PARTIAL -> OperationFact.READ_PARTIAL
            FastbootInventoryReader.Status.UNAVAILABLE -> OperationFact.FAILED
            FastbootInventoryReader.Status.TRANSPORT_LOST -> OperationFact.UNKNOWN
        }
        persist { ledger.record(key, 0, fact) }
        return receipt
    }
}
