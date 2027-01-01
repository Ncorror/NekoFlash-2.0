package ru.forum.adbfastboottool

/**
 * Read-only metadata backfill for one getvar:all response. The caller owns the
 * actual transport, transaction/session admission, cancellation and publication.
 * This boundary can request only the four typed partition metadata fields.
 */
object FastbootInventoryCollection {
    sealed interface ProbeReply {
        data class Value(val raw: String) : ProbeReply
        data object Unavailable : ProbeReply
        data class SessionLost(val attempted: Boolean) : ProbeReply
    }

    private data class PointProbe(
        val name: String,
        var sizeBytes: Long? = null,
        var type: String? = null,
        var logical: Boolean? = null,
        var hasSlot: Boolean? = null,
        val attemptedFields: MutableSet<FastbootGetVarAllParser.MetadataField> = linkedSetOf(),
        val resolvedFields: MutableSet<FastbootGetVarAllParser.MetadataField> = linkedSetOf()
    ) {
        fun accept(field: FastbootGetVarAllParser.MetadataField, raw: String) {
            when (field) {
                FastbootGetVarAllParser.MetadataField.SIZE ->
                    sizeBytes = FastbootPartitionSizeCodec.partitionBytes(raw) ?: return
                FastbootGetVarAllParser.MetadataField.TYPE ->
                    type = raw.trim().takeIf { it.isNotBlank() } ?: return
                FastbootGetVarAllParser.MetadataField.LOGICAL ->
                    logical = FastbootGetVarAllParser.parseBooleanValue(raw) ?: return
                FastbootGetVarAllParser.MetadataField.HAS_SLOT ->
                    hasSlot = FastbootGetVarAllParser.parseBooleanValue(raw) ?: return
            }
            resolvedFields += field
        }

        fun snapshot(): FastbootPartitionInventory.PointProbe = FastbootPartitionInventory.PointProbe(
            name = name,
            sizeBytes = sizeBytes,
            type = type,
            logical = logical,
            hasSlot = hasSlot,
            attemptedFields = attemptedFields.toSet(),
            resolvedFields = resolvedFields.toSet()
        )
    }

    fun collect(
        source: FastbootGetVarAllParser.Snapshot,
        supplementalVariables: Map<String, String>,
        maxQueries: Int,
        query: (FastbootPartitionProbePlanner.Request) -> ProbeReply
    ): FastbootPartitionInventory.Snapshot {
        val initial = FastbootPartitionInventory.from(
            source = source,
            fallbackProduct = supplementalVariables["product"],
            supplementalVariables = supplementalVariables
        )
        val plan = FastbootPartitionProbePlanner.plan(source, initial, maxQueries)
        val probes = linkedMapOf<String, PointProbe>()
        var abortedByBrokenSession = false
        for (request in plan.requests) {
            val reply = query(request)
            if (reply !is ProbeReply.SessionLost || reply.attempted) {
                val probe = probes.getOrPut(request.partition) { PointProbe(request.partition) }
                probe.attemptedFields += request.field
                if (reply is ProbeReply.Value) probe.accept(request.field, reply.raw)
            }
            if (reply is ProbeReply.SessionLost) {
                abortedByBrokenSession = true
                break
            }
        }

        val collectionWarnings = buildList {
            if (plan.discoveryFallbackUsed) {
                add(FastbootPartitionInventory.Warning(
                    code = "LIMITED_POINT_DISCOVERY",
                    message = "getvar:all did not confirm concrete partitions; a limited read-only scan of known names was performed.",
                    severity = FastbootPartitionInventory.WarningSeverity.WARNING
                ))
            }
            if (plan.omittedRequestCount > 0) {
                add(FastbootPartitionInventory.Warning(
                    code = "POINT_QUERY_BUDGET_EXHAUSTED",
                    message = "Point getvar limit reached; skipped requests: ${plan.omittedRequestCount}.",
                    severity = FastbootPartitionInventory.WarningSeverity.INFO
                ))
            }
            if (abortedByBrokenSession) {
                add(FastbootPartitionInventory.Warning(
                    code = "POINT_QUERY_ABORTED",
                    message = "Metadata backfill stopped: Fastboot session lost synchronization.",
                    severity = FastbootPartitionInventory.WarningSeverity.CRITICAL
                ))
            }
        }

        return FastbootPartitionInventory.from(
            source = source,
            fallbackProduct = supplementalVariables["product"],
            supplementalVariables = supplementalVariables,
            pointProbes = probes.values.map { it.snapshot() },
            collectionWarnings = collectionWarnings
        )
    }
}
