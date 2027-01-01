package ru.forum.adbfastboottool

import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test
import ru.forum.adbfastboottool.FastbootInventoryCollection.ProbeReply
import ru.forum.adbfastboottool.FastbootPartitionInventory.SlotTopology

/** Host characterization. No Android context, permissive USB mock, or equipment is involved. */
class ReadOnlyInventoryContractTest {
    private val completeSingle = listOf("INFOproduct: demo", "(bootloader) partition-size:boot: 100000000",
        "TEXTpartition-type:boot: raw", "is-logical:boot: no", "has-slot:boot: no")
    private fun collect(lines: List<String>, max: Int = 24, complete: Boolean = true,
        final: String = "OKAY", reason: String? = null,
        read: (FastbootPartitionProbePlanner.Request) -> ProbeReply = { error("Unexpected read: $it") }
    ) = FastbootInventoryCollection.collect(
        FastbootGetVarAllParser.parse(lines, complete, final, reason), emptyMap(), max, read)

    @Test fun partitionSizesAndTransportCapsHaveDifferentGrammars() {
        val fields = mapOf<String?, Long?>(null to null, "" to null, "0x" to null, "0" to 0L,
            "0X00001000" to 4096L, " 00001000 " to 4096L, "100000000" to 4294967296L,
            "7fffffffffffffff" to Long.MAX_VALUE, "8000000000000000" to null,
            "+A" to null, "-1" to null, "12G" to null, "12 bytes" to null)
        fields.forEach { (raw, bytes) ->
            assertEquals("partition-size: $raw", bytes, FastbootPartitionSizeCodec.partitionBytes(raw))
        }
        // Public parser still used by the legacy port for max-download-size, not a partition.
        assertEquals(100000000L, FastbootGetVarAllParser.parseSizeValue("100000000"))
        assertEquals(4294967296L, FastbootGetVarAllParser.parseSizeValue("0x100000000"))
    }

    @Test fun completeKnownSingleRequiresNoFollowupEvenWhenViewedTwice() {
        val snapshot = collect(completeSingle)
        repeat(2) {
            assertEquals(listOf("boot"), snapshot.entries.map { it.name })
            assertEquals(4294967296L, snapshot.partition("BOOT")?.sizeBytes)
        }
        assertEquals(0, snapshot.pointQueryCount)
        assertTrue(snapshot.complete)
    }

    @Test fun partialRetainsTerminalFailureAndConcreteFacts() {
        val snapshot = collect(completeSingle, complete = false, final = "FAIL", reason = "not finished")
        assertFalse(snapshot.complete)
        assertEquals("FAIL", snapshot.finalStatus)
        assertEquals("not finished", snapshot.finalMessage)
        assertEquals(listOf("boot"), snapshot.entries.map { it.name })
        assertTrue(snapshot.warnings.map { it.code }.containsAll(listOf("PARTIAL_GETVAR_ALL", "GETVAR_ALL_FINAL_STATUS")))
    }

    @Test fun discoveryQueriesAreBoundedReadOnlyAndNeverEvidenceByThemselves() {
        val vars = mutableListOf<String>()
        val snapshot = collect(listOf("INFOall: done!")) { req ->
            vars += req.variableName
            ProbeReply.Unavailable
        }
        val allowed = Regex("(partition-size|partition-type|is-logical|has-slot):(boot|init_boot|vendor_boot|vendor_kernel_boot|recovery|dtbo|vbmeta|super)")
        assertEquals(24, vars.size)
        assertEquals(vars.size, vars.toSet().size)
        assertTrue(vars.all { allowed.matches(it) })
        assertTrue(snapshot.entries.isEmpty())
        assertEquals(SlotTopology.UNKNOWN, snapshot.topology)
        assertEquals(vars.size, snapshot.unresolvedPointQueryCount)
        assertTrue(snapshot.warnings.map { it.code }.containsAll(listOf("NO_CONCRETE_PARTITIONS", "POINT_QUERY_BUDGET_EXHAUSTED")))
    }

    @Test fun familyMetadataIsNotProofOfEitherSlotOrBasePartition() {
        val snapshot = collect(listOf("INFOhas-slot:boot: yes", "slot-count: 2"), max = 0)
        assertEquals(SlotTopology.A_B, snapshot.topology)
        assertEquals(true, snapshot.slotFamilies["boot"])
        assertTrue(snapshot.entries.isEmpty())
        assertEquals(0, snapshot.pointQueryCount)
    }

    @Test fun targetedSizeUsesSameHexRulesAsGetvarAll() {
        val missingSize = completeSingle.filterNot { "partition-size" in it }
        val transcript = mutableListOf<String>()
        val snapshot = collect(missingSize) { read ->
            assertEquals("partition-size:boot", read.variableName)
            transcript += read.variableName
            ProbeReply.Value("100000000")
        }
        assertEquals(listOf("partition-size:boot"), transcript)
        assertEquals(4294967296L, snapshot.partition("boot")?.sizeBytes)
        assertEquals(1, snapshot.pointQueryCount)
        assertEquals(0, snapshot.unresolvedPointQueryCount)
    }

    @Test fun lostSessionAbortsRemainingRequestsWithoutCountingUnsentQuery() {
        for (sent in listOf(false, true)) {
            var invocations = 0
            val snapshot = collect(emptyList()) {
                check(++invocations == 1) { "Requested extra metadata after loss" }
                ProbeReply.SessionLost(attempted = sent)
            }
            assertEquals(1, invocations)
            assertEquals(if (sent) 1 else 0, snapshot.pointQueryCount)
            assertTrue(snapshot.entries.isEmpty())
            assertTrue(snapshot.warnings.any { it.code == "POINT_QUERY_ABORTED" &&
                it.severity == FastbootPartitionInventory.WarningSeverity.CRITICAL })
        }
    }

    @Test fun cancelledPortIsNotReinterpretedAsAnEmptyInventory() {
        val stop = CancellationException("fixture cancelled")
        var requests = 0
        try {
            collect(emptyList()) { requests++; throw stop }
            fail("Cancellation must escape, not yield a successful snapshot")
        } catch (e: CancellationException) {
            assertSame(stop, e)
        }
        assertEquals(1, requests)
    }

    @Test fun blankProductInManuallyConstructedSnapshotPreservesIndependentFallback() {
        // The text parser normally ignores blank values. Snapshot is also a public value type.
        val source = FastbootGetVarAllParser.parse(emptyList()).copy(variables = mapOf("product" to " "))
        val snapshot = FastbootInventoryCollection.collect(source, mapOf("product" to "vayu"), 0) {
            error("Zero budget must not trigger I/O")
        }
        assertEquals("vayu", snapshot.product)
        assertEquals(SlotTopology.LEGACY_A_ONLY, snapshot.topology)
        assertTrue(snapshot.warnings.any { it.code == "VARIABLE_CONFLICT" })
        assertTrue(snapshot.entries.isEmpty())
    }

    @Test fun conflictingEvidenceRemainsVisibleAndDoesNotSynthesizePartitions() {
        val snapshot = collect(listOf("product: vayu", "has-slot:boot: yes",
            "partition-type:boot_a: raw", "partition-type:boot_a: ext4"), max = 0)
        assertEquals(1, snapshot.duplicateMetadataCount)
        assertEquals(listOf("boot_a"), snapshot.entries.map { it.name })
        assertEquals("ext4", snapshot.partition("boot_a")?.type)
        assertTrue(snapshot.warnings.map { it.code }.containsAll(listOf("CONFLICTING_DUPLICATE", "LEGACY_SLOT_CONTRADICTION")))
    }
}
