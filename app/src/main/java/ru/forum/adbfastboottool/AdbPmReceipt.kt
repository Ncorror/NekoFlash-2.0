package ru.forum.adbfastboottool

/** Positive receipts, not an orderly CLSE or an incidental "success" substring. */
internal object AdbPmReceipt {
    fun accepts(stdout: String, stderr: String, marker: String): Boolean {
        val lines = stdout.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val tag = "$marker:"
        val result = lines.lastOrNull() ?: return false
        if (result != "${tag}0" || lines.count { it.startsWith(tag) } != 1) return false
        val output = lines.dropLast(1)
        if ((output.asSequence() + stderr.lineSequence().map { it.trim() }).any {
                it.startsWith("Failure", true) || it.startsWith("Error:", true) ||
                    it.startsWith("Exception", true)
            }) return false
        return output.any { it == "Success" || it.startsWith("Success:") }
    }
}
