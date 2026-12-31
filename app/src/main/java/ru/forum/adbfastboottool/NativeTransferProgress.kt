package ru.forum.adbfastboottool

/** Pure, confirmed-byte based progress math shared by Native USBFS UI and tests. */
object NativeTransferProgress {
    data class Metrics(
        val confirmedBytes: Long,
        val totalBytes: Long,
        val elapsedMs: Long,
        val percent: Int,
        val averageBytesPerSecond: Double,
        val etaMs: Long?
    )

    fun calculate(confirmedBytes: Long, totalBytes: Long, elapsedMs: Long): Metrics {
        val safeTotal = totalBytes.coerceAtLeast(0L)
        val confirmed = if (safeTotal > 0L) confirmedBytes.coerceIn(0L, safeTotal) else 0L
        val elapsed = elapsedMs.coerceAtLeast(0L)
        val percent = when {
            safeTotal <= 0L -> 0
            confirmed >= safeTotal -> 100
            else -> ((confirmed.toDouble() / safeTotal.toDouble()) * 100.0)
                .toInt()
                .coerceIn(0, 99)
        }
        val average = if (elapsed > 0L && confirmed > 0L) confirmed * 1000.0 / elapsed.toDouble() else 0.0
        val remaining = (safeTotal - confirmed).coerceAtLeast(0L)
        val eta = if (safeTotal <= 0L) null else if (remaining == 0L) 0L else if (average > 1.0) {
            ((remaining / average) * 1000.0).toLong().coerceAtLeast(0L)
        } else null
        return Metrics(confirmed, safeTotal, elapsed, percent, average, eta)
    }

}
