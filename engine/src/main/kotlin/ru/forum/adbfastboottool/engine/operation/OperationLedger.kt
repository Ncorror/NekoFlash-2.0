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
    /** All unfinished or UNKNOWN attempts in the valid retained prefix, including the latest. */
    val unresolvedCount: Int = 0,
    /** Most recent unresolved attempts, oldest first; may also occur in history/snapshot.
     * With non-CLEAN status this is only the valid prefix, not a fully enumerated history. */
    val unresolved: List<OperationSnapshot> = emptyList(),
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
class OperationLedger @JvmOverloads constructor(
    private val journal: OperationEventJournal,
    private val clockMillis: () -> Long = System::currentTimeMillis,
) {
    @Volatile private var current: OperationSnapshot? = null
    @Volatile private var progressValue: OperationProgressSample? = null
    private var loaded = false
    private var poisoned = false
    private var failedAttemptId: String? = null
    private val seenAttempts = HashSet<String>()
    private val completedReads = LinkedHashSet<String>()
    private val writeOperationIds = HashSet<String>()

    fun snapshot(): OperationSnapshot? = current
    fun progress(): OperationProgressSample? = progressValue

    /**
     * Entry for a NEW explicitly requested read. An otherwise poisoned ledger may re-inspect
     * the same physical adapter (which retains its failed-force latch). Never retries an append,
     * resumes I/O, admits a write, or revives the attempt whose commit failed.
     */
    @Synchronized @Throws(OperationJournalException::class)
    fun beginRead(key: AttemptKey, kind: OperationKind = OperationKind.INVENTORY): Boolean {
        require(kind != OperationKind.CONTROLLED_WRITE)
        if (poisoned) {
            if (key.attemptId == failedAttemptId || key == current?.key) return false
            loaded = false
            poisoned = false
        }
        return try { begin(key, kind) } catch (e: OperationJournalException) {
            failedAttemptId = key.attemptId
            throw e
        }
    }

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
            parsed.completedReadIds.forEach(::rememberCompletedRead)
            writeOperationIds.addAll(parsed.writes)
            current = parsed.recovery.snapshot
            loaded = true
        }
        if (current?.finished == false || key.attemptId in seenAttempts ||
            (kind == OperationKind.CONTROLLED_WRITE && key.operationId in writeOperationIds)) return false
        val next = OperationEvidence.start(key, kind, items)
        persist(next, "B", "${kind.name}|$items")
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
        persist(next, "C")
        return true
    }

    @Synchronized @Throws(OperationJournalException::class)
    fun record(key: AttemptKey, item: Int, fact: OperationFact): Boolean {
        val prior = current?.takeIf { it.key == key } ?: return false
        val next = OperationEvidence.apply(prior, item, fact) ?: return false
        persist(next, "F", "$item|${fact.name}")
        if (next.finished || next.items[item].outcome != OperationResult.RUNNING ||
            fact == OperationFact.DISPATCH_INTENT || fact == OperationFact.TRANSFER_COMPLETE) progressValue = null
        return true
    }

    /** One forced frame binds the count, digest, optional expected digest and terminal fact. */
    @Synchronized @Throws(OperationJournalException::class)
    fun completeHash(key: AttemptKey, bytes: Long, sha256: String, expectedSha256: String? = null): Boolean {
        val prior = current?.takeIf { it.key == key } ?: return false
        val sample = progressValue
        if (sample != null && (bytes < sample.bytes || (sample.totalBytes != null && bytes != sample.totalBytes))) return false
        // Reject non-ASCII input before normalisation; the wire representation stays canonical.
        require(sha256.matches(inputHex) && (expectedSha256 == null || expectedSha256.matches(inputHex)))
        val receipt = HashReceipt(bytes, sha256.lowercase(), expectedSha256?.lowercase())
        val next = OperationEvidence.finishHash(prior, receipt) ?: return false
        persist(next, "H", "${receipt.bytes}|${receipt.sha256}|${receipt.expectedSha256 ?: "-"}")
        progressValue = null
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

    private fun persist(next: OperationSnapshot, type: String, tail: String? = null) {
        ensureWritable()
        val timestamp = clockMillis().coerceAtLeast(0L)
        val data = encode(type, next.key, next.sequence, tail, timestamp)
        try {
            journal.append(data)
        } catch (e: OperationJournalException) {
            poisoned = true
            // A failed sync may still have reached disk. Do not retry; unsafe facts are not
            // published as durable and any in-flight side effect remains explicitly uncertain.
            failedAttemptId = next.key.attemptId
            current = current?.let { OperationEvidence.interrupted(it) }
            progressValue = null
            throw e
        }
        current = next.at(timestamp)
        if (next.pruneableRead()) rememberCompletedRead(next.key.attemptId)
    }

    // The durable adapter contains at most this many frames; any older *finished read* has
    // left its recent-history window. Writes, incomplete and UNKNOWN evidence are never evicted.
    private fun rememberCompletedRead(id: String) {
        if (completedReads.add(id) && completedReads.size > READ_ID_WINDOW) {
            val head = completedReads.iterator()
            seenAttempts.remove(head.next())
            head.remove()
        }
    }

    companion object {
        @JvmStatic fun recover(journal: OperationEventJournal): OperationRecovery = try {
            inspect(journal.read()).recovery
        } catch (_: OperationJournalException) {
            OperationRecovery(null, OperationJournalStatus.UNAVAILABLE)
        }

        /** Exact historical lookup for a saved presentation record, not a live admission check. */
        @JvmStatic fun findLatest(journal: OperationEventJournal, operationId: String,
                                  kind: OperationKind): OperationSnapshot? = try {
            val read = journal.read()
            var match: OperationSnapshot? = null
            val parsed = inspect(read.records, read.status) { previous, _ ->
                if (previous.kind == kind && previous.key.operationId == operationId) {
                    match = OperationEvidence.interrupted(previous)
                }
            }
            match.takeIf { parsed.recovery.status == OperationJournalStatus.CLEAN }
        } catch (_: OperationJournalException) { null }

        private fun encode(type: String, k: AttemptKey, sequence: Int, tail: String?, timestamp: Long): ByteArray =
            (listOf("2", type, k.operationId, k.attemptId, k.sessionId, k.generation.toString(), sequence.toString())
                .joinToString("|") + (tail?.let { "|$it" } ?: "") + "|$timestamp").toByteArray(Charsets.US_ASCII)

        private fun OperationSnapshot.at(time: Long?): OperationSnapshot =
            if (time == null) this else copy(startedAtEpochMillis = if (sequence == 0) time else startedAtEpochMillis,
                lastEventAtEpochMillis = time)

        private val inputHex = Regex("[0-9a-fA-F]{64}")
        private const val HISTORY_LIMIT = 16
        private const val READ_ID_WINDOW = 8192
        private fun OperationSnapshot.pruneableRead() =
            kind != OperationKind.CONTROLLED_WRITE && finished && outcome != OperationResult.UNKNOWN

        /**
         * Pure maintenance policy. Inspect *all* evidence before returning anything. Preserve the
         * exact original frames of all modelled writes, unfinished and ambiguous attempts and the
         * newest attempt. Trim only older terminal reads. No executable payload or replay.
         */
        @JvmStatic @Throws(OperationJournalException::class)
        fun retainedRecords(read: OperationJournalRead, keepCompleted: Int): List<ByteArray> {
            require(keepCompleted >= 0)
            val records = read.records
            val protected = mutableListOf<IntRange>()
            val recent = ArrayDeque<IntRange>()
            val parsed = inspect(records, read.status) { snapshot, range ->
                if (!snapshot.pruneableRead()) {
                    protected.add(range)
                } else {
                    if (keepCompleted > 0) {
                        if (recent.size == keepCompleted) recent.removeFirst()
                        recent.addLast(range)
                    } else if (range.last == records.lastIndex) protected.add(range)
                }
            }
            when (parsed.recovery.status) {
                OperationJournalStatus.CLEAN -> Unit
                OperationJournalStatus.UNSUPPORTED -> throw OperationJournalException(OperationJournalFailure.UNSUPPORTED_VERSION)
                OperationJournalStatus.UNAVAILABLE -> throw OperationJournalException(OperationJournalFailure.IO)
                OperationJournalStatus.CORRUPT -> throw OperationJournalException(read.failure ?: OperationJournalFailure.INVALID_FORMAT)
            }
            // Attempt boundaries are contiguous; each selected source range appears exactly once.
            return (protected + recent).sortedBy { it.first }.flatMap { records.subList(it.first, it.last + 1) }
        }

        private data class Parsed(val recovery: OperationRecovery, val attempts: Set<String>, val writes: Set<String>,
                                      val completedReadIds: List<String>)

        private fun inspect(read: OperationJournalRead): Parsed = inspect(read.records, read.status)

        private fun inspect(records: List<ByteArray>, readStatus: OperationJournalStatus,
                            onAttempt: ((OperationSnapshot, IntRange) -> Unit)? = null): Parsed {
            val completedReadIds = mutableListOf<String>()
            val ids = HashSet<String>()
            val writes = HashSet<String>()
            var previous: OperationSnapshot? = null
            var status = readStatus
            var beginIndex = 0
            val history = ArrayDeque<OperationSnapshot>()
            var omitted = 0
            var unresolvedCount = 0
            val unresolved = ArrayDeque<OperationSnapshot>()
            fun noteUnresolved(snapshot: OperationSnapshot) {
                if (snapshot.finished && snapshot.outcome != OperationResult.UNKNOWN) return
                unresolvedCount++
                if (unresolved.size == HISTORY_LIMIT) unresolved.removeFirst()
                unresolved.addLast(OperationEvidence.interrupted(snapshot))
            }
            for ((index, record) in records.withIndex()) {
                if (record.size !in 1..768 || record.any { it.toInt() !in 32..126 }) {
                    status = OperationJournalStatus.CORRUPT
                    break
                }
                val raw = record.toString(Charsets.US_ASCII).split('|')
                val v2 = raw.first() == "2"
                if (!v2 && raw.first() != "1") {
                    status = OperationJournalStatus.UNSUPPORTED
                    break
                }
                try {
                    require(raw.size >= if (v2) 8 else 7)
                    require(v2 || record.size <= 512)
                    val time = if (v2) raw.last().toLong().also { require(it >= 0) } else null
                    val fields = if (v2) raw.subList(0, raw.lastIndex) else raw
                    val key = AttemptKey(fields[2], fields[3], fields[4], fields[5].toLong())
                    val seq = fields[6].toInt()
                    val prior = previous
                    previous = when (fields[1]) {
                        "B" -> {
                            require(fields.size == 9 && seq == 0 && ids.add(key.attemptId))
                            val kind = OperationKind.valueOf(fields[7])
                            require(v2 || kind != OperationKind.FILE_HASH)
                            require(kind != OperationKind.CONTROLLED_WRITE || writes.add(key.operationId))
                            OperationEvidence.start(key, kind, fields[8].toInt()).also {
                                if (prior != null) {
                                    if (prior.pruneableRead()) completedReadIds.add(prior.key.attemptId)
                                    onAttempt?.invoke(prior, beginIndex until index)
                                    if (history.size == HISTORY_LIMIT) { history.removeFirst(); omitted++ }
                                    history.addLast(OperationEvidence.interrupted(prior))
                                    noteUnresolved(prior)
                                }
                                beginIndex = index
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
                        "H" -> {
                            require(v2 && fields.size == 10 && prior != null && prior.key == key && seq == prior.sequence + 1)
                            val receipt = HashReceipt(fields[7].toLong(), fields[8], fields[9].takeUnless { it == "-" })
                            requireNotNull(OperationEvidence.finishHash(prior, receipt))
                        }
                        else -> throw IllegalArgumentException()
                    }.at(time)
                } catch (_: IllegalArgumentException) {
                    status = OperationJournalStatus.CORRUPT
                    break
                }
            }
            if (previous != null && status == OperationJournalStatus.CLEAN) {
                if (previous.pruneableRead()) completedReadIds.add(previous.key.attemptId)
                onAttempt?.invoke(previous, beginIndex..records.lastIndex)
            }
            val historical = previous?.let { noteUnresolved(it); OperationEvidence.interrupted(it) }
            return Parsed(OperationRecovery(historical.takeIf { status == OperationJournalStatus.CLEAN },
                status, previous, Collections.unmodifiableList(history.toList()), omitted,
                unresolvedCount, Collections.unmodifiableList(unresolved.toList())), ids, writes, completedReadIds)
        }
    }
}
