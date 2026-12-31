package ru.forum.adbfastboottool

/** User-visible transfer event. Formatting/ETA/throttling belongs to the terminal. */
internal data class AdbTransferProgress(val operation: String, val phase: String, val bytes: Long, val total: Long?)
