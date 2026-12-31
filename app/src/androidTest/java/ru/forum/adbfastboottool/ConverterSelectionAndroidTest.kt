package ru.forum.adbfastboottool

import android.net.Uri
import android.view.View
import android.widget.EditText
import android.widget.TextView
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
        val deadline = System.nanoTime() + 10_000_000_000L
        while (true) {
            var ready = false
            scenario.onActivity { ready = condition(it) }
            if (ready) return
            check(System.nanoTime() < deadline) { "converter preview did not settle" }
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
                        scenario.onActivity { it.findViewById<EditText>(R.id.sparseOutput).setText("edited-name.img") }
                        scenario.recreate()
                        until(scenario) { it.findViewById<EditText>(R.id.sparseOutput).text.toString() == "edited-name.img" }
                    }
                    scenario.onActivity {
                        assertTrue(it.findViewById<View>(R.id.btnClearConverterSelection).performClick())
                        expectEmpty(it)
                    }
                }
                scenario.recreate()
                scenario.onActivity { expectEmpty(it) }
            }
            original.forEach { (file, bytes) -> assertArrayEquals(bytes, file.readBytes()) }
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
                until(scenario) { resolver.call(provider, "stats", null, null)!!.getInt("queryWaits") == 1 }
                scenario.onActivity {
                    assertEquals(View.VISIBLE, it.findViewById<View>(R.id.btnClearConverterSelection).visibility)
                    assertTrue(it.findViewById<View>(R.id.btnClearConverterSelection).performClick())
                    expectEmpty(it)
                }
                until(scenario) { resolver.call(provider, "stats", null, null)!!.getInt("queryCancels") == 1 }
                resolver.call(provider, "release", null, null)
                scenario.recreate()
                scenario.onActivity { expectEmpty(it) }
            }
        } finally { resolver.call(provider, "release", null, null) }
    }
}
