package ru.forum.adbfastboottool

import org.junit.Assert.*
import org.junit.Test

class FastbootEraseTargetsTest {
    @Test fun destructiveTargetsRequireProofAndRespectExplicitNames() {
        val vars = mutableMapOf("has-slot:boot" to "yes", "current-slot" to "_a", "slot-count" to "2")
        fun resolve(p: String, slot: String?, legacy: Boolean = false) =
            FastbootSlotTargets.resolve(p, slot, true, vars::get, "2", { legacy }, {})
        assertEquals(listOf("boot_b"), resolve("boot", "b"))
        assertEquals(listOf("boot_b"), resolve("boot", "other"))
        assertEquals(listOf("boot_a"), resolve("boot", null))
        assertEquals(listOf("boot_a", "boot_b"), resolve("boot", "all"))
        assertEquals(listOf("boot_b"), resolve("boot_b", "a"))
        assertEquals(listOf("xbl_ab"), resolve("xbl_ab", "all"))
        assertNull(resolve("boot", "c")); assertNull(resolve("boot", ""))
        vars.remove("slot-count")
        assertNull(resolve("boot", "b")) // Old topology alone cannot authorize an erase.
        assertNull(resolve("vendor", "all"))
        assertEquals(listOf("vendor"), resolve("vendor", "all", legacy = true))
        vars["has-slot:vendor"] = "no"
        assertEquals(listOf("vendor"), resolve("vendor", "all"))
    }
}
