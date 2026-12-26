package ru.forum.adbfastboottool

/**
 * One editable line, shared by local output and interactive PTYs. Coordinates are
 * Unicode code points. Only the Android caret needs a UTF-16 offset. No screen grid.
 */
internal class InlineShellRow(private val limit: Int) {
    private val cells = IntArray(limit)
    private val styles = arrayOfNulls<String>(limit)
    private var style = ""
    private var count = 0
    private var cursor = 0
    private var high = '\u0000'
    private var redraw = false
    private enum class State { TEXT, ESC, CSI, STRING, STRING_ESC, CHARSET }
    private var state = State.TEXT
    private val params = StringBuilder()
    var clipped = false
        private set
    var dirty = false
        private set
    val full get() = count == limit
    val empty get() = count == 0

    fun text(colors: Boolean): String = buildString(count) {
        var previous = ""
        for (i in 0 until count) {
            if (colors) {
                val next = styles[i].orEmpty()
                if (previous != next) {
                    if (previous.isNotEmpty()) append("\u001b[0m")
                    append(next)
                    previous = next
                }
            }
            appendCodePoint(cells[i])
        }
    }

    fun tail(): Int {
        var units = 0
        for (i in cursor until count) units += Character.charCount(cells[i])
        return units
    }

    fun published() { dirty = false }

    fun clear() {
        styles.fill(null, 0, count)
        state = State.TEXT
        high = 0.toChar()
        count = 0
        cursor = 0
        clipped = false
        redraw = false
        dirty = false
    }

    /** CR followed by LF commits the existing line. A new frame replaces it. */
    fun accept(ch: Char) {
        when (state) {
            State.ESC -> {
                state = when (ch) {
                    '[' -> { params.setLength(0); State.CSI }
                    ']', 'P', '^', '_' -> State.STRING
                    '(', ')', '*', '+' -> State.CHARSET
                    else -> State.TEXT
                }
                return
            }
            State.CHARSET -> { state = State.TEXT; return }
            State.STRING, State.STRING_ESC -> {
                state = when {
                    ch == '\u0007' || (state == State.STRING_ESC && ch == '\\') -> State.TEXT
                    ch == '\u001b' -> State.STRING_ESC
                    else -> State.STRING
                }
                return
            }
            State.CSI -> {
                if (ch in '@'..'~') {
                    if (params.length <= 64) control(ch)
                    state = State.TEXT
                } else if (params.length <= 64) params.append(ch)
                return
            }
            State.TEXT -> Unit
        }
        when (ch) {
            '\u001b' -> { state = State.ESC; return }
            '\r' -> { redraw = true; cursor = 0; dirty = true; return }
            '\b' -> { move(cursor - 1); return }
            '\t' -> Unit
            else -> if (ch.isISOControl()) return
        }
        if (ch.isHighSurrogate()) { high = ch; return }
        val point = if (ch.isLowSurrogate() && high != '\u0000') Character.toCodePoint(high, ch) else ch.code
        high = '\u0000'
        if (redraw) clear()
        if (cursor >= limit) { clipped = true; return }
        cells[cursor] = point
        styles[cursor] = style
        cursor++
        count = maxOf(count, cursor)
        dirty = true
    }

    private fun move(to: Int) {
        redraw = false
        cursor = to.coerceIn(0, limit)
        while (count < cursor) {
            cells[count] = 32
            styles[count++] = ""
        }
        dirty = true
    }

    private fun control(command: Char) {
        if (params.any { !it.isDigit() && it != ';' }) return
        val arg = params.toString().substringBefore(';').toIntOrNull() ?: 0
        val n = arg.coerceIn(1, limit)
        when (command) {
            'm' -> {
                val seq = "\u001b[${params}m"
                style = when {
                    params.isEmpty() || params.toString() == "0" -> ""
                    style.length + seq.length > 96 -> seq
                    else -> style + seq
                }
            }
            'D' -> move(cursor - n)
            'C', 'a' -> move(cursor + n)
            'G', '`' -> move(n - 1)
            'K' -> {
                when (arg) {
                    0 -> { count = cursor; clipped = false }
                    1 -> cells.fill(32, 0, minOf(count, cursor + 1))
                    2 -> { val at = cursor; clear(); move(at) }
                }
                dirty = true
            }
            'P' -> {
                val start = minOf(cursor + n, count)
                cells.copyInto(cells, cursor, start, count)
                styles.copyInto(styles, cursor, start, count)
                count -= start - cursor
                dirty = true
            }
            'X' -> { cells.fill(32, cursor, minOf(count, cursor + n)); dirty = true }
            '@' -> {
                val amount = minOf(n, limit - cursor)
                val end = minOf(count, limit - amount)
                cells.copyInto(cells, cursor + amount, cursor, end)
                styles.copyInto(styles, cursor + amount, cursor, end)
                cells.fill(32, cursor, cursor + amount)
                styles.fill("", cursor, cursor + amount)
                count = end + amount
                dirty = true
            }
        }
    }
}
