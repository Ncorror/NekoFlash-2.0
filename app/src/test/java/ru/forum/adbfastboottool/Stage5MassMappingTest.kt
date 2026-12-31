package ru.forum.adbfastboottool

import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.descendants
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 34])
class Stage5MassMappingTest {
    class Host : AppCompatActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_NekoFlash)
            super.onCreate(savedInstanceState)
        }
    }

    private fun item(partition: String) = FlashQueueDraftItem(
        partition, "content://fixture/$partition", "$partition.img", 4096, 123
    )

    @Test fun retargetRetainsIdentityAndOrderAndRejectsStaleOrUnreviewedReplacement() {
        val old = item("recovery")
        val first = item("boot")
        val last = item("dtbo")
        val draft = FlashOperationDraft(listOf(first, old, last), 6, "a")
        fun change(expected: FlashQueueDraftItem, destination: String, allowed: Boolean = false) =
            FlashOperationDraftPolicy.retarget(draft, expected, destination, allowed)
        assertSame(draft, change(old, "boot"))
        assertSame(draft, change(old.copy(sourceUri = "content://fixture/stale"), "boot", true))
        assertSame(draft, change(old, "../wrong name"))
        assertEquals(draft.copy(items = listOf(first, old.copy(partition = "boot_b"), last), revision = 7),
            change(old, "boot_b"))
        assertEquals(draft.copy(items = listOf(old.copy(partition = "boot"), last), revision = 7),
            change(old, "boot", true))
    }

    @Test fun stalePickerCannotBeReboundAfterClearOrRecreation() {
        var gate = MassPickerGate.restore(null)
        assertTrue(gate.issue(batch = false))
        assertFalse(gate.issue(batch = true))
        gate.invalidate()
        gate = MassPickerGate.restore(Bundle().also(gate::save))
        assertTrue(gate.outstanding)
        assertNull(gate.drain(batch = true)) // unsolicited callback must not consume the old request
        assertFalse(gate.issue(batch = false))
        assertNull(gate.drain(batch = false)) // actual previous result, invalidated by Clear All
        assertTrue(gate.issue(batch = true))
        assertEquals(1L, gate.drain(batch = true))
        val legacy = MassPickerGate.restore(Bundle().apply { putString("mass_picker_partition", "boot") })
        assertTrue(legacy.outstanding)
        assertEquals(0L, legacy.drain(batch = false))
    }

    @Test @Config(sdk = [34])
    fun replacingExistingPartitionRequiresConfirmationAndPreservesTheEditedImage() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        OnboardingGate.complete()
        val ctl = Robolectric.buildActivity(MainActivity::class.java).setup()
        val ctx = ctl.get()
        val vm = DeviceSessionStore.get(ctx.application)
        try {
            fun row(target: String) {
                val source = java.io.File(ctx.cacheDir, "$target.img").apply { writeBytes(ByteArray(512)) }
                vm.addFlashQueueFile(target, source)
            }
            row("boot"); row("recovery")
            val original = vm.currentFlashOperationDraft()
            val old = original.items.single { it.partition == "recovery" }
            val dialog = MassFlashImageMappingDialog.edit(old, listOf("boot", "recovery"), 0L)
            dialog.showNow(ctx.supportFragmentManager, MassFlashImageMappingDialog.RESULT_KEY)
            shadowOf(Looper.getMainLooper()).idle()
            val form = dialog.requireDialog() as AlertDialog
            val add = form.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
            val field = (form.window!!.decorView as ViewGroup).descendants.filterIsInstance<EditText>().single()
            field.setText("boot")
            assertTrue(add.performClick())
            fun confirmation() = (org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog)
                .also { assertNotSame(form, it); assertTrue(it.isShowing) }
            val first = confirmation()
            val details = first.findViewById<android.widget.TextView>(android.R.id.message)!!.text.toString()
            assertTrue(details.contains("recovery.img") && details.contains("boot.img"))
            assertTrue(first.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(original, vm.currentFlashOperationDraft()); assertTrue(form.isShowing)
            assertTrue(add.performClick())
            assertTrue(confirmation().getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(old.copy(partition = "boot")), vm.currentFlashOperationDraft().items)
            assertFalse(vm.operationActive.value == true)
        } finally {
            ctl.pause().stop().destroy()
            DeviceSessionStore.viewModelStore.clear()
            DeviceSessionStore.checkpointWriter.barrier()
            OnboardingGate.endSession()
        }
    }

    @Test fun automaticTargetRequiresExactKnownNameOrLiteralSlotSuffix() {
        val options = listOf("boot", "recovery", "deviceSpecific")
        fun guess(s: String) = MassFlashImageMappingDialog.suggest(s, options)
        assertEquals("recovery", guess("recovery.img"))
        assertEquals("boot_b", guess("boot_b.img"))
        assertEquals("deviceSpecific", guess("deviceSpecific.bin"))
        assertEquals("", guess("patched-recovery.img")); assertEquals("", guess("BOOT.img"))
        assertEquals("", guess("boot_b_b.img"))
    }

    @Test fun mappingKeepsExactSourcesRejectsDuplicateTargetsAndAllowsManualInput() {
        val ctl = Robolectric.buildActivity(Host::class.java).setup()
        try {
            val fm = ctl.get().supportFragmentManager
            var result: Bundle? = null
            fm.setFragmentResultListener(MassFlashImageMappingDialog.RESULT_KEY, ctl.get()) { _, value -> result = value }
            val uris = listOf(Uri.parse("content://fixture/boot.img"), Uri.parse("content://fixture/custom.img"))
            val f = MassFlashImageMappingDialog.create(uris, listOf("boot", "recovery"), 4)
            f.showNow(fm, "stage5-mass-test")
            val d = f.requireDialog() as AlertDialog
            val add = d.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            do {
                shadowOf(Looper.getMainLooper()).idle()
                if (add.isEnabled) break
                Thread.sleep(5)
            } while (System.nanoTime() < deadline)
            assertTrue(add.isEnabled)
            val win = requireNotNull(d.window)
            assertEquals(0, win.attributes.flags and WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
            val fields = (win.decorView as ViewGroup).descendants.filterIsInstance<EditText>().toList()
            assertEquals(listOf("boot", ""), fields.map { it.text.toString() })
            fields[1].setText("boot"); assertTrue(add.performClick())
            assertNotNull(fields[1].error); assertNull(result)
            fields[1].setText("custom_a"); assertTrue(add.performClick())
            val verified = requireNotNull(result)
            assertEquals(4L, MassFlashImageMappingDialog.epoch(verified))
            val mapped = MassFlashImageMappingDialog.readResult(verified)
            assertEquals(listOf("boot", "custom_a"), mapped.map { it.first })
            assertEquals(uris, mapped.map { (it.second as FirmwareSource.SafDocument).uri })
        } finally { ctl.pause().stop().destroy() }
    }
}
