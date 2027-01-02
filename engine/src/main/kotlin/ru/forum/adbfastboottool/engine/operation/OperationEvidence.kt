package ru.forum.adbfastboottool.engine.operation

import java.util.Collections

/**
 * Bookkeeping identity, not transport authority. The caller must additionally hold the live
 * device lease and drain its service-owned I/O before releasing the resource. Do not put
 * serials, command text, URIs or packet contents in these identifiers.
 */
data class AttemptKey(val operationId: String, val attemptId: String, val sessionId: String, val generation: Long) {
    init {
        require(generation >= 0 && listOf(operationId, attemptId, sessionId).all { validId.matches(it) })
    }

    private companion object { val validId = Regex("[A-Za-z0-9._:-]{1,128}") }
}

/** CONTROLLED_WRITE is evidence modelling only. This module has no executor or transport API. */
enum class OperationKind { INVENTORY, CONTROLLED_WRITE }

enum class OperationFact {
    ITEM_STARTED, TRANSFER_COMPLETE, DISPATCH_INTENT, COMMAND_SENT, ACKNOWLEDGED, REJECTED,
    VERIFIED, FINISH_ACKNOWLEDGED, READ_COMPLETE, READ_PARTIAL, FAILED, CANCELLED, UNKNOWN,
}

enum class OperationResult {
    NOT_STARTED, RUNNING, CANCEL_REQUESTED, READ_COMPLETE, VERIFIED, ACKNOWLEDGED,
    REJECTED, PARTIAL, FAILED, CANCELLED, UNKNOWN,
}

@ConsistentCopyVisibility
data class OperationItem internal constructor(val facts: Set<OperationFact>, val outcome: OperationResult)
@ConsistentCopyVisibility
data class OperationSnapshot internal constructor(
    val key: AttemptKey,
    val kind: OperationKind,
    val items: List<OperationItem>,
    val cancelRequested: Boolean,
    val outcome: OperationResult,
    /** Ordinal of the last persisted milestone within this attempt. Not a byte count. */
    val sequence: Int,
) {
    val finished: Boolean get() = outcome !in live
}

private val live = setOf(OperationResult.RUNNING, OperationResult.CANCEL_REQUESTED)
private val completedItems = setOf(OperationResult.VERIFIED, OperationResult.ACKNOWLEDGED, OperationResult.READ_COMPLETE)
private val unstarted = OperationItem(emptySet(), OperationResult.NOT_STARTED)

internal object OperationEvidence {
    const val MAX_ITEMS = 256

    fun start(key: AttemptKey, kind: OperationKind, count: Int): OperationSnapshot {
        require(count in 1..MAX_ITEMS)
        return OperationSnapshot(key, kind, Collections.nCopies(count, unstarted), false, OperationResult.RUNNING, 0)
    }

    fun cancel(snapshot: OperationSnapshot): OperationSnapshot? =
        if (snapshot.finished || snapshot.cancelRequested) null else snapshot.copy(
            cancelRequested = true, outcome = OperationResult.CANCEL_REQUESTED, sequence = snapshot.sequence + 1,
        )

    /** Only the next unfinished item can accept evidence; a stop never "runs" the tail. */
    fun apply(s: OperationSnapshot, index: Int, fact: OperationFact): OperationSnapshot? {
        if (s.finished || index !in s.items.indices || index != s.items.indexOfFirst { it.outcome !in completedItems }) return null
        val old = s.items[index].facts
        if (fact in old) return null
        val write = s.kind == OperationKind.CONTROLLED_WRITE
        val intent = OperationFact.DISPATCH_INTENT in old
        val sent = OperationFact.COMMAND_SENT in old
        val ack = OperationFact.ACKNOWLEDGED in old
        val outcome = when (fact) {
            OperationFact.ITEM_STARTED -> if (old.isEmpty() && !s.cancelRequested) OperationResult.RUNNING else return null
            OperationFact.TRANSFER_COMPLETE -> if (write && !intent && (!s.cancelRequested || OperationFact.ITEM_STARTED in old)) OperationResult.RUNNING else return null
            OperationFact.DISPATCH_INTENT -> if (write && !s.cancelRequested) OperationResult.RUNNING else return null
            // A cancellation can race real wire facts; do not throw away a received response.
            OperationFact.COMMAND_SENT -> if (write && intent) OperationResult.RUNNING else return null
            OperationFact.ACKNOWLEDGED -> if (write && sent) OperationResult.RUNNING else return null
            OperationFact.REJECTED -> if (write && sent && !ack) OperationResult.REJECTED else return null
            OperationFact.VERIFIED -> if (write && ack) OperationResult.VERIFIED else return null
            OperationFact.FINISH_ACKNOWLEDGED -> if (write && ack) OperationResult.ACKNOWLEDGED else return null
            OperationFact.READ_COMPLETE -> if (!write && OperationFact.ITEM_STARTED in old) OperationResult.READ_COMPLETE else return null
            OperationFact.READ_PARTIAL -> if (!write && OperationFact.ITEM_STARTED in old) OperationResult.PARTIAL else return null
            OperationFact.FAILED -> if (!intent) OperationResult.FAILED else return null
            OperationFact.CANCELLED -> if (!intent && s.cancelRequested) OperationResult.CANCELLED else return null
            OperationFact.UNKNOWN -> OperationResult.UNKNOWN
        }
        val items = s.items.toMutableList()
        items[index] = OperationItem(Collections.unmodifiableSet(old + fact), outcome)
        val aggregate = when {
            outcome == OperationResult.UNKNOWN -> OperationResult.UNKNOWN
            outcome == OperationResult.RUNNING -> if (s.cancelRequested) OperationResult.CANCEL_REQUESTED else OperationResult.RUNNING
            outcome !in completedItems -> if (index > 0) OperationResult.PARTIAL else outcome
            index < items.lastIndex -> if (s.cancelRequested) OperationResult.CANCEL_REQUESTED else OperationResult.RUNNING
            items.any { it.outcome == OperationResult.ACKNOWLEDGED } -> OperationResult.ACKNOWLEDGED
            else -> outcome
        }
        return s.copy(items = Collections.unmodifiableList(items), outcome = aggregate, sequence = s.sequence + 1)
    }

    /** Observation after loss of process, not an instruction to replay or a made-up wire event. */
    fun interrupted(s: OperationSnapshot): OperationSnapshot {
        if (s.finished) return s
        val i = s.items.indexOfFirst { it.outcome !in completedItems }
        if (i < 0) return s
        val items = s.items.toMutableList()
        // The next item in a queue is not necessarily running. A durable dispatch intent is
        // required before a write; absent such an intent, never invent a possibly written item.
        val current = items[i]
        val ambiguous = (s.kind == OperationKind.INVENTORY && OperationFact.ITEM_STARTED in current.facts) ||
            OperationFact.DISPATCH_INTENT in current.facts
        if (ambiguous || current.outcome != OperationResult.NOT_STARTED) {
            items[i] = current.copy(outcome = if (ambiguous) OperationResult.UNKNOWN else OperationResult.FAILED)
        }
        val aggregate = when {
            ambiguous -> OperationResult.UNKNOWN
            i > 0 -> OperationResult.PARTIAL
            current.outcome == OperationResult.NOT_STARTED -> OperationResult.NOT_STARTED
            else -> OperationResult.FAILED
        }
        return s.copy(items = Collections.unmodifiableList(items), outcome = aggregate)
    }
}
