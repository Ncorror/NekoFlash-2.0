package ru.forum.adbfastboottool

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.InputStream
import java.util.concurrent.ArrayBlockingQueue

/** One bounded input queue per session. Never replay keys after a session change. */
internal class LocalPty(val shell: String, val bashPath: String? = null, vt: Boolean = false) {
    private val pending = ArrayBlockingQueue<ByteArray>(256)
    val screen = if (vt) VtScreen { offer(it) } else null
    fun offer(bytes: ByteArray) = bytes.size <= 32_768 && pending.offer(bytes)
    fun poll(): ByteArray? = pending.poll()
}

/** The IO coroutine owns both the fd and PID. No signal or blocking syscall runs on the UI thread. */
internal object NativeTerminal {
    init { System.loadLibrary("nekoflash_usbfs") }
    private external fun start(argv: ByteArray, env: ByteArray, cwd: ByteArray, interactive: Boolean, rows: Int, columns: Int): Long
    private external fun resize(fd: Int, rows: Int, columns: Int)
    private external fun receive(fd: Int, bytes: ByteArray): Int
    private external fun send(fd: Int, bytes: ByteArray, offset: Int): Int
    private external fun finish(pid: Int, fd: Int, cancel: Boolean): Int

    // Only reap our original child after cancellation. No file descriptor,
    // shell lock, UI reference or worker thread stays pinned during the wait.
    private val reaper = CoroutineScope(Dispatchers.IO)
    private fun hangUp(pid: Int, fd: Int) {
        if (finish(pid, fd, true) >= 0) return
        reaper.launch {
            var pause = 25L
            while (finish(pid, -1, false) < 0) {
                delay(pause)
                pause = minOf(pause * 2, 2000L)
            }
        }
    }

    private fun pack(values: List<String>): ByteArray {
        require(values.none { '\u0000' in it }) { "NUL in shell argument" }
        return values.joinToString("\u0000", postfix = "\u0000").toByteArray()
    }

    fun run(
        builder: ProcessBuilder,
        checkCancelled: () -> Unit,
        pty: LocalPty? = null,
        onIdle: () -> Unit = {},
        consume: (InputStream) -> Unit,
    ): Int {
        val argv = pack(builder.command())
        val env = pack(builder.environment().map { "${it.key}=${it.value}" })
        val cwd = pack(listOf(builder.directory().absolutePath))
        checkCancelled()
        val screen = pty?.screen
        var applied = screen?.size
        val handle = start(argv, env, cwd, pty != null, applied?.rows ?: 24, applied?.columns ?: 256)
        val pid = (handle ushr 32).toInt()
        val fd = handle.toInt()
        var reaped = false
        try {
            val stream = object : InputStream() {
                private val buffer = ByteArray(8192)
                private var head = 0
                private var size = 0
                private var writing: ByteArray? = null
                private var offset = 0
                // Before the shell configures its line editor, the PTY itself echoes
                // queued input. Sending it then can display a command twice. Prefer
                // the first prompt, with a bounded fallback for silent shells.
                private val openedAt = System.nanoTime()
                private var ready = false

                private fun drainInput() {
                    if (pty == null) return
                    val next = screen?.size
                    if (next != null && next != applied) {
                        resize(fd, next.rows, next.columns)
                        applied = next
                    }
                    if (!ready && System.nanoTime() - openedAt < 500_000_000L) return
                    ready = true
                    repeat(32) {
                        val bytes = writing ?: pty.poll() ?: return
                        if (bytes.isEmpty()) return@repeat
                        offset += send(fd, bytes, offset)
                        if (offset < bytes.size) {
                            writing = bytes
                            return
                        }
                        writing = null
                        offset = 0
                    }
                }
                override fun read(): Int {
                    val byte = ByteArray(1)
                    return if (read(byte, 0, 1) < 0) -1 else byte[0].toInt() and 255
                }
                override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                    if (len == 0) return 0
                    while (head >= size) {
                        checkCancelled()
                        drainInput()
                        size = receive(fd, buffer)
                        head = 0
                        if (size < 0) return -1
                        if (size == 0) onIdle() else ready = true
                    }
                    val n = minOf(len, size - head)
                    buffer.copyInto(bytes, off, head, head + n)
                    head += n
                    return n
                }
            }
            consume(stream)
            while (true) {
                checkCancelled()
                val code = finish(pid, fd, false)
                if (code >= 0) {
                    reaped = true
                    return code
                }
                Thread.sleep(25)
            }
        } finally {
            if (!reaped) hangUp(pid, fd)
        }
    }
}
