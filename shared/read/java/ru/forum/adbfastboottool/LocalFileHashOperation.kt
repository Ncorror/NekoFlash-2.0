package ru.forum.adbfastboottool

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import ru.forum.adbfastboottool.engine.operation.AttemptKey
import ru.forum.adbfastboottool.engine.operation.OperationFact
import ru.forum.adbfastboottool.engine.operation.OperationJournalException
import ru.forum.adbfastboottool.engine.operation.OperationKind
import ru.forum.adbfastboottool.engine.operation.OperationLedger
import ru.forum.adbfastboottool.engine.operation.OperationProgressSample

/** Owns exactly one open stream. Cancellation may close it concurrently with a blocked read. */
internal class OpenLocalHashFile(
    val stream: InputStream,
    val declaredBytes: Long?,
    private val onClosed: (OpenLocalHashFile) -> Unit = {},
) : Closeable {
    init { require(declaredBytes == null || declaredBytes >= 0L) }
    private var closed = false

    // Worker only. If a cancellation worker owns close, completion waits for it.
    // Do not hold this monitor across stream.read(): close must be able to unblock it.
    @Synchronized override fun close() {
        if (!closed) {
            closed = true
            try { stream.close() } finally { onClosed(this) }
        }
    }
}

internal data class LocalFileHashResult(
    val bytes: Long,
    val sha256: String,
    val comparison: Comparison,
) {
    enum class Comparison { COMPUTED, MATCH, MISMATCH }
}

internal enum class LocalFileHashProblem {
    SOURCE_UNAVAILABLE, SOURCE_READ_FAILED, LENGTH_MISMATCH, BYTE_COUNT_OVERFLOW, JOURNAL, BUSY
}

internal class LocalFileHashFailure(
    val problem: LocalFileHashProblem,
    val bytes: Long? = null,
    val declaredBytes: Long? = null,
    cause: Throwable? = null,
) : IOException(problem.name, cause)

/**
 * Explicit local read only, no staging, seeking, remote transport or replay. The caller owns
 * admission/lifetime and supplies the same process-owned ledger as other typed operations.
 * A digest is returned only after EOF, closing the source, and durable evidence publication.
 */
internal class LocalFileHashOperation(
    private val ledger: OperationLedger,
    private val monotonicNanos: () -> Long = System::nanoTime,
) {
    /** Optional durable stop request; call on a worker, not while holding admission. */
    fun recordCancelRequest(operationId: String): Boolean {
        val key = ledger.snapshot()?.takeIf {
            it.key.operationId == operationId && it.kind == OperationKind.FILE_HASH
        }?.key ?: return false
        return journal { ledger.requestCancel(key) }
    }

    fun run(
        operationId: String,
        processSessionId: String,
        expectedSha256: String?,
        open: () -> OpenLocalHashFile,
        requireCurrent: () -> Unit,
        onProgress: (OperationProgressSample) -> Unit = {},
    ): LocalFileHashResult {
        val expected = expectedSha256?.let(::parseExpectedSha256)
        val key = AttemptKey(operationId, UUID.randomUUID().toString(), processSessionId, 0L)
        requireCurrent()
        if (!journal { ledger.beginRead(key, OperationKind.FILE_HASH) })
            throw LocalFileHashFailure(LocalFileHashProblem.BUSY)

        try {
            requireCurrent()
            if (!journal { ledger.record(key, 0, OperationFact.ITEM_STARTED) }) {
                if (ledger.snapshot()?.let { it.key == key && it.cancelRequested } == true)
                    throw CancellationException("File hash cancelled before opening")
                throw LocalFileHashFailure(LocalFileHashProblem.JOURNAL)
            }
            requireCurrent()
            val source = try {
                open()
            } catch (e: IOException) {
                throw LocalFileHashFailure(LocalFileHashProblem.SOURCE_UNAVAILABLE, cause = e)
            } catch (e: SecurityException) {
                throw LocalFileHashFailure(LocalFileHashProblem.SOURCE_UNAVAILABLE, cause = e)
            }
            fun sample(bytes: Long, total: Long?, elapsed: Long) {
                if (ledger.sample(key, 0, bytes, total, elapsed)) ledger.progress()?.let(onProgress)
            }
            val hash = source.use { read(it, requireCurrent, ::sample) }
            requireCurrent()
            sample(hash.bytes, hash.bytes, hash.elapsedMillis)
            requireCurrent()
            if (!journal { ledger.completeHash(key, hash.bytes, hash.sha256, expected) }) {
                if (ledger.snapshot()?.let { it.key == key && it.cancelRequested } == true)
                    throw CancellationException("File hash cancelled before receipt")
                throw LocalFileHashFailure(LocalFileHashProblem.JOURNAL)
            }
            val comparison = when {
                expected == null -> LocalFileHashResult.Comparison.COMPUTED
                expected == hash.sha256 -> LocalFileHashResult.Comparison.MATCH
                else -> LocalFileHashResult.Comparison.MISMATCH
            }
            return LocalFileHashResult(hash.bytes, hash.sha256, comparison)
        } catch (error: Exception) {
            if (error is LocalFileHashFailure && error.problem == LocalFileHashProblem.JOURNAL) throw error
            // A cancellation can surface as an IOException when another worker closes the
            // SAF stream. Verify the operation fence again before classifying it as a failure.
            val cancelled = error as? CancellationException ?: try {
                requireCurrent()
                null
            } catch (cause: CancellationException) {
                cause
            }
            try {
                if (cancelled != null) {
                    checkFact(journal { ledger.requestCancel(key) } ||
                        ledger.snapshot()?.let { it.key == key && it.cancelRequested } == true)
                    checkFact(journal { ledger.record(key, 0, OperationFact.CANCELLED) })
                } else {
                    checkFact(journal { ledger.record(key, 0, OperationFact.FAILED) })
                }
            } catch (failure: LocalFileHashFailure) {
                failure.addSuppressed(error)
                throw failure
            }
            if (cancelled != null) throw cancelled
            if (error is LocalFileHashFailure) throw error
            if (error is IOException || error is SecurityException)
                throw LocalFileHashFailure(LocalFileHashProblem.SOURCE_READ_FAILED, cause = error)
            throw error
        }
    }

    private data class Digest(val bytes: Long, val sha256: String, val elapsedMillis: Long)

    private fun read(
        source: OpenLocalHashFile,
        requireCurrent: () -> Unit,
        progress: (bytes: Long, total: Long?, elapsedMillis: Long) -> Unit,
    ): Digest {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_BYTES)
        val started = monotonicNanos()
        val declared = source.declaredBytes
        var processed = 0L
        while (true) {
            requireCurrent()
            var got = source.stream.read(buffer, 0, buffer.size)
            requireCurrent()
            if (got < -1 || got > buffer.size) throw IOException("Invalid stream read count")
            if (got == 0) {
                // A provider may produce a zero-length bulk read. Do not interpret it as
                // EOF or loop forever without advancing; retry only one byte.
                val single = source.stream.read()
                requireCurrent()
                if (single !in -1..255) throw IOException("Invalid stream byte")
                if (single == -1) break
                buffer[0] = single.toByte()
                got = 1
            }
            if (got == -1) break
            if (processed > Long.MAX_VALUE - got)
                throw LocalFileHashFailure(LocalFileHashProblem.BYTE_COUNT_OVERFLOW)
            processed += got
            if (declared != null && processed > declared)
                throw LocalFileHashFailure(LocalFileHashProblem.LENGTH_MISMATCH, processed, declared)
            hash.update(buffer, 0, got)
            // Do not display 100% before the actual EOF and final checks.
            if (processed != declared) progress(processed, declared, elapsedMillis(started))
        }
        if (declared != null && processed != declared)
            throw LocalFileHashFailure(LocalFileHashProblem.LENGTH_MISMATCH, processed, declared)
        requireCurrent()
        return Digest(processed, hex(hash.digest()), elapsedMillis(started))
    }

    private fun elapsedMillis(started: Long): Long =
        (monotonicNanos() - started).coerceAtLeast(0L) / 1_000_000L

    private inline fun <T> journal(block: () -> T): T = try {
        block()
    } catch (error: OperationJournalException) {
        throw LocalFileHashFailure(LocalFileHashProblem.JOURNAL, cause = error)
    }

    private fun checkFact(recorded: Boolean) {
        if (!recorded) throw LocalFileHashFailure(LocalFileHashProblem.JOURNAL)
    }

    companion object {
        const val BUFFER_BYTES = 64 * 1024
        private const val HEX = "0123456789abcdef"

        fun parseExpectedSha256(input: String): String? {
            val value = input.trim()
            if (value.isEmpty()) return null
            require(value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                "Expected SHA-256 must contain exactly 64 hexadecimal digits"
            }
            return value.lowercase()
        }

        private fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
            for (byte in bytes) {
                val value = byte.toInt() and 0xff
                append(HEX[value ushr 4])
                append(HEX[value and 0xf])
            }
        }
    }
}
