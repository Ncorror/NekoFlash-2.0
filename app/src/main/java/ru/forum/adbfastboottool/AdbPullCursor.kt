package ru.forum.adbfastboottool

import java.io.EOFException
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption

/** The length of an interrupted write can look exactly like a valid legacy checkpoint.
 * Persist a committed offset before appending, then advance only after the remote receipt and
 * the file fsync. A process kill at any instruction leaves either the old or the new cursor.
 * Its filename inherits the data checkpoint's full remote digest/size/mtime/path identity. */
internal class AdbPullCursor(part: File, private val size: Long, private val onSync: () -> Unit = {}) {
    internal val file = File(part.parentFile, part.name + ".cursor")
    private val stage = File(part.parentFile, part.name + ".cursor-new")

    /** Without a cursor this is an untouched legacy part; install its cursor BEFORE any write.
     * Invalid/truncated metadata is never interpreted as an old-format file. */
    fun recover(physicalLength: Long): Long {
        Files.deleteIfExists(stage.toPath())
        val saved = try {
            val bytes = ByteBuffer.allocate(16)
            FileChannel.open(file.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { ch ->
                if (ch.size() != bytes.capacity().toLong()) return@use -1L
                while (bytes.hasRemaining()) if (ch.read(bytes) <= 0) throw EOFException("Incomplete ADB Pull cursor")
                val value = bytes.getLong(0)
                if (bytes.getLong(8) == value.inv()) value else -1L
            }
        } catch (_: NoSuchFileException) {
            null
        }
        val value = saved ?: physicalLength
        val safe = if (value <= physicalLength && AdbCheckpointedPullPolicy.isValidCheckpointLength(size, value)) value else 0L
        if (saved != safe) persist(safe)
        return safe
    }

    fun persist(value: Long) {
        require(AdbCheckpointedPullPolicy.isValidCheckpointLength(size, value))
        val bytes = ByteBuffer.allocate(16).putLong(0, value).putLong(8, value.inv())
        var ownsStage = false
        try {
            FileChannel.open(stage.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS).use { ch ->
                ownsStage = true
                while (bytes.hasRemaining()) if (ch.write(bytes) <= 0) throw IOException("Incomplete ADB Pull cursor write")
                ch.force(true)
                onSync()
            }
            FilePublication.replace(stage, file)
        } catch (e: Exception) {
            if (ownsStage) {
                try { Files.deleteIfExists(stage.toPath()) } catch (cleanup: Exception) { e.addSuppressed(cleanup) }
            }
            throw e
        }
    }

    fun clear() { Files.deleteIfExists(file.toPath()) }
}

/** Ranges are remote-command transactions; a cursor is a recovery boundary. Avoid one
 * second forced metadata write per small Wi-Fi helper. On handled interruption publish the
 * last fully received and data-synced range, never the number of bytes merely seen on the wire. */
internal class AdbPullCommitWindow(
    initial: Long,
    private val total: Long,
    private val wireless: Boolean,
    private val persist: (Long) -> Unit
) {
    var synced: Long = initial
        private set
    var saved: Long = initial
        private set
    private var cursorFailure = false

    /** Call only after a complete, exact, successful helper. Cancellation during sync must
     * not advance a cursor before it returns, nor discard the receipt after a successful sync. */
    fun accept(end: Long, syncData: () -> Unit) {
        require(end in (synced + 1)..total)
        syncData()
        // 15 x 256 KiB keeps even the just-before-cursor crash strictly below 4 MiB on Wi-Fi.
        val stride = AdbCheckpointedPullPolicy.WINDOW_BYTES - AdbCheckpointedPullPolicy.RANGE_BYTES
        if (!wireless || end == total || saved == 0L || end - saved >= stride) save(end)
        synced = end
    }

    /** If a mandatory cursor update failed, its outcome may be uncertain. Do not retry or
     * pretend that a newer known checkpoint exists; next run validates cursor vs file length. */
    fun retainOnStop() {
        if (!cursorFailure && saved != synced) save(synced)
    }

    private fun save(end: Long) {
        try {
            persist(end)
        } catch (e: IOException) {
            cursorFailure = true
            throw e
        }
        saved = end
    }
}
