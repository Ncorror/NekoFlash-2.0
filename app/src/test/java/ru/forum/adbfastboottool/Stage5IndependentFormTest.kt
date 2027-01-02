package ru.forum.adbfastboottool

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * Acceptance tests against public UI interactions and the process session, not a second
 * implementation of the UI's rules. No fake or real USB peer, no service submission.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Stage5IndependentFormTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val vm: DeviceViewModel get() = DeviceSessionStore.get(app)

    private fun until(description: String, ok: () -> Boolean) {
        val deadline = System.nanoTime() + 8_000_000_000L
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (ok()) return
            Thread.sleep(8)
        } while (System.nanoTime() < deadline)
        fail(description)
    }

    private fun expectPicker(a: MainActivity, view: View, multiple: Boolean = false): Int {
        assertTrue("offline selection is accessible", view.isEnabled)
        assertTrue("picker field accepts click", view.performClick())
        shadowOf(Looper.getMainLooper()).idle()
        val launched = checkNotNull(shadowOf(a).nextStartedActivityForResult) {
            "The field must open SAF directly, without a second source-selection dialog"
        }
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, launched.intent.action)
        assertTrue(launched.intent.hasCategory(Intent.CATEGORY_OPENABLE))
        assertEquals(multiple, launched.intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
        return launched.requestCode
    }

    private fun boot() = Robolectric.buildActivity(MainActivity::class.java).setup()
    private fun prep() { RobolectricStorageFixture.installPrimaryExternalDirectory(); OnboardingGate.complete() }
    private fun clean() {
        DeviceSessionStore.viewModelStore.clear()
        DeviceSessionStore.checkpointWriter.barrier()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun cancelSystemQuickPickerPreservesTheExactSourceAndClearSurvivesRecreation() {
        prep()
        val screen = boot()
        val file = File.createTempFile("verified-", ".img", app.filesDir).apply { writeBytes(ByteArray(4096){0x47}) }
        val original = file.readBytes()
        try {
            val a = screen.get()
            vm.selectQuickFlashSource(FirmwareSource.WorkspaceFile(file))
            until("selection ready") { vm.currentQuickFlashSelection()?.displayName == file.name }
            val picker = a.findViewById<TextView>(R.id.btnQuickSelectImage)
            val rc = expectPicker(a, picker)
            assertTrue(a.activityResultRegistry.dispatchResult(rc, Activity.RESULT_CANCELED, null))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(file.name, picker.text.toString())
            // Dynamic lookup lets this same contract compile and run (RED) against #1042.
            val clear = a.resources.getIdentifier("btnQuickClearImage", "id", a.packageName)
            assertNotEquals("accessible clear control in Quick", 0, clear)
            assertTrue(a.findViewById<View>(clear).performClick())
            until("state/metadata must be empty") { vm.quickFlashSource.value?.selection == null }
            screen.recreate()
            until("clear survives recreation") {
                val b = screen.get()
                file.name != b.findViewById<TextView>(R.id.btnQuickSelectImage).text.toString() &&
                    !b.findViewById<View>(R.id.btnQuickExecute).isEnabled && vm.quickFlashSource.value?.selection == null
            }
            assertArrayEquals("clear never unlinks or truncates source", original, file.readBytes())
            assertFalse(vm.operationActive.value == true)
        } finally { screen.pause().stop().destroy(); clean(); file.delete() }
    }

    @Test fun malformedQuickResultRemainsVisibleUntilClearAcrossRecreation() {
        prep(); val screen = boot()
        try {
            val a = screen.get()
            val request = expectPicker(a, a.findViewById(R.id.btnQuickSelectImage))
            assertTrue(a.activityResultRegistry.dispatchResult(request, Activity.RESULT_OK, Intent()))
            shadowOf(Looper.getMainLooper()).idle()
            fun assertRejected(b: MainActivity) {
                val feedback = b.findViewById<TextView>(R.id.tvQuickSelectedImage)
                assertEquals(b.getString(R.string.selection_no_document), feedback.text.toString())
                assertEquals(b.getColor(R.color.selection_error), feedback.currentTextColor)
                assertEquals(View.VISIBLE, b.findViewById<View>(R.id.btnQuickClearImage).visibility)
                assertFalse(b.findViewById<View>(R.id.btnQuickExecute).isEnabled)
            }
            assertRejected(a)
            screen.recreate()
            val b = screen.get()
            assertRejected(b)
            val cancelled = expectPicker(b, b.findViewById(R.id.btnQuickSelectImage))
            assertTrue(b.activityResultRegistry.dispatchResult(cancelled, Activity.RESULT_CANCELED, null))
            shadowOf(Looper.getMainLooper()).idle()
            assertRejected(b)
            assertTrue(b.findViewById<View>(R.id.btnQuickClearImage).performClick())
            assertEquals(View.GONE, b.findViewById<View>(R.id.btnQuickClearImage).visibility)
            screen.recreate()
            assertEquals(View.GONE, screen.get().findViewById<View>(R.id.btnQuickClearImage).visibility)
            assertFalse(vm.operationActive.value == true)
        } finally { screen.pause().stop().destroy(); clean() }
    }

    @Test fun malformedPickerResultsAreNotCancellationAndNeverMapSubset() {
        val one = DocumentPickerContract(false)
        val many = DocumentPickerContract(true)
        val a = android.net.Uri.parse("content://fixture/a")
        val b = android.net.Uri.parse("content://fixture/b")
        assertFalse(one.parseResult(Activity.RESULT_CANCELED, Intent().setData(a)).accepted)
        assertTrue(one.parseResult(Activity.RESULT_OK, Intent()).malformed)
        val clip = android.content.ClipData.newRawUri("fixture", a).apply {
            addItem(android.content.ClipData.Item(b)); addItem(android.content.ClipData.Item(a))
        }
        val ok = many.parseResult(Activity.RESULT_OK, Intent().setData(a).apply { clipData = clip })
        assertFalse(ok.malformed)
        assertEquals(listOf(a, b), ok.documents)
        clip.addItem(android.content.ClipData.Item(android.net.Uri.parse("file:///fixture")))
        val bad = many.parseResult(Activity.RESULT_OK, Intent().apply { clipData = clip })
        assertTrue(bad.accepted)
        assertTrue(bad.malformed)
        assertTrue(bad.documents.isEmpty())
    }

    @Test fun feedbackBindingDoesNotDependOnChildOrderAndRestoresStyle() {
        prep(); val screen = boot()
        try {
            val a = screen.get()
            val group = android.widget.LinearLayout(a)
            group.setPaddingRelative(3, 5, 7, 9)
            val sibling = View(a)
            val heading = TextView(a).apply { id = R.id.selectionHeading }
            val detail = TextView(a)
            group.addView(sibling); group.addView(heading); group.addView(detail)
            val picker = com.google.android.material.button.MaterialButton(a)
            val original = picker.strokeColor
            detail.selectionFeedback("Reason", R.string.selection_problem, picker, "test.img")
            assertEquals(a.getString(R.string.selection_named, a.getString(R.string.selection_problem), "test.img"), heading.text.toString())
            assertEquals(a.getColor(R.color.selection_error), detail.currentTextColor)
            assertNotNull(group.background)
            detail.selectionFeedback("Reason", R.string.selection_problem, picker, "test.img")
            assertEquals("Reason", detail.text.toString())
            detail.selectionFeedback("Warning", R.string.selection_picker_problem, picker,
                severity = SelectionFeedbackSeverity.WARNING)
            assertEquals(a.getColor(R.color.log_warning), detail.currentTextColor)
            assertNull(group.background)
            detail.selectionFeedback(null, picker = picker)
            assertEquals(original, picker.strokeColor)
            assertEquals(listOf(3, 5, 7, 9), listOf(group.paddingStart, group.paddingTop, group.paddingEnd, group.paddingBottom))
            assertEquals(View.GONE, group.visibility)
            val unrelated = android.widget.LinearLayout(a)
            val standalone = TextView(a)
            unrelated.addView(standalone)
            standalone.selectionFeedback(null)
            assertEquals(View.VISIBLE, unrelated.visibility)
        } finally { screen.pause().stop().destroy(); clean() }
    }

    @Test fun sideloadDirectPickerCancelDoesNotAdmitAnyOfflineTransfer() {
        prep(); val screen = boot()
        try {
            val a = screen.get()
            val rc = expectPicker(a, a.findViewById(R.id.btnAdbSideload))
            assertTrue(a.activityResultRegistry.dispatchResult(rc, Activity.RESULT_CANCELED, null))
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(a.findViewById<View>(R.id.btnStartAdbSideload).isEnabled)
            assertFalse(vm.operationActive.value == true)
        } finally { screen.pause().stop().destroy(); clean() }
    }

    @Test @Config(qualifiers = "ru-rRU-w320dp-h480dp-land-night")
    fun massSingleAndMultipleUseSafAndClearRequiresPositiveConsent() {
        prep(); val screen = boot()
        val file = File.createTempFile("kept-", ".img", app.filesDir).apply { writeBytes(ByteArray(4096){0x47}) }
        try {
            val a = screen.get()
            a.findViewById<View>(R.id.tabFastboot).performClick()
            a.findViewById<View>(R.id.btnFastbootSectionMass).performClick()
            val ui = org.robolectric.util.ReflectionHelpers.getField<MassFlashQueueUi>(a, "massQueueUi")
            fun control(name: String): View {
                val id = a.resources.getIdentifier(name, "id", a.packageName)
                assertNotEquals("Missing $name", 0, id)
                // Queue title/clear may live outside RecyclerView in portrait. In
                // Robolectric the list header can exist before its first mock layout.
                return requireNotNull(a.findViewById<View>(id) ?: ui.header.findViewById<View>(id)) { "Missing action $name" }
            }
            for ((button, many) in listOf("btnMassSelectImage" to false, "btnMassSelectMultiple" to true)) {
                val rc = expectPicker(a, control(button), many)
                assertTrue(a.activityResultRegistry.dispatchResult(rc, Activity.RESULT_CANCELED, null))
                assertTrue(vm.currentFlashOperationDraft().items.isEmpty())
            }
            vm.addFlashQueueFile("recovery", file)
            until("queue fully verified") { vm.currentFlashOperationDraft().items.size == 1 &&
                vm.queueSourceState.value?.saving == false }
            val before = vm.currentFlashOperationDraft().items
            fun ask(): androidx.appcompat.app.AlertDialog {
                val button = control("btnMassClearQueue")
                assertTrue(button.isEnabled && button.performClick())
                shadowOf(Looper.getMainLooper()).idle()
                return org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            }
            ask().getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(before, vm.currentFlashOperationDraft().items)
            ask().getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            until("confirmation cleared queue") { vm.currentFlashOperationDraft().items.isEmpty() }
            assertEquals(4096L, file.length())
            assertFalse(ui.execute.isEnabled)
            assertFalse(vm.operationActive.value == true)
        } finally { screen.pause().stop().destroy(); clean(); file.delete() }
    }

    @Test fun finishingTheTaskNotBackgroundingItDropsOnlyTemporaryFilesAndQueue() {
        prep()
        var screen = boot()
        val f = File.createTempFile("independent-", ".img", app.filesDir).apply { writeBytes(ByteArray(8192){0x39}) }
        try {
            vm.selectQuickFlashSource(FirmwareSource.WorkspaceFile(f))
            vm.addFlashQueueFile("recovery", f)
            until("both drafts exist") {
                vm.currentQuickFlashSelection()?.displayName == f.name &&
                    vm.currentFlashOperationDraft().items.singleOrNull()?.displayName == f.name &&
                    vm.queueSourceState.value?.saving == false
            }
            screen.pause().stop().restart().start().resume().visible()
            // Resume revalidates the provider asynchronously; VERIFYING is not a lost file.
            until("background/resume retains the selection and queue after revalidation") {
                vm.currentQuickFlashSelection()?.displayName == f.name &&
                    vm.currentFlashOperationDraft().items.singleOrNull()?.partition == "recovery"
            }
            screen.recreate()
            until("rotation is not a new task") { vm.currentQuickFlashSelection()?.displayName == f.name &&
                vm.currentFlashOperationDraft().items.singleOrNull()?.partition == "recovery" }
            screen.get().finish()
            screen.pause().stop().destroy()
            // Deliberately keep the process alive. A newly independent launch must re-enter the
            // mandatory Welcome gate; completing it here is only a test-fixture replacement for
            // a real user tap. Without it Main redirects and never attaches the next UI task.
            OnboardingGate.complete()
            screen = boot()
            assertNotNull("new Main reached its actual UI", screen.get().findViewById<View>(R.id.tabHome))
            until("fresh task must not revive the finished task's sources") {
                vm.quickFlashSource.value?.selection == null && vm.currentFlashOperationDraft().items.isEmpty()
            }
            assertEquals(8192L, f.length())
            assertFalse(vm.operationActive.value == true)
        } finally { screen.pause().stop().destroy(); clean(); f.delete() }
    }
}
