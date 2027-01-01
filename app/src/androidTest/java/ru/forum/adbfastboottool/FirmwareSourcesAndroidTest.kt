package ru.forum.adbfastboottool

import android.app.Application
import android.net.Uri
import android.view.KeyEvent
import android.view.View
import android.widget.Spinner
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FirmwareSourcesAndroidTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val resolver get() = context.contentResolver
    private val uri = Uri.parse("content://${instrumentation.context.packageName}.images/image")
    private fun source() = FirmwareSource.SafDocument(uri, "provider image.img", 1)
    @Before fun resetProvider() { resolver.call(uri, "reset", null, null) }

    @Test fun realProviderDescriptorSupportsProbeReadsAndResparseWithoutFullCopy() {
        val selection = FirmwareSelection.from(source()).verify(resolver)
        assertEquals(8192L, selection.expectedSizeBytes)
        val work = File(context.cacheDir, "saf-packets").also { it.mkdirs() }
        val reconstructed = ByteArray(8192) { 0x5a }
        val opened = selection.source().open(resolver)
        try {
            assertNotNull(opened.nativeFd)
            val plan = FastbootFlashImage.prepare(opened, 5000)
            assertEquals(2L, plan.partCount)
            assertTrue(plan.forEachPart(work) { file, _, _ ->
                assertEquals(1, work.listFiles()!!.size)
                val data = file.readBytes(); val header = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
                assertTrue(data.size <= 5000)
                var pos = header.getShort(8).toInt(); var output = 0
                repeat(header.getInt(20)) {
                    val kind = header.getShort(pos).toInt() and 0xffff
                    val bytes = header.getInt(pos + 4) * 4096
                    when (kind) {
                        0xcac1 -> data.copyInto(reconstructed, output, pos + 12, pos + 12 + bytes)
                        0xcac3 -> Unit
                        else -> error("Unexpected raw resparse chunk")
                    }
                    output += bytes; pos += header.getInt(pos + 8)
                }
                assertEquals(8192, output)
                true
            })
            assertArrayEquals(ByteArray(8192) { (it % 251).toByte() }, reconstructed)
            assertTrue(work.listFiles()!!.isEmpty())
        } finally { opened.close(); work.deleteRecursively() }
        assertThrows(IOException::class.java) { opened.readFullyAt(0, ByteArray(1)) }
    }
    @Test fun pipeIsRejectedAsANonSeekableImage() {
        val pipe = source().copy(uri = uri.buildUpon().path("pipe").build())
        assertThrows(IOException::class.java) { FirmwareSelection.from(pipe).verify(resolver) }
    }
    @Test fun persistedMetadataDoesNotBypassProviderAccessDenial() {
        val selection = FirmwareSelection.from(source()).verify(resolver)
        val work = File(context.cacheDir, "saf-selection-state").also { it.mkdirs() }
        try {
            OperationRecoveryStore(work).writeQuickSource(selection)
            resolver.call(uri, "deny", null, null)
            val restored = OperationRecoveryStore(work).readQuickSource()!!
            assertEquals(selection, restored)
            assertThrows(SecurityException::class.java) { restored.verify(resolver) }
            assertNull(OperationRecoveryStore(work).readOperation())
        } finally { work.deleteRecursively() }
    }
    @Test fun changedDocumentSizeRequiresExplicitReselection() {
        val selection = FirmwareSelection.from(source()).verify(resolver)
        resolver.call(uri, "resize", "8193", null)
        assertThrows(IOException::class.java) { selection.verify(resolver) }
        assertEquals(8193L, FirmwareSelection.from(source()).verify(resolver).expectedSizeBytes)
    }
    @Test fun mixedFileAndSafQueueKeepsExactOrderAndReopensAfterStoreRecreation() {
        val work = File(context.cacheDir, "saf-queue-state").also { it.mkdirs() }
        try {
            val file = File(work, "local.img").apply { writeBytes(ByteArray(512)) }
            val local = FirmwareSelection.from(FirmwareSource.WorkspaceFile(file)).verify().queueItem("boot_b")
            val document = FirmwareSelection.from(source()).verify(resolver).queueItem("boot_a")
            OperationRecoveryStore(work).writeDraft(FlashOperationDraft(listOf(local, document)))
            val restored = OperationRecoveryStore(work).readDraft()!!
            assertEquals(listOf(local, document), restored.items)
            restored.items.forEach { assertEquals(it.expectedSizeBytes, FirmwareSelection.from(it).verify(resolver).expectedSizeBytes) }
        } finally { work.deleteRecursively() }
    }
    @Test fun realQuickScreenRestoresImageSlotAndPendingPickerEpoch() {
        instrumentation.runOnMainSync { OnboardingGate.complete(); DeviceSessionStore.viewModelStore.clear() }
        val image = File(context.filesDir, "selected-for-recreation.img").apply { writeBytes(ByteArray(8192)) }
        val vm = arrayOfNulls<DeviceViewModel>(1)
        fun waitForCheck() {
            val deadline = System.nanoTime() + 10_000_000_000L
            while (vm[0]!!.quickFlashSource.value?.checking != false) {
                check(System.nanoTime() < deadline) { "Source check did not finish" }
                Thread.sleep(10)
            }
            instrumentation.waitForIdleSync()
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    vm[0] = DeviceSessionStore.get(context.applicationContext as Application)
                    vm[0]!!.selectQuickFlashSource(FirmwareSource.WorkspaceFile(image))
                    activity.findViewById<View>(R.id.tabFastboot).performClick()
                    activity.findViewById<Spinner>(R.id.spinQuickPartition).setSelection(2)
                    activity.findViewById<View>(R.id.btnQuickSlot).performClick()
                    val picker = MainActivity::class.java.getDeclaredField("massPicker").apply { isAccessible = true }
                        .get(activity) as MassPickerGate
                    assertTrue(picker.issue(batch = true))
                }
                instrumentation.waitForIdleSync()
                repeat(5) { instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN) }
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
                instrumentation.waitForIdleSync(); waitForCheck()
                scenario.recreate()
                waitForCheck()
                scenario.onActivity { activity ->
                    assertEquals(image.name, activity.findViewById<TextView>(R.id.btnQuickSelectImage).text.toString())
                    val metadata = activity.findViewById<TextView>(R.id.tvQuickSelectedImage).text.toString()
                    assertFalse(metadata.contains(image.name))
                    assertTrue(metadata.contains(activity.getString(R.string.flash_format_raw)))
                    assertTrue(activity.findViewById<View>(R.id.btnQuickSelectImage).isEnabled)
                    assertFalse("Offline source selection must not enable a write", activity.findViewById<View>(R.id.btnQuickExecute).isEnabled)
                    assertFalse(activity.findViewById<View>(R.id.btnQuickReboot).isEnabled)
                    assertEquals(2, activity.findViewById<Spinner>(R.id.spinQuickPartition).selectedItemPosition)
                    assertTrue(activity.findViewById<TextView>(R.id.btnQuickSlot).text.contains(activity.getString(R.string.flash_rev7_slot_all)))
                    val picker = MainActivity::class.java.getDeclaredField("massPicker").apply { isAccessible = true }
                        .get(activity) as MassPickerGate
                    assertTrue(picker.outstanding)
                    assertNull(picker.drain(batch = false))
                    assertEquals(picker.generation, picker.drain(batch = true))
                    assertFalse(vm[0]!!.operationActive.value!!)
                }
                AndroidUiCapture.save(scenario, "quick-restored.png", "source-test-output")
                scenario.onActivity { it.findViewById<Spinner>(R.id.spinQuickPartition).performClick() }
                instrumentation.waitForIdleSync()
                AndroidUiCapture.save(scenario, "quick-partition-menu.png", "source-test-output")
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                instrumentation.waitForIdleSync()
                scenario.onActivity { activity ->
                    val partition = activity.findViewById<Spinner>(R.id.spinQuickPartition)
                    partition.setSelection(partition.count - 1) // Manual name
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity { activity ->
                    val manual = activity.findViewById<android.widget.EditText>(R.id.edQuickManualPartition)
                    val slot = activity.findViewById<TextView>(R.id.btnQuickSlot)
                    val target = activity.findViewById<TextView>(R.id.tvQuickTarget)
                    for (literal in listOf("boot_a", "vendor_boot_b", "xbl_ab")) {
                        manual.setText(literal)
                        assertEquals(View.GONE, slot.visibility)
                        assertEquals(literal, manual.text.toString())
                        assertEquals(activity.getString(R.string.quick_exact_target), target.text.toString())
                        assertFalse(target.text.toString().contains(literal))
                    }
                    manual.setText("boot")
                    assertEquals(View.VISIBLE, slot.visibility)
                    assertTrue(slot.text.contains(activity.getString(R.string.flash_rev7_slot_all)))
                    assertFalse(vm[0]!!.operationActive.value!!)
                }
                assertTrue(image.delete())
                scenario.onActivity { vm[0]!!.refreshQuickFlashSource() }
                instrumentation.waitForIdleSync(); waitForCheck()
                scenario.onActivity { activity ->
                    assertFalse(activity.findViewById<View>(R.id.btnQuickExecute).isEnabled)
                    assertNotNull(vm[0]!!.quickFlashSource.value!!.error)
                }
                AndroidUiCapture.save(scenario, "quick-unavailable.png", "source-test-output")
                scenario.onActivity { activity ->
                    activity.findViewById<View>(R.id.btnFastbootSectionMass).performClick()
                    vm[0]!!.addFlashQueueSource("vendor_boot_b", source())
                }
                val queueDeadline = System.nanoTime() + 10_000_000_000L
                while (vm[0]!!.queueSourceState.value!!.pending.isNotEmpty()) {
                    check(System.nanoTime() < queueDeadline) { "Queue document check did not finish" }
                    Thread.sleep(10)
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity { activity ->
                    val item = vm[0]!!.currentFlashOperationDraft().items.single()
                    assertEquals("vendor_boot_b", item.partition)
                    assertEquals(uri.toString(), item.sourceUri)
                    assertFalse("The offline queue can be prepared but not executed", activity.findViewById<View>(R.id.btnMassExecute).isEnabled)
                    assertFalse(activity.findViewById<View>(R.id.btnMassReboot).isEnabled)
                    assertFalse(vm[0]!!.operationActive.value!!)
                }
                AndroidUiCapture.save(scenario, "mass-saf-queue.png", "source-test-output")

                // Simulate Android restoring a ZIP reference after its temporary grant expired.
                scenario.onActivity { activity ->
                    val stale = FirmwareSource.SafDocument(Uri.parse("content://expired.invalid/package.zip"),
                        "unavailable.zip", 4096L)
                    MainActivity::class.java.getDeclaredField("selectedSideloadSource").apply {
                        isAccessible = true
                        set(activity, stale)
                    }
                }
                scenario.recreate()
                scenario.onActivity { activity ->
                    activity.findViewById<View>(R.id.tabAdb).performClick()
                    assertEquals(activity.getString(R.string.sideload_reselect),
                        activity.findViewById<TextView>(R.id.tvSideloadSelectedZip).text.toString())
                    assertEquals(View.GONE, activity.findViewById<View>(R.id.tvSideloadReadiness).visibility)
                    assertFalse(activity.findViewById<View>(R.id.btnStartAdbSideload).isEnabled)
                    assertTrue(activity.findViewById<View>(R.id.btnAdbSideload).isEnabled)
                    assertFalse(vm[0]!!.operationActive.value!!)
                }
            }
        } finally {
            image.delete()
            instrumentation.runOnMainSync {
                vm[0]?.clearFlashQueueDraft()
                DeviceSessionStore.viewModelStore.clear()
            }
        }
    }
}
