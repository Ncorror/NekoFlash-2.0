package ru.forum.adbfastboottool

import java.security.MessageDigest

/**
 * Pure policy for the large-file ADB Pull fallback used on normal Android.
 *
 * The fallback never retries a failed ADB packet. It checkpoints only fully
 * received byte ranges, so a later manually reconnected transport can resume
 * from the last durable range without publishing a partial destination file.
 */
internal object AdbCheckpointedPullPolicy {
    const val RANGE_BYTES: Int = 256 * 1024
    const val MIN_FILE_BYTES: Long = 16L * 1024L * 1024L

    // 256 KiB remains the on-disk alignment of checkpoints from older builds.
    // Establish the first one quickly, then amortize shell OPEN/dd/EXIT and fsync.
    const val WINDOW_BYTES: Int = 4 * 1024 * 1024
    const val REMOTE_BLOCK_BYTES: Int = 64 * 1024

    fun usbInputLimit(sdk: Int): Int = if (sdk >= 28) 64 * 1024 else 16 * 1024

    data class Range(val offset: Long, val length: Int)

    fun shouldUse(isDeviceMode: Boolean, supportsShellV2: Boolean, fileSize: Long): Boolean =
        isDeviceMode && supportsShellV2 && fileSize >= MIN_FILE_BYTES

    fun nextRange(totalBytes: Long, committedBytes: Long, wireless: Boolean = false): Range? {
        require(totalBytes >= 0L)
        require(committedBytes >= 0L)
        require(committedBytes <= totalBytes)
        if (committedBytes == totalBytes) return null
        val remaining = totalBytes - committedBytes
        // Peer TCP delayed ACK/Nagle can penalize long uninterrupted shell streams.
        // On Wi-Fi keep the proven cadence; select by transport, never switch mid-operation.
        val span = if (wireless || committedBytes == 0L) RANGE_BYTES.toLong()
            else WINDOW_BYTES.toLong() - committedBytes % WINDOW_BYTES
        return Range(committedBytes, minOf(remaining, span).toInt())
    }

    fun isValidCheckpointLength(totalBytes: Long, checkpointBytes: Long): Boolean {
        if (totalBytes < 0L || checkpointBytes < 0L || checkpointBytes > totalBytes) return false
        if (checkpointBytes == totalBytes) return true
        return checkpointBytes % RANGE_BYTES.toLong() == 0L
    }

    fun parseSha256Sum(output: String): String? {
        val match = Regex("""(?i)^\s*([0-9a-f]{64})(?:\s|$)""").find(output) ?: return null
        return match.groupValues[1].lowercase()
    }

    fun checkpointFileName(
        localAbsolutePath: String,
        remotePath: String,
        size: Long,
        mtime: Long,
        remoteSha256: String
    ): String {
        require(Regex("""(?i)^[0-9a-f]{64}$""").matches(remoteSha256))
        val identity = buildString {
            append(localAbsolutePath).append('\u0000')
            append(remotePath).append('\u0000')
            append(size).append('\u0000')
            append(mtime).append('\u0000')
            append(remoteSha256.lowercase())
        }.toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256").digest(identity)
            .joinToString("") { "%02x".format(it) }
        return ".nekoflash-pull-${digest.take(24)}.part"
    }
}
