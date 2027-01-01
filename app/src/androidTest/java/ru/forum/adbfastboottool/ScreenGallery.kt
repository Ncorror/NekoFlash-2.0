package ru.forum.adbfastboottool

import android.accessibilityservice.AccessibilityService
import android.app.ActivityManager
import android.content.res.Configuration
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.descendants
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** UI-only walkthrough for the isolated CI emulator. Never confirm a device operation. */
internal class ScreenGallery(private val scenario: ActivityScenario<MainActivity>) {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation get() = instrumentation.uiAutomation

    private fun click(id: Int) {
        scenario.onActivity { assertTrue(it.findViewById<View>(id).performClick()) }
    }

    private fun waitForUi(description: String, timeoutMs: Long = 10_000L, condition: (MainActivity) -> Boolean) {
        val end = SystemClock.uptimeMillis() + timeoutMs
        do {
            var ready = false
            scenario.onActivity { ready = condition(it) }
            if (ready) return
            SystemClock.sleep(40)
        } while (SystemClock.uptimeMillis() < end)
        error("Timed out waiting for $description")
    }

    private fun capture(name: String) = AndroidUiCapture.save(scenario, "$name.png")

    private fun panel(name: String, open: () -> Unit) {
        waitForUi("focus before $name") { it.hasWindowFocus() }
        open()
        waitForUi("opening $name") { !it.hasWindowFocus() }
        capture(name)
        assertTrue(automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
        waitForUi("closing $name") { it.hasWindowFocus() }
    }

    /** SAF owns the top window. A stopped activity cannot post screenshot frames. */
    private fun systemPicker(name: String, button: Int, afterClick: (MainActivity) -> Unit = {}) {
        waitForUi("focus before $name") { it.hasWindowFocus() }
        scenario.onActivity { activity ->
            assertTrue(activity.findViewById<View>(button).performClick())
            // Check immediately, in the same main-thread event, before DocumentsUI takes focus.
            afterClick(activity)
        }
        // These are the platform DocumentsUI packages on the API 26/34 Google APIs AVDs.
        // Do not count the app's former chooser, launcher or System UI as a successful pick.
        val documents = setOf("com.android.documentsui", "com.google.android.documentsui")
        val end = SystemClock.uptimeMillis() + 15_000
        while (automation.rootInActiveWindow?.packageName?.toString() !in documents) {
            check(SystemClock.uptimeMillis() < end) { "System document picker did not open for $name" }
            SystemClock.sleep(40)
        }
        try {
            AndroidUiCapture.saveDisplay("$name.png")
        } finally {
            assertTrue(automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
        }
        val returned = SystemClock.uptimeMillis() + 15_000
        while (automation.rootInActiveWindow?.packageName?.toString() != instrumentation.targetContext.packageName) {
            check(SystemClock.uptimeMillis() < returned) { "SAF cancellation did not return to NekoFlash" }
            SystemClock.sleep(40)
        }
        waitForUi("return from $name") { it.hasWindowFocus() }
    }

    fun cancelReadyConverterReplacement(file: String) {
        waitForUi("ready converter fixture") {
            it.findViewById<TextView>(R.id.sparseSource).text.toString() == file &&
                it.findViewById<View>(R.id.sparseConvert).isEnabled
        }
        systemPicker("tools-replace-source", R.id.sparseSource) { a ->
            assertTrue("pending replacement must suspend conversion", !a.findViewById<View>(R.id.sparseConvert).isEnabled)
            assertEquals(file, a.findViewById<TextView>(R.id.sparseSource).text.toString())
        }
        waitForUi("ready previous converter choice after cancelling DocumentsUI") {
            it.findViewById<TextView>(R.id.sparseSource).text.toString() == file &&
                it.findViewById<View>(R.id.sparseConvert).isEnabled
        }
    }

    fun mapping(name: String) {
        lateinit var mapping: MassFlashImageMappingDialog
        scenario.onActivity { activity ->
            mapping = MassFlashImageMappingDialog.create(
                listOf(Uri.parse("file:///boot.img"), Uri.parse("file:///vendor_boot.img")),
                listOf("boot", "vendor_boot")
            )
            mapping.showNow(activity.supportFragmentManager, "gallery-mapping")
        }
        waitForUi("image names") {
            val root = mapping.dialog?.window?.decorView as? ViewGroup
            root?.descendants?.filterIsInstance<android.widget.EditText>()?.count() == 2
        }
        capture(name)
        scenario.onActivity { mapping.dismissNow() }
    }

    fun navigation() {
        systemPicker("mass-source", R.id.btnMassSelectImage)
        panel("mass-slot") { click(R.id.btnMassSlot) }
        mapping("mass-mapping")
        click(R.id.btnFastbootSectionQuick)
        systemPicker("quick-source", R.id.btnQuickSelectImage)
        panel("quick-slots") { click(R.id.btnQuickSlot) }
        click(R.id.tabAdb)
        systemPicker("sideload-source", R.id.btnAdbSideload)
        click(R.id.tabHome)
        click(R.id.cardHomeDeviceInfo)
        capture("home-expanded")
        panel("usb-panel") { click(R.id.usbPanel) }
    }

    private fun setting(label: Int) {
        scenario.onActivity { activity ->
            val rows = activity.findViewById<ViewGroup>(R.id.settingsContainer)
            val title = rows.descendants.filterIsInstance<TextView>().first { it.text == activity.getString(label) }
            assertTrue((title.parent as View).performClick())
        }
    }

    private fun select(id: Int, expected: String, night: Int? = null) {
        scenario.onActivity { activity ->
            val button = activity.findViewById<MaterialButton>(id)
            assertTrue(button.isEnabled && button.isShown)
            // The group handles selection. performClick() only reports a button click listener.
            button.performClick()
        }
        waitForUi("theme $expected") { activity ->
            val group = activity.findViewById<MaterialButtonToggleGroup>(R.id.themeSwitch)
            val mask = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            activity.hasWindowFocus() && group.isShown && group.checkedButtonId == id && group.width > 0 &&
                AppTheme.selectedMode(activity) == expected && (night == null || night == mask)
        }
    }

    fun settingsAndRecents() {
        click(R.id.tabSettings)
        panel("settings-language") { setting(R.string.settings_open_language) }
        panel("settings-permissions") { setting(R.string.settings_open_permissions) }
        panel("settings-battery") { setting(R.string.settings_open_battery) }
        scenario.onActivity { it.findViewById<ScrollView>(R.id.pageSettings).fullScroll(View.FOCUS_DOWN) }
        capture("settings-links")
        panel("about") { setting(R.string.settings_about) }
        panel("reports") { setting(R.string.layout_reports_menu) }
        panel("logs") { scenario.onActivity { it.showLogsMenu() } }
        panel("terminal-settings") { scenario.onActivity { it.showTerminalSettings() } }
        panel("terminal-reference") { scenario.onActivity { TerminalWelcomeMessage.showReference(it) } }
        panel("transcript") { scenario.onActivity { it.showSelectableTerminalTranscript() } }
        panel("log-summary") { scenario.onActivity { it.showCurrentSessionSummaryDialog() } }
        panel("export-warning") { scenario.onActivity { it.requestDiagnosticArchive() } }
        scenario.onActivity { it.findViewById<ScrollView>(R.id.pageSettings).scrollTo(0, 0) }
        select(R.id.themeLight, AppTheme.MODE_WHITE, Configuration.UI_MODE_NIGHT_NO)
        capture("theme-light")
        select(R.id.themeDark, AppTheme.MODE_DARK, Configuration.UI_MODE_NIGHT_YES)
        scenario.recreate()
        waitForUi("saved dark theme") {
            it.hasWindowFocus() && it.findViewById<MaterialButtonToggleGroup>(R.id.themeSwitch).checkedButtonId == R.id.themeDark &&
                it.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        }
        capture("theme-dark")
        select(R.id.themeSystem, AppTheme.MODE_FOLLOW_SYSTEM)
        capture("theme-system")
        click(R.id.tabHome)
        waitForUi("Home before switching apps") { it.hasWindowFocus() && it.findViewById<View>(R.id.pageHome).isShown }
        capture("before-recents")
        lateinit var task: ActivityManager.AppTask
        var taskId = -1
        scenario.onActivity { activity ->
            taskId = activity.taskId
            @Suppress("DEPRECATION")
            task = (activity.getSystemService(android.content.Context.ACTIVITY_SERVICE) as ActivityManager).appTasks.first { it.taskInfo.id == taskId }
        }
        assertTrue(automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS))
        try {
            // Wait for the system launcher, which is not driven by the activity frame clock.
            SystemClock.sleep(1200)
            AndroidUiCapture.saveDisplay("system-recents.png")
        } finally {
            // On Oreo moving the task can leave it paused behind System UI.
            // Dismiss Recents via Back and still require the same resumed task below.
            if (android.os.Build.VERSION.SDK_INT == 26 &&
                automation.rootInActiveWindow?.packageName?.toString() == "com.android.systemui") {
                assertTrue(automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
            } else {
                task.moveToFront()
            }
        }
        // On API 26 focus may return in STARTED while System UI still draws Recents.
        // Closing ActivityScenario there also leaves a restart racing the next test.
        val expectedPackage = instrumentation.targetContext.packageName
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (automation.rootInActiveWindow?.packageName?.toString() != expectedPackage) {
            check(SystemClock.uptimeMillis() < deadline) { "Recents did not return to $expectedPackage" }
            SystemClock.sleep(40)
        }
        // API 26 can spend the full 10s launch timeout pausing System UI. Give
        // the same task a chance to resume before ActivityScenario closes it.
        val resumeTimeout = if (android.os.Build.VERSION.SDK_INT == 26) 20_000L else 10_000L
        waitForUi("resumed task after Recents", resumeTimeout) {
            it.lifecycle.currentState == Lifecycle.State.RESUMED && it.hasWindowFocus() &&
                it.taskId == taskId && it.findViewById<View>(R.id.pageHome).isShown
        }
        scenario.onActivity {
            assertEquals(taskId, it.taskId)
            assertTrue(it.findViewById<View>(R.id.pageHome).isShown)
        }
        capture("after-recents")
    }
}
