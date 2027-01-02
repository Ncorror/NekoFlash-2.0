package ru.forum.adbfastboottool.engine.operation


/**
 * Durable evidence sink, not a work queue. The coordinator encodes a versioned, bounded record
 * and must never include commands, credentials, device serials, document URIs or log dumps.
 * No methods execute work, repair evidence, or replay an operation.
 */
interface OperationEventJournal {
    /** Returns only after the record is forced to storage; call on an I/O worker. */
    @Throws(OperationJournalException::class)
    fun append(payload: ByteArray)

    /** Returns only valid records. An unclean status means the prefix is incomplete evidence. */
    fun read(): OperationJournalRead
}

enum class OperationJournalStatus {
    CLEAN, CORRUPT, UNAVAILABLE, UNSUPPORTED
}

enum class OperationJournalFailure {
    INVALID_PAYLOAD, CAPACITY, TRUNCATED, INVALID_FORMAT, CHECKSUM, UNSUPPORTED_VERSION, IO
}

class OperationJournalException(
    val reason: OperationJournalFailure,
    cause: Throwable? = null,
) : Exception("Operation journal: ${reason.name}", cause)

class OperationJournalRead(
    records: List<ByteArray>,
    val status: OperationJournalStatus,
    val failure: OperationJournalFailure? = null,
) {
    private val payloads = records.map { it.copyOf() }

    /** Each access is a defensive copy; callers cannot mutate the journal snapshot. */
    val records: List<ByteArray> get() = payloads.map { it.copyOf() }
}
