package ru.forum.adbfastboottool

import android.view.View
import android.widget.ListView
import android.widget.TextView
import org.junit.Assert.assertTrue
import android.os.Bundle
import android.os.Looper
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 34])
class AdbDeviceFilesDialogTest {
    class Screen : AppCompatActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_NekoFlash)
            super.onCreate(savedInstanceState)
        }
    }

    @Test fun aLateListingDoesNotOverwriteTheCurrentDirectory() {
        val controller = Robolectric.buildActivity(Screen::class.java).setup()
        try {
            var downloaded: String? = null
            var olderRequest: Continuation<List<AdbDeviceDirectory.Entry>?>? = null
            val browser = AdbDeviceFilesDialog(
                activity = controller.get(),
                initialDirectory = "/sdcard",
                list = { path ->
                    when (path) {
                        "/sdcard/older" -> suspendCoroutine { olderRequest = it }
                        "/sdcard/newer" -> listOf(AdbDeviceDirectory.Entry("fresh.txt", false))
                        else -> emptyList()
                    }
                },
                pull = { downloaded = it; true },
                send = {}
            )
            browser.show()
            shadowOf(Looper.getMainLooper()).idle()

            // Simulate two queued navigation requests whose ADB responses arrive out of order.
            val open = AdbDeviceFilesDialog::class.java.getDeclaredMethod("open", String::class.java)
            open.isAccessible = true
            open.invoke(browser, "/sdcard/older")
            shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(olderRequest)

            open.invoke(browser, "/sdcard/newer")
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            val rows = dialog.findViewById<ListView>(R.id.deviceEntries)!!
            assertEquals("fresh.txt", rows.adapter.getItem(0).toString())

            olderRequest!!.resume(listOf(AdbDeviceDirectory.Entry("stale.txt", false)))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("fresh.txt", rows.adapter.getItem(0).toString())
            rows.performItemClick(null, 0, rows.adapter.getItemId(0))
            assertEquals(null, downloaded)
            assertFalse(dialog.findViewById<View>(R.id.transferAction)!!.isShown)
            assertTrue(dialog.findViewById<TextView>(R.id.transferDestination)!!.text.contains("fresh.txt"))
            dialog.findViewById<View>(R.id.transferDownload)!!.performClick()
            assertEquals("/sdcard/newer/fresh.txt", downloaded)
            assertFalse(dialog.isShowing)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun retryReadsTheSameFolderAndEmptyListingAllowsOnlyUpload() {
        val controller = Robolectric.buildActivity(Screen::class.java).setup()
        try {
            val reads = mutableListOf<String>()
            val dialog = AdbDeviceFilesDialog(
                controller.get(), "/sdcard/Download",
                list = { path -> reads.add(path); if (reads.size == 1) null else emptyList() },
                pull = { error("Unexpected download") }, send = { error("Unexpected upload") }
            ).show()
            shadowOf(Looper.getMainLooper()).idle()
            val retry = dialog.findViewById<View>(R.id.transferAlternative)!!
            assertTrue(retry.isShown)
            retry.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("/sdcard/Download", "/sdcard/Download"), reads)
            assertFalse(retry.isShown)
            assertTrue(dialog.findViewById<View>(R.id.transferAction)!!.isShown)
            dialog.dismiss()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun uploadSelectionAndDirectoryConfirmationDoNotTriggerEachOther() {
        val controller = Robolectric.buildActivity(Screen::class.java).setup()
        try {
            var sent: String? = null
            var received: String? = null
            val dialog = AdbDeviceFilesDialog(
                controller.get(), "/sdcard/Download",
                list = { listOf(AdbDeviceDirectory.Entry("test.bin", false)) },
                pull = { received = it; true }, send = { sent = it }
            ).show()
            shadowOf(Looper.getMainLooper()).idle()
            val rows = dialog.findViewById<ListView>(R.id.deviceEntries)!!
            val other = dialog.findViewById<View>(R.id.transferAlternative)!!
            rows.performItemClick(null, 0, 0)
            other.performClick()
            assertEquals(null, received)
            assertEquals(null, sent)
            assertFalse(dialog.findViewById<View>(R.id.transferDownload)!!.isShown)
            dialog.findViewById<View>(R.id.transferAction)!!.performClick()
            assertEquals("/sdcard/Download", sent)
            other.performClick()
            val cancelled = ShadowDialog.getLatestDialog() as AlertDialog
            cancelled.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(null, received)
            assertTrue(dialog.isShowing)
            other.performClick()
            val confirm = ShadowDialog.getLatestDialog() as AlertDialog
            assertEquals(null, received)
            confirm.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            // AppCompat posts the button callback and dismiss to the main looper.
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("/sdcard/Download/", received)
            assertFalse(dialog.isShowing)
        } finally { controller.pause().stop().destroy() }
    }
}
