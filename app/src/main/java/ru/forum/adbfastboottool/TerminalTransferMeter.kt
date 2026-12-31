package ru.forum.adbfastboottool

import java.util.Locale

/** One meter per terminal command (never global to the connection). Worker updates counters,
 * UI samples at its normal 200 ms cadence. No formatter or LiveData post in the DATA loop.
 */
internal class TerminalTransferMeter {
    private var current: AdbTransferProgress? = null
    private var startMs = 0L
    private var startBytes = 0L
    private var advancedMs = 0L

    @Synchronized fun accept(next: AdbTransferProgress, nowMs: Long) {
        val old = current
        if (old == next) return
        if (old == null || next.phase != old.phase || next.operation != old.operation ||
            next.total != old.total || next.bytes < old.bytes) {
            startMs = nowMs
            startBytes = next.bytes // don't count bytes already saved in a resumed transfer
            advancedMs = nowMs
        } else if (next.bytes > old.bytes) {
            advancedMs = nowMs
        }
        current = next
    }

    internal data class Sample(val operation: String, val phase: String, val percent: Int?,
                              val bytes: Long, val total: Long?, val rate: Double?, val etaMs: Long?)

    @Synchronized fun sample(nowMs: Long): Sample? {
        val event = current ?: return null
        val total = event.total?.takeIf { it >= 0L }
        val count = event.bytes.coerceAtLeast(0L)
        val percent = if (event.phase == "transfer" && total != null && total > 0) {
            (100.0 * count / total).toInt().coerceIn(0, 100)
        } else null
        val age = nowMs - startMs
        val rate = when {
            event.phase != "transfer" || age < 1_000L -> null
            nowMs - advancedMs >= 5_000L -> 0.0
            count <= startBytes -> null
            else -> (count - startBytes) * 1_000.0 / age
        }
        val eta = if (rate != null && rate > 0 && total != null && count < total)
            ((total - count) / rate * 1_000).toLong() else null
        return Sample(event.operation, event.phase, percent, count, total, rate, eta)
    }

    companion object {
        private val units = arrayOf("B", "KiB", "MiB", "GiB", "TiB", "PiB", "EiB")
        fun size(bytes: Long): String {
            var n = bytes.coerceAtLeast(0L).toDouble()
            var unit = 0
            while (n >= 1024 && unit < units.lastIndex) { n /= 1024; unit++ }
            return if (unit == 0) "${bytes.coerceAtLeast(0L)} B" else String.format(Locale.US, "%.1f %s", n, units[unit])
        }
    }
}
