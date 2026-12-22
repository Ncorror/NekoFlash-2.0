package ru.forum.adbfastboottool

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Stateful, bounded-heap renderer for ADB shell output.
 *
 * USB/shell-v2 packets have arbitrary boundaries: a single UTF-8 character or
 * CRLF line may span multiple packets. The on-screen text must not substitute
 * U+FFFD for valid text just because a packet ended inside a code point.
 *
 * This is only the human-readable view. AdbShellOutputRecord preserves every
 * original byte separately; no byte is removed or re-encoded in raw evidence.
 */
internal class ShellOutputTextRenderer(
    isStderr: Boolean,
    private val emit: (String) -> Unit
) {
    private val prefix = if (isStderr) "│ stderr: " else "│ "
    private val decoder = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private val characters = CharBuffer.allocate(4096)
    private val currentLine = StringBuilder()
    private var pendingUtf8 = ByteArray(0)
    private var finished = false
    // A PTY prompt/echo is editable until newline. Repaint just the pending row.
    var preview: ((String) -> Unit)? = null
    private var lastPreview = ""
    // A CR can be the first half of CRLF across two reads, or an in-place PTY redraw.
    private var awaitingLineFeed = false
    private fun updatePreview(value: String) {
        if (value != lastPreview) {
            lastPreview = value
            preview?.invoke(value)
        }
    }

    fun accept(bytes: ByteArray) {
        check(!finished) { "Shell output renderer is already finished" }
        if (bytes.isEmpty()) return
        val buffer = ByteBuffer.allocate(pendingUtf8.size + bytes.size)
        buffer.put(pendingUtf8)
        buffer.put(bytes)
        buffer.flip()
        decode(buffer, endOfInput = false)
        pendingUtf8 = ByteArray(buffer.remaining()).also { buffer.get(it) }
    }

    /**
     * Show decoded PTY prompts that do not end with a newline. A UTF-8
     * code point split across USB packets remains in the decoder for the next
     * accept() call; no fabricated replacement glyph is emitted here.
     */
    fun flushVisibleFragment() {
        check(!finished) { "Shell output renderer is already finished" }
        if (preview == null) emitLine(trimCr = false)
        else updatePreview(currentLine.toString())
    }

    fun finish() {
        if (finished) return
        finished = true
        val buffer = ByteBuffer.wrap(pendingUtf8)
        decode(buffer, endOfInput = true)
        pendingUtf8 = ByteArray(0)
        while (true) {
            val result = decoder.flush(characters)
            drainCharacters()
            if (result.isUnderflow) break
            if (!result.isOverflow) result.throwException()
        }
        emitLine(trimCr = true)
    }

    private fun decode(buffer: ByteBuffer, endOfInput: Boolean) {
        while (true) {
            val result = decoder.decode(buffer, characters, endOfInput)
            drainCharacters()
            if (result.isUnderflow) return
            if (!result.isOverflow) result.throwException()
        }
    }

    private fun drainCharacters() {
        characters.flip()
        while (characters.hasRemaining()) {
            val char = characters.get()
            if (awaitingLineFeed) {
                if (char != '\n' && char != '\r') currentLine.setLength(0)
                awaitingLineFeed = false
            }
            when (char) {
                '\u0000' -> Unit // Keep exact NUL in the raw record, not in terminal text.
                '\b' -> if (preview != null && currentLine.isNotEmpty()) {
                    currentLine.setLength(Character.offsetByCodePoints(currentLine, currentLine.length, -1))
                } else if (preview == null) currentLine.append(char)
                '\r' -> if (preview == null) emitLine(trimCr = false) else awaitingLineFeed = true
                '\n' -> emitLine(trimCr = true)
                else -> {
                    currentLine.append(char)
                    // Long output without newlines is displayed in complete
                    // fragments rather than retained as an unbounded String.
                    // Do not split a UTF-16 surrogate pair at this boundary.
                    if (currentLine.length >= MAX_VIEW_FRAGMENT && !Character.isHighSurrogate(char)) {
                        emitLine(trimCr = false)
                    }
                }
            }
        }
        characters.clear()
    }

    private fun emitLine(trimCr: Boolean) {
        updatePreview("")
        if (currentLine.isEmpty()) return
        val rendered = if (trimCr) currentLine.toString().trimEnd('\r') else currentLine.toString()
        if (rendered.isNotEmpty()) emit(prefix + rendered)
        currentLine.setLength(0)
    }

    private companion object {
        const val MAX_VIEW_FRAGMENT = 8192
    }
}
