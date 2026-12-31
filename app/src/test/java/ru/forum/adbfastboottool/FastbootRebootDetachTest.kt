package ru.forum.adbfastboottool

import org.junit.Assert.*
import org.junit.Test

class FastbootRebootDetachTest {
    @Test fun expiresAtBoundAndNeverCrossesSessionOrAdmittedOperation() {
        var clock = 0L
        val gate = FastbootRebootDetach { clock }
        gate.accepted("reboot:fastboot")
        clock = FastbootRebootDetach.MAX_RECEIPT_AGE_NS + 1
        assertNull(gate.detach())
        assertFalse(gate.start())
        gate.open()
        assertTrue(gate.start())
        assertNull(gate.detach())
        gate.open()
        gate.accepted("reboot-recovery")
        assertTrue(gate.start())
        assertNull(gate.detach())
    }

    @Test fun repliesToOtherCommandsAndLateReceiptsNeverMaskLoss() {
        for (cmd in listOf("", "reboot-disabled", "oem reboot", "flash:reboot", "getvar:product")) {
            val gate = FastbootRebootDetach()
            gate.accepted(cmd)
            assertNull(cmd, gate.detach())
            gate.accepted("reboot-fastboot")
            assertNull("no retroactive receipt", gate.detach())
        }
    }
}
