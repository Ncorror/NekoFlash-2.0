package ru.forum.adbfastboottool

import java.util.Locale

internal data class FastbootTerminalOptions(
    val tokens: List<String>,
    val wireCommand: String,
    val slot: String? = null,
    val setActive: String? = null,
    val setActiveRequested: Boolean = false,
    val serial: String? = null,
    val wipe: Boolean = false,
    val force: Boolean = false,
    val filesystemOptions: Set<String> = emptySet(),
    val sparseLimit: Long? = null
)

/** Parses host options without owning an Activity, a transport or a command executor. */
internal class FastbootOptionParser(private val report: (Int, String?) -> Unit) {
    fun normalizeFastbootSlot(raw: String): String? {
        val slot = raw.trim().removePrefix("_").lowercase(Locale.US)
        if (slot.isBlank()) {
            report(R.string.notice_slot_empty, null)
            return null
        }
        if (slot == "all" || slot == "other" || (slot.length == 1 && slot[0] in 'a'..'z')) {
            return slot
        }
        report(R.string.notice_slot_invalid, raw)
        return null
    }

    fun parse(lexicalTokens: List<FastbootCommandLine.Token>): FastbootTerminalOptions? {
        val tokens = lexicalTokens.map { it.value }
        val commandTokens = mutableListOf<String>()
        val wireTokens = mutableListOf<String>()
        var slot: String? = null
        var setActive: String? = null
        var setActiveRequested = false
        var serial: String? = null
        var wipe = false
        var force = false
        var filesystemOptions = emptySet<String>()
        var sparseLimit: Long? = null
        var i = 0

        fun nextOptionValue(option: String): String? {
            val value = tokens.getOrNull(i + 1)
            if (value == null) {
                report(R.string.notice_option_value, option)
                return null
            }
            i += 1
            return value
        }

        while (i < tokens.size) {
            val token = tokens[i]
            if (token.equals("raw", ignoreCase = true) && commandTokens.isEmpty()) {
                commandTokens += tokens.drop(i)
                wireTokens += lexicalTokens.drop(i).map { it.literal }
                break
            }
            if (token == "--") {
                commandTokens += tokens.drop(i + 1)
                wireTokens += lexicalTokens.drop(i + 1).map { it.literal }
                break
            }
            val lower = token.lowercase(Locale.US)
            when {
                token == "-w" || lower == "--wipe" && !commandTokens.firstOrNull().equals("update-super", ignoreCase = true) -> wipe = true
                lower == "--fs-options" || lower.startsWith("--fs-options=") -> {
                    val value = if ('=' in token) token.substringAfter('=') else nextOptionValue(token) ?: return null
                    filesystemOptions = try {
                        filesystemOptions + FastbootHostSyntax.filesystemOptions(value)
                    } catch (_: IllegalArgumentException) {
                        report(R.string.notice_fs_options, value)
                        return null
                    }
                }
                lower == "--slot" -> {
                    val value = nextOptionValue("--slot") ?: return null
                    slot = normalizeFastbootSlot(value) ?: return null
                }
                lower.startsWith("--slot=") -> {
                    slot = normalizeFastbootSlot(token.substringAfter('=')) ?: return null
                }
                lower == "--set-active" || lower == "-a" -> {
                    setActiveRequested = true
                }
                lower.startsWith("--set-active=") -> {
                    setActiveRequested = true
                    setActive = normalizeFastbootSlot(token.substringAfter('=')) ?: return null
                }
                lower.startsWith("-a") && token.length > 2 -> {
                    setActiveRequested = true
                    val attached = token.substring(2).removePrefix("=")
                    setActive = normalizeFastbootSlot(attached) ?: return null
                }
                lower == "--disable-verity" || lower == "--disable-verification" -> {
                    report(R.string.notice_desktop_option, token)
                    return null
                }
                lower == "--force" -> force = true
                lower == "--skip-reboot" || lower == "--skip-secondary" || lower == "--verbose" || lower == "-v" -> {
                    report(R.string.notice_option_ignored, token)
                }
                token == "-S" || lower == "--sparse-limit" ||
                    token.startsWith("-S") && token.length > 2 || lower.startsWith("--sparse-limit=") -> {
                    val value = when {
                        lower.startsWith("--sparse-limit=") -> token.substringAfter('=')
                        token.length > 2 && token.startsWith("-S") -> token.substring(2)
                        else -> nextOptionValue(token) ?: return null
                    }
                    sparseLimit = try {
                        FastbootFlashImage.parseLimit(value)
                    } catch (_: IllegalArgumentException) {
                        report(R.string.notice_sparse_limit, value)
                        return null
                    }
                }
                token == "-s" || token.startsWith("-s") && token.length > 2 -> {
                    val value = if (token == "-s") nextOptionValue("-s") ?: return null else token.substring(2)
                    serial = try {
                        FastbootSerialSelection.select(serial, value)
                    } catch (_: IllegalArgumentException) {
                        report(if (value.isBlank()) R.string.notice_option_value
                            else R.string.notice_serial_conflict, "-s")
                        return null
                    }
                }
                else -> {
                    commandTokens += token
                    wireTokens += lexicalTokens[i].literal
                }
            }
            i += 1
        }

        return FastbootTerminalOptions(
            commandTokens,
            wireTokens.joinToString(" "),
            slot,
            setActive,
            setActiveRequested,
            serial,
            wipe,
            force,
            filesystemOptions,
            sparseLimit
        )
    }
}
