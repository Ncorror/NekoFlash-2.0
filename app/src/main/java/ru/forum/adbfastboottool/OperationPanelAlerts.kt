package ru.forum.adbfastboottool

/** A global console message isn't automatically an alert for the operation currently shown.
 * Keep just the last classified event; the complete, independent journal is untouched. */
internal class OperationPanelAlerts {
    private data class Alert(val owner: String, val message: String, val level: DiagnosticLogPolicy.Level)
    @Volatile private var recent: Alert? = null

    fun record(owner: String?, message: String, level: DiagnosticLogPolicy.Level, alreadyInResult: Boolean) {
        recent = if (owner != null && !alreadyInResult &&
            (level == DiagnosticLogPolicy.Level.WARNING || level == DiagnosticLogPolicy.Level.ERROR))
            Alert(owner, message, level) else null
    }

    fun level(owner: String?, message: String?): DiagnosticLogPolicy.Level? =
        recent?.takeIf { it.owner == owner && it.message == message }?.level
}
