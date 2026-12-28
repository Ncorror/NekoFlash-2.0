package ru.forum.adbfastboottool

import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.concurrent.thread

/** Feed a SAF document to the same executable used by the local shell.
 * Only WorkspaceFileImporter publishes the finished staging file. */
internal object SparseConversion {
    fun run(tool: File, input: InputStream, staged: File, cancellation: ImportCancellation,
            abortProvider: () -> Unit, progress: (Long, Long) -> Unit): Long {
        cancellation.check()
        val process = ProcessBuilder(tool.absolutePath, "-", staged.absolutePath)
            .redirectErrorStream(true).start()
        var diagnostic = ""
        var expanded = 0L
        // Drain output concurrently: a small FILL chunk can expand for minutes
        // before the converter consumes the next byte of its input.
        val reader = thread(name = "simg2img-progress") {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        val parts = line.split(' ')
                        val done = parts.getOrNull(1)?.toLongOrNull()
                        val total = parts.getOrNull(2)?.toLongOrNull()
                        if (parts.first() == "RAW" && done != null && total != null) {
                            expanded = total
                            progress(done, total)
                        } else diagnostic = line
                    }
                }
            } catch (e: IOException) {
                diagnostic = e.message.orEmpty()
            }
        }
        try {
            cancellation.attachInputAbort {
                try { process.destroy() } finally {
                    try { abortProvider() } finally { input.close() }
                }
            }
            val transfer = runCatching {
                process.outputStream.use { pipe ->
                    val bytes = ByteArray(256 * 1024)
                    while (true) {
                        cancellation.check()
                        val n = input.read(bytes)
                        if (n < 0) break
                        if (n > 0) pipe.write(bytes, 0, n)
                    }
                }
            }
            val code = process.waitFor()
            reader.join()
            cancellation.check()
            if (code != 0) throw IOException(diagnostic.ifBlank { "simg2img exit $code" }, transfer.exceptionOrNull())
            transfer.getOrThrow()
            if (expanded <= 0 || staged.length() != expanded) throw IOException("Incomplete RAW image")
            return expanded
        } finally {
            cancellation.detachInput()
            if (process.isAlive) process.destroy()
            reader.join()
        }
    }
}
