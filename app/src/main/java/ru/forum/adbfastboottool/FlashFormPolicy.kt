package ru.forum.adbfastboottool

/** Display evidence only. No getvar queries or storage work during a UI render. */
internal object FlashFormPolicy {
    private val virtualAbKeys = setOf("virtual-ab", "virtual_ab", "virtual-ab-enabled", "ro.virtual_ab.enabled")
    private val affirmative = setOf("yes", "true", "1")
    fun hasMultiSlotEvidence(d: FastbootProtocol.DeviceDiagnostics?, inventory: FastbootPartitionInventory.Snapshot?): Boolean {
        val counts = listOf(d?.slotCount, inventory?.variables?.get("slot-count")).mapNotNull { it?.trim()?.toIntOrNull() }
        val hasSlotToken = listOf(d?.currentSlot, d?.slotSuffix, inventory?.currentSlot, inventory?.variables?.get("current-slot"),
            inventory?.variables?.get("slot-suffix"), inventory?.variables?.get("slot-suffixes"))
            .filterNotNull().flatMap { it.split(',', ' ') }.any { token ->
                token.trim().removePrefix("_").singleOrNull()?.lowercaseChar()?.let { it in 'a'..'z' } == true
            }
        val virtualAb = virtualAbKeys.any { key ->
            inventory?.variables?.get(key)?.trim()?.lowercase(java.util.Locale.ROOT) in affirmative
        } || listOf(d?.snapshotUpdateStatus, inventory?.variables?.get("snapshot-update-status")).any {
            when (FastbootValueParser.parseSnapshotState(it)) {
                FastbootValueParser.SnapshotState.SNAPSHOTTED, FastbootValueParser.SnapshotState.MERGING -> true
                else -> false
            }
        }
        return virtualAb || hasSlotToken || counts.any { it >= 2 } ||
            inventory?.topology == FastbootPartitionInventory.SlotTopology.A_B ||
            inventory?.slotFamilies?.values?.any { it == true } == true ||
            inventory?.entries?.any { it.hasSlot == true || it.name.endsWith("_a", true) || it.name.endsWith("_b", true) } == true
    }
    fun confirmedAOnly(d: FastbootProtocol.DeviceDiagnostics?, inventory: FastbootPartitionInventory.Snapshot?): Boolean {
        if (hasMultiSlotEvidence(d, inventory)) return false
        val counts = listOf(d?.slotCount, inventory?.variables?.get("slot-count")).mapNotNull { it?.trim()?.toIntOrNull() }
        return counts.any { it == 0 || it == 1 } || FastbootPartitionInventory.isLegacyAOnlyProduct(d?.product) ||
            inventory?.topology == FastbootPartitionInventory.SlotTopology.LEGACY_A_ONLY
    }
}

/** Session identity is deliberately not saved across reconnection/process death. */
internal data class ReviewedFlashTargets(val transport: FastbootProtocol, val targets: List<String>) {
    fun matches(proto: FastbootProtocol, resolved: List<String?>) =
        transport === proto && proto.isConnected && targets.isNotEmpty() && resolved == targets
}

internal enum class SelectedImageFormat {
    ANDROID_SPARSE, ANDROID_BOOT, VENDOR_BOOT, RAW;
    companion object {
        fun fromHeader(header: ByteArray): SelectedImageFormat = when {
            header.size >= 4 && header[0] == 0x3a.toByte() && header[1] == 0xff.toByte() &&
                header[2] == 0x26.toByte() && header[3] == 0xed.toByte() -> ANDROID_SPARSE
            header.toString(Charsets.US_ASCII).startsWith("ANDROID!") -> ANDROID_BOOT
            header.toString(Charsets.US_ASCII).startsWith("VNDRBOOT") -> VENDOR_BOOT
            else -> RAW // an unwrapped byte stream; not a claim about its filesystem
        }
    }
}
