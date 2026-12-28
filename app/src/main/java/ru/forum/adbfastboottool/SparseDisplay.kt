package ru.forum.adbfastboottool

import android.content.Context
import java.text.NumberFormat

/** Binary units throughout the converter, including estimates and log entries. */
internal fun Context.imageSize(bytes: Long): String {
    val units = resources.getStringArray(R.array.sparse_units)
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit++
    }
    val number = NumberFormat.getNumberInstance(resources.configuration.locales[0]).apply {
        maximumFractionDigits = 2
        isGroupingUsed = false
    }
    return number.format(value) + " " + units[unit]
}

internal fun Context.sparseFailure(message: String?): String {
    val reason = message.orEmpty().removePrefix("simg2img: ")
    val text = when (reason) {
        "insufficient free space", "No space left on device" -> R.string.sparse_space
        "expected Android sparse v1" -> R.string.sparse_invalid
        "input read error", "Could not open source document" -> R.string.sparse_read_error
        "truncated sparse image" -> R.string.sparse_truncated
        "invalid sparse header" -> R.string.sparse_header
        "chunk exceeds declared length", "sparse length mismatch" -> R.string.sparse_length
        "bad RAW size", "bad FILL size", "bad DONT_CARE size" ->
            return getString(R.string.sparse_chunk, reason.split(' ')[1])
        "unknown sparse chunk" -> R.string.sparse_unknown_chunk
        "bad CRC32 chunk" -> R.string.sparse_crc_chunk
        "header CRC32 mismatch" -> R.string.sparse_crc_header
        "cannot finish output", "output write failed", "Incomplete RAW image",
        "Imported file is empty or incomplete" -> R.string.sparse_write_error
        "destination already exists", "File exists" -> R.string.sparse_exists
        "output path too long", "File name too long" -> R.string.sparse_long_path
        "Another workspace import is still running" -> R.string.sparse_busy
        "Workspace is unavailable", "Cannot create import staging directory", "Invalid import staging directory",
        "Permission denied", "Read-only file system" -> R.string.sparse_folder_error
        else -> R.string.sparse_unexpected
    }
    return getString(text)
}

internal fun Context.sparseResult(state: WorkspaceImportController.State): String = when (state.phase) {
    WorkspaceImportController.Phase.COMPLETED -> getString(R.string.sparse_saved, state.target.orEmpty(), imageSize(state.copied))
    WorkspaceImportController.Phase.CANCELLED -> getString(R.string.sparse_cancelled)
    WorkspaceImportController.Phase.FAILED -> getString(R.string.sparse_failed, sparseFailure(state.error))
    WorkspaceImportController.Phase.CANCELLING -> getString(R.string.rev26_import_cancelling)
    WorkspaceImportController.Phase.COPYING -> state.expected?.let { total ->
        val written = getString(R.string.sparse_progress, imageSize(state.copied), imageSize(total))
        val speed = state.bytesPerSecond
        if (speed <= 0L || state.copied >= total) written else {
            val remaining = android.text.format.DateUtils.formatElapsedTime(1 + (total - state.copied - 1) / speed)
            val percent = (state.copied * 100.0 / total).toInt()
            written + "\n" + getString(R.string.sparse_rate, percent, imageSize(speed), remaining)
        }
    } ?: getString(R.string.sparse_reading)
}
