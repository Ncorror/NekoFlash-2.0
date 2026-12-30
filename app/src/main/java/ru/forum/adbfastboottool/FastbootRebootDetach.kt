package ru.forum.adbfastboottool

/**
 * One instance per open Fastboot session. The USB receiver must never take the protocol's
 * transaction lock: it can be held by a blocking read on the very device being detached.
 * A short monitor only orders receipt publication, admission of the next OUT and detach.
 */
internal class FastbootRebootDetach(private val nowNs: () -> Long = System::nanoTime) {
    private data class Receipt(val command: String, val atNs: Long)
    private var accepted: Receipt? = null
    private var detached = false
    private var terminalCommand: String? = null

    @Synchronized fun open() { accepted = null; detached = false; terminalCommand = null }

    /** Starting any subsequent command/operation invalidates a prior expected mode change. */
    @Synchronized fun start(): Boolean {
        accepted = null
        return !detached
    }

    /** Only final OKAY of a known reboot command, never intent, USB OUT, INFO, DATA or FAIL. */
    @Synchronized fun accepted(command: String) {
        if (!detached && command in rebootCommands) accepted = Receipt(command, nowNs())
    }

    @Synchronized fun detach(): String? {
        if (detached) return null
        return seal()
    }

    /** The replacement transition, not necessarily the detach job, drains this old transport.
     * Retain its sealed receipt across that handoff, but never transfer it to another protocol. */
    @Synchronized fun retire(): String? = if (detached) terminalCommand else seal()

    private fun seal(): String? {
        detached = true
        val last = accepted ?: return null
        accepted = null
        terminalCommand = last.command.takeIf { nowNs() - last.atNs in 0..MAX_RECEIPT_AGE_NS }
        return terminalCommand
    }

    companion object {
        // A later unrelated cable removal must not be masked if a device acknowledged reboot
        // but remained enumerated. The POCO trace detached within the same second as OKAY.
        internal const val MAX_RECEIPT_AGE_NS = 10_000_000_000L
        private val rebootCommands = setOf("reboot", "reboot-bootloader", "reboot-recovery", "reboot-fastboot",
            "reboot:bootloader", "reboot:recovery", "reboot:fastboot", "reboot-edl")
    }
}
