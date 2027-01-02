package ru.forum.adbfastboottool.engine.operation

import java.util.Collections

data class OperationRecovery(
    /** Authoritative latest snapshot only for clean, parseable storage. */
    val snapshot: OperationSnapshot?, val status: OperationJournalStatus,
    /** Historical prefix; never present this as a current completed result on damaged storage. */
    val confirmedPrefix: OperationSnapshot? = snapshot,
    /** Most recent preceding attempts, oldest first; older records remain in the journal. */
    val history: List<OperationSnapshot> = emptyList(),
    val omittedHistory: Int = 0,
)

data class OperationProgressSample(
    val bytes: Long, val totalBytes: Long?, val elapsedMillis: Long,
    val bytesPerSecond: Double?, val remainingMillis: Long?,
)

/**
 * Operation evidence, not a second USB owner/worker/queue. Exactly one process-owned writer for
 * a journal; service admission supplies the live lease. All durable methods run on a worker and
 * may block on fsync. Callers must never hold the device admission or wire lock here. Snapshot
 * reads are lock-free; a successful transition is visible only after its append completed.
 *
 * Recovery is observation only (no executable data). A new explicit read may follow a killed
 * read; a fresh operation identity is required for modelled writes after uncertain effects.
 */
class OperationLedger(private val journal: OperationEventJournal) {
    @Volatile private var current: OperationSnapshot? = null
    @Volatile private var progressValue: OperationProgressSample? = null
    private var loaded = false
    private var poisoned = false
    private val seenAttempts = HashSet<String>()
    private val writeOperationIds = HashSet<String>()

    fun snapshot(): OperationSnapshot? = current
    fun progress(): OperationProgressSample? = progressValue

    @Synchronized @Throws(OperationJournalException::class)
    fun begin(key: AttemptKey, kind: OperationKind = OperationKind.INVENTORY, items: Int = 1): Boolean {
        require(items in 1..OperationEvidence.MAX_ITEMS)
        ensureWritable()
        if (!loaded) {
            val parsed = try { inspect(journal.read()) } catch (e: OperationJournalException) {
                poisoned = true
                throw e
            }
            if (parsed.recovery.status != OperationJournalStatus.CLEAN) {
                poisoned = true
                val reason = when (parsed.recovery.status) {
                    OperationJournalStatus.UNSUPPORTED -> OperationJournalFailure.UNSUPPORTED_VERSION
                    OperationJournalStatus.CORRUPT -> OperationJournalFailure.INVALID_FORMAT
                    else -> OperationJournalFailure.IO
                }
                throw OperationJournalException(reason)
            }
            seenAttempts.addAll(parsed.attempts)
            writeOperationIds.addAll(parsed.writes)
            current = parsed.recovery.snapshot
            loaded = true
        }
        if (current?.finished == false || key.attemptId in seenAttempts ||
            (kind == OperationKind.CONTROLLED_WRITE && key.operationId in writeOperationIds)) return false
        val next = OperationEvidence.start(key, kind, items)
        persist(next, encode("B", key, 0, "${kind.name}|$items"))
        seenAttempts.add(key.attemptId)
        if (kind == OperationKind.CONTROLLED_WRITE) writeOperationIds.add(key.operationId)
        progressValue = null
        return true
    }

    /** Request is distinct from drain and never erases previously confirmed wire facts. */
    @Synchronized @Throws(OperationJournalException::class)
    fun requestCancel(key: AttemptKey): Boolean {
        val prior = current?.takeIf { it.key == key } ?: return false
        val next = OperationEvidence.cancel(prior) ?: return false
        persist(next, encode("C", key, next.sequence))
        return true
    }

    @Synchronized @Throws(OperationJournalException::class)
    fun record(key: AttemptKey, item: Int, fact: OperationFact): Boolean {
        val prior = current?.takeIf { it.key == key } ?: return false
        val next = OperationEvidence.apply(prior, item, fact) ?: return false
        persist(next, encode("F", key, next.sequence, "$item|${fact.name}"))
        if (next.finished || next.items[item].outcome != OperationResult.RUNNING ||
            fact == OperationFact.DISPATCH_INTENT || fact == OperationFact.TRANSFER_COMPLETE) progressValue = null
        return true
    }

    /** Optional in-memory transfer projection. At most four ordinary samples/second. No journal I/O. */
    @Synchronized
    fun sample(key: AttemptKey, item: Int, bytes: Long, totalBytes: Long?, elapsedMillis: Long): Boolean {
        val s = current ?: return false
        if (poisoned || s.key != key || s.finished || item !in s.items.indices ||
            s.items[item].outcome != OperationResult.RUNNING || OperationFact.ITEM_STARTED !in s.items[item].facts ||
            OperationFact.TRANSFER_COMPLETE in s.items[item].facts || OperationFact.DISPATCH_INTENT in s.items[item].facts ||
            bytes < 0 || elapsedMillis < 0 || (totalBytes != null && totalBytes < bytes)) return false
        val old = progressValue
        if (old != null && (bytes < old.bytes || elapsedMillis < old.elapsedMillis ||
            (old.totalBytes != null && old.totalBytes != totalBytes) ||
            (old.bytes == bytes && old.totalBytes == totalBytes) ||
            (elapsedMillis - old.elapsedMillis < 250 && totalBytes != bytes))) return false
        val rate = if (elapsedMillis > 0 && bytes > 0) bytes.toDouble() * 1000 / elapsedMillis else null
        val remaining = if (totalBytes != null && rate != null) ((totalBytes - bytes).toDouble() * 1000 / rate).toLong() else null
        progressValue = OperationProgressSample(bytes, totalBytes, elapsedMillis, rate, remaining)
        return true
    }

    private fun ensureWritable() { if (poisoned) throw OperationJournalException(OperationJournalFailure.IO) }

    private fun persist(next: OperationSnapshot, data: ByteArray) {
        ensureWritable()
        try {
            journal.append(data)
        } catch (e: OperationJournalException) {
            poisoned = true
            // A failed sync may still have reached disk. Do not retry; unsafe facts are not
            // published as durable and any in-flight side effect remains explicitly uncertain.
            current = current?.let { OperationEvidence.interrupted(it) }
            progressValue = null
            throw e
        }
        current = next
    }

    companion object {
        @JvmStatic fun recover(journal: OperationEventJournal): OperationRecovery = try {
            inspect(journal.read()).recovery
        } catch (_: OperationJournalException) {
            OperationRecovery(null, OperationJournalStatus.UNAVAILABLE)
        }

        private fun encode(type: String, k: AttemptKey, sequence: Int, tail: String? = null): ByteArray =
            (listOf("1", type, k.operationId, k.attemptId, k.sessionId, k.generation.toString(), sequence.toString())
                .joinToString("|") + (tail?.let { "|$it" } ?: "")).toByteArray(Charsets.US_ASCII)

        private const val HISTORY_LIMIT = 16

        private data class Parsed(val recovery: OperationRecovery, val attempts: Set<String>, val writes: Set<String>)

        private fun inspect(read: OperationJournalRead): Parsed {
            val ids = HashSet<String>()
            val writes = HashSet<String>()
            var previous: OperationSnapshot? = null
            var status = read.status
            val history = ArrayDeque<OperationSnapshot>()
            var omitted = 0
            for (record in read.records) {
                if (record.size !in 1..512 || record.any { it.toInt() !in 32..126 }) {
                    status = OperationJournalStatus.CORRUPT
                    break
                }
                val fields = record.toString(Charsets.US_ASCII).split('|')
                if (fields.firstOrNull() != "1") {
                    status = OperationJournalStatus.UNSUPPORTED
                    break
                }
                try {
                    require(fields.size >= 7)
                    val key = AttemptKey(fields[2], fields[3], fields[4], fields[5].toLong())
                    val seq = fields[6].toInt()
                    val prior = previous
                    previous = when (fields[1]) {
                        "B" -> {
                            require(fields.size == 9 && seq == 0 && ids.add(key.attemptId))
                            val kind = OperationKind.valueOf(fields[7])
                            require(kind != OperationKind.CONTROLLED_WRITE || writes.add(key.operationId))
                            OperationEvidence.start(key, kind, fields[8].toInt()).also {
                                if (prior != null) {
                                    if (history.size == HISTORY_LIMIT) { history.removeFirst(); omitted++ }
                                    history.addLast(OperationEvidence.interrupted(prior))
                                }
                            }
                        }
                        "C" -> {
                            require(fields.size == 7 && prior != null && prior.key == key && seq == prior.sequence + 1)
                            requireNotNull(OperationEvidence.cancel(prior))
                        }
                        "F" -> {
                            require(fields.size == 9 && prior != null && prior.key == key && seq == prior.sequence + 1)
                            requireNotNull(OperationEvidence.apply(prior, fields[7].toInt(), OperationFact.valueOf(fields[8])))
                        }
                        else -> throw IllegalArgumentException()
                    }
                } catch (_: IllegalArgumentException) {
                    status = OperationJournalStatus.CORRUPT
                    break
                }
            }
            val historical = previous?.let(OperationEvidence::interrupted)
            return Parsed(OperationRecovery(historical.takeIf { status == OperationJournalStatus.CLEAN },
                status, previous, Collections.unmodifiableList(history.toList()), omitted), ids, writes)
        }
    }
}
