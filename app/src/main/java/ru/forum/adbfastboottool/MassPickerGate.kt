package ru.forum.adbfastboottool

import android.os.Bundle

/** ActivityResult contracts return no request token. Never reuse their outstanding slot
 * after Clear All until the matching callback (even RESULT_CANCELED) has drained. */
internal class MassPickerGate private constructor(
    var generation: Long,
    private var issuedAt: Long,
    private var multiple: Boolean
) {
    val outstanding get() = issuedAt >= 0
    fun issue(batch: Boolean): Boolean {
        if (outstanding) return false
        issuedAt = generation
        multiple = batch
        return true
    }
    fun drain(batch: Boolean): Long? {
        if (!outstanding || batch != multiple) return null
        val ticket = issuedAt
        issuedAt = -1
        return ticket.takeIf { it == generation }
    }
    fun invalidate() { generation++ }
    fun save(state: Bundle) {
        state.putLong("mass_epoch", generation)
        state.putLong("mass_picker_epoch", issuedAt)
        state.putBoolean("mass_picker_batch", multiple)
    }
    companion object {
        fun restore(state: Bundle?): MassPickerGate {
            if (state == null) return MassPickerGate(0L, -1L, false)
            // #1042 could persist an outstanding single-document SAF request.
            // Reopen mapping; never treat its saved partition as permission to queue.
            val legacy = !state.getString("mass_picker_partition").isNullOrEmpty()
            return MassPickerGate(state.getLong("mass_epoch", 0L),
                state.getLong("mass_picker_epoch", if (legacy) 0L else -1L),
                state.getBoolean("mass_picker_batch", false))
        }
    }
}
