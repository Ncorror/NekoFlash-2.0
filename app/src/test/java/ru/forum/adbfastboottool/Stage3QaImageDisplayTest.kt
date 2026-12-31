package ru.forum.adbfastboottool

import android.app.Application
import android.content.res.Configuration
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Contract of the same localized detail used by the conversion dialog. No allocations proportional to 5 GiB. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Stage3QaImageDisplayTest {
    @Test fun englishDisplayDistinguishesInputConsumptionFromOutputSize() = checkDisplay("en")
    @Test fun russianDisplayDistinguishesInputConsumptionFromOutputSize() = checkDisplay("ru")

    private fun checkDisplay(tag: String) {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        val app: Application = RuntimeEnvironment.getApplication()
        val ctx = app.createConfigurationContext(Configuration(app.resources.configuration).apply {
            setLocale(Locale.forLanguageTag(tag))
        })
        val gib = 1L shl 30
        for (mode in ImageTool.entries) {
            val state = WorkspaceImportController.State(sparse = true, name = "qa.img", copied = gib,
                expected = 5 * gib, bytesPerSecond = gib / 2, tool = mode)
            val text = ctx.sparseResult(state)
            val first = text.lineSequence().first().lowercase(Locale.ROOT)
            if (mode == ImageTool.ENCODE) {
                assertTrue("encoder input accounting: $text", first.contains(if (tag == "en") "processed" else "обработано"))
            } else {
                // Both counters must denote the actual bytes produced for decode and partition extraction.
                assertTrue("output progress $mode: $text", first.contains(if (tag == "en") "written" else "записано"))
            }
            assertTrue(text, first.contains(ctx.imageSize(gib).lowercase(Locale.ROOT)))
            assertTrue(text, first.contains(ctx.imageSize(5 * gib).lowercase(Locale.ROOT)))
            assertTrue(text, "20%" in text && ctx.imageSize(gib / 2) in text && "0:08" in text)
        }
        val finished = WorkspaceImportController.State(sparse = true, name = "qa.img", copied = 44,
            expected = 5 * gib, target = "/qa/qa.img", phase = WorkspaceImportController.Phase.COMPLETED, tool = ImageTool.ENCODE)
        val line = ctx.sparseResult(finished)
        assertTrue(line, ctx.imageSize(44) in line && ctx.imageSize(5 * gib) !in line)
    }
}
