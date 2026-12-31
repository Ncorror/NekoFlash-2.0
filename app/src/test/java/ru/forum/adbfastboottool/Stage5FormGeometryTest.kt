package ru.forum.adbfastboottool

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Rect
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.util.Locale
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Geometry of the real XML rows, without changing a phone's display, locale, font or theme. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Stage5FormGeometryTest {
    @Test fun smallWindowsLongNamesAndLargeTextLeaveAllSelectorTargetsReachable() {
        val life = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val a = life.get()
            val longName = "загрузочный-образ-diagnostic-test-".repeat(7) + "init_boot_a.img"
            for (locale in listOf("en", "ru")) for (dark in listOf(false, true)) for (land in listOf(false, true)) {
                val config = Configuration(a.resources.configuration).apply {
                    setLocale(Locale.forLanguageTag(locale)); fontScale = 1.5f
                    uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                        (if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
                    orientation = if (land) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
                    screenWidthDp = if (land) 480 else 320; screenHeightDp = if (land) 320 else 480
                    smallestScreenWidthDp = 320
                }
                val theme = ContextThemeWrapper(a.createConfigurationContext(config), R.style.Theme_NekoFlash)
                val context = "$locale, dark=$dark, landscape=$land"
                val inflate = LayoutInflater.from(theme)
                val scale = theme.resources.displayMetrics.density
                val width = ((config.screenWidthDp - 32) * scale).roundToInt()
                val target = (48 * scale).roundToInt()
                fun layout(row: ViewGroup) {
                    row.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                    row.layout(0, 0, width, row.measuredHeight)
                }
                fun bounds(parent: ViewGroup, view: View): Rect = Rect(0, 0, view.width, view.height).also {
                    parent.offsetDescendantRectToMyCoords(view, it)
                    assertTrue("Child outside row: $context $it", it.left >= 0 && it.top >= 0 &&
                        it.right <= parent.width && it.bottom <= parent.height)
                    assertTrue("Undersized action: $context $it", it.width() >= target && it.height() >= target)
                }
                fun id(name: String) = theme.resources.getIdentifier(name, "id", theme.packageName).also {
                    assertNotEquals("Missing $name", 0, it)
                }
                for ((xml, selectName, clearName) in listOf(
                        Triple(R.layout.page_fastboot, "btnQuickSelectImage", "btnQuickClearImage"),
                        Triple(R.layout.page_adb, "btnAdbSideload", "btnClearSideloadSelection"),
                        Triple(R.layout.panel_sparse, "sparseSource", "btnClearConverterSelection"))) {
                    val root = inflate.inflate(xml, null, false)
                    val select = root.findViewById<TextView>(id(selectName))
                    val clear = root.findViewById<View>(id(clearName))
                    val row = select.parent as ViewGroup
                    clear.visibility = View.VISIBLE; select.text = longName
                    layout(row)
                    assertSame("The clear action belongs with this selector", row, clear.parent)
                    assertFalse("Overlapping $selectName ×: $context", Rect.intersects(bounds(row, select), bounds(row, clear)))
                    assertEquals("Visible label must still retain the full filename", longName, select.text.toString())
                    assertFalse("Clear needs a spoken label", clear.contentDescription.isNullOrBlank())
                    assertNotNull("Long selections need a defined truncation policy", select.ellipsize)
                }
                val mass = inflate.inflate(R.layout.view_mass_flash_header, null, false) as ViewGroup
                layout(mass)
                val single = mass.findViewById<TextView>(id("btnMassSelectImage"))
                val multi = mass.findViewById<TextView>(id("btnMassSelectMultiple"))
                assertNotEquals(single.text.toString(), multi.text.toString())
                assertFalse("Mass actions intersect: $context", Rect.intersects(bounds(mass, single), bounds(mass, multi)))
                val queue = inflate.inflate(R.layout.item_flash_queue, null, false) as ViewGroup
                queue.findViewById<TextView>(R.id.tvQueueImage).text = longName
                layout(queue)
                val actions = listOf("btnQueueUp", "btnQueueDown", "btnQueueEdit", "btnQueueRemove")
                    .map { bounds(queue, queue.findViewById(id(it))) }
                for (i in actions.indices) for (j in 0 until i)
                    assertFalse("Queue actions intersect: $context", Rect.intersects(actions[i], actions[j]))
            }
        } finally { life.pause().stop().destroy() }
    }
}
