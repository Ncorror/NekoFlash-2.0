package ru.forum.adbfastboottool

import java.io.File
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.forum.adbfastboottool.device.FastbootInventoryReader
import ru.forum.adbfastboottool.engine.operation.*

class InventoryOperationEvidenceTest {
    @get:Rule val temporary = TemporaryFolder()

    private class Port : FastbootInventoryReader.Port<String> {
        var requests = 0
        override fun refreshDiagnostics() = "fixture".also { requests++ }
        override fun collectInventory(diagnostics: String): FastbootPartitionInventory.Snapshot? {
            requests++
            return null // Unavailable; never a false success.
        }
        override fun transportHealthy() = true
    }

    @Test fun cancelBetweenAdmissionAndFirstWireIntentDoesNotWedgeTheFollowingAttempt() {
        val journal = FileOperationEventJournal(temporary.newFile())
        val evidence = InventoryOperationEvidence(journal)
        val port = Port()
        var first = true
        assertThrows(CancellationException::class.java) {
            evidence.read("first", "process", 1, { true }, {
                if (first) {
                    first = false
                    evidence.recordCancelRequest("first")
                }
            }, port)
        }
        assertEquals(0, port.requests)
        val cancelled = requireNotNull(OperationLedger.recover(journal).snapshot)
        assertEquals(OperationResult.CANCELLED, cancelled.outcome)
        assertFalse(OperationFact.ITEM_STARTED in cancelled.items.single().facts)
        assertEquals(FastbootInventoryReader.Status.UNAVAILABLE,
            evidence.read("next", "process", 1, { true }, {}, port).status)
        assertEquals(2, port.requests)
        assertFalse(evidence.completed("next"))
    }

    @Test fun staleLeaseBeforeFirstWireIntentIsNotAnUnknownPhysicalRead() {
        val journal = FileOperationEventJournal(temporary.newFile())
        val port = Port()
        assertThrows(CancellationException::class.java) {
            InventoryOperationEvidence(journal).read("old", "session", 1, { false }, {
                throw CancellationException("lease lost before first call")
            }, port)
        }
        assertEquals(0, port.requests)
        val stopped = requireNotNull(OperationLedger.recover(journal).snapshot)
        assertEquals(OperationResult.CANCELLED, stopped.outcome)
        assertFalse(OperationFact.ITEM_STARTED in stopped.items.single().facts)
    }

    @Test fun newExplicitAttemptMayRecheckRepairedStorageWithoutRestartingTheApp() {
        val directory = temporary.newFolder()
        val path = File(directory, "g2-inventory.events").apply { mkdir() }
        val port = Port()
        val evidence = InventoryOperationEvidence(directory)
        assertThrows(InventoryOperationEvidence.StorageFailure::class.java) {
            evidence.read("blocked", "process", 1, { true }, {}, port)
        }
        assertEquals(0, port.requests)
        assertTrue(path.delete()) // Only this test's empty obstruction.
        evidence.read("manual-retry", "process", 1, { true }, {}, port)
        assertEquals(2, port.requests)
        assertEquals("manual-retry", OperationLedger.recover(FileOperationEventJournal(path)).snapshot?.key?.operationId)
    }
}
