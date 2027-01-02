package ru.forum.adbfastboottool

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import ru.forum.adbfastboottool.engine.operation.OperationEventJournal
import ru.forum.adbfastboottool.engine.operation.OperationJournalException
import ru.forum.adbfastboottool.engine.operation.OperationJournalFailure
import ru.forum.adbfastboottool.engine.operation.OperationJournalRead
import ru.forum.adbfastboottool.engine.operation.OperationJournalStatus
import ru.forum.adbfastboottool.engine.operation.OperationLedger

/**
 * One process-owned writer, possibly reopened after process death. All cooperating instances
 * take the non-replaced .owner lock across lookup, full validation and atomic replacement.
 * The old NFJE frame layout remains readable: there is no destructive startup conversion.
 * Bounded history is evidence, never authority to run an operation.
 */
internal class RetainedOperationEventJournal(
    file: File,
    private val limits: FileOperationEventJournal.Limits = FileOperationEventJournal.Limits(),
    private val keepCompleted: Int = 64,
    private val syncSnapshot: (FileChannel) -> Unit = { it.force(true) },
) : OperationEventJournal {
    private val path = file.absoluteFile.toPath().normalize()
    private val marker = path.resolveSibling("${path.fileName}.owner")
    private val stage = path.resolveSibling("${path.fileName}.compact")
    private fun newLog() = FileOperationEventJournal(path.toFile(), limits) { it.force(true) }
        .also { it.cacheValidatedTail = true }
    private var log = newLog()

    init { require(keepCompleted >= 1) }

    @Synchronized
    override fun read(): OperationJournalRead = try {
        withOwner(createData = false) { log.read() }
    } catch (e: OperationJournalException) {
        OperationJournalRead(emptyList(), OperationJournalStatus.UNAVAILABLE, e.reason)
    }

    @Synchronized
    override fun append(payload: ByteArray) {
        if (payload.size !in 1..limits.payloadBytes) throw OperationJournalException(OperationJournalFailure.INVALID_PAYLOAD)
        val immutable = payload.copyOf()
        withOwner(createData = true) {
            try {
                log.append(immutable)
            } catch (full: OperationJournalException) {
                if (full.reason != OperationJournalFailure.CAPACITY) throw full
                // Re-scan all frames *and* validate the entire event sequence before discarding
                // any completed read. A corrupt file is evidence, not available scratch space.
                val original = log.read()
                val kept = OperationLedger.retainedRecords(original, keepCompleted)
                // Submit the incoming record in the same commit, so compaction never leaves a
                // durable prefix with the old history gone and the new record absent on ENOSPC.
                try {
                    FileChannel.open(stage, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                        StandardOpenOption.TRUNCATE_EXISTING).use {
                        FileOperationEventJournal.writeSnapshot(it, kept + listOf(immutable), limits, syncSnapshot)
                    }
                    // No non-atomic fallback, no window in which the authoritative path is absent.
                    Files.move(stage, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    try { Files.deleteIfExists(stage) } catch (_: IOException) { /* non-authoritative; reused next compaction */ }
                }
                log = newLog()
                syncParent()
            }
        }
    }

    private inline fun <T> withOwner(createData: Boolean, block: () -> T): T {
        try {
            Files.createDirectories(path.parent)
            FileChannel.open(marker, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE).use { owner ->
                (owner.tryLock() ?: throw OperationJournalException(OperationJournalFailure.IO)).use {
                    val size = try { Files.size(path) } catch (_: NoSuchFileException) { -1L }
                    var nonempty = false
                    when (owner.size()) {
                        0L -> {
                            if (size >= 0L) {
                                if (!Files.isRegularFile(path) || size == 0L) throw OperationJournalException(OperationJournalFailure.IO)
                                // Don't anchor an obstructing path or alter legacy corruption.
                                // Recovery still returns its confirmed historical prefix.
                                val existing = log.read()
                                if (existing.status != OperationJournalStatus.CLEAN) {
                                    if (!createData) return block()
                                    throw OperationJournalException(existing.failure ?: OperationJournalFailure.IO)
                                }
                            }
                            if (createData && size < 0L) {
                                // Install header before marking initialization; a process death
                                // between the two leaves a readable, empty v1 journal.
                                FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use {
                                    FileOperationEventJournal.writeSnapshot(it, emptyList(), limits) { channel -> channel.force(true) }
                                }
                            }
                            if (size >= 0L || createData) {
                                val b = ByteBuffer.wrap(MARKER)
                                while (b.hasRemaining()) if (owner.write(b) <= 0) throw IOException("Incomplete owner marker")
                                if (size > FileOperationEventJournal.HEADER_BYTES) {
                                    markNonempty(owner) // Adopt a validated preexisting receipt.
                                    nonempty = true
                                } else {
                                    owner.force(true)
                                }
                                syncParent()
                            }
                        }
                        MARKER.size.toLong(), MARKER.size + 1L -> {
                            val b = ByteBuffer.allocate(owner.size().toInt())
                            while (b.hasRemaining()) if (owner.read(b) <= 0) throw IOException("Incomplete owner marker")
                            val bytes = b.array()
                            nonempty = bytes.size > MARKER.size
                            if (!MARKER.indices.all { MARKER[it] == bytes[it] } ||
                                (nonempty && bytes.last() != NONEMPTY) || size <= 0L ||
                                (nonempty && size == FileOperationEventJournal.HEADER_BYTES.toLong())) {
                                throw OperationJournalException(OperationJournalFailure.IO)
                            }
                        }
                        else -> throw OperationJournalException(OperationJournalFailure.IO)
                    }
                    val result = block()
                    // An interrupted first append may leave a valid non-empty log before its
                    // marker flag. Seal that evidence when freshly validated, not only on writes.
                    val recoveredFirst = result is OperationJournalRead &&
                        result.status == OperationJournalStatus.CLEAN && size > FileOperationEventJournal.HEADER_BYTES
                    if (!nonempty && (createData || recoveredFirst)) markNonempty(owner)
                    return result
                }
            }
        } catch (e: IOException) {
            throw OperationJournalException(OperationJournalFailure.IO, e)
        } catch (e: SecurityException) {
            throw OperationJournalException(OperationJournalFailure.IO, e)
        } catch (e: OverlappingFileLockException) {
            throw OperationJournalException(OperationJournalFailure.IO, e)
        }
    }

    private fun markNonempty(owner: FileChannel) {
        owner.position(MARKER.size.toLong())
        if (owner.write(ByteBuffer.wrap(byteArrayOf(NONEMPTY))) != 1) throw IOException("Incomplete receipt marker")
        owner.force(true)
    }

    // Some Android filesystems/providers cannot force directory FDs. Process-death atomicity
    // of rename does not depend on this; sudden power loss there remains a separate limitation.
    private fun syncParent() {
        try { FileChannel.open(path.parent, StandardOpenOption.READ).use { it.force(true) } }
        catch (_: IOException) { /* directory fsync not supported on all app-private storage */ }
        catch (_: UnsupportedOperationException) { /* no directory channel */ }
    }

    private companion object {
        const val NONEMPTY: Byte = 1
        val MARKER = byteArrayOf(0x4e, 0x46, 0x4f, 0x31) // NFO1
    }
}
