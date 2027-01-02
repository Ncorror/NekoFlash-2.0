package ru.forum.adbfastboottool

import android.graphics.Rect
import android.net.Uri
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** UI fixture exercises the real installed preview helpers, never starts conversion or flashing. */
@RunWith(AndroidJUnit4::class)
class ConverterSelectionAndroidTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun until(scenario: ActivityScenario<MainActivity>, condition: (MainActivity) -> Boolean) {
        awaitCondition {
            var ready = false
            scenario.onActivity { ready = condition(it) }
            ready
        }
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "converter UI or provider did not settle" }
            Thread.sleep(25)
        }
    }

    private fun expectEmpty(activity: MainActivity) {
        assertEquals(View.GONE, activity.findViewById<View>(R.id.btnClearConverterSelection).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.imageResultFields).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.imagePartitions).visibility)
        assertEquals("", activity.findViewById<TextView>(R.id.sparseSize).text.toString())
        assertEquals("", activity.findViewById<TextView>(R.id.sparseInfo).text.toString())
        assertEquals("", activity.findViewById<EditText>(R.id.sparseOutput).text.toString())
        assertFalse(activity.findViewById<View>(R.id.sparseConvert).isEnabled)
    }

    @Test fun clearAcrossFourModesDetachesPreviewAndPreservesFilesEvenAfterRecreation() {
        instrumentation.runOnMainSync { OnboardingGate.complete() }
        val dir = File(instrumentation.targetContext.cacheDir, "converter-clear-" + java.util.UUID.randomUUID())
        check(dir.mkdir())
        try {
            val raw = ImageFixtures.superImage(dir)
            val payload = ImageFixtures.payload(dir)
            val sparse = File(dir, "stage5-sparse.img")
            AndroidSparseImage.Writer(sparse, 4096, 16L).use { it.fill(0x04030201, 16L); it.finish() }
            val sources = listOf(ImageTool.DECODE to sparse, ImageTool.ENCODE to raw,
                ImageTool.SUPER to raw, ImageTool.PAYLOAD to payload)
            val original = sources.map { it.second }.distinct().associateWith { it.readBytes() }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                for ((mode, file) in sources) {
                    scenario.onActivity {
                        it.findViewById<View>(R.id.tabFastboot).performClick()
                        it.findViewById<View>(R.id.btnFastbootSectionTools).performClick()
                        it.sparsePanel.changeMode(mode)
                        it.sparsePanel.select(Uri.fromFile(file))
                    }
                    until(scenario) {
                        it.findViewById<TextView>(R.id.sparseSource).text.toString() == file.name &&
                            it.findViewById<View>(R.id.btnClearConverterSelection).isShown
                    }
                    if (mode == ImageTool.ENCODE) {
                        scenario.onActivity { activity ->
                            val editor = activity.findViewById<EditText>(R.id.sparseOutput)
                            assertTrue(editor.requestFocus())
                            WindowInsetsControllerCompat(activity.window, editor).show(WindowInsetsCompat.Type.ime())
                        }
                        until(scenario) { activity ->
                            val editor = activity.findViewById<EditText>(R.id.sparseOutput)
                            val visible = Rect()
                            ViewCompat.getRootWindowInsets(editor)?.isVisible(WindowInsetsCompat.Type.ime()) == true &&
                                editor.hasFocus() && editor.getGlobalVisibleRect(visible) && visible.height() > 0
                        }
                        scenario.onActivity { activity ->
                            val editor = activity.findViewById<EditText>(R.id.sparseOutput)
                            editor.selectAll()
                            assertTrue(requireNotNull(editor.onCreateInputConnection(EditorInfo())).commitText("edited-name.img", 1))
                            assertEquals("edited-name.img", editor.text.toString())
                            WindowInsetsControllerCompat(activity.window, editor).hide(WindowInsetsCompat.Type.ime())
                        }
                        scenario.onActivity { it.findViewById<View>(R.id.tabHome).performClick() }
                        scenario.moveToState(Lifecycle.State.CREATED)
                        scenario.moveToState(Lifecycle.State.RESUMED)
                        scenario.onActivity {
                            it.findViewById<View>(R.id.tabFastboot).performClick()
                            it.findViewById<View>(R.id.btnFastbootSectionTools).performClick()
                            assertEquals(file.name, it.findViewById<TextView>(R.id.sparseSource).text.toString())
                            assertEquals("edited-name.img", it.findViewById<EditText>(R.id.sparseOutput).text.toString())
                        }
                        scenario.recreate()
                        until(scenario) { it.findViewById<EditText>(R.id.sparseOutput).text.toString() == "edited-name.img" }
                    }
                    scenario.onActivity {
                        assertTrue(it.findViewById<View>(R.id.btnClearConverterSelection).performClick())
                        expectEmpty(it)
                    }
                }
                scenario.recreate()
                scenario.onActivity {
                    expectEmpty(it)
                    it.sparsePanel.changeMode(ImageTool.ENCODE)
                    it.sparsePanel.select(Uri.fromFile(sparse))
                }
                until(scenario) { it.findViewById<View>(R.id.switchImageMode).visibility == View.VISIBLE }
                scenario.recreate()
                until(scenario) { it.findViewById<View>(R.id.switchImageMode).visibility == View.VISIBLE }
                scenario.onActivity {
                    assertEquals(sparse.name, it.findViewById<TextView>(R.id.sparseSource).text.toString())
                    val feedback = it.findViewById<TextView>(R.id.sparseInfo)
                    assertEquals(it.getString(R.string.image_sparse_input), feedback.text.toString())
                    assertEquals(it.getColor(R.color.selection_error), feedback.currentTextColor)
                    assertFalse(it.findViewById<View>(R.id.sparseConvert).isEnabled)
                    assertTrue(it.findViewById<View>(R.id.switchImageMode).performClick())
                }
                until(scenario) { it.findViewById<View>(R.id.imageResultFields).visibility == View.VISIBLE }
                scenario.onActivity {
                    assertEquals(sparse.name, it.findViewById<TextView>(R.id.sparseSource).text.toString())
                    assertEquals(View.GONE, it.findViewById<View>(R.id.switchImageMode).visibility)
                    assertEquals(it.getColor(R.color.text_secondary), it.findViewById<TextView>(R.id.sparseInfo).currentTextColor)
                }
            }
            // Closing the previous task correctly ends Welcome. Complete the same explicit
            // onboarding action as the first launch, then assert the fresh Main is actually shown.
            instrumentation.runOnMainSync { OnboardingGate.complete() }
            // No instance-state bundle: a new launch must not resurrect the previous editor.
            ActivityScenario.launch(MainActivity::class.java).use { fresh -> fresh.onActivity { expectEmpty(it) } }
            original.forEach { (file, bytes) -> assertArrayEquals(bytes, file.readBytes()) }
        } finally { dir.deleteRecursively() }
    }

    @Test fun rejectedArchiveNamedImgSurvivesRecreationAndClearAllowsReselection() {
        instrumentation.runOnMainSync { OnboardingGate.complete() }
        val dir = File(instrumentation.targetContext.cacheDir, "selection-" + java.util.UUID.randomUUID())
        check(dir.mkdir())
        try {
            val archive = File(dir, "candidate-" + "long-name-".repeat(7) + ".img")
            java.util.zip.ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("README.txt"))
                zip.write("fixture".toByteArray(Charsets.UTF_8)); zip.closeEntry()
            }
            val original = archive.readBytes()
            val valid = File(dir, "valid.img")
            AndroidSparseImage.Writer(valid, 4096, 16L).use { it.fill(0x04030201, 16L); it.finish() }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.findViewById<View>(R.id.tabFastboot).performClick()
                    activity.findViewById<View>(R.id.btnFastbootSectionTools).performClick()
                    activity.sparsePanel.changeMode(ImageTool.DECODE)
                    activity.sparsePanel.select(Uri.fromFile(archive))
                }
                fun awaitRejection() {
                    until(scenario) { activity ->
                        activity.findViewById<TextView>(R.id.sparseInfo).text.toString() == activity.getString(R.string.selection_zip)
                    }
                    scenario.onActivity { activity ->
                        assertEquals(archive.name, activity.findViewById<TextView>(R.id.sparseSource).text.toString())
                        assertTrue(activity.findViewById<View>(R.id.sparseInfo).isShown)
                        assertEquals(View.GONE, activity.findViewById<View>(R.id.switchImageMode).visibility)
                        assertEquals(View.GONE, activity.findViewById<View>(R.id.imageResultFields).visibility)
                        assertFalse(activity.findViewById<View>(R.id.sparseConvert).isEnabled)
                    }
                }
                awaitRejection()
                scenario.recreate(); awaitRejection()
                scenario.onActivity { activity ->
                    val feedback = activity.findViewById<View>(R.id.sparseInfo)
                    feedback.requestRectangleOnScreen(Rect(0, 0, feedback.width, feedback.height), true)
                }
                instrumentation.waitForIdleSync()
                val shot = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
                try {
                    val evidence = File(instrumentation.targetContext.filesDir, "ui-test-output").apply { check(isDirectory || mkdirs()) }
                    File(evidence, "converter-rejected-archive.png").outputStream().use { out ->
                        check(shot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out))
                    }
                } finally { shot.recycle() }
                scenario.onActivity { activity ->
                    assertTrue(activity.findViewById<View>(R.id.btnClearConverterSelection).performClick())
                    expectEmpty(activity)
                }
                scenario.recreate()
                scenario.onActivity { activity ->
                    expectEmpty(activity)
                    activity.sparsePanel.select(Uri.fromFile(valid))
                }
                until(scenario) { activity ->
                    activity.findViewById<View>(R.id.imageResultFields).visibility == View.VISIBLE &&
                        activity.findViewById<TextView>(R.id.sparseSource).text.toString() == valid.name
                }
                scenario.onActivity { activity ->
                    assertEquals(View.GONE, activity.findViewById<View>(R.id.switchImageMode).visibility)
                    assertTrue(activity.findViewById<EditText>(R.id.sparseOutput).isEnabled)
                }
            }
            assertArrayEquals(original, archive.readBytes())
        } finally { dir.deleteRecursively() }
    }

    @Test fun clearWhileProviderPendingDoesNotRestorePreview() {
        instrumentation.runOnMainSync { OnboardingGate.complete() }
        val resolver = instrumentation.targetContext.contentResolver
        val provider = Uri.parse("content://${instrumentation.context.packageName}.images")
        resolver.call(provider, "reset", null, null)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { it.sparsePanel.select(Uri.withAppendedPath(provider, "query-wait")) }
                awaitCondition { resolver.call(provider, "stats", null, null)!!.getInt("queryWaits") == 1 }
                scenario.onActivity {
                    assertEquals(View.VISIBLE, it.findViewById<View>(R.id.btnClearConverterSelection).visibility)
                    assertTrue(it.findViewById<View>(R.id.btnClearConverterSelection).performClick())
                    expectEmpty(it)
                }
                awaitCondition { resolver.call(provider, "stats", null, null)!!.getInt("queryCancels") == 1 }
                resolver.call(provider, "release", null, null)
                scenario.recreate()
                scenario.onActivity { expectEmpty(it) }
            }
        } finally { resolver.call(provider, "release", null, null) }
    }
}
