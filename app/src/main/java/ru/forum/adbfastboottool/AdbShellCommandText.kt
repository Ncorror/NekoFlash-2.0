package ru.forum.adbfastboottool

/** NekoFlash has no intermediate host shell to remove quoting around one script argument.
 * Decode that single transport layer only, after parsing host-side redirection. Never expand
 * variables, command substitution or globs locally. Quotes on individual remote words stay raw.
 */
internal object AdbShellCommandText {
    fun remote(command: String): String {
        val quote = command.firstOrNull() ?: return command // no arguments: interactive shell
        if (quote != '\'' && quote != '"') return command
        val body = StringBuilder()
        var i = 1
        while (i < command.length) {
            val c = command[i++]
            if (c == quote) {
                if (i != command.length) return command
                // An explicitly empty script is a one-shot no-op, not an interactive request.
                return body.toString().ifBlank { ":" }
            }
            if (quote == '"' && c == '\\' && i < command.length && command[i] in "\\\"$`\n") {
                val escaped = command[i++]
                if (escaped != '\n') body.append(escaped)
            } else body.append(c)
        }
        return command // caller reports unbalanced input
    }
}
