package ru.forum.adbfastboottool

import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import ru.forum.adbfastboottool.device.DeviceSessionOwner
import ru.forum.adbfastboottool.device.FastbootInventoryReader

/** Typed fake read port, no USB device. The protocol's real wire assertions live in app tests. */
class FastbootInventoryReaderIndependentTest {
    private data class Diagnostics(val product: String)
    private class Target(val product: String)
    private class Port(private val product: String) : FastbootInventoryReader.Port<Diagnostics> {
        val calls = CopyOnWriteArrayList<String>()
        val healthy = AtomicBoolean(true)
        var afterDiagnostics: () -> Unit = {}
        var afterInventory: () -> Unit = {}
        var response: FastbootPartitionInventory.Snapshot? = snapshot(product)

        override fun refreshDiagnostics(): Diagnostics {
            calls += "diagnostics"
            afterDiagnostics()
            return Diagnostics(product)
        }
        override fun collectInventory(diagnostics: Diagnostics): FastbootPartitionInventory.Snapshot? {
            assertEquals(product, diagnostics.product)
            calls += "inventory"
            afterInventory()
            return response
        }
        override fun transportHealthy() = healthy.get()
    }

    companion object {
        private fun snapshot(product: String, complete: Boolean = true, status: String = "OKAY", message: String? = null) =
            FastbootPartitionInventory.from(FastbootGetVarAllParser.parse(
                listOf("INFOproduct: $product", "INFOpartition-size:boot: 100000000",
                    "INFOpartition-type:boot: raw", "INFOis-logical:boot: no"), complete, status, message))
    }

    private fun expectCancellation(block: () -> Unit) {
        try { block(); fail("A stale or cancelled read must throw, not publish or return") }
        catch (_: CancellationException) { }
    }

    @Test fun cancellationBeforeReadBetweenReadStagesAndAfterReadPreventsReturn() {
        for (stage in listOf("before", "diagnostics", "inventory")) {
            val port = Port("fixture")
            val cancelled = AtomicBoolean(stage == "before")
            if (stage == "diagnostics") port.afterDiagnostics = { cancelled.set(true) }
            if (stage == "inventory") port.afterInventory = { cancelled.set(true) }
            expectCancellation {
                FastbootInventoryReader(port).read { if (cancelled.get()) throw CancellationException(stage) }
            }
            assertEquals(stage, when (stage) {
                "before" -> emptyList()
                "diagnostics" -> listOf("diagnostics")
                else -> listOf("diagnostics", "inventory")
            }, port.calls)
        }
    }

    @Test fun partialAndUnknownTopologyRemainVisibleButNeverBecomeComplete() {
        val port = Port("unknown-fixture")
        port.response = snapshot("unknown-fixture", complete = false, status = "FAIL", message = "not all variables")
        val receipt = FastbootInventoryReader(port).read { }
        assertEquals("PARTIAL", receipt.status.name)
        val partial = requireNotNull(receipt.snapshot)
        assertFalse(partial.complete)
        assertEquals("FAIL", partial.finalStatus)
        assertEquals("not all variables", partial.finalMessage)
        assertEquals(FastbootPartitionInventory.SlotTopology.UNKNOWN, partial.topology)
        assertEquals(4294967296L, partial.partition("boot")?.sizeBytes)
        assertEquals(listOf("diagnostics", "inventory"), port.calls)
    }

    @Test fun syntacticallyNamedButUnusableMetadataAndConflictingDuplicatesAreNotComplete() {
        val inputs = listOf(
            listOf("INFOpartition-size:boot: garbage"),
            listOf("INFOpartition-size:boot: 1000", "INFOpartition-size:boot: 2000")
        )
        for (fields in inputs) {
            val port = Port("fixture").apply {
                response = FastbootPartitionInventory.from(FastbootGetVarAllParser.parse(fields))
            }
            val receipt = FastbootInventoryReader(port).read {}
            assertEquals(fields.toString(), "PARTIAL", receipt.status.name)
            assertTrue(requireNotNull(receipt.snapshot).complete) // wire OKAY alone is insufficient
            assertEquals(listOf("diagnostics", "inventory"), port.calls)
        }
        val empty = Port("fixture").apply {
            response = FastbootPartitionInventory.from(FastbootGetVarAllParser.parse(emptyList()))
        }
        assertEquals("UNAVAILABLE", FastbootInventoryReader(empty).read {}.status.name)
    }

    @Test fun contradictorySupplementalDiagnosticsDowngradeWireOkayButMatchingEvidenceDoesNot() {
        val source = FastbootGetVarAllParser.parse(listOf("INFOslot-count: 2", "INFOpartition-size:boot_a: 1000",
            "INFOpartition-type:boot_a: raw", "INFOis-logical:boot_a: no"))
        val consistent = FastbootPartitionInventory.from(source, supplementalVariables = mapOf("slot-count" to "2"))
        val contradictory = FastbootPartitionInventory.from(source, supplementalVariables = mapOf("slot-count" to "1"))
        assertFalse(consistent.warnings.any { it.code == "VARIABLE_CONFLICT" })
        assertTrue(contradictory.warnings.any { it.code == "VARIABLE_CONFLICT" })
        val metadataConflict = consistent.copy(warnings = consistent.warnings + FastbootPartitionInventory.Warning(
            "PARTITION_METADATA_CONFLICT", "Point evidence differs from listing test fixture",
            FastbootPartitionInventory.WarningSeverity.WARNING, "boot_a"))
        for ((snapshot, expected) in listOf(consistent to "COMPLETE", contradictory to "PARTIAL", metadataConflict to "PARTIAL")) {
            val port = Port("fixture").apply { response = snapshot }
            assertEquals(expected, FastbootInventoryReader(port).read {}.status.name)
        }
    }

    @Test fun unsupportedEmptyAndTransportLostRemainDistinct() {
        val unavailable = Port("fixture").apply { response = null }
        assertEquals("UNAVAILABLE", FastbootInventoryReader(unavailable).read {}.status.name)
        assertEquals(listOf("diagnostics", "inventory"), unavailable.calls)
        val lostBefore = Port("fixture").apply { healthy.set(false) }
        val before = FastbootInventoryReader(lostBefore).read {}
        assertEquals("TRANSPORT_LOST", before.status.name)
        assertTrue(lostBefore.calls.isEmpty())
        assertNull(before.diagnostics)
        assertNull(before.snapshot)
        val lostAfterDiagnostics = Port("fixture").apply { afterDiagnostics = { healthy.set(false) } }
        assertEquals("TRANSPORT_LOST", FastbootInventoryReader(lostAfterDiagnostics).read {}.status.name)
        assertEquals(listOf("diagnostics"), lostAfterDiagnostics.calls)
        val lostAfterInventory = Port("fixture").apply { afterInventory = { healthy.set(false) } }
        assertEquals("TRANSPORT_LOST", FastbootInventoryReader(lostAfterInventory).read {}.status.name)
        assertEquals(listOf("diagnostics", "inventory"), lostAfterInventory.calls)
    }

    @Test fun completedReadIncludesOnlyCollectionTimeAndDoesNotTriggerAdditionalIoWhenInspected() {
        val port = Port("fixture")
        val ticks = java.util.ArrayDeque(listOf(10_000_000L, 15_000_000L))
        val receipt = FastbootInventoryReader(port) { ticks.removeFirst() }.read { }
        assertEquals("COMPLETE", receipt.status.name)
        assertEquals(5L, receipt.collectionMs)
        assertEquals("fixture", receipt.diagnostics?.product)
        repeat(3) { assertEquals(4294967296L, receipt.snapshot?.partition("boot")?.sizeBytes) }
        assertEquals(listOf("diagnostics", "inventory"), port.calls)
        assertTrue(ticks.isEmpty())
    }

    @Test fun lateReadCannotReturnAfterReplacingTargetEvenWhenAdvertisedIdentityMatches() {
        for (product in listOf("same", "different")) {
            val owner = DeviceSessionOwner<Target, Target>()
            val first = Target("same")
            assertTrue(owner.bindFastboot(owner.advance(), first))
            val oldLease = requireNotNull(owner.captureFastboot())
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val published = AtomicReference<FastbootInventoryReader.Receipt<Diagnostics>?>()
            val old = Port("same").apply { afterInventory = {
                entered.countDown()
                check(release.await(5, SECONDS))
            } }
            val worker = Executors.newSingleThreadExecutor()
            try {
                val read = worker.submit {
                    val receipt = FastbootInventoryReader(old).read {
                        if (!owner.isCurrent(oldLease)) throw CancellationException("old binding")
                    }
                    published.set(receipt)
                }
                assertTrue(entered.await(5, SECONDS))
                val held = owner.heldResources()
                val next = owner.advance()
                assertFalse(owner.isCurrent(oldLease))
                assertNull(owner.captureFastboot())
                // Resource remains held until wire worker drains; second bind cannot occur concurrently.
                assertFalse(owner.bindFastboot(next, Target(product)))
                release.countDown()
                try { read.get(5, SECONDS); fail("Old inventory returned as current") }
                catch (e: ExecutionException) { assertTrue(e.cause is CancellationException) }
                assertTrue(owner.clearDrained(held))
                assertTrue(owner.bindFastboot(next, Target(product)))
                val newer = requireNotNull(owner.captureFastboot())
                val current = FastbootInventoryReader(Port(product)).read {
                    if (!owner.isCurrent(newer)) throw CancellationException("replacement lost")
                }
                published.set(current)
                assertFalse(owner.releaseFastboot(oldLease.generation, first))
                assertEquals(product, published.get()?.diagnostics?.product)
                assertTrue(owner.isCurrent(newer))
                assertEquals(listOf("diagnostics", "inventory"), old.calls)
            } finally {
                release.countDown()
                worker.shutdownNow()
                assertTrue(worker.awaitTermination(5, SECONDS))
            }
        }
    }
}
