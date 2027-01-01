package ru.forum.adbfastboottool

import java.io.File

/** Command palette and target preview never invoke a shell or probe a connected phone. */
internal object TerminalInput {
    private val whitespace = Regex("\\s+")
    private val starters = listOf(
        "sh", "su", "id", "su -c id", "adb shell", "adb shell id", "adb shell su -c id",
        "adb devices", "adb shell getprop ro.product.model", "adb logcat", "adb push ", "adb pull ",
        "adb install ", "adb shell ls /sdcard/Download/", "fastboot devices", "fastboot getvar product",
        "fastboot getvar current-slot", "fastboot getvar all", "pwd", "ls -la", "cd ", "cat ", "grep ",
        "find ", "sha256sum ", "clear", "help"
    )

    fun clock(elapsedMs: Long): String {
        val seconds = elapsedMs.coerceAtLeast(0L) / 1000L
        return (seconds / 60).toString().padStart(2, '0') + ":" +
            (seconds % 60).toString().padStart(2, '0')
    }

    fun displayTarget(session: String?, active: String?, draft: String): String =
        session ?: active ?: target(draft)

    fun modifiedBytes(key: Char, original: String, ctrl: Boolean, alt: Boolean): ByteArray? {
        val payload = when {
            !ctrl -> original.toByteArray()
            key in 'a'..'z' -> byteArrayOf((key - 'a' + 1).toByte())
            key == ' ' -> byteArrayOf(0)
            key == '-' -> byteArrayOf(31)
            else -> return null
        }
        return if (alt) byteArrayOf(27) + payload else payload
    }

    fun balanced(line: String): Boolean {
        var quote: Char? = null
        var escape = false
        for (c in line) when {
            escape -> escape = false
            quote == '\'' -> if (c == '\'') quote = null
            c == '\\' -> escape = true
            quote != null -> if (c == quote) quote = null
            c == '\'' || c == '"' -> quote = c
        }
        return !escape && quote == null
    }

    fun target(line: String): String {
        val command = firstCommand(line)
        if (command == ":inventory refresh") return "FASTBOOT"
        val words = command.split(whitespace, limit = 4)
        val adb = words.first().equals("adb", true)
        val first = when {
            adb && words.getOrNull(1).equals("shell", true) -> 2
            adb || words.first() == "local" -> 1
            else -> 0
        }
        val destination = when {
            adb -> "ADB"
            words.first().equals("fastboot", true) -> "FASTBOOT"
            else -> "LOCAL"
        }
        return if (words.getOrNull(first) == "su") "$destination · SU?" else destination
    }

    // Keep the command prefix in the editable line exactly once.
    fun prompt(target: String, directory: String): String =
        if (target.substringBefore(' ') == "LOCAL") "$directory $" else "~ $"

    // Android mksh may prefix the path with the previous exit status and hostname.
    // Keep the actual privilege character supplied by the shell. Preserve arbitrary
    // output, custom prompts and any text following the prompt byte for byte.
    private val androidPrompt = Regex("""^([0-9]+\|)?[\w.-]*:(/.*?) ([$#]) """)
    fun shellPrompt(line: String, home: String, shell: String): String {
        if (shell != "sh" && shell != "su") return line
        val match = androidPrompt.find(line) ?: return line
        val (status, path, sign) = match.destructured
        val directory = when {
            path == home -> "~"
            path.startsWith("$home/") -> "~" + path.drop(home.length)
            else -> path
        }
        val source = if (sign == "#") "su" else "sh"
        return "$status$source:$directory $sign " + line.substring(match.value.length)
    }

    /** Format only the display. The on-disk diagnostic and copy buffer retain the raw line. */
    fun displayCommand(record: String): Pair<String, String> {
        val raw = record.removePrefix("> ")
        if (raw.startsWith("~ ") || raw.startsWith("~/") || raw.startsWith("/")) {
            val end = raw.indexOf(' ')
            if (end > 0) return raw.take(end) + " $ " to raw.substring(end + 1)
        }
        return "~ $ " to raw
    }

    /** A completion owns only the prefix on the caret line and any selected text. */
    data class Edit(val draft: String, val anchor: Int, val focus: Int) {
        private val left = minOf(anchor, focus).coerceIn(0, draft.length)
        private val right = maxOf(anchor, focus).coerceIn(left, draft.length)
        val start = draft.lastIndexOf('\n', left - 1) + 1
        val prefix = draft.substring(start, left)
        val lineEnd = draft.indexOf('\n', right).let { if (it < 0) draft.length else it }
        val line = draft.substring(start, lineEnd)
        fun endFor(value: String): Int {
            if (left != right || right == lineEnd) return right
            val rest = draft.substring(right, lineEnd).takeWhile { !it.isWhitespace() }
            return if (rest.isNotEmpty() && value.endsWith(rest)) right + rest.length else right
        }
    }

    fun expand(prefix: String, choices: List<String>): String? {
        if (prefix.isBlank()) return null
        val matching = choices.filter { it.startsWith(prefix) }
        val common = matching.reduceOrNull { a, b -> a.commonPrefixWith(b) } ?: return null
        return common.takeIf { it.length > prefix.length }
    }

    fun completion(query: String, history: List<String>): String? {
        if (query.isBlank()) return null
        return expand(query, suggestions(query, history))
    }

    // A clipboard terminator is text, never an editor action. Keep spaces, quotes and UTF-8.
    fun pastedText(input: String): String =
        input.replace("\r\n", "\n").replace('\r', '\n').trimEnd('\n')

    // Each explicit Send admits at most one command. Later lines keep their own routing.
    fun firstCommand(draft: String): String = draft.trimStart().lineSequence().first().trimEnd()

    fun afterFirstCommand(draft: String): String =
        draft.trimStart().lineSequence().drop(1).dropWhile { it.isBlank() }.joinToString("\n")

    fun suggestions(query: String, history: List<String>): List<String> {
        val q = query.trim()
        // A new built-in example must never outrank the user's own commands.
        fun matches(commands: List<String>) = commands.filter { it.contains(q, true) }
            .sortedBy { !it.startsWith(q, true) }
        return (matches(history.asReversed()) + matches(starters)).distinct()
    }

    // Only host paths. Do not mix local names with paths in a remote ADB command.
    fun paths(input: String, cwd: File, home: File): List<String> {
        val start = input.lastIndexOf(' ') + 1
        if (start == 0) return emptyList()
        val prefix = input.take(start)
        val words = prefix.trim().split(whitespace)
        if (words.first().equals("adb", true) && words != listOf("adb", "push")) return emptyList()
        if (prefix.any { it in ";&|<>$\u0060\n\r" }) return emptyList()
        val path = input.drop(start)
        val parent = path.substringBeforeLast('/', "").let { if ('/' in path) "$it/" else "" }
        val directory = when {
            parent.startsWith("/") -> File(parent)
            parent.startsWith("~/") -> File(home, parent.drop(2))
            else -> File(cwd, parent)
        }
        val name = path.substringAfterLast('/')
        return directory.listFiles().orEmpty().asSequence()
            .filter { it.name.startsWith(name, true) && (name.startsWith('.') || !it.name.startsWith('.')) }
            .filter { it.name.none { c -> c.isISOControl() } }
            .take(20).sortedBy { it.name.lowercase() }
            .map {
                val value = parent + it.name + if (it.isDirectory) "/" else ""
                val expanded = if (value.startsWith("~/")) File(home, value.drop(2)).path else value
                prefix + if (expanded.all { c -> c.isLetterOrDigit() || c in "_-./" }) expanded
                    else "'" + expanded.replace("'", "'\\''") + "'"
            }.toList()
    }
}
