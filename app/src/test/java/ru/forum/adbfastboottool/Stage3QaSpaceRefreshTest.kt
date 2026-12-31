package ru.forum.adbfastboottool

import android.content.DialogInterface
import android.os.Environment
import android.os.Looper
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.MutableLiveData
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs
import org.robolectric.util.ReflectionHelpers

/** Android may report updated free blocks after a file was unlinked. Returning from a
 * terminal result must not leave the old number cached until the user picks a new document. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
class Stage3QaSpaceRefreshTest {
    @Test fun freeSpaceIsCurrentWhenUserReturnsFromCancelledConversion() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        OnboardingGate.complete()
        val screen = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = screen.get()
            val vm = DeviceSessionStore.get(activity.application)
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "NekoFlash")
            assertTrue(dir.mkdirs() || dir.isDirectory)
            val free = activity.findViewById<TextView>(R.id.sparseFree)
            fun report(blocks: Int) = ShadowStatFs.registerStats(dir, 1_000_000, blocks, blocks)
            fun expect(blocks: Int) {
                val expected = activity.imageSize(blocks * ShadowStatFs.BLOCK_SIZE.toLong())
                val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                do {
                    shadowOf(Looper.getMainLooper()).idle()
                    if (free.text.toString() == expected) return
                    Thread.sleep(5)
                } while (System.nanoTime() < limit)
                assertEquals(expected, free.text.toString())
            }
            report(64 * 1024)
            assertTrue(activity.findViewById<android.view.View>(R.id.tabFastboot).performClick())
            assertTrue(activity.findViewById<android.view.View>(R.id.btnFastbootSectionTools).performClick())
            expect(64 * 1024)
            // Use the VM's real observable and actual dialog button/observer, without
            // assuming how long FUSE might take to account a real 5-GiB file.
            @Suppress("UNCHECKED_CAST")
            val state = vm.workspaceImport.state as MutableLiveData<WorkspaceImportController.State?>
            report(32 * 1024)
            state.value = WorkspaceImportController.State(sparse = true, name = "qa.img",
                phase = WorkspaceImportController.Phase.CANCELLED)
            val dialog = ReflectionHelpers.getField<AlertDialog>(activity, "importDialog")
            expect(32 * 1024)
            report(128 * 1024)
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            expect(128 * 1024)
        } finally {
            screen.pause().stop().destroy()
            DeviceSessionStore.viewModelStore.clear()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
