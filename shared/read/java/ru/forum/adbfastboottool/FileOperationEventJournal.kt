package ru.forum.adbfastboottool

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.zip.CRC32
import ru.forum.adbfastboottool.engine.operation.OperationEventJournal
import ru.forum.adbfastboottool.engine.operation.OperationJournalException
import ru.forum.adbfastboottool.engine.operation.OperationJournalFailure
import ru.forum.adbfastboottool.engine.operation.OperationJournalRead
import ru.forum.adbfastboottool.engine.operation.OperationJournalStatus

/**
 * Single app-private log. A header identifies the format; each frame stores length, CRC32,
 * then its payload. The CRC detects accidental damage, not intentional tampering.
 *
 * One instance serializes calls within the owner process. File locks prevent another process
 * from interleaving records or reading a half-written frame. Contention fails closed rather
 * than blocking recovery indefinitely. Never share this file with file providers or writers
 * that do not honor this contract.
 *
 * A partial/corrupt log is not truncated, replaced, or resumed. The caller decides retention
 * and the policy for a recovered prefix. Force gives process-restart durability; this does not
 * promise battery-power-loss durability of the directory entry on every filesystem.
 */
internal class FileOperationEventJournal(
    file: File,
    private val limits: Limits,
    private val force: (FileChannel) -> Unit,
) : OperationEventJournal {
    constructor(file: File) : this(file, Limits(), { it.force(true) })

    internal data class Limits(
        val bytes: Long = 4L * 1024 * 1024,
        val records: Int = 8192,
        val payloadBytes: Int = 16 * 1024,
    ) {
        init {
            require(bytes in (HEADER_BYTES + FRAME_BYTES + 1L)..(4L * 1024 * 1024))
            require(records in 1..8192)
            require(payloadBytes in 1..16 * 1024)
        }
    }

    private val path = file.absoluteFile.toPath().normalize()
    private var uncertainAppendOffset: Long? = null
    // Opt-in only for an owner with a stable external lock that spans atomic path replacements.
    // read() always verifies the complete CRC chain; same-size changes outside the ownership
    // protocol may only be discovered by read()/reopen/maintenance, not the next hot append.
    internal var cacheValidatedTail: Boolean = false
    private data class Stamp(val key: Any?, val size: Long, val modified: FileTime)
    private var cursor: Pair<Stamp, Int>? = null
    private fun stamp(size: Long): Stamp? = if (!cacheValidatedTail) null else try {
        val a = Files.readAttributes(path, BasicFileAttributes::class.java)
        if (a.fileKey() == null || a.size() != size) null else Stamp(a.fileKey(), size, a.lastModifiedTime())
    } catch (_: IOException) {
        null // Optional optimization; never convert a successful force into a failed append.
    } catch (_: UnsupportedOperationException) {
        null
    }
    private fun remember(size: Long, count: Int) {
        cursor = stamp(size)?.let { it to count }
    }

    @Synchronized
    override fun append(payload: ByteArray) {
        if (payload.size !in 1..limits.payloadBytes) {
            throw OperationJournalException(OperationJournalFailure.INVALID_PAYLOAD)
        }
        if (uncertainAppendOffset != null) throw OperationJournalException(OperationJournalFailure.IO)
        val immutablePayload = payload.copyOf()
        try {
            Files.createDirectories(path.parent)
            FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE).use { channel ->
                (channel.tryLock() ?: throw OperationJournalException(OperationJournalFailure.IO)).use {
                    val size = channel.size()
                    val currentStamp = stamp(size)
                    val scan = cursor?.takeIf { currentStamp != null && it.first == currentStamp }?.let { Scan(it.second) }
                        ?: scan(channel, size, null)
                    cursor = null
                    scan.failure?.let { throw OperationJournalException(it) }
                    val headerBytes = if (size == 0L) HEADER_BYTES else 0
                    if (scan.count == limits.records || size + headerBytes + FRAME_BYTES + immutablePayload.size > limits.bytes) {
                        throw OperationJournalException(OperationJournalFailure.CAPACITY)
                    }
                    channel.position(size)
                    // Any exception from this point until force is uncertain: do not append
                    // more events or advertise a clean in-process read after that exception.
                    uncertainAppendOffset = size
                    if (headerBytes != 0) writeFully(channel, header())
                    writeFrame(channel, immutablePayload)
                    force(channel)
                    uncertainAppendOffset = null
                    remember(channel.size(), scan.count + 1)
                }
            }
        } catch (error: OperationJournalException) {
            throw error
        } catch (error: IOException) {
            throw OperationJournalException(OperationJournalFailure.IO, error)
        } catch (error: SecurityException) {
            throw OperationJournalException(OperationJournalFailure.IO, error)
        } catch (error: OverlappingFileLockException) {
            throw OperationJournalException(OperationJournalFailure.IO, error)
        }
    }

    @Synchronized
    override fun read(): OperationJournalRead {
        val records = mutableListOf<ByteArray>()
        return try {
            FileChannel.open(path, StandardOpenOption.READ).use { channel ->
                val lock = channel.tryLock(0L, Long.MAX_VALUE, true)
                    ?: return result(records, OperationJournalFailure.IO)
                lock.use {
                    val size = channel.size()
                    val uncertain = uncertainAppendOffset
                    // A complete frame can remain visible in page cache after force
                    // fails. Do not include those bytes in the durable prefix.
                    val check = scan(channel, minOf(size, uncertain ?: size), records)
                    if (check.failure == null && uncertain == null) remember(size, check.count) else cursor = null
                    result(records, check.failure ?: OperationJournalFailure.IO.takeIf { uncertain != null })
                }
            }
        } catch (_: NoSuchFileException) {
            result(records, OperationJournalFailure.IO.takeIf { uncertainAppendOffset != null })
        } catch (_: IOException) {
            result(records, OperationJournalFailure.IO)
        } catch (_: SecurityException) {
            result(records, OperationJournalFailure.IO)
        } catch (_: OverlappingFileLockException) {
            result(records, OperationJournalFailure.IO)
        }
    }

    private data class Scan(val count: Int, val failure: OperationJournalFailure? = null)

    private fun scan(channel: FileChannel, size: Long, records: MutableList<ByteArray>?): Scan {
        if (size == 0L) return Scan(0)
        if (size < HEADER_BYTES) return Scan(0, OperationJournalFailure.TRUNCATED)
        channel.position(0L)
        // The channel/lock remains owned by the caller. Buffer the scan so a long log
        // needs block reads rather than two syscalls per already-durable frame.
        val input = DataInputStream(BufferedInputStream(Channels.newInputStream(channel), 32 * 1024))
        if (input.readInt() != MAGIC) return Scan(0, OperationJournalFailure.INVALID_FORMAT)
        if (input.readInt() != VERSION) return Scan(0, OperationJournalFailure.UNSUPPORTED_VERSION)
        var count = 0
        var position = HEADER_BYTES.toLong()
        val payload = ByteArray(limits.payloadBytes)
        val checksum = CRC32()
        while (position < size) {
            if (count >= limits.records || position + FRAME_BYTES + 1 > limits.bytes) {
                return Scan(count, OperationJournalFailure.CAPACITY)
            }
            if (size - position < FRAME_BYTES) return Scan(count, OperationJournalFailure.TRUNCATED)
            val length = input.readInt()
            val expected = input.readInt()
            if (length !in 1..limits.payloadBytes) return Scan(count, OperationJournalFailure.INVALID_FORMAT)
            position += FRAME_BYTES + length
            if (position > limits.bytes) return Scan(count, OperationJournalFailure.CAPACITY)
            if (position > size) return Scan(count, OperationJournalFailure.TRUNCATED)
            input.readFully(payload, 0, length)
            checksum.reset()
            checksum.update(payload, 0, length)
            if (checksum.value.toInt() != expected) return Scan(count, OperationJournalFailure.CHECKSUM)
            records?.add(payload.copyOf(length))
            count++
        }
        return Scan(count)
    }

    private fun result(
        records: List<ByteArray>,
        failure: OperationJournalFailure?,
    ): OperationJournalRead = OperationJournalRead(records, when (failure) {
        null -> OperationJournalStatus.CLEAN
        OperationJournalFailure.IO -> OperationJournalStatus.UNAVAILABLE
        OperationJournalFailure.UNSUPPORTED_VERSION -> OperationJournalStatus.UNSUPPORTED
        else -> OperationJournalStatus.CORRUPT
    }, failure)

    internal companion object {
        /** A complete replacement written to a private, non-authoritative staging path.
         * Its caller may rename it over the original only after this function returns. */
        fun writeSnapshot(channel: FileChannel, records: List<ByteArray>, limits: Limits, sync: (FileChannel) -> Unit) {
            var bytes = HEADER_BYTES.toLong()
            if (records.size > limits.records) throw OperationJournalException(OperationJournalFailure.CAPACITY)
            for (record in records) {
                if (record.size !in 1..limits.payloadBytes) throw OperationJournalException(OperationJournalFailure.INVALID_PAYLOAD)
                bytes += FRAME_BYTES + record.size
            }
            if (bytes > limits.bytes) throw OperationJournalException(OperationJournalFailure.CAPACITY)
            writeFully(channel, header())
            for (record in records) writeFrame(channel, record)
            sync(channel)
        }

        private fun writeFrame(channel: FileChannel, payload: ByteArray) {
            val frameHeader = ByteBuffer.allocate(FRAME_BYTES)
                .putInt(0, payload.size)
                .putInt(Int.SIZE_BYTES, crc(payload, payload.size))
            writeFully(channel, frameHeader)
            writeFully(channel, ByteBuffer.wrap(payload))
        }

        private fun header(): ByteBuffer = ByteBuffer.allocate(HEADER_BYTES)
            .putInt(0, MAGIC)
            .putInt(Int.SIZE_BYTES, VERSION)

        private fun crc(bytes: ByteArray, length: Int): Int = CRC32().run {
            update(bytes, 0, length)
            value.toInt()
        }

        private fun writeFully(channel: FileChannel, buffer: ByteBuffer) {
            while (buffer.hasRemaining()) {
                if (channel.write(buffer) <= 0) throw IOException("Incomplete operation journal write")
            }
        }

        const val MAGIC = 0x4e464a45 // NFJE
        const val VERSION = 1
        const val HEADER_BYTES = 8
        const val FRAME_BYTES = 8
    }
}
