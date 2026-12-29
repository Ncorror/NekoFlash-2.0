package ru.forum.adbfastboottool

import android.app.Application
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.concurrent.thread

internal enum class ImageTool(val command: String, val label: Int, val extract: Boolean = false) {
    DECODE("simg2img", R.string.sparse_direction),
    ENCODE("img2simg", R.string.image_encode),
    SUPER("lpunpack", R.string.image_super, true),
    PAYLOAD("payload-dumper", R.string.image_payload, true)
}

internal data class ImageTask(
    val tool: ImageTool,
    val inputBytes: Long? = null,
    val partitions: Map<String, Long> = emptyMap(),
    val fragments: SuperParts? = null
) {
    val directory get() = partitions.size > 1

    fun inspect(nativeDir: String, input: InputStream, cancellation: ImportCancellation): Map<String, Long> {
        require(tool.extract)
        val sizes = linkedMapOf<String, Long>()
        pipe(nativeDir, listOf("--list", "-"), input, cancellation, {}) { line ->
            val fields = line.split(' ')
            if (fields.size == 3 && fields[0] == "PART") {
                sizes[fields[2]] = fields[1].toLong()
            }
        }
        if (sizes.isEmpty()) throw IOException("no partitions")
        return sizes
    }

    fun run(application: Application, input: InputStream, staged: File, cancellation: ImportCancellation,
            abortProvider: () -> Unit, progress: (Long, Long) -> Unit): Long {
        val nativeDir = application.applicationInfo.nativeLibraryDir
        if (tool == ImageTool.DECODE) return SparseConversion.run(File(nativeDir, "libneko_simg2img.so"),
            input, staged, cancellation, abortProvider, progress)
        val args = mutableListOf<String>()
        if (tool.extract) {
            require(partitions.isNotEmpty())
            if (!directory) args.add("--single")
            partitions.keys.forEach { args.add("-p"); args.add(it) }
        } else inputBytes?.let { args.add("--size"); args.add(it.toString()) }
        args.add("-")
        args.add(staged.absolutePath)
        var finished = false
        pipe(nativeDir, args, input, cancellation, abortProvider, application.cacheDir) { line ->
            if (line == "DONE") finished = true
            val fields = line.split(' ')
            if (fields.size == 3 && fields[0] == "RAW") progress(fields[1].toLong(), fields[2].toLong())
        }
        if (!finished) throw IOException("incomplete partition")
        if (!tool.extract) return staged.length()
        var bytes = 0L
        for ((name, size) in partitions) {
            val file = if (directory) File(staged, "$name.img") else staged
            if (!file.isFile || file.length() != size) throw IOException("incomplete partition")
            bytes = Math.addExact(bytes, size)
        }
        return bytes
    }

    private fun pipe(nativeDir: String, args: List<String>, input: InputStream,
                     cancellation: ImportCancellation, abort: () -> Unit, scratch: File? = null,
                     onLine: (String) -> Unit) {
        cancellation.check()
        val exe = File(nativeDir, "libneko_images.so")
        val builder = ProcessBuilder(listOf(exe.absolutePath, tool.command) + args)
        if (tool == ImageTool.PAYLOAD && scratch != null) builder.environment()["TMPDIR"] = scratch.absolutePath
        val process = builder.redirectErrorStream(true).start()
        var failure: String? = null
        val reader = thread(name = "image-tool-events") {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (line.startsWith("images: ")) failure = line.removePrefix("images: ")
                        else onLine(line)
                    }
                }
            } catch (_: Exception) {
                failure = "bad metadata"
                process.destroy()
            }
        }
        try {
            cancellation.attachInputAbort {
                try { process.destroy() } finally { try { abort() } finally { input.close() } }
            }
            // Listing and selected RAW/payload partitions may close the pipe early.
            // A provider read failure is not a broken output pipe: close alone would
            // turn that failure into an apparent clean EOF for sparse verification.
            val extractingSuper = tool == ImageTool.SUPER && "--list" !in args
            var inputFailure: Exception? = null
            val transfer = runCatching {
                process.outputStream.use { pipe ->
                    val buffer = ByteArray(128 * 1024)
                    while (process.isAlive) {
                        cancellation.check()
                        val n = try { input.read(buffer) } catch (e: Exception) {
                            if (extractingSuper) {
                                inputFailure = e
                                process.destroy()
                            }
                            throw e
                        }
                        if (n < 0) break
                        if (n > 0) pipe.write(buffer, 0, n)
                    }
                }
            }
            val code = process.waitFor()
            reader.join()
            cancellation.check()
            inputFailure?.let { throw IOException("input read error", it) }
            if (code != 0 || failure != null) throw IOException(failure ?: "filter failed", transfer.exceptionOrNull())
            if (!tool.extract) transfer.getOrThrow()
        } finally {
            cancellation.detachInput()
            if (process.isAlive) process.destroy()
            reader.join()
        }
    }
}
