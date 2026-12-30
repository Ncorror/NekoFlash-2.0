package ru.forum.adbfastboottool

import android.app.Activity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class RebootChoicesUiTest {
    @Test @Config(sdk = [26], qualifiers = "en-rUS-port-notnight")
    fun lightEnglishChoicesRouteToMatchingCommands() = verifyChoices()

    @Test @Config(sdk = [34], qualifiers = "ru-rRU-land-night")
    fun darkRussianLandscapeChoicesRouteToMatchingCommands() = verifyChoices()

    private fun verifyChoices() {
        val controller = Robolectric.buildActivity(Activity::class.java)
        val activity = controller.get().apply { setTheme(R.style.Theme_NekoFlash) }
        controller.setup()
        val expected = listOf(
            Triple(R.string.layout_reboot_system, R.drawable.ic_reboot_system, "reboot"),
            Triple(R.string.layout_reboot_bootloader, R.drawable.ic_reboot_bootloader, "reboot-bootloader"),
            Triple(R.string.layout_reboot_recovery, R.drawable.ic_reboot_recovery, "reboot-recovery"),
            Triple(R.string.layout_reboot_fastbootd, R.drawable.ic_reboot_fastbootd, "reboot-fastboot")
        )
        val commands = mutableListOf<String>()
        val accent = activity.getColor(R.color.accent)
        try {
            for ((label, icon, command) in expected) {
                val dialog = showFastbootRebootChoices(activity) { commands += it }
                val decor = requireNotNull(dialog.window).decorView
                fun text(id: Int): TextView {
                    val value = activity.getString(id)
                    val matches = arrayListOf<View>()
                    decor.findViewsWithText(matches, value, View.FIND_VIEWS_WITH_TEXT)
                    return matches.filterIsInstance<TextView>().single { it.text.toString() == value }
                }
                val heading = text(R.string.layout_reboot_menu)
                assertEquals(R.drawable.ic_reboot_system,
                    shadowOf(heading.compoundDrawablesRelative[0]).createdFromResId)
                val labelView = text(label)
                val row = labelView.parent.parent as LinearLayout
                val image = row.getChildAt(0) as ImageView
                assertEquals(icon, shadowOf(image.drawable).createdFromResId)
                assertEquals(ConnectionUi(activity).dp(24), image.layoutParams.width)
                assertEquals(image.layoutParams.width, image.layoutParams.height)
                assertEquals(accent, requireNotNull(image.imageTintList).defaultColor)
                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, image.importantForAccessibility)
                assertTrue(row.isFocusable)
                assertTrue(row.performClick())
                assertFalse(dialog.isShowing)
                assertEquals(command, commands.last())
                row.performClick() // A stale click on the dismissed dialog must not issue another reboot.
            }
            val closed = showFastbootRebootChoices(activity) { commands += it }
            assertTrue(closed.findViewById<View>(R.id.connectionClose)!!.performClick())
            assertFalse(closed.isShowing)
            assertEquals(expected.map { it.third }, commands)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
