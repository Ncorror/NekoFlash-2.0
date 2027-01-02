package ru.forum.adbfastboottool

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class OperationRecoveryStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun record(phase: PersistedOperationPhase) = PersistedOperation(
        "attempt-1", "Прошивка boot_a", "52% · файл с пробелами\nпередано 12345 B", 123456L, 52, phase)

    @Test fun runningStateBecomesInterruptedAfterProcessDeath() {
        assertEquals(PersistedOperationPhase.INTERRUPTED, record(PersistedOperationPhase.RUNNING).afterProcessRestart().phase)
    }
    @Test fun pendingStartIsNeverResumedAfterRestart() {
        assertEquals(PersistedOperationPhase.INTERRUPTED, record(PersistedOperationPhase.PREPARING).afterProcessRestart().phase)
    }
    @Test fun allBytesTransferredWithoutFinalResultIsStillInterrupted() {
        val transferred = record(PersistedOperationPhase.RUNNING).copy(percent = 100)
        assertEquals(PersistedOperationPhase.INTERRUPTED, transferred.afterProcessRestart().phase)
    }
    @Test fun completedAndUnverifiedResultsKeepTheirMeaning() {
        listOf(PersistedOperationPhase.SUCCESS, PersistedOperationPhase.FAILED, PersistedOperationPhase.CANCELLED,
            PersistedOperationPhase.VERIFY_PENDING, PersistedOperationPhase.INTERRUPTED).forEach {
            assertEquals(record(it), record(it).afterProcessRestart())
        }
    }
    @Test fun interruptionRecoveryIsIdempotent() {
        val restored = record(PersistedOperationPhase.RUNNING).afterProcessRestart()
        assertEquals(restored, restored.afterProcessRestart())
    }
    @Test fun unicodeAndMultilineCheckpointSurvivesStoreRecreation() {
        val dir = temporary.newFolder()
        val expected = record(PersistedOperationPhase.RUNNING)
        OperationRecoveryStore(dir).writeOperation(expected)
        assertEquals(expected, OperationRecoveryStore(dir).readOperation())
        assertEquals(1, dir.listFiles()!!.size)
    }
    @Test fun finalCheckpointReplacesTheRunningRecord() {
        val store = OperationRecoveryStore(temporary.newFolder())
        store.writeOperation(record(PersistedOperationPhase.RUNNING))
        val complete = record(PersistedOperationPhase.SUCCESS).copy(percent = 100)
        store.writeOperation(complete)
        assertEquals(complete, store.readOperation())
    }
    @Test fun missingCheckpointDoesNotInventAnOperation() {
        assertNull(OperationRecoveryStore(temporary.newFolder()).readOperation())
    }
    @Test(expected = IOException::class)
    fun truncatedCheckpointCannotBecomeSuccess() {
        val dir = temporary.newFolder()
        File(dir, "last-operation.properties").writeText("schema=1\nphase=SUCCESS\n")
        OperationRecoveryStore(dir).readOperation()
    }
    @Test(expected = IOException::class)
    fun unsupportedSchemaIsReported() {
        val dir = temporary.newFolder()
        File(dir, "last-operation.properties").writeText("schema=99\n")
        OperationRecoveryStore(dir).readOperation()
    }
    @Test fun markedReceiptUsesDistinctRequiredSchemaWhileLegacyRemainsSchemaOne() {
        val dir = temporary.newFolder()
        val store = OperationRecoveryStore(dir)
        val checkpoint = File(dir, "last-operation.properties")
        val expected = record(PersistedOperationPhase.SUCCESS).copy(inventoryPilot = true)
        store.writeOperation(expected)
        assertEquals(expected, OperationRecoveryStore(dir).readOperation())
        val fields = java.util.Properties().apply { checkpoint.inputStream().use(::load) }
        assertEquals("2", fields.getProperty("schema"))
        assertEquals("inventory.v1", fields.getProperty("evidence"))

        store.writeOperation(expected.copy(inventoryPilot = false))
        val legacy = java.util.Properties().apply { checkpoint.inputStream().use(::load) }
        assertEquals("1", legacy.getProperty("schema"))
        assertNull(legacy.getProperty("evidence"))
        // Legacy completion still does not require the G2 receipt.
        assertEquals(expected.copy(inventoryPilot = false), OperationStartupRecovery.read(store,
            { error("Legacy must not require G2 receipt") }, { "unconfirmed" }, { "interrupted" })?.record)
    }

    @Test fun missingOrCorruptEvidenceMarkerCannotRecoverMarkedSuccessAsLegacy() {
        val dir = temporary.newFolder()
        val store = OperationRecoveryStore(dir)
        val checkpoint = File(dir, "last-operation.properties")
        val confirmed = record(PersistedOperationPhase.SUCCESS).copy(inventoryPilot = true)
        val corruptions: List<(java.util.Properties) -> Unit> = listOf(
            { it.remove("evidence") },
            { it.setProperty("evidence", "unknown") },
            { it.remove("evidence"); it.setProperty("evidencf", "inventory.v1") },
            { it.setProperty("schema", "1") },
            { it.remove("schema") }
        )
        for (damage in corruptions) {
            store.writeOperation(confirmed)
            val fields = java.util.Properties().apply { checkpoint.inputStream().use(::load) }
            damage(fields)
            checkpoint.outputStream().use { fields.store(it, null) }
            // Real startup reader; not just a format-helper unit test.
            assertThrows(IOException::class.java) {
                OperationStartupRecovery.read(store, { true }, { "unconfirmed" }, { "interrupted" })
            }
        }
        store.writeOperation(confirmed)
        assertEquals(PersistedOperationPhase.INTERRUPTED, OperationStartupRecovery.read(store,
            { false }, { "unconfirmed" }, { "interrupted" })?.record?.phase)
    }

    @Test fun orderedQueueSurvivesStoreRecreationWithoutAnExecutor() {
        val dir = temporary.newFolder()
        val image = temporary.newFile("boot image.img").apply { writeText("payload") }
        val first = FlashQueueDraftItem("boot_b", image.toURI().toString(), image.name, image.length(), 123456)
        val second = first.copy(partition = "boot_a")
        val draft = FlashOperationDraft(listOf(first, second), slot = "b")
        OperationRecoveryStore(dir).writeDraft(draft)
        val restored = OperationRecoveryStore(dir).readDraft()!!
        assertEquals(listOf("boot_b", "boot_a"), restored.items.map { it.partition })
        assertEquals(draft.items, restored.items)
        assertEquals("b", restored.slot)
    }
    @Test fun legacyAndOtherTaskRecordsNeverRestoreAcrossNewTaskBoundary() {
        val store = OperationRecoveryStore(temporary.newFolder())
        val image = temporary.newFile("selected.img").apply { writeText("unchanged") }
        val selection = FirmwareSelection(image.toURI().toASCIIString(), image.name, image.length())
        val draft = FlashOperationDraft(listOf(selection.queueItem("boot")))
        val running = record(PersistedOperationPhase.RUNNING)
        store.writeOperation(running)
        store.writeDraft(draft); store.writeQuickSource(selection) // #1042 unscoped metadata
        assertNull(store.readDraft("new-task")); assertNull(store.readQuickSource("new-task"))
        store.writeDraft(draft, "old"); store.writeQuickSource(selection, "old")
        assertNull(store.readDraft("new-task")); assertNull(store.readQuickSource("new-task"))
        assertEquals(draft.items, store.readDraft("old")!!.items)
        assertEquals(selection, store.readQuickSource("old"))
        store.forgetTemporaryForms()
        assertNull(store.readDraft()); assertNull(store.readQuickSource())
        assertEquals(running, store.readOperation())
        assertEquals("unchanged", image.readText())
    }
    @Test fun clearingDraftPersistsAnEmptyQueue() {
        val store = OperationRecoveryStore(temporary.newFolder())
        store.writeDraft(FlashOperationDraft())
        assertTrue(store.readDraft()!!.items.isEmpty())
    }
}
