package ru.forum.adbfastboottool

import android.content.Context
import android.text.format.DateUtils
import java.text.NumberFormat
import kotlin.math.ceil
import kotlin.math.roundToLong

/** Human-facing presentation uses the converter's localized IEC unit family. Driver profile,
 * URB counts and wire statuses belong in the protocol trace, never in the progress payload. */
internal fun Context.flashTransferDetail(metrics: NativeTransferProgress.Metrics, image: String?, part: String?): String =
    buildList {
        image?.let { add(getString(R.string.op_image, it)) }
        part?.let(::add)
        add(getString(R.string.op_transferred, imageSize(metrics.confirmedBytes), imageSize(metrics.totalBytes)))
        if (metrics.averageBytesPerSecond > 0) {
            val rate = getString(R.string.terminal_transfer_rate, imageSize(metrics.averageBytesPerSecond.roundToLong()))
            val eta = metrics.etaMs?.takeIf { metrics.confirmedBytes < metrics.totalBytes }
            add(if (eta == null) rate else getString(R.string.op_rate_remaining, rate,
                DateUtils.formatElapsedTime(ceil(eta / 1000.0).toLong().coerceAtLeast(1))))
        }
    }.joinToString("\n")

/** Built only from fully acknowledged flash transactions. The image's file size may differ
 * from total DATA bytes on the wire (resparse headers or multiple slots). */
internal fun Context.flashReceipt(targets: List<String>, image: String, imageBytes: Long,
                                  dataBytes: Long, dataNs: Long): String = buildList {
    add(getString(if (targets.size == 1) R.string.op_flash_done else R.string.op_flash_targets_done, targets.joinToString(", ")))
    add(getString(R.string.op_image, image))
    add(getString(R.string.op_image_size, imageSize(imageBytes)))
    if (dataBytes != imageBytes) add(getString(R.string.op_wire_total, imageSize(dataBytes)))
    if (dataBytes > 0 && dataNs > 0) {
        val speed = (dataBytes.toDouble() * 1_000_000_000.0 / dataNs).roundToLong()
        add(getString(R.string.op_average_rate, getString(R.string.terminal_transfer_rate, imageSize(speed))))
        val seconds = NumberFormat.getNumberInstance(resources.configuration.locales[0]).apply {
            maximumFractionDigits = 1
        }.format(dataNs / 1_000_000_000.0)
        add(if (dataNs < 100_000_000L) getString(R.string.op_transfer_subsecond)
            else getString(R.string.op_transfer_time, seconds))
    }
}.joinToString("\n")

/** Exact wire verbs only. Never infer a reboot or its receipt from free-form console text. */
internal fun fastbootRebootTitle(command: String): Int? = when (FastbootRebootTarget.fromWire(command)) {
    FastbootRebootTarget.SYSTEM -> R.string.op_reboot_system
    FastbootRebootTarget.BOOTLOADER -> R.string.op_reboot_bootloader
    FastbootRebootTarget.RECOVERY -> R.string.op_reboot_recovery
    FastbootRebootTarget.FASTBOOTD -> R.string.op_reboot_fastbootd
    FastbootRebootTarget.EDL -> R.string.op_reboot_edl
    null -> null
}

/** Don't promote free-form OEM arguments or credentials into lock-screen notification titles
 * or shareable summaries. Exact typed partition commands may include their public target. */
internal fun Context.fastbootOperationTitle(command: String): String {
    fastbootRebootTitle(command)?.let { return getString(it) }
    val verb = command.substringBefore(':').substringBefore(' ')
    val arg = command.substringAfter(':', "")
    if (verb in setOf("getvar", "erase", "flash", "set_active") &&
        arg.matches(Regex("[A-Za-z0-9._-]{1,64}"))) return getString(R.string.op_fastboot_named, "$verb:$arg")
    return getString(R.string.notif_fastboot_command)
}

internal fun Context.operationOutcomeLabel(raw: String?): String = when (raw) {
    "SUCCESS" -> getString(R.string.layout_operation_center_completed)
    "FAILED" -> getString(R.string.layout_operation_center_failed)
    "CANCELLED" -> getString(R.string.layout_operation_center_cancelled)
    "VERIFY_PENDING" -> getString(R.string.layout_operation_center_verify_pending)
    "INTERRUPTED" -> getString(R.string.rev20_operation_interrupted)
    "RUNNING" -> getString(R.string.layout_operation_center_running)
    else -> raw ?: getString(R.string.logs_none)
}
