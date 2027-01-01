package ru.forum.adbfastboottool.device

import ru.forum.adbfastboottool.FastbootPartitionInventory

/**
 * One explicit read through an already admitted Fastboot session. The caller owns service
 * execution, the port owns wire serialization. Neither a second reader nor a retry is created.
 */
class FastbootInventoryReader<D : Any>(
    private val port: Port<D>,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private companion object {
        val contradictoryEvidence = setOf("CONFLICTING_DUPLICATE", "VARIABLE_CONFLICT", "PARTITION_METADATA_CONFLICT")
    }

    /** Contains no raw-command, write, connection or session-reset capability. */
    interface Port<D : Any> {
        fun refreshDiagnostics(): D
        fun collectInventory(diagnostics: D): FastbootPartitionInventory.Snapshot?
        /** Read local connection/protocol state only; this must not probe the device. */
        fun transportHealthy(): Boolean
    }

    /** COMPLETE means a finished read, not complete device metadata or permission to write. */
    enum class Status { COMPLETE, PARTIAL, UNAVAILABLE, TRANSPORT_LOST }

    data class Receipt<D : Any>(
        val diagnostics: D?,
        val snapshot: FastbootPartitionInventory.Snapshot?,
        val status: Status,
        /** Inventory wire phase only, excluding the preceding forced diagnostics pass. */
        val collectionMs: Long,
    )

    /**
     * [requireCurrent] rejects cancellation or replacement of this session/attempt.
     * Exceptions are propagated, not turned into partial results. A queued UI delivery
     * must check the same owner again immediately before publication.
     */
    fun read(requireCurrent: () -> Unit): Receipt<D> {
        requireCurrent()
        if (!port.transportHealthy()) {
            requireCurrent()
            return Receipt(null, null, Status.TRANSPORT_LOST, 0)
        }
        requireCurrent()
        val diagnostics = port.refreshDiagnostics()
        requireCurrent()
        if (!port.transportHealthy()) {
            requireCurrent()
            return Receipt(diagnostics, null, Status.TRANSPORT_LOST, 0)
        }

        val started = nanoTime()
        requireCurrent()
        val snapshot = port.collectInventory(diagnostics)
        requireCurrent()
        val elapsedMs = (nanoTime() - started).coerceAtLeast(0L) / 1_000_000L
        val status = when {
            !port.transportHealthy() -> Status.TRANSPORT_LOST
            snapshot == null -> Status.UNAVAILABLE
            !snapshot.complete || !snapshot.finalStatus.equals("OKAY", ignoreCase = true) -> Status.PARTIAL
            snapshot.entries.isEmpty() -> Status.UNAVAILABLE
            // A malformed getvar field can identify a name syntactically but have no
            // usable value. Preserve the evidence and warnings; do not call it complete.
            snapshot.entries.any { it.sizeBytes == null && it.type.isNullOrBlank() && it.logical == null } ||
                snapshot.warnings.any {
                    it.severity == FastbootPartitionInventory.WarningSeverity.CRITICAL || it.code in contradictoryEvidence
                } -> Status.PARTIAL
            else -> Status.COMPLETE
        }
        requireCurrent()
        return Receipt(diagnostics, snapshot, status, elapsedMs)
    }
}
