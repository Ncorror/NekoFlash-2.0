package ru.forum.adbfastboottool

import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

/** An idle dispatcher poll is not a disconnect, nor evidence of a finished install. */
internal object SideloadPacketWait {
    enum class Phase(val budgetMs: Long) {
        OPEN(10_000), ACK(30_000),
        // Recovery can spend minutes applying/verifying data before asking for the next block.
        RECOVERY_REQUEST(15 * 60_000)
    }
    class Disconnected : IOException("ADB transport disconnected during sideload")
    class Expired(phase: Phase) : IOException("Sideload ${phase.name} timed out after ${phase.budgetMs / 1000}s without a response")

    fun <T> await(phase: Phase, cancelled: () -> Boolean, disconnected: () -> Boolean,
                  now: () -> Long = System::nanoTime, read: (Int) -> T?): T {
        val start = now()
        val budget = TimeUnit.MILLISECONDS.toNanos(phase.budgetMs)
        while (true) {
            // A transport failure also sets AdbProtocol.cancelled. Drain any already
            // queued terminal receipt first, then classify link loss as link loss.
            val lost = disconnected()
            if (!lost && cancelled()) throw CancellationException("Sideload cancelled")
            val left = budget - (now() - start)
            if (left <= 0L) throw Expired(phase)
            val slice = if (lost) 0 else minOf(100L, (left + 999_999) / 1_000_000).toInt()
            read(slice)?.let { return it }
            if (lost || disconnected()) throw Disconnected()
        }
    }
}
