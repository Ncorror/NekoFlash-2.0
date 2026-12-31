package ru.forum.adbfastboottool

import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Real ContentResolver/FDs. Uses only this test's temporary directory, never starts recovery. */
@RunWith(AndroidJUnit4::class)
class Stage5SideloadPackageAndroidTest {
    private val ins get() = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = ins.targetContext

    private fun archive(file: File, vararg entries: Pair<String, String>): File {
        ZipOutputStream(file.outputStream()).use { z ->
            for ((name, value) in entries) {
                z.putNextEntry(ZipEntry(name)); z.write(value.toByteArray()); z.closeEntry()
            }
        }
        return file
    }
    private fun pick(s: ActivityScenario<MainActivity>, file: File) {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
        // The DocumentsUI paths have their own external-window/cancellation test. Here inject
        // a real content URI at the result boundary, not a local-file-only validation shortcut.
        s.onActivity { a ->
            MainActivity::class.java.getDeclaredMethod("readSideloadChoice", Uri::class.java)
                .apply { isAccessible = true }.invoke(a, uri)
        }
    }
    private fun awaitUi(s: ActivityScenario<MainActivity>, label: String, condition: (MainActivity) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        do {
            var ready = false
            s.onActivity { ready = condition(it) }
            if (ready) return
            SystemClock.sleep(40)
        } while (SystemClock.uptimeMillis() < deadline)
        fail("No UI acknowledgment: $label")
    }
    @Test fun updateZipAcceptedButSameMimeRenamedApkAndTruncatedZipAreNotSelected() {
        ins.runOnMainSync { OnboardingGate.complete() }
        val parent = File(ctx.cacheDir, "shared-logs").apply { mkdirs() }
        val dir = Files.createTempDirectory(parent.toPath(), "stage5-fixture-").toFile()
        val accepted = archive(File(dir, "test-recovery.zip"),
            "META-INF/com/google/android/update-binary" to "fixture-data-only",
            "META-INF/com/google/android/updater-script" to "fixture-data-only")
        val masked = archive(File(dir, "renamed-update.zip"),
            "AndroidManifest.xml" to "fixture", "classes.dex" to "dex", "assets/fixture" to "1")
        val cut = File(dir, "incomplete.zip").apply { writeBytes(accepted.readBytes().dropLast(17).toByteArray()) }
        val photos = archive(File(dir, "photos.zip"), "IMG-001.jpg" to "fixture-data-only")
        val inputs = listOf(accepted, masked, cut, photos).associateWith { it.readBytes() }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { s ->
                s.onActivity { it.findViewById<View>(R.id.tabAdb).performClick() }
                pick(s, accepted)
                awaitUi(s, "accepted valid ZIP") {
                    it.findViewById<TextView>(R.id.btnAdbSideload).text.toString() == accepted.name
                }
                for ((invalid, reason) in listOf(masked to "sideload_zip_is_apk", cut to "sideload_zip_invalid",
                        photos to "sideload_zip_not_update")) {
                    pick(s, invalid)
                    awaitUi(s, "specific localized rejection of ${invalid.name}") { a ->
                        val id = a.resources.getIdentifier(reason, "string", a.packageName)
                        id != 0 && a.findViewById<TextView>(R.id.tvSideloadSelectedZip).text.toString() == a.getString(id)
                    }
                    s.onActivity { a ->
                        assertNotEquals(invalid.name, a.findViewById<TextView>(R.id.btnAdbSideload).text.toString())
                        assertFalse(a.findViewById<View>(R.id.btnStartAdbSideload).isEnabled)
                        assertTrue(a.findViewById<View>(R.id.btnClearSideloadSelection).performClick())
                    }
                }
                pick(s, accepted)
                awaitUi(s, "valid re-selection after clear/error") {
                    it.findViewById<TextView>(R.id.btnAdbSideload).text.toString() == accepted.name
                }
                s.onActivity { a ->
                    assertTrue(a.findViewById<View>(R.id.btnClearSideloadSelection).performClick())
                    assertFalse(a.findViewById<View>(R.id.btnStartAdbSideload).isEnabled)
                }
                inputs.forEach { (file, expected) -> assertArrayEquals(expected, file.readBytes()) }
            }
        } finally { dir.deleteRecursively() }
    }
}
