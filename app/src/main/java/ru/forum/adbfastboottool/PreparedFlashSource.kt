package ru.forum.adbfastboottool

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * A URI or workspace pathname can be replaced, and even a pinned external fd can be
 * modified in place. Copy once, then validate and send only the private snapshot.
 * Unlink immediately: low-memory process death, cancellation and ENOSPC cannot leave
 * a large named image behind; close releases the blocks. No public/imported file is touched.
 */
internal class PreparedFlashSource private constructor(
    val displayName: String,
    private val pinned: RandomAccessFile,
    val image: FastbootFlashImage
) : Closeable {
    val sizeBytes get() = pinned.length()
    val fileDescriptor get() = pinned.fd
    val channel: FileChannel get() = pinned.channel
    override fun close() = pinned.close()

    companion object {
        fun prepare(displayName: String, cache: File, deviceMax: Long?, sparseLimit: Long,
            expectedSizeBytes: Long?, checkCancelled: () -> Unit,
            open: () -> FirmwareSource.Opened): PreparedFlashSource {
            checkCancelled()
            val temp = File.createTempFile("flash-snapshot-", ".part", cache)
            var pinned: RandomAccessFile? = null
            var committed = false
            try {
                val snapshot = RandomAccessFile(temp, "rw")
                pinned = snapshot
                check(temp.delete()) { "Could not unlink private flash snapshot" }
                open().use { source ->
                    val size = source.sizeBytes
                    require(size > 0 && (expectedSizeBytes == null || size == expectedSizeBytes)) {
                        "Source size changed or empty: expected=$expectedSizeBytes, actual=$size"
                    }
                    require(hasImmediateSparseSpace(cache, size)) {
                        "Not enough private storage to validate $displayName: need $size bytes"
                    }
                    var offset = 0L
                    val buffer = ByteArray(minOf(256L * 1024, size).toInt())
                    while (offset < size) {
                        checkCancelled()
                        val remaining = size - offset
                        val block = if (remaining >= buffer.size) buffer else ByteArray(remaining.toInt())
                        source.readFullyAt(offset, block)
                        snapshot.write(block)
                        offset += block.size
                    }
                }
                checkCancelled()
                val opened = object : FirmwareSource.Opened {
                    override val sizeBytes = snapshot.length()
                    override fun readFullyAt(offset: Long, target: ByteArray) {
                        val bytes = ByteBuffer.wrap(target)
                        var pos = offset
                        while (bytes.hasRemaining()) {
                            val n = snapshot.channel.read(bytes, pos)
                            check(n > 0) { "Private flash snapshot ended unexpectedly" }
                            pos += n
                        }
                    }
                    // PreparedFlashSource owns the handle until every target and response is done.
                    override fun close() = Unit
                }
                val image = FastbootFlashImage.prepare(opened, deviceMax, sparseLimit, checkCancelled)
                if (image.needsResparse) require(hasImmediateSparseSpace(cache, image.largestPartBytes)) {
                    "Not enough temporary storage for a sparse packet: need ${image.largestPartBytes} bytes"
                }
                return PreparedFlashSource(displayName, snapshot, image).also { committed = true }
            } finally {
                if (!committed) pinned?.close()
                if (temp.exists()) temp.delete()
            }
        }
    }
}
