package ru.forum.adbfastboottool

import java.util.Locale

/** Resolve once with read-only topology queries. The caller retains these exact names across confirmation. */
internal object FastbootSlotTargets {
    fun resolve(partition: String, slotOverride: String?, erase: Boolean, getVar: (String) -> String?,
        fallbackSlotCount: String?, verifiedLegacyTarget: () -> Boolean, log: (String) -> Unit): List<String>? {
        val token = slotOverride?.trim()?.removePrefix("_")?.lowercase(Locale.US)
        val slot = token.takeUnless { erase && it == "current" || !erase && it.isNullOrEmpty() }
        if (slot != null && slot !in setOf("all", "other") && !(slot.length == 1 && slot[0] in 'a'..'z')) {
            log("Invalid slot: $slotOverride")
            return null
        }
        if (erase && FlashOperationDraftPolicy.isExplicitSlotTarget(partition)) return listOf(partition)
        val base = partition.substringBefore(':')
        val hasSlot = getVar("has-slot:$base")?.trim()?.lowercase(Locale.US)
        if (hasSlot != "yes") {
            if (erase && hasSlot != "no" && !verifiedLegacyTarget()) {
                log("Cannot determine whether $base is slotted; refusing an ambiguous erase")
                return null
            }
            if (slot != null) log("Partition $base does not report has-slot=yes; --slot=$slot will be ignored.")
            return listOf(partition)
        }
        fun current(): String? = getVar("current-slot")?.trim()?.removePrefix("_")?.lowercase(Locale.US)
            ?.takeIf { it.length == 1 && it[0] in 'a'..'z' }
            .also { if (it == null) log("Cannot determine current-slot") }
        fun suffixed(suffix: String) = base + "_" + suffix + partition.removePrefix(base)
        if (slot == null) return current()?.let { listOf(suffixed(it)) }
        val count = (getVar("slot-count") ?: fallbackSlotCount.takeUnless { erase })?.trim()?.toIntOrNull()
        if (count == null || count !in 1..26) {
            log("Invalid or unknown slot-count for $base")
            return null
        }
        return when (slot) {
            "all" -> (0 until count).map { suffixed(('a' + it).toString()) }
            "other" -> {
                val index = (current() ?: return null)[0] - 'a'
                if (count < 2 || index !in 0 until count) return null
                listOf(suffixed(('a' + (index + 1) % count).toString()))
            }
            else -> if (slot[0] - 'a' in 0 until count) listOf(suffixed(slot)) else {
                log("Slot $slot does not exist; slot-count=$count")
                null
            }
        }
    }
}
