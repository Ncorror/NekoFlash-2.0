package ru.forum.adbfastboottool

import java.util.ArrayDeque

/** Command output is independent of the complete diagnostic journal. */
internal class TerminalTranscript {
    private val lines = ArrayDeque<String>()
    fun append(message: String) {
        lines.addLast(message)
        // This bounds only the live viewport. The full diagnostic files remain available.
        while (lines.size > CompactLogRenderPolicy.MAX_VISIBLE_LINES) lines.removeFirst()
    }
    var preview: String = ""
    var cursorTail: Int = 0
    /** One immutable publication. Export sees every line, the editor owns only the live tail. */
    class WithPreview(private val rows: Array<String>, val cursorTail: Int) : AbstractList<String>(), RandomAccess {
        override val size get() = rows.size
        override fun get(index: Int) = rows[index]
        val completed get() = subList(0, lastIndex)
        val echo get() = last()
    }

    fun snapshot(): List<String> {
        if (preview.isEmpty()) return lines.toList()
        // A single, detached array. ArrayDeque fills the prefix and writes a
        // null terminator into the extra slot, which becomes the live row.
        val rows = lines.toArray(arrayOfNulls<String>(lines.size + 1))
        rows[rows.lastIndex] = preview
        return WithPreview(rows.requireNoNulls(), cursorTail)
    }

    fun clear() {
        lines.clear()
        preview = ""
        cursorTail = 0
    }

    companion object {
        private val ansiControlSequence = Regex("\u001B\\[[0-?]*[ -/]*[@-~]")

        fun plainText(lines: List<String>): String =
            lines.joinToString("\n") {
                if ('\u001B' in it) ansiControlSequence.replace(it, "") else it
            }

        fun select(message: String, declaredLevel: DiagnosticLogPolicy.Level?,
                   userInput: Boolean, protocol: Boolean, terminalOperation: Boolean): String? {
            // Keep actual command payload verbatim, including repeated lines.
            if (protocol && terminalOperation) {
                if (message.startsWith("│ ")) return message.removePrefix("│ ")
                if (message.startsWith("↩ ")) return message.removePrefix("↩ ")
                if (message.startsWith("✅ ")) return message
                if (message.startsWith("=== ADB") && message.contains("EXIT:")) {
                    return "exit: " + message.substringAfter("EXIT:").substringBefore("===").trim()
                }
            }
            if (userInput || message.startsWith("> ")) return message
            val level = DiagnosticLogPolicy.classify(message, declaredLevel).level
            return message.takeIf { level == DiagnosticLogPolicy.Level.ERROR || level == DiagnosticLogPolicy.Level.WARNING }
        }
    }
}
