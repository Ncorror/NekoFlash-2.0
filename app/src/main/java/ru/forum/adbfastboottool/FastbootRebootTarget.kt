package ru.forum.adbfastboottool

/** Exact wire aliases (not CLI token inference). Shared by outcome presentation and
 * the per-session expected-detach guard; unknown OEM verbs never imply a reboot. */
internal enum class FastbootRebootTarget {
    SYSTEM, BOOTLOADER, RECOVERY, FASTBOOTD, EDL;

    companion object {
        fun fromWire(command: String): FastbootRebootTarget? = when (command) {
            "reboot" -> SYSTEM
            "reboot-bootloader", "reboot:bootloader" -> BOOTLOADER
            "reboot-recovery", "reboot:recovery" -> RECOVERY
            "reboot-fastboot", "reboot:fastboot" -> FASTBOOTD
            "reboot-edl" -> EDL
            else -> null
        }
    }
}
