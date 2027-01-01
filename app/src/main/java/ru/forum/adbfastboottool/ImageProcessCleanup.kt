package ru.forum.adbfastboottool

import java.util.concurrent.TimeUnit

/**
 * Runs on the import/preview worker, never the main thread. EOF on the progress
 * pipe is *not* an exit receipt: a process can close stderr before its output FD.
 * Keep staging owned until both the process and its last progress callback exit.
 */
internal fun finishImageProcess(process: Process, reader: Thread) {
    var interrupted = false
    try {
        if (process.isAlive) {
            process.destroy()
            try {
                // Grace period only for a misbehaving child, not a storage/UI delay.
                if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
            } catch (_: InterruptedException) {
                interrupted = true
                process.destroyForcibly()
            }
        }
        while (process.isAlive) {
            try { process.waitFor() } catch (_: InterruptedException) { interrupted = true }
        }
        while (reader.isAlive) {
            try { reader.join() } catch (_: InterruptedException) { interrupted = true }
        }
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}
