package ru.forum.adbfastboottool

import android.app.Activity
import android.content.res.Configuration
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import androidx.core.view.descendants
import com.google.android.material.bottomsheet.BottomSheetDialog
import org.robolectric.shadows.ShadowDialog
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 34])
class NavigationLayoutTest {
    @Test fun settingsKeepLongDetailsOptionalAndCloseBackToSettings() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        OnboardingGate.complete()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.findViewById<View>(R.id.tabSettings).performClick()
            val rows = activity.findViewById<ViewGroup>(R.id.settingsContainer)
            fun verify(entry: Int, toggle: Int, details: Int) {
                val label = rows.descendants.filterIsInstance<android.widget.TextView>()
                    .first { it.text.toString() == activity.getString(entry) }
                assertTrue((label.parent as View).performClick())
                val dialog = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
                val texts = (dialog.window!!.decorView as ViewGroup).descendants
                    .filterIsInstance<android.widget.TextView>().toList()
                val action = texts.first { it.text.toString() == activity.getString(toggle) }
                val detail = texts.first { it.text.toString() == activity.getString(details) }
                assertEquals(View.GONE, detail.visibility)
                assertTrue(action.performClick())
                assertEquals(View.VISIBLE, detail.visibility)
                assertTrue(action.performClick())
                assertEquals(View.GONE, detail.visibility)
                assertTrue(dialog.findViewById<View>(R.id.connectionClose)!!.performClick())
                assertFalse(dialog.isShowing)
                assertTrue(activity.findViewById<View>(R.id.pageSettings).isShown)
            }
            verify(R.string.settings_open_permissions, R.string.panel_access_detail, R.string.permissions_dialog_message)
            verify(R.string.settings_about, R.string.panel_licenses, R.string.panel_attribution)
        } finally {
            controller.pause().stop().destroy()
            OnboardingGate.endSession()
        }
    }

    @Test fun homeFactsAndHeaderWirelessShortcutWorkWithoutACable() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        OnboardingGate.complete()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.findViewById<View>(R.id.tabHome).performClick()
            assertTrue(activity.findViewById<View>(R.id.homeDeviceFacts).isShown)
            assertTrue(activity.findViewById<View>(R.id.tvDeviceAndroidValue).isShown)
            assertTrue(activity.findViewById<View>(R.id.cardHomeDeviceInfo).performClick())
            assertTrue(activity.findViewById<View>(R.id.homeAdvancedInfo).isShown)
            assertEquals(activity.getString(R.string.layout_model_empty),
                activity.findViewById<android.widget.TextView>(R.id.tvDeviceProductValue).text)
            activity.findViewById<View>(R.id.tabSettings).performClick()
            activity.findViewById<View>(R.id.usbPanel).performClick()
            val panel = ShadowDialog.getLatestDialog() as BottomSheetDialog
            val buttons = (panel.window!!.decorView as ViewGroup).descendants.filterIsInstance<Button>()
            val files = buttons.first { it.text == activity.getString(R.string.adb_device_files) }
            assertFalse(files.isEnabled)
            assertEquals(View.GONE, files.visibility)
            assertTrue(buttons.first { it.text == activity.getString(R.string.adb_wifi_title) }.performClick())
            assertFalse(panel.isShowing)
            ShadowDialog.getLatestDialog().dismiss()
            assertTrue(activity.findViewById<View>(R.id.btnHeaderWifi).performClick())
            val pairing = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            assertTrue(pairing.isShowing)
            val controls = (pairing.window!!.decorView as ViewGroup).descendants.filterIsInstance<Button>()
            val code = pairing.findViewById<android.widget.EditText>(R.id.wifiPairingCode)!!
            val manual = pairing.findViewById<View>(R.id.wifiManual)!!
            val submit = pairing.findViewById<Button>(R.id.wifiSubmit)!!
            // Discovery accepts a code immediately but needs a live PAIR service before submission.
            assertTrue(code.isShown && code.isEnabled)
            assertFalse(code.isSaveEnabled)
            assertTrue(submit.isShown)
            assertFalse(submit.isEnabled)
            code.setText("012345")
            assertEquals("012345", code.text.toString())
            assertFalse(submit.isEnabled)
            assertTrue(manual.performClick())
            assertFalse(code.isShown)
            assertTrue(code.text.isNullOrEmpty())
            assertTrue(controls.first { it.text == activity.getString(R.string.adb_wifi_use_pairing) }.performClick())
            assertTrue(code.isShown)
            assertFalse(code.isSaveEnabled)
            code.setText("012345")
            assertTrue(submit.isEnabled)
            assertTrue(manual.performClick())
            assertTrue(code.isShown)
            assertTrue(code.text.isNullOrEmpty())
            assertFalse(submit.isEnabled)
            assertTrue(pairing.findViewById<View>(R.id.connectionClose)!!.performClick())
            assertFalse(pairing.isShowing)
            assertTrue(activity.findViewById<View>(R.id.pageSettings).isShown)
        } finally {
            controller.pause().stop().destroy()
            OnboardingGate.endSession()
        }
    }

    @Test fun settingsKeepOneInlineChoiceAndExposeAllLanguages() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        OnboardingGate.complete()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.findViewById<View>(R.id.tabSettings).performClick()
            val choices = activity.findViewById<com.google.android.material.button.MaterialButtonToggleGroup>(R.id.themeSwitch)
            assertTrue(choices.isShown)
            assertEquals(3, choices.childCount)
            val selected = when (AppTheme.selectedMode(activity)) {
                AppTheme.MODE_DARK -> R.id.themeDark
                AppTheme.MODE_WHITE -> R.id.themeLight
                else -> R.id.themeSystem
            }
            assertEquals(listOf(selected), choices.checkedButtonIds)
            choices.findViewById<View>(selected).performClick()
            assertEquals(listOf(selected), choices.checkedButtonIds)
            val rows = activity.findViewById<ViewGroup>(R.id.settingsContainer)
            val language = rows.descendants.filterIsInstance<android.widget.TextView>()
                .first { it.text == activity.getString(R.string.settings_open_language) }
            (language.parent as View).performClick()
            val dialog = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            assertTrue(dialog.listView.isShown)
            assertEquals(3, dialog.listView.count)
            dialog.dismiss()
        } finally {
            controller.pause().stop().destroy()
            OnboardingGate.endSession()
        }
    }

    @Test fun largeRussianLabelsLeaveRoomForContentAndStayInsideNavigation() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            val config = Configuration(activity.resources.configuration).apply {
                fontScale = 1.3f
                setLocale(Locale.forLanguageTag("ru"))
            }
            val context = ContextThemeWrapper(activity.createConfigurationContext(config), R.style.Theme_NekoFlash)
            val root = LayoutInflater.from(context).inflate(R.layout.activity_main, null, false)
            val density = context.resources.displayMetrics.density
            val width = (320 * density).toInt()
            val height = (640 * density).toInt()
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, height)
            val wifi = root.findViewById<View>(R.id.btnHeaderWifi)
            val terminal = root.findViewById<View>(R.id.btnTerminalOpen)
            val status = root.findViewById<View>(R.id.usbPanel)
            assertTrue(status.width > 0 && status.right <= wifi.left && wifi.right <= terminal.left)
            assertEquals(terminal.width, wifi.width)
            assertEquals(terminal.height, wifi.height)
            val navigation = root.findViewById<LinearLayout>(R.id.bottomNavigation)
            assertTrue("Navigation consumed the content area", navigation.height < 120 * density)
            assertTrue(root.findViewById<View>(R.id.contentContainer).height > height / 2)
            for (index in 0 until navigation.childCount) {
                val child = navigation.getChildAt(index)
                assertTrue("Navigation child clipped at top", child.top >= 0)
                assertTrue("Navigation child clipped at bottom", child.bottom <= navigation.height)
            }
        } finally { controller.pause().stop().destroy() }
    }
    @Test fun flashToolTabRespectsLargeFontAndKeepsScrollableContent() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            for (locale in listOf("en", "ru")) for (landscape in listOf(false, true)) {
                val config = Configuration(activity.resources.configuration).apply {
                    fontScale = 1.5f
                    setLocale(Locale.forLanguageTag(locale))
                    orientation = if (landscape) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
                }
                val context = ContextThemeWrapper(activity.createConfigurationContext(config), R.style.Theme_NekoFlash)
                val root = LayoutInflater.from(context).inflate(R.layout.activity_main, null, false)
                root.findViewById<View>(R.id.containerFastboot).visibility = View.VISIBLE
                root.findViewById<View>(R.id.pageHome).visibility = View.GONE
                val density = context.resources.displayMetrics.density
                val width = ((if (landscape) 640 else 320) * density).toInt()
                val height = ((if (landscape) 320 else 640) * density).toInt()
                root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, width, height)
                val tool = root.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnFastbootSectionTools)
                assertEquals("Tools must not autoshrink the configured text size", 0, tool.autoSizeTextType)
                assertTrue(tool.width > 0 && tool.height > 0)
                assertTrue(root.findViewById<View>(R.id.fastbootQuickSection).height > 0)
            }
        } finally { controller.pause().stop().destroy() }
    }

}
