package ru.forum.adbfastboottool

import java.io.File
import java.io.OutputStream

internal object FastbootFetchPolicy {
    fun dataSize(reply: String, expected: Long?): Long? {
        if (reply.length != 8 || reply.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) return null
        val size = reply.toLongOrNull(16) ?: return null
        return size.takeIf { it > 0L && (expected == null || it == expected) }
    }

    /** Never publish an unbounded response as a complete partition backup. */
    fun saveVerified(partition: String, rawSize: String?, maxFetch: Long?, target: File,
        cancelled: () -> Boolean, log: (String) -> Unit,
        receive: (String, OutputStream, Long, Long, Long) -> Long?): Boolean {
        val total = rawSize?.let { runCatching { FastbootHostSyntax.hexSize(it) }.getOrNull() }
        if (total == null) {
            log("Cannot verify partition-size:$partition ($rawSize); previous backup unchanged.")
            return false
        }
        val limit = maxFetch?.takeIf { it > 0 }?.coerceAtMost(FastbootDownloadSizePolicy.WIRE_MAX_BYTES)
        if (limit == null && total > FastbootDownloadSizePolicy.WIRE_MAX_BYTES) {
            log("Partition exceeds a single DATA packet and the peer supplied no fetch chunk limit.")
            return false
        }
        val part = FilePublication.temporarySibling(target)
        try {
            part.outputStream().use { out ->
                var offset = 0L
                while (offset < total) {
                    if (cancelled()) return false
                    val count = minOf(limit ?: total, total - offset)
                    // Match desktop fastboot: range numbers explicitly carry the hexadecimal radix.
                    val command = if (limit == null) "fetch:$partition" else
                        "fetch:$partition:0x${offset.toString(16).padStart(8, '0')}:0x${count.toString(16).padStart(8, '0')}"
                    val received = receive(command, out, offset, total, count)
                    if (received != count) {
                        log("Incomplete fetch at $offset: expected $count bytes, received $received.")
                        return false
                    }
                    offset += count
                }
                out.fd.sync()
            }
            if (cancelled() || part.length() != total) return false
            FilePublication.replace(part, target)
            return true
        } finally {
            if (part.exists() && part.length() > 0L) log("Incomplete fetch retained: ${part.absolutePath}")
            if (part.exists() && part.length() == 0L) part.delete()
        }
    }
}
