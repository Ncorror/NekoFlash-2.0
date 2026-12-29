package ru.forum.adbfastboottool

import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CancellableDocumentAndroidTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val resolver get() = instrumentation.targetContext.contentResolver
    private val base get() = Uri.parse("content://${instrumentation.context.packageName}.images")
    private fun stats(key: String) = resolver.call(base, "stats", null, null)!!.getInt(key)
    private fun until(predicate: () -> Boolean) {
        val until = System.nanoTime() + 5_000_000_000L
        while (!predicate()) { check(System.nanoTime() < until) { "Timed out" }; Thread.sleep(20) }
    }

    @Test fun stalledQueryYieldsMainAndCannotOverwriteNewSelection() {
        resolver.call(base, "reset", null, null)
        instrumentation.runOnMainSync { OnboardingGate.complete() }
        val published = java.util.concurrent.CopyOnWriteArrayList<String>()
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            lateinit var reader: DocumentSelectionReader
            scenario.onActivity { activity ->
                reader = DocumentSelectionReader(activity.lifecycleScope, resolver)
                reader.read("quick", Uri.withAppendedPath(base, "query-wait")) { _, _ -> published.add("stale") }
            }
            until { stats("queryWaits") == 1 }
            scenario.onActivity {
                assertTrue(reader.loading("quick"))
                reader.read("quick", Uri.withAppendedPath(base, "image")) { metadata, _ ->
                    published.add("${metadata.name}:${metadata.bytes}")
                }
            }
            until { stats("queryCancels") == 1 && published.isNotEmpty() }
            assertEquals(listOf("provider image.img:1"), published)
            scenario.onActivity { reader.close() }
        } finally { resolver.call(base, "release", null, null); scenario.close() }
    }

    @Test fun stalledHeaderReadCompletesAfterModeSwitchWithoutReleasingPipeWriter() {
        resolver.call(base, "reset", null, null)
        instrumentation.runOnMainSync { OnboardingGate.complete() }
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            var next = 0
            for (mode in listOf(ImageTool.DECODE, ImageTool.ENCODE)) {
                lateinit var job: Job
                scenario.onActivity { activity ->
                    val panel = activity.sparsePanel
                    panel.changeMode(mode)
                    panel.select(Uri.withAppendedPath(base, "onebyte"))
                    job = SparsePanel::class.java.getDeclaredField("probe").apply { isAccessible = true }.get(panel) as Job
                }
                next++
                until { stats("opens") >= next }
                scenario.onActivity { it.sparsePanel.changeMode(ImageTool.SUPER) }
                until { job.isCompleted }
                assertTrue(job.isCancelled)
            }
        } finally { resolver.call(base, "release", null, null); scenario.close() }
    }
}
