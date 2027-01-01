package ru.forum.adbfastboottool

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.app.LocaleManager
import android.content.Context
import android.content.DialogInterface
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.text.Spannable
import android.text.Selection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.LocaleList
import android.provider.Settings
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.EditorInfo
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.core.view.ViewCompat
import androidx.core.view.descendants
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.lifecycle.MutableLiveData
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** No USB device: command admission/failure and Binder provider fixtures only. */
@RunWith(AndroidJUnit4::class)
class TerminalAndImportAndroidTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val resolver get() = context.contentResolver
    private val uri = Uri.parse("content://${instrumentation.context.packageName}.images/import")
    private val workspace get() = File(context.filesDir, "rev26-import-fixture")
    private val prefs get() = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private var previousLanguage: String? = null
    private var previousPlatformLanguage = ""
    private fun vm() = DeviceSessionStore.get(context.applicationContext as Application)

    private var originalKeys: Boolean? = null

    @Before fun prepare() {
        originalKeys = if (prefs.contains(TerminalSettings.KEYS)) prefs.getBoolean(TerminalSettings.KEYS, false) else null
        prefs.edit().remove(TerminalSettings.KEYS).commit()
        previousLanguage = prefs.getString("language_tag", null)
        if (Build.VERSION.SDK_INT >= 33) previousPlatformLanguage = context.getSystemService(LocaleManager::class.java).applicationLocales.toLanguageTags()
        prefs.edit().putString("language_tag", "ru").commit()
        resolver.call(uri, "reset", null, null)
        workspace.mkdirs()
        instrumentation.runOnMainSync { DeviceSessionStore.viewModelStore.clear(); OnboardingGate.complete(); setLocale("ru") }
        File(context.filesDir, "execution-state").deleteRecursively()
    }
    @After fun cleanup() {
        prefs.edit().apply {
            val value = originalKeys
            if (value == null) remove(TerminalSettings.KEYS) else putBoolean(TerminalSettings.KEYS, value)
        }.commit()
        resolver.call(uri, "release", null, null)
        instrumentation.runOnMainSync {
            vm().workspaceImport.cancel()
            setLocale(if (Build.VERSION.SDK_INT >= 33) previousPlatformLanguage else previousLanguage.orEmpty())
        }
        waitUntil { !vm().workspaceImport.isBusy }
        instrumentation.runOnMainSync { DeviceSessionStore.viewModelStore.clear() }
        prefs.edit().putString("language_tag", previousLanguage).commit()
        workspace.deleteRecursively(); File(context.filesDir, "execution-state").deleteRecursively()
    }
    private fun setLocale(tag: String) {
        if (Build.VERSION.SDK_INT >= 33) context.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags(tag)
        else AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
    }
    private fun waitUntil(stage: String = "REV30 asynchronous state", condition: () -> Boolean) =
        waitUntil({ stage }, condition)

    private fun waitUntil(stage: () -> String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "${stage()} did not settle within 15s" }
            Thread.sleep(20)
        }
        instrumentation.waitForIdleSync()
    }
    private fun waitUi(
        scenario: ActivityScenario<MainActivity>,
        stage: String = "REV30 UI",
        condition: (MainActivity) -> Boolean
    ) = waitUi(scenario, { stage }, condition)

    private fun waitUi(
        scenario: ActivityScenario<MainActivity>,
        stage: () -> String,
        condition: (MainActivity) -> Boolean
    ) = waitUntil(stage) {
        var ready = false; scenario.onActivity { ready = condition(it) }; ready
    }
    private fun expanded(activity: MainActivity) = BottomSheetBehavior.from(activity.findViewById<View>(R.id.consolePanel)).state == BottomSheetBehavior.STATE_EXPANDED
    private fun visible(view: View) {
        val rect = Rect()
        assertTrue("Control not visible: ${view.id}", view.getGlobalVisibleRect(rect))
        assertEquals("Clipped width", view.width, rect.width()); assertEquals("Clipped height", view.height, rect.height())
    }
    private fun field(activity: MainActivity, name: String): Any? = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity)
    private fun command(activity: MainActivity, text: String) {
        activity.findViewById<EditText>(R.id.etCommand).apply {
            setText(text)
            onEditorAction(EditorInfo.IME_ACTION_SEND)
        }
    }
    private fun shell(command: String): String = instrumentation.uiAutomation.executeShellCommand(command).use {
        android.os.ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().use { reader -> reader.readText().trim() }
    }

    @Test fun cachedInventoryWithoutADeviceDoesNotStartATransportOperation() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.findViewById<View>(R.id.btnTerminalOpen).performClick() }
            waitUi(scenario, "inventory terminal open") { expanded(it) }
            scenario.onActivity { activity ->
                val expected = activity.getString(R.string.terminal_inventory_offline)
                val before = vm().terminalSnapshot().count { it == expected }
                val lastOperation = vm().currentDiagnosticSessionSummary().lastOperation
                repeat(2) { command(activity, ":inventory") }
                assertEquals(before + 2, vm().terminalSnapshot().count { it == expected })
                assertNull(vm().currentFastbootPartitionInventory())
                assertNotEquals(true, vm().operationActive.value)
                assertEquals(lastOperation, vm().currentDiagnosticSessionSummary().lastOperation)
            }
        }
    }

    @Test fun offlineInventoryRefreshRejectsWithoutServiceAndActivityRecreationDoesNotReplay() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.findViewById<View>(R.id.btnTerminalOpen).performClick() }
            waitUi(scenario, "inventory terminal open") { expanded(it) }
            var baselineOperation: String? = null
            var rejected = ""
            var rejectedBefore = 0
            scenario.onActivity { activity ->
                rejected = activity.getString(R.string.notice_command_rejected,
                    activity.getString(R.string.error_no_fastboot).trimEnd('.'))
                rejectedBefore = vm().terminalSnapshot().count { it == rejected }
                baselineOperation = vm().currentDiagnosticSessionSummary().lastOperation
                command(activity, ":inventory refresh")
                assertEquals(rejectedBefore + 1, vm().terminalSnapshot().count { it == rejected })
                assertEquals(":inventory refresh", activity.findViewById<EditText>(R.id.etCommand).text.toString())
                assertNotEquals(true, vm().operationActive.value)
                assertEquals(baselineOperation, vm().currentDiagnosticSessionSummary().lastOperation)
            }
            scenario.recreate()
            scenario.onActivity { activity ->
                assertEquals("No refresh may be replayed by recreation", rejectedBefore + 1,
                    vm().terminalSnapshot().count { it == rejected })
                assertEquals(baselineOperation, vm().currentDiagnosticSessionSummary().lastOperation)
                assertNotEquals(true, vm().operationActive.value)
                assertNull(vm().currentFastbootPartitionInventory())
                val offline = activity.getString(R.string.terminal_inventory_offline)
                val before = vm().terminalSnapshot().count { it == offline }
                command(activity, ":inventory")
                assertEquals(before + 1, vm().terminalSnapshot().count { it == offline })
                assertEquals(rejectedBefore + 1, vm().terminalSnapshot().count { it == rejected })
            }
        }
    }

    @Test fun runningCommandKeepsDraftAndAcceptsCtrlCFromTheCompactRow() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.findViewById<View>(R.id.btnTerminalOpen).performClick() }
            waitUi(scenario, "default keypad") {
                expanded(it) && !it.findViewById<View>(R.id.terminalMoreKeys).isShown &&
                    it.findViewById<View>(R.id.terminalKeys).width > 0
            }
            fun keys(activity: MainActivity, id: Int): List<TextView> {
                val row = activity.findViewById<android.widget.LinearLayout>(id)
                return (0 until row.childCount).map { row.getChildAt(it) as TextView }.filter { it.isShown }
            }
            val draft = "local echo still-a-draft"
            scenario.onActivity {
                assertEquals(0, it.findViewById<View>(R.id.consolePanel).top)
                assertEquals(listOf("Tab", "Ctrl", "Alt", "←", "↑", "↓", "→"),
                    keys(it, R.id.terminalKeys).map { key -> key.text.toString() })
                val paletteTitle = it.getString(R.string.terminal_palette)
                assertTrue(it.findViewById<View>(R.id.btnTerminalPalette).isShown)
                val settings = it.showTerminalSettings()
                val contents = settings.window!!.decorView as android.view.ViewGroup
                assertFalse(contents.descendants.filterIsInstance<TextView>().any { label ->
                    label.text.toString() == paletteTitle
                })
                val toggle = requireNotNull(settings.findViewById<android.widget.CompoundButton>(R.id.terminalExtraKeys))
                assertFalse(toggle.isChecked)
                toggle.performClick()
                settings.dismiss()
            }
            waitUi(scenario, "second row opted in") { it.findViewById<View>(R.id.terminalMoreKeys).isShown }
            scenario.onActivity {
                assertEquals(listOf("Esc", "/", "-", "Home", "↑", "End", "PgUp"),
                    keys(it, R.id.terminalMoreKeys).map { key -> key.text.toString() })
                assertEquals(listOf("Tab", "Ctrl", "Alt", "←", "↓", "→", "PgDn"),
                    keys(it, R.id.terminalKeys).map { key -> key.text.toString() })
                val settings = it.showTerminalSettings()
                requireNotNull(settings.findViewById<View>(R.id.terminalExtraKeys)).performClick()
                settings.dismiss()
                command(it, "local sleep 20")
            }
            waitUi(scenario, "elapsed status without flashing stop") {
                it.findViewById<View>(R.id.terminalActivityLine).isShown &&
                    !it.findViewById<View>(R.id.terminalMoreKeys).isShown
            }
            scenario.onActivity {
                assertFalse(it.findViewById<View>(R.id.btnTerminalStop).isShown)
                assertFalse(it.findViewById<View>(R.id.terminalPrompt).isShown)
                val base = keys(it, R.id.terminalKeys)
                assertEquals(listOf("Tab", "Ctrl", "Alt", "←", "↑", "↓", "→"),
                    base.map { key -> key.text.toString() })
                base.forEach { key -> visible(key) }
                command(it, draft)
                val editor = it.findViewById<PtyInputEditText>(R.id.etCommand)
                assertEquals(draft, editor.text.toString())
                base[1].performClick()
                val ime = requireNotNull(editor.onCreateInputConnection(EditorInfo()))
                assertTrue(ime.setComposingText("с", 1))
                assertTrue(ime.commitText("с", 1))
                assertFalse(base[1].isSelected)
            }
            waitUi(scenario, "interrupted once") {
                vm().terminalRun == null && vm().terminalSnapshot().contains("^C") &&
                    !it.findViewById<View>(R.id.terminalActivityLine).isShown
            }
            scenario.onActivity {
                val editor = it.findViewById<EditText>(R.id.etCommand)
                assertEquals(draft, editor.text.toString())
                val row = keys(it, R.id.terminalKeys)
                editor.setSelection(2, 6)
                row[4].performClick()
                assertEquals("local sleep 20", editor.text.toString())
                row[5].performClick()
                assertEquals(draft, editor.text.toString())
                assertEquals(2, editor.selectionStart)
                assertEquals(6, editor.selectionEnd)
                row[3].performClick()
                assertEquals(2, editor.selectionEnd)
                editor.setText("pwd\nfastboot dev\necho last")
                editor.setSelection("pwd\nfastboot dev".length)
                row[0].performClick()
                assertEquals("pwd\nfastboot devices\necho last", editor.text.toString())
                assertEquals("pwd\nfastboot devices".length, editor.selectionEnd)
                val surface = it.findViewById<View>(R.id.inlineConsole)
                val before = editor.textSize
                val time = android.os.SystemClock.uptimeMillis()
                fun touch(action: Int, vararg xs: Float) {
                    val props = Array(xs.size) { i -> MotionEvent.PointerProperties().apply {
                        id = i
                        toolType = MotionEvent.TOOL_TYPE_FINGER
                    } }
                    val coords = Array(xs.size) { i -> MotionEvent.PointerCoords().apply {
                        x = xs[i]
                        y = 50f
                        pressure = 1f
                    } }
                    val event = MotionEvent.obtain(time, android.os.SystemClock.uptimeMillis(), action,
                        xs.size, props, coords, 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
                    try { surface.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                touch(MotionEvent.ACTION_DOWN, 20f)
                touch(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 20f, 120f)
                touch(MotionEvent.ACTION_MOVE, 20f, 260f)
                assertTrue(editor.textSize > before)
                touch(MotionEvent.ACTION_MOVE, 20f, 120f)
                touch(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 20f, 120f)
                touch(MotionEvent.ACTION_UP, 20f)
                assertEquals(before, editor.textSize, 0.01f)
                assertFalse(vm().terminalSnapshot().any { line -> "still-a-draft" in line })
            }
        }
    }

    @Test fun inlineEditorSeparatesThePromptAndSubmitsOnce() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.findViewById<View>(R.id.btnTerminalOpen).performClick() }
            waitUi(scenario, "inline prompt visible") {
                expanded(it) && it.findViewById<View>(R.id.etCommand).hasFocus()
            }
            scenario.onActivity { activity ->
                val field = activity.findViewById<PtyInputEditText>(R.id.etCommand)
                val prompt = activity.findViewById<TextView>(R.id.terminalPrompt)
                assertEquals("~ $", prompt.text.toString())
                assertNull(field.hint)
                val info = EditorInfo()
                val ime = requireNotNull(field.onCreateInputConnection(info))
                assertEquals(EditorInfo.IME_ACTION_SEND, info.imeOptions and EditorInfo.IME_MASK_ACTION)
                assertEquals(0, info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION)
                assertTrue(ime.commitText("local echo inline-один", 1))
                assertTrue(ime.performEditorAction(EditorInfo.IME_ACTION_SEND))
                assertTrue(field.text.isNullOrEmpty())
                field.setText("fastboot devices")
                field.setSelection(4)
            }
            waitUntil("one echo result") {
                vm().localTerminalRunning.value != true && vm().terminalSnapshot().contains("> [Local] inline-один")
            }
            waitUi(scenario, "inline response appears above the editor") { activity ->
                val list = activity.findViewById<RecyclerView>(R.id.rvConsoleOutput)
                val bar = activity.findViewById<View>(R.id.consoleInputBar)
                bar.top == list.bottom && (0 until list.childCount).any {
                    (list.getChildAt(it) as? TextView)?.text?.toString() == "inline-один"
                }
            }
            scenario.onActivity { activity ->
                assertEquals(1, vm().terminalSnapshot().count { it == "> [Local] inline-один" })
                val field = activity.findViewById<PtyInputEditText>(R.id.etCommand)
                assertEquals("fastboot devices", field.text.toString())
                assertEquals(activity.getString(R.string.status_no_device), activity.findViewById<TextView>(R.id.terminalTarget).text.toString())
                assertEquals(4, field.selectionStart)
                field.setText("local echo hardware-once")
                for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                    assertTrue(field.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_ENTER)))
                }
            }
            waitUntil("hardware echo") { vm().terminalSnapshot().contains("> [Local] hardware-once") }
            assertEquals(1, vm().terminalSnapshot().count { it == "> [Local] hardware-once" })
        }
    }

    @Test fun closedTerminalDefersOutputAndReopensWithNewestTranscript() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var logs: AlertDialog
            fun labels() = (logs.window!!.decorView as android.view.ViewGroup).descendants
                .filterIsInstance<TextView>().map { it.text.toString() }.toList()
            scenario.onActivity { activity -> logs = activity.showLogsMenu() }
            scenario.onActivity { activity ->
                val menu = labels()
                for (id in listOf(R.string.logs_history, R.string.logs_more, R.string.logs_export_zip)) {
                    assertEquals(1, menu.count { it == activity.getString(id) })
                }
                for (id in listOf(R.string.terminal_clear, R.string.terminal_copy_short,
                    R.string.logs_current_summary, R.string.logs_open_folder)) {
                    assertFalse(activity.getString(id) in menu)
                }
                logs.dismiss()
                logs = activity.showLogDetails()
            }
            AndroidUiCapture.save(scenario, "terminal-log-details.png")
            scenario.onActivity { activity ->
                assertTrue(activity.getString(R.string.logs_current_summary) in labels())
                assertTrue(activity.getString(R.string.logs_open_folder) in labels())
                logs.dismiss()
            }
            var hiddenRows = -1
            scenario.onActivity {
                assertFalse(expanded(it))
                hiddenRows = it.findViewById<RecyclerView>(R.id.rvConsoleOutput).adapter!!.itemCount
            }
            repeat(220) { vm().log("> rev27-hidden-$it") }
            waitUntil { vm().terminalLines.value?.lastOrNull() == "> rev27-hidden-219" }
            scenario.onActivity {
                assertEquals("Closed Console must not bind hundreds of rows", hiddenRows,
                    it.findViewById<RecyclerView>(R.id.rvConsoleOutput).adapter!!.itemCount)
                it.findViewById<View>(R.id.btnTerminalOpen).performClick()
            }
            waitUi(scenario, "newest deferred output is visible on open") { activity ->
                val output = activity.findViewById<RecyclerView>(R.id.rvConsoleOutput)
                expanded(activity) && output.adapter!!.itemCount == vm().terminalSnapshot().size &&
                    (0 until output.childCount).any { index ->
                        val row = output.getChildAt(index) as? TextView
                        row != null && row.text.contains("rev27-hidden-219") && row.getGlobalVisibleRect(Rect())
                    }
            }
            scenario.onActivity { it.findViewById<View>(R.id.btnConsoleClose).performClick() }
            waitUi(scenario) {
                BottomSheetBehavior.from(it.findViewById<View>(R.id.consolePanel))
                    .state == BottomSheetBehavior.STATE_COLLAPSED
            }
            var beforeSecondBurst = -1
            scenario.onActivity {
                beforeSecondBurst = it.findViewById<RecyclerView>(R.id.rvConsoleOutput).adapter!!.itemCount
            }
            repeat(240) { vm().log("> rev27-second-$it") }
            waitUntil { vm().terminalLines.value?.lastOrNull() == "> rev27-second-239" }
            scenario.onActivity {
                assertEquals(beforeSecondBurst,
                    it.findViewById<RecyclerView>(R.id.rvConsoleOutput).adapter!!.itemCount)
                // Reopen immediately after a new line, before LiveData debounce.
                vm().log("> rev27-before-publish")
                it.findViewById<View>(R.id.btnTerminalOpen).performClick()
            }
            waitUi(scenario) {
                expanded(it) && it.findViewById<RecyclerView>(R.id.rvConsoleOutput)
                    .adapter!!.itemCount == vm().terminalSnapshot().size
            }
            assertEquals("> rev27-before-publish", vm().terminalSnapshot().last())
            waitUi(scenario, "REV39 selectable console row") {
                it.findViewById<RecyclerView>(R.id.rvConsoleOutput).childCount > 0
            }
            scenario.onActivity {
                val view = it.findViewById<RecyclerView>(R.id.rvConsoleOutput).getChildAt(0)
                val line = view as TextView
                assertTrue("Visible Console lines must support native Select/Copy", line.isTextSelectable)
                assertTrue("No visible line text to copy", line.text.isNotBlank())
                // Test the actual visible TextView selection state used by
                // MainActivity's auto-follow guard, not just a policy Boolean.
                val span = line.text as Spannable
                Selection.setSelection(span, 0, minOf(3, span.length))
                val selected = MainActivity::class.java
                    .getDeclaredMethod("hasSelectedConsoleText").apply { isAccessible = true }
                assertEquals("Active text selection must block automatic following",
                    true, selected.invoke(it))
                Selection.removeSelection(span)
                assertEquals("Clearing selection must resume normal following",
                    false, selected.invoke(it))
                assertEquals("> rev27-before-publish", vm().terminalSnapshot().last())
            }
        }
    }

    /** Reproducible load, with no USB commands, root, or access to personal files.
     * Timings are observations, never pass/fail thresholds on shared CI runners.
     */
    @Test fun terminalLoadKeepsNewestRowsAndFiltersShareCopy() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val session = vm()
            val runtime = Runtime.getRuntime()
            fun heapKiB() = (runtime.totalMemory() - runtime.freeMemory()) / 1024
            fun measure(label: String, work: (() -> Unit) -> Unit) {
                val frames = mutableListOf<Long>()
                var dropped = 0
                val listener = android.view.Window.OnFrameMetricsAvailableListener { _, metrics, lost ->
                    val duration = metrics.getMetric(android.view.FrameMetrics.TOTAL_DURATION)
                    if (duration > 0) frames.add(duration)
                    dropped += lost
                }
                val handler = android.os.Handler(android.os.Looper.getMainLooper())
                val initial = heapKiB()
                var high = initial
                val pss = android.os.Debug.getPss()
                scenario.onActivity { it.window.addOnFrameMetricsAvailableListener(listener, handler) }
                val start = System.nanoTime()
                try {
                    work { high = maxOf(high, heapKiB()) }
                } finally {
                    scenario.onActivity { it.window.removeOnFrameMetricsAvailableListener(listener) }
                }
                val elapsed = (System.nanoTime() - start) / 1_000_000
                instrumentation.waitForIdleSync()
                val sorted = frames.sorted()
                val p95 = if (sorted.isEmpty()) -1L else sorted[(sorted.size * 95 - 1) / 100] / 1000
                val summary = "stage=$label elapsedMs=$elapsed heapStartKiB=$initial " +
                    "sampledHeapHighKiB=$high pssStartKiB=$pss pssEndKiB=" + android.os.Debug.getPss() +
                    " frames=" + sorted.size + " p95Us=$p95 lostMetrics=$dropped"
                instrumentation.sendStatus(2, android.os.Bundle().apply { putString("nf_profile", summary) })
            }

            val count = CompactLogRenderPolicy.MAX_VISIBLE_LINES + 200
            fun burst(label: String) = measure(label) { sample ->
                repeat(count) { index ->
                    session.log("> profile-$label-$index")
                    if (index % 80 == 79) {
                        sample()
                        Thread.sleep(25)
                    }
                }
                val last = "> profile-$label-" + (count - 1)
                waitUntil("full transcript burst") { session.terminalLines.value?.contains(last) == true }
                val rows = session.terminalSnapshot()
                assertEquals(CompactLogRenderPolicy.MAX_VISIBLE_LINES, rows.size)
                assertFalse(rows.contains("> profile-$label-0"))
                assertTrue(rows.contains(last))
                sample()
            }

            scenario.onActivity { assertFalse(expanded(it)) }
            burst("closed")
            scenario.onActivity { it.findViewById<View>(R.id.btnTerminalOpen).performClick() }
            waitUi(scenario) { expanded(it) }
            burst("open")
            waitUi(scenario) {
                it.findViewById<RecyclerView>(R.id.rvConsoleOutput).adapter!!.itemCount ==
                    CompactLogRenderPolicy.MAX_VISIBLE_LINES
            }

            val source = File(workspace, "synthetic.log")
            source.bufferedWriter().use { out ->
                repeat(8192) { out.appendLine("row=$it adb -s DemoSerial shell id") }
            }
            measure("share") { sample ->
                val copy = SanitizedLogShare.create(source, File(workspace, "copies"),
                    ReportSanitizer.Scope(workspace = workspace, logFile = source))
                sample()
                copy.bufferedReader().useLines { rows ->
                    var seen = 0
                    rows.forEach { row ->
                        assertEquals("row=$seen adb -s " + ReportSanitizer.REDACTED_SERIAL + " shell id", row)
                        seen++
                    }
                    assertEquals(8192, seen)
                }
                assertTrue(source.bufferedReader().use { it.readLine() }?.contains("DemoSerial") == true)
                sample()
            }
        }
    }

    @Test fun bareHostEchoRunsWithoutPrefixInAdbTerminal() {
        val previousWindow = prefs.getString("last_window", null)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                var batchHint = ""
                scenario.onActivity { activity ->
                    activity.findViewById<View>(R.id.tabAdb).performClick()
                    batchHint = activity.getString(
                        R.string.terminal_batch_syntax_hint, "echo local-terminal-fixture"
                    )
                    command(activity, "echo local-terminal-fixture")
                }
                waitUntil("bare host echo output in ADB tab") {
                    vm().terminalSnapshot().contains("> [Local] local-terminal-fixture")
                }
                assertFalse(
                    "A supported host command must not be rejected as ADB batch syntax",
                    vm().logSnapshot().contains(batchHint),
                )
                waitUntil("host command complete") { vm().localTerminalRunning.value != true }
                scenario.onActivity { activity ->
                    if (!expanded(activity)) activity.findViewById<View>(R.id.btnTerminalOpen).performClick()
                }
                waitUi(scenario, "terminal open before live input") { expanded(it) }
                scenario.onActivity { activity ->
                    assertFalse(prefs.getBoolean(TerminalSettings.KEYS, false))
                    command(activity, "sh")
                }
                waitUntil("interactive local session") { vm().interactiveTarget() == "LOCAL · sh" }
                waitUi(scenario, "contextual shell controls") { activity ->
                    activity.findViewById<View>(R.id.btnTerminalPalette).visibility == View.GONE &&
                        activity.findViewById<View>(R.id.terminalPrompt).visibility == View.GONE &&
                        activity.findViewById<View>(R.id.terminalTools).visibility == View.VISIBLE &&
                        activity.findViewById<View>(R.id.terminalKeys).visibility == View.VISIBLE &&
                        !activity.findViewById<View>(R.id.btnTerminalStop).isShown
                }
                scenario.onActivity {
                    // A stale click on the hidden external cancel must not terminate the PTY.
                    it.findViewById<View>(R.id.btnTerminalStop).performClick()
                }
                assertTrue(vm().sendTerminalKeys("export NF_TEST=retained\n".toByteArray()))
                assertTrue(vm().sendTerminalKeys("echo check-\$NF_TEST\n".toByteArray()))
                waitUntil("local shell environment") { vm().terminalSnapshot().any { it.contains("check-retained") } }
                var counts = ""
                try {
                    waitUi(scenario, { "one complete shell echo and one result ($counts)" }) { activity ->
                        val list = activity.findViewById<RecyclerView>(R.id.rvConsoleOutput)
                        val rows = (0 until list.childCount).map { (list.getChildAt(it) as TextView).text.toString() }
                        val echoes = rows.count { it.endsWith("echo check-\$NF_TEST") }
                        val answers = rows.count { it == "check-retained" }
                        val saved = vm().terminalSnapshot().count { it.endsWith("echo check-\$NF_TEST") }
                        counts = "visible echoes=$echoes, results=$answers, transcript echoes=$saved"
                        echoes == 1 && answers == 1 && saved == 1
                    }
                } finally {
                    AndroidUiCapture.save(scenario, "terminal-live.png")
                }
                scenario.onActivity { activity ->
                    val parent = activity.findViewById<RecyclerView>(R.id.rvConsoleOutput)
                    val adapter = ConsoleLogAdapter(10f, null)
                    val bash = "\u001b[38;2;12;34;56mu0_a562@vayu\u001b[0m /files/HOME $ pwd"
                    val samples = listOf("sh:~ $ id", "su:~ # id", "130|sh:~ $ ls", bash, "uid=10562(u0_a562)")
                    adapter.replaceAll(samples)
                    val holder = adapter.onCreateViewHolder(parent, 0)
                    fun ink(line: CharSequence, at: Int): Int {
                        val span = android.text.style.ForegroundColorSpan::class.java
                        return (line as android.text.Spanned).getSpans(at, at + 1, span).single().foregroundColor
                    }
                    samples.forEachIndexed { index, raw ->
                        adapter.onBindViewHolder(holder, index)
                        val saved = (holder.itemView as TextView).text
                        val live = adapter.shellLine(activity, raw)
                        assertEquals(adapter.displayedLine(index), saved.toString())
                        assertEquals(saved.toString(), live.toString())
                        for (row in listOf(saved, live)) {
                            if (raw.startsWith("uid=")) {
                                assertEquals(activity.getColor(R.color.log_local_output), ink(row, 0))
                            } else {
                                val first = if (raw == bash) android.graphics.Color.rgb(12, 34, 56)
                                    else activity.getColor(R.color.accent)
                                assertEquals(first, ink(row, 0))
                                assertEquals(activity.getColor(R.color.text_primary), ink(row, row.lastIndex))
                            }
                        }
                    }
                }
                val owner = requireNotNull(vm().interactiveIdentity())
                exerciseSessionSwitch(scenario, owner)
                val progress = "printf 'stage-1\\r'; sleep 2; printf '\\033[2Kstage-2\\n'\n"
                assertTrue(vm().sendTerminalKeys(progress.toByteArray()))
                waitUntil("live progress before newline") {
                    (vm().terminalSnapshot() as? TerminalTranscript.WithPreview)?.echo == "stage-1"
                }
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                waitUntil("shell finishes work while activity is stopped") {
                    vm().terminalSnapshot().contains("stage-2")
                }
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                assertTrue(vm().interactiveIdentity() === owner)
                assertFalse(vm().terminalSnapshot().contains("stage-1"))
                assertTrue(vm().sendTerminalKeys("echo interrupt-ready; sleep 20\n".toByteArray()))
                waitUntil("foreground job running") { vm().terminalSnapshot().contains("interrupt-ready") }
                assertTrue(vm().sendTerminalKeys(byteArrayOf(3)))
                waitUntil("shell prompt after interrupt") {
                    (vm().terminalSnapshot() as? TerminalTranscript.WithPreview)?.echo?.contains("$ ") == true
                }
                assertTrue(vm().sendTerminalKeys("echo resumed-\$NF_TEST\n".toByteArray()))
                waitUntil("same shell after Ctrl+C") { vm().terminalSnapshot().contains("resumed-retained") }
                assertTrue(vm().sendTerminalKeys("exit 7\n".toByteArray()))
                waitUntil("interactive exit status") {
                    vm().interactiveTarget() == null && vm().terminalSnapshot().contains("exit: 7") &&
                        vm().terminalRun == null
                }
                scenario.onActivity { command(it, "sh") }
                waitUntil("next shell ready for EOF") {
                    vm().interactiveIdentity() != null &&
                        (vm().terminalSnapshot() as? TerminalTranscript.WithPreview)?.echo?.isNotEmpty() == true
                }
                assertTrue(vm().sendTerminalKeys(byteArrayOf(4)))
                waitUntil("Ctrl+D released local session") {
                    vm().interactiveIdentity() == null && vm().terminalRun == null
                }
                scenario.onActivity { command(it, "echo after-eof") }
                waitUntil("ready after EOF") { vm().terminalSnapshot().contains("> [Local] after-eof") }
            }
        } finally {
            prefs.edit().putString("last_window", previousWindow).commit()
        }
    }

    private fun exerciseSessionSwitch(scenario: ActivityScenario<MainActivity>, owner: Any) {
        val first = vm().terminalId
        val startDir = vm().localShell.prompt()
        assertTrue(vm().sendTerminalKeys("sleep 1; echo first-\$NF_TEST\n".toByteArray()))
        lateinit var panel: AlertDialog
        scenario.onActivity { activity ->
            panel = activity.showTerminalSessions()
            val label = activity.getString(R.string.terminal_new_session)
            (panel.window!!.decorView as android.view.ViewGroup).descendants.filterIsInstance<TextView>().first { it.text.toString() == label }
                .let { button -> assertTrue(button.performClick()) }
            assertNotEquals(first, vm().terminalId)
            assertNull(vm().interactiveIdentity())
            command(activity, "cd /")
        }
        val second = vm().terminalId
        waitUntil("second independent cwd") { vm().terminalRun == null && vm().localShell.prompt() == "/" }
        scenario.onActivity { activity ->
            val editor = activity.findViewById<PtyInputEditText>(R.id.etCommand)
            editor.setText("echo second-draft")
            editor.setSelection(5, 11)
            val oldIme = requireNotNull(editor.onCreateInputConnection(EditorInfo()))
            activity.switchTerminal(null)
            assertFalse(oldIme.commitText("stale", 1))
            assertEquals("", editor.text.toString())
            assertEquals("~", vm().localShell.prompt())
            command(activity, "sh")
        }
        waitUntil("two live PTYs") { vm().interactiveIdentity()?.let { it !== owner } == true }
        val third = vm().terminalId
        assertTrue(vm().sendTerminalKeys("echo third-only\n".toByteArray()))
        waitUntil("third reply") { vm().terminalSnapshot().contains("third-only") }
        scenario.onActivity { activity ->
            panel = activity.showTerminalSessions()
        }
        AndroidUiCapture.save(scenario, "terminal-sessions.png")
        scenario.onActivity { activity ->
            panel.dismiss()
            assertTrue(activity.findViewById<View>(R.id.btnTerminalSessions).performLongClick())
            assertEquals(first, vm().terminalId)
            assertSame(owner, vm().interactiveIdentity())
            assertEquals(startDir, vm().localShell.prompt())
        }
        waitUntil("first PTY kept running") { vm().terminalSnapshot().contains("first-retained") }
        assertFalse(vm().terminalSnapshot().any { "third-only" in it })
        scenario.onActivity { it.switchTerminal(third) }
        assertTrue(vm().sendTerminalKeys("exit\n".toByteArray()))
        waitUntil("third session stopped") { vm().terminalRun == null }
        scenario.onActivity { activity ->
            activity.switchTerminal(second, closeCurrent = true)
            val editor = activity.findViewById<PtyInputEditText>(R.id.etCommand)
            assertEquals("echo second-draft", editor.text.toString())
            assertEquals(5, editor.selectionStart)
            assertEquals(11, editor.selectionEnd)
            assertEquals("/", vm().localShell.prompt())
            assertTrue(editor.onKeyDown(KeyEvent.KEYCODE_DPAD_UP, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP)))
            assertEquals("cd /", editor.text.toString())
            assertFalse(vm().terminalSnapshot().any { "third-only" in it || "first-retained" in it })
            activity.switchTerminal(first, closeCurrent = true)
            assertSame(owner, vm().interactiveIdentity())
            assertEquals(1, vm().terminalTabs().size)
        }
    }

    @Suppress("DEPRECATION")
    @Test fun localWorkspaceCommandsPreserveFilesAndDirectoryAcrossRecreation() {
        if (!PermissionGate.hasStorage(context)) {
            val packageName = context.packageName
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                shell("appops set --uid $packageName MANAGE_EXTERNAL_STORAGE allow")
            } else {
                shell("pm grant $packageName android.permission.READ_EXTERNAL_STORAGE")
                shell("pm grant $packageName android.permission.WRITE_EXTERNAL_STORAGE")
            }
        }
        waitUntil("workspace storage access") { PermissionGate.hasStorage(context) }
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val sharedWorkspace = File(downloads, "NekoFlash").apply { mkdirs() }
        val fixture = Files.createTempDirectory(sharedWorkspace.toPath(), "local-terminal-").toFile()
        val sourceBytes = ByteArray(4_096) { (it * 13).toByte() }
        val existingBytes = byteArrayOf(11, 22, 33)
        val source = File(fixture, "source file.img")
        val copy = File(fixture, "copy file.img")
        val existing = File(fixture, "existing file.img")
        val moved = File(fixture, "moved file.img")
        val note = File(fixture, "release notes.txt")
        val noteLine = "> [Local] Workspace note from cat"
        try {
            source.writeBytes(sourceBytes)
            existing.writeBytes(existingBytes)
            note.writeText("Workspace note from cat\n")
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun run(text: String) = scenario.onActivity { command(it, text) }
                run("local cd \"Download/NekoFlash/${fixture.name}\"")
                waitUntil("local cd completed") {
                    vm().localTerminalRunning.value != true &&
                        vm().terminalSnapshot().any { it.contains("~/Download/NekoFlash/${fixture.name}") }
                }

                run("local cp \"${source.name}\" \"${copy.name}\"")
                waitUntil("local cp published") { copy.isFile && vm().localTerminalRunning.value != true }
                assertArrayEquals(sourceBytes, copy.readBytes())

                run("local cp \"${source.name}\" \"${existing.name}\"")
                waitUi(scenario, "overwrite confirmation") {
                    (field(it, "localOverwriteDialog") as? AlertDialog)?.isShowing == true
                }
                scenario.recreate()
                waitUi(scenario, "restored overwrite confirmation") {
                    (field(it, "localOverwriteDialog") as? AlertDialog)?.isShowing == true
                }
                scenario.onActivity {
                    (field(it, "localOverwriteDialog") as AlertDialog)
                        .getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
                }
                waitUntil("local overwrite declined") { vm().localTerminalRunning.value != true }
                assertArrayEquals(existingBytes, existing.readBytes())
                assertArrayEquals(sourceBytes, source.readBytes())

                run("local pwd")
                waitUntil("retained working directory") {
                    val current = vm().localShell.workingDirectory
                    vm().localTerminalRunning.value != true &&
                        current?.canonicalFile == fixture.canonicalFile &&
                        current?.let { vm().terminalSnapshot().contains("> [Local] ${it.path}") } == true
                }
                run("local mv \"${copy.name}\" \"${moved.name}\"")
                waitUntil("local mv published") {
                    moved.isFile && !copy.exists() && vm().localTerminalRunning.value != true
                }
                assertArrayEquals(sourceBytes, moved.readBytes())

                run("local cat \"${note.name}\"")
                waitUntil("local cat output") {
                    vm().localTerminalRunning.value != true && vm().terminalSnapshot().contains(noteLine)
                }
                scenario.onActivity {
                    command(it, "local clear")
                    assertFalse(vm().terminalSnapshot().contains(noteLine))
                    assertTrue(vm().logSnapshot().contains(noteLine))
                }
            }
        } finally {
            instrumentation.runOnMainSync { vm().cancelLocalTerminalCommand() }
            waitUntil("workspace command cleanup") { vm().localTerminalRunning.value != true }
            fixture.deleteRecursively()
        }
    }

    @Test fun inlineSelectionSpansRowsAndKeepsTheDraftDuringLiveOutput() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.findViewById<View>(R.id.btnTerminalOpen).performClick()
                vm().clearTerminal()
                vm().appendLocalTerminalOutput("> ~ echo first")
                vm().appendLocalTerminalOutput("> [Local] first")
                vm().appendLocalTerminalOutput("next line")
                activity.findViewById<EditText>(R.id.etCommand).setText("draft")
            }
            waitUi(scenario, "visible rows for selection") { activity ->
                val list = activity.findViewById<RecyclerView>(R.id.rvConsoleOutput)
                expanded(activity) && (list.findViewHolderForAdapterPosition(3)?.itemView as? TextView)
                    ?.text?.toString() == "next line"
            }
            scenario.onActivity { activity ->
                val list = activity.findViewById<RecyclerView>(R.id.rvConsoleOutput)
                val first = requireNotNull(list.findViewHolderForAdapterPosition(1)).itemView
                val selection = requireNotNull(activity.findViewById<InlineConsoleLayout>(R.id.inlineConsole).selection)
                assertTrue(first.performLongClick())
                assertTrue(selection.active)
                selection.selectAll()
                assertTrue(selection.selectedText().endsWith("~ $ echo first\nfirst\nnext line"))
                vm().appendLocalTerminalOutput("late response")
            }
            waitUi(scenario, "incoming output while selecting") { activity ->
                (field(activity, "pendingConsoleSnapshot") as? List<*>)?.lastOrNull() == "late response"
            }
            scenario.onActivity { activity ->
                val selection = requireNotNull(activity.findViewById<InlineConsoleLayout>(R.id.inlineConsole).selection)
                assertTrue(selection.selectedText().endsWith("next line"))
                assertTrue(selection.finish())
                assertEquals("draft", activity.findViewById<EditText>(R.id.etCommand).text.toString())
            }
            waitUi(scenario, "fresh rows after selection") { activity ->
                activity.findViewById<RecyclerView>(R.id.rvConsoleOutput).adapter?.itemCount == 5
            }
        }
    }

    @Test fun bundledToolsRunInHostAndInteractiveBash() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.findViewById<View>(R.id.btnTerminalOpen).performClick() }
            waitUi(scenario) { expanded(it) }
            fun checkHost(line: String, expected: String) {
                scenario.onActivity { command(it, line) }
                waitUntil({ "Expected $expected in ${vm().terminalSnapshot().takeLast(10)}" }) {
                    vm().terminalRun == null && vm().terminalSnapshot().contains("> [Local] $expected")
                }
            }
            checkHost("for i in {1..60}; do n=\$i; done; echo brace-\$n", "brace-60")
            checkHost("bash -c 'v=(ok tools); echo host-\${v[1]}'", "host-tools")
            val sparse = File(workspace, "fixture.img")
            val raw = File(workspace, "shell.img")
            val data = ByteArray(4096) { it.toByte() }
            AndroidSparseImage.Writer(sparse, 4096, 3).use { writer ->
                writer.raw(data)
                writer.fill(0x04030201, 1)
                writer.skip(1)
                writer.finish()
            }
            val expected = data + ByteArray(4096) { (it % 4 + 1).toByte() } + ByteArray(4096)
            checkHost("simg2img '$sparse' '$raw' && echo raw-ready", "raw-ready")
            assertArrayEquals(expected, raw.readBytes())
            val encoded = File(workspace, "encoded.img")
            val restored = File(workspace, "restored.img")
            checkHost("img2simg '$raw' '$encoded' && simg2img '$encoded' '$restored' && echo round-trip", "round-trip")
            assertArrayEquals(expected, restored.readBytes())
            val superFile = ImageFixtures.superImage(workspace)
            val payload = ImageFixtures.payload(workspace)
            checkHost("lpunpack -p vendor_a '$superFile' '$workspace/super_out' && echo lp-ready", "lp-ready")
            assertArrayEquals(ByteArray(4096) { 118 }, File(workspace, "super_out/vendor_a.img").readBytes())
            checkHost("payload-dumper '$payload' '$workspace/ota' && echo ota-ready", "ota-ready")
            assertArrayEquals(data, File(workspace, "ota/dtbo.img").readBytes())
            assertArrayEquals(data + ByteArray(4096) + ByteArray(4096) { 65 } + ByteArray(4096) { 66 },
                File(workspace, "ota/boot.img").readBytes())
            checkHost("busybox --list", "zcip")
            val applets = vm().terminalSnapshot().takeLastWhile { it.startsWith("> [Local] ") }
            assertEquals(407, applets.size)
            assertEquals("> [Local] [", applets.first())
            assertTrue("> [Local] wget" in applets)
            java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 8000
                scenario.onActivity { command(it, "busybox wget -qO- http://127.0.0.1:${server.localPort}/") }
                server.accept().use { socket ->
                    socket.soTimeout = 3000
                    val input = socket.getInputStream().bufferedReader()
                    assertTrue(input.readLine().startsWith("GET / "))
                    while (!input.readLine().isNullOrEmpty()) Unit
                    socket.getOutputStream().write("HTTP/1.0 200 OK\r\nContent-Length: 8\r\n\r\nnet-ok!!".toByteArray())
                }
                waitUntil("BusyBox loopback download") {
                    vm().terminalRun == null && vm().terminalSnapshot().contains("> [Local] net-ok!!")
                }
            }
            scenario.onActivity { command(it, "bash") }
            waitUntil("interactive Bash") { vm().interactiveTarget() == "LOCAL · bash" }
            assertTrue(vm().sendTerminalKeys("echo version-\$BASH_VERSION\n".toByteArray()))
            waitUntil({ "Bash version in ${vm().terminalSnapshot().takeLast(8)}" }) {
                vm().terminalSnapshot().any { it.contains("version-5.2.37") }
            }
            assertTrue(vm().sendTerminalKeys("echo archive-ok | busybox gzip | busybox gunzip | busybox awk '{print toupper(\$0)}'\n".toByteArray()))
            waitUntil({ "archive pipeline in ${vm().terminalSnapshot().takeLast(8)}" }) {
                vm().terminalSnapshot().any { it.endsWith("ARCHIVE-OK") }
            }
            assertTrue(vm().sendTerminalKeys("exit 0\n".toByteArray()))
            waitUntil("Bash left no session") { vm().terminalRun == null && vm().interactiveIdentity() == null }
            scenario.onActivity { command(it, "echo after-bash") }
            waitUntil("host available") { vm().terminalSnapshot().contains("> [Local] after-bash") }
        }
    }

    @Test fun shellOperationCannotCollapseTerminalOrOpenProgressDialog() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.findViewById<View>(R.id.btnTerminalOpen).performClick() }
            waitUi(scenario, "terminal expanded") { expanded(it) }
            // Keep activation observable: immediate no-device failure can coalesce true/false.
            @Suppress("UNCHECKED_CAST")
            val active = DeviceViewModel::class.java.getDeclaredField("_operationActive").apply { isAccessible = true }.get(vm()) as MutableLiveData<Boolean>
            scenario.onActivity { active.value = true }
            waitUi(scenario) { it.findViewById<View>(R.id.terminalOperationStatus).isShown }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                assertTrue("Operation activation collapsed terminal", expanded(it))
                visible(it.findViewById(R.id.btnTerminalStop))
                assertFalse((field(it, "operationCenterDialog") as BottomSheetDialog).isShowing)
                it.findViewById<View>(R.id.btnConsoleClose).performClick()
            }
            waitUi(scenario) { BottomSheetBehavior.from(it.findViewById<View>(R.id.consolePanel)).state == BottomSheetBehavior.STATE_COLLAPSED }
            assertTrue("Closing the terminal cancelled the operation", active.value == true)
            scenario.onActivity { it.findViewById<View>(R.id.btnTerminalOpen).performClick() }
            waitUi(scenario, "terminal expanded") { expanded(it) }
            scenario.onActivity {
                it.findViewById<View>(R.id.btnTerminalStop).performClick()
                assertEquals(true, field(it, "operationCancelRequested"))
                assertFalse(it.findViewById<View>(R.id.btnTerminalStop).isEnabled)
                active.value = false
                command(it, "adb shell id")
            }
            val strings = context.withAppLanguage()
            val offline = strings.getString(R.string.notice_adb_offline)
            waitUntil { offline in vm().terminalSnapshot() }
            assertEquals(CompactLogRenderPolicy.Tone.ERROR, CompactLogRenderPolicy.format(offline).tone)
            val rejected = strings.getString(R.string.notice_command_rejected,
                strings.getString(R.string.error_no_adb).trimEnd('.'))
            // REV52 rejects an ADB shell with no USB *before* creating a
            // service operation, PREPARING checkpoint, or completion card.
            // The old fixture waited for a service completion which cannot
            // happen by design. Keep the UI regression and verify rejection.
            scenario.onActivity { vm().withTerminalCommand { vm().runAdbShell("id") } }
            waitUntil("REV52 no-USB Shell admission") {
                rejected in vm().terminalSnapshot()
            }
            scenario.onActivity {
                assertTrue("Rejected command collapsed terminal", expanded(it))
                assertFalse((field(it, "operationCenterDialog") as BottomSheetDialog).isShowing)
                assertFalse("Rejected command left an operation active", vm().operationActive.value == true)
                assertFalse("No-USB rejection created an operation result", vm().operationProgress.value?.finished == true)
                assertFalse("No-USB rejection persisted PREPARING", File(context.filesDir, "execution-state/last-operation.properties").exists())
                assertTrue(vm().terminalSnapshot().any { line -> line == "> adb shell id" })
                assertTrue(rejected in vm().terminalSnapshot())
                vm().log("Routine connection inventory fixture")
                val notifyFailure = DeviceViewModel::class.java
                    .getDeclaredMethod("notifyLogStorageFailure", Exception::class.java, String::class.java)
                    .apply { isAccessible = true }
                val failure = java.io.IOException("fixture full disk")
                val warning = strings.getString(R.string.notice_storage_write_failed, failure.javaClass.simpleName)
                // The production writer calls this under logLock. Supply the
                // optional localized detail explicitly when injecting the same
                // generic I/O error through reflection (Kotlin defaults are synthetic).
                val logLock = DeviceViewModel::class.java.getDeclaredField("logLock")
                    .apply { isAccessible = true }.get(vm())
                synchronized(requireNotNull(logLock)) {
                    repeat(2) { notifyFailure.invoke(vm(), failure, null) }
                }
                assertEquals(1, vm().terminalSnapshot().count { line -> line == warning })
                assertEquals(1, vm().logSnapshot().count { line -> line == warning })
            }
            assertFalse(vm().terminalSnapshot().contains("Routine connection inventory fixture"))
            assertTrue(vm().logSnapshot().contains("Routine connection inventory fixture"))
            scenario.onActivity { vm().clearTerminal(); command(it, "adb devices") }
            waitUntil { vm().terminalSnapshot().any { it == "> adb devices" } }
            AndroidUiCapture.save(scenario, "terminal-command.png")
            // Reproducible UI sample only. No shell, device or transfer is involved.
            scenario.onActivity { activity ->
                val input = activity.findViewById<EditText>(R.id.etCommand)
                if (input.hasFocus() || ViewCompat.getRootWindowInsets(input)?.isVisible(WindowInsetsCompat.Type.ime()) == true) {
                    (field(activity, "consoleDockController") as ConsoleDockController).handleBack()
                }
                val model = vm()
                model.clearTerminal()
                assertEquals(activity.getString(R.string.log_cleared), model.terminalSnapshot().single())
                listOf(
                    "> local pwd", "> [Local] /sdcard/Download/NekoFlash",
                    "> local ls", "> [Local] error.log", "> [Local] backup.zip",
                    "> adb shell getprop ro.product.model", "Android SDK", "exit: 0",
                    "> adb shell ls /sdcard/example.txt", "stderr: No such file or directory", "exit: 1",
                ).forEach(model::appendLocalTerminalOutput)
            }
            waitUi(scenario, "render sample transcript") { activity ->
                val output = activity.findViewById<RecyclerView>(R.id.rvConsoleOutput)
                // clearTerminal() keeps its localized clearance notice in the live transcript.
                val snapshot = vm().terminalSnapshot()
                val position = snapshot.lastIndexOf("exit: 1")
                val result = output.findViewHolderForAdapterPosition(position)?.itemView as? TextView
                output.adapter?.itemCount == snapshot.size && result != null &&
                    result.text.toString() == "exit: 1" && result.currentTextColor == activity.getColor(R.color.log_error)
            }
            AndroidUiCapture.save(scenario, "terminal-output.png")
            scenario.onActivity { it.findViewById<View>(R.id.btnConsoleClose).performClick() }
            waitUi(scenario) { BottomSheetBehavior.from(it.findViewById<View>(R.id.consolePanel)).state == BottomSheetBehavior.STATE_COLLAPSED }
            assertFalse(vm().operationActive.value!!)
        }
    }
    /**
     * Use the platform Settings API on Q+ to notify ActivityManager of the
     * configuration change, then wait for the Activity's actual Resources.
     * Writing the settings database just before launch can race with the
     * configuration observer on API 34.
     */
    private fun setFontScaleForTest(value: Float) {
        if (Build.VERSION.SDK_INT >= 29) {
            val automation = instrumentation.uiAutomation
            automation.adoptShellPermissionIdentity()
            try {
                assertTrue("Cannot set font scale", Settings.System.putFloat(
                    instrumentation.context.contentResolver, Settings.System.FONT_SCALE, value))
            } finally {
                automation.dropShellPermissionIdentity()
            }
        } else {
            shell("settings put system font_scale $value")
        }
    }

    private fun showCommandIme(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity { activity ->
            val input = activity.findViewById<EditText>(R.id.etCommand)
            input.requestFocus()
            WindowInsetsControllerCompat(activity.window, input).show(WindowInsetsCompat.Type.ime())
        }
        waitUi(scenario, "command keyboard visible") {
            ViewCompat.getRootWindowInsets(it.findViewById(R.id.rootCoordinator))
                ?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }
    }

    private fun checkRenderedCommand(scenario: ActivityScenario<MainActivity>, token: String) {
        waitUntil("invalid command reached the retained transcript") {
            vm().terminalSnapshot().any { it.startsWith("❌") && it.contains(token) }
        }
        scenario.onActivity { activity ->
            WindowInsetsControllerCompat(activity.window, activity.findViewById(R.id.rootCoordinator))
                .hide(WindowInsetsCompat.Type.ime())
        }
        try {
            waitUi(scenario, "command result rendered below the terminal header") { activity ->
                val output = activity.findViewById<RecyclerView>(R.id.rvConsoleOutput)
                // Some Android 14 IMEs keep the visible-insets flag true even
                // after a hide request. That does not mean terminal rows are
                // missing. Assert actual on-screen geometry and rendered text,
                // including if the keyboard remains open after the command.
                val outputRect = Rect()
                output.isShown && output.height > 0 &&
                    output.getGlobalVisibleRect(outputRect) && outputRect.height() > 0 &&
                    output.adapter!!.itemCount == vm().terminalSnapshot().size &&
                    (0 until output.childCount).any { index ->
                        val row = output.getChildAt(index) as? TextView
                        val rowRect = Rect()
                        row != null && row.text.contains(token) &&
                            row.getGlobalVisibleRect(rowRect) && rowRect.height() > 0
                    }
            }
        } catch (failure: IllegalStateException) {
            // Do not weaken the visible-render assertion. Preserve enough
            // evidence to distinguish a stale adapter, off-screen row,
            // still-visible IME, or an incorrectly restored Material sheet.
            var diagnosis = "UI unavailable"
            scenario.onActivity { activity ->
                val output = activity.findViewById<RecyclerView>(R.id.rvConsoleOutput)
                val root = activity.findViewById<View>(R.id.rootCoordinator)
                val panel = activity.findViewById<View>(R.id.consolePanel)
                val transcript = vm().terminalSnapshot()
                val visibleRows = (0 until output.childCount).mapNotNull { index ->
                    (output.getChildAt(index) as? TextView)?.text?.toString()
                }
                diagnosis = "token=$token, " +
                    "orientation=${activity.resources.configuration.orientation}, " +
                    "ime=${ViewCompat.getRootWindowInsets(root)?.isVisible(WindowInsetsCompat.Type.ime())}, " +
                    "sheetState=${BottomSheetBehavior.from(panel).state}, " +
                    "controllerExpanded=${(field(activity, "consoleDockController") as ConsoleDockController).isExpanded}, " +
                    "rootHeight=${root.height}, bodyHeight=${activity.findViewById<View>(R.id.consoleBody).height}, " +
                    "outputHeight=${output.height}, outputChildren=${output.childCount}, " +
                    "adapterCount=${output.adapter?.itemCount}, transcriptCount=${transcript.size}, " +
                    "transcriptContainsToken=${transcript.any { it.contains(token) }}, " +
                    "visibleContainsToken=${visibleRows.any { it.contains(token) }}, " +
                    "visibleTail=${visibleRows.takeLast(3)}, transcriptTail=${transcript.takeLast(3)}"
            }
            throw IllegalStateException("${failure.message}; ${diagnosis}", failure)
        }
        scenario.onActivity { activity ->
            assertTrue((field(activity, "consoleDockController") as ConsoleDockController).isExpanded)
            visible(activity.findViewById(R.id.terminalTarget))
            visible(activity.findViewById(R.id.terminalPrompt))
            visible(activity.findViewById(R.id.btnTerminalSettings))
            visible(activity.findViewById(R.id.btnTerminalPalette))
            visible(activity.findViewById(R.id.btnConsoleClose))
            visible(activity.findViewById(R.id.etCommand))
            assertTrue(activity.findViewById<RecyclerView>(R.id.rvConsoleOutput).height > 0)
        }
    }

    @Test fun backAfterSuccessfulImeShowDoesNotReopenKeyboard() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.findViewById<View>(R.id.btnTerminalOpen).performClick() }
            waitUi(scenario, "terminal expanded with keyboard") { activity ->
                expanded(activity) && ViewCompat.getRootWindowInsets(activity.findViewById(R.id.rootCoordinator))
                    ?.isVisible(WindowInsetsCompat.Type.ime()) == true
            }
            scenario.onActivity { activity ->
                // Use the app's Back path. A raw InsetsController.hide while
                // leaving the editor focused can independently trigger Android
                // 8's implicit IME show and does not exercise controller hide.
                val editor = activity.findViewById<EditText>(R.id.etCommand)
                assertTrue(editor.hasFocus())
                assertTrue((field(activity, "consoleDockController") as ConsoleDockController).handleBack())
                assertFalse(editor.hasFocus())
            }
            waitUi(scenario, "keyboard hidden after successful show") { activity ->
                ViewCompat.getRootWindowInsets(activity.findViewById(R.id.rootCoordinator))
                    ?.isVisible(WindowInsetsCompat.Type.ime()) != true
            }
            // Observe beyond the controller's 180ms retry, not a larger timeout
            // for the existing rotation/visible-output assertions.
            Thread.sleep(350)
            scenario.onActivity { activity ->
                assertFalse("An obsolete show retry reopened the keyboard",
                    ViewCompat.getRootWindowInsets(activity.findViewById(R.id.rootCoordinator))
                        ?.isVisible(WindowInsetsCompat.Type.ime()) == true)
                assertTrue(expanded(activity))
                vm().appendLocalTerminalOutput("tap-to-edit")
            }
            waitUi(scenario, "transcript ready for tap") {
                it.findViewById<RecyclerView>(R.id.rvConsoleOutput).height > 0
            }
            scenario.onActivity { activity ->
                val console = activity.findViewById<View>(R.id.inlineConsole)
                val output = activity.findViewById<View>(R.id.rvConsoleOutput)
                val down = android.os.SystemClock.uptimeMillis()
                for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                    val event = android.view.MotionEvent.obtain(down, down + action * 30L, action,
                        output.width * 0.3f, output.height * 0.5f, 0)
                    try { console.dispatchTouchEvent(event) } finally { event.recycle() }
                }
            }
            waitUi(scenario, "tap on output restores keyboard and editing focus") {
                it.findViewById<View>(R.id.etCommand).hasFocus() &&
                    ViewCompat.getRootWindowInsets(it.findViewById(R.id.rootCoordinator))
                        ?.isVisible(WindowInsetsCompat.Type.ime()) == true
            }
        }
    }

    @Test fun commandsAfterRotationRenderInTheBodyAndKeepTheExpandedHeader() {
        val key = "terminal_text_size_sp"
        val previous = if (prefs.contains(key)) prefs.getFloat(key, 0f) else null
        prefs.edit().remove(key).commit()
        try {
            verifyTerminalRotationAndZoom()
        } finally {
            if (previous == null) prefs.edit().remove(key).commit()
            else prefs.edit().putFloat(key, previous).commit()
        }
    }

    private fun verifyTerminalRotationAndZoom() {
        fun assertSize(activity: MainActivity, sp: Int) {
            val expected = android.util.TypedValue.applyDimension(
                android.util.TypedValue.COMPLEX_UNIT_SP, sp.toFloat(), activity.resources.displayMetrics)
            assertEquals(expected, activity.findViewById<EditText>(R.id.etCommand).textSize, 0.1f)
            assertEquals(expected, activity.findViewById<TextView>(R.id.terminalPrompt).textSize, 0.1f)
        }
        // Use a parser-level Fastboot error. Unknown Fastboot commands are
        // forwarded as raw wire commands and correctly require a USB device,
        // while this UI test intentionally runs without one.
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.findViewById<View>(R.id.btnTerminalOpen).performClick() }
            waitUi(scenario, "terminal initially expanded") { expanded(it) }
            showCommandIme(scenario)
            scenario.onActivity { command(it, "fastboot -S invalid_до_поворота49 getvar product") }
            checkRenderedCommand(scenario, "до_поворота49")
            scenario.onActivity { activity ->
                val expected = activity.getString(R.string.notice_sparse_limit, "invalid_до_поворота49")
                assertTrue(vm().terminalSnapshot().any { it.contains(expected) })
            }

            // Keep IME open while rotating, then send through the editor
            // action without touching Open again (which could mask the bug).
            showCommandIme(scenario)
            scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            waitUi(scenario, "landscape restored") {
                it.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE && expanded(it)
            }
            showCommandIme(scenario)
            // Some keyboards leave only 100 dp in landscape. Verify the input
            // and output together before hiding the IME, not just after resize.
            waitUi(scenario, "landscape command line above the keyboard") { activity ->
                val root = activity.findViewById<View>(R.id.rootCoordinator)
                val editor = activity.findViewById<View>(R.id.etCommand)
                val rect = Rect()
                ViewCompat.getRootWindowInsets(root)?.isVisible(WindowInsetsCompat.Type.ime()) == true &&
                    editor.hasFocus() && editor.getGlobalVisibleRect(rect) && rect.height() == editor.height &&
                    editor.width > 0 && activity.findViewById<View>(R.id.rvConsoleOutput).height > 0
            }
            scenario.onActivity {
                visible(it.findViewById(R.id.terminalPrompt))
                visible(it.findViewById(R.id.terminalTarget))
                command(it, "fastboot -S invalid_горизонталь49 getvar product")
            }
            waitUi(scenario, "landscape reply visible before keyboard dismissal") { activity ->
                val output = activity.findViewById<RecyclerView>(R.id.rvConsoleOutput)
                val position = vm().terminalSnapshot().indexOfLast {
                    it.startsWith("❌") && it.contains("горизонталь49")
                }
                val reply = if (position >= 0) output.findViewHolderForAdapterPosition(position)?.itemView as? TextView else null
                val rect = Rect()
                reply != null && reply.text.contains("горизонталь49") &&
                    reply.getGlobalVisibleRect(rect) && rect.height() > 0
            }
            waitUi(scenario, "landscape keyboard keeps the base keys reachable") {
                val keys = it.findViewById<View>(R.id.terminalKeys)
                val rect = Rect()
                keys.getGlobalVisibleRect(rect) && rect.width() == keys.width && rect.height() == keys.height
            }
            AndroidUiCapture.save(scenario, "terminal-landscape-ime.png")
            checkRenderedCommand(scenario, "горизонталь49")
            AndroidUiCapture.save(scenario, "terminal-rotated-command-landscape.png")

            showCommandIme(scenario)
            scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
            waitUi(scenario, "portrait restored") {
                it.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT && expanded(it)
            }
            showCommandIme(scenario)
            scenario.onActivity { command(it, "fastboot -S invalid_портрет49 getvar product") }
            checkRenderedCommand(scenario, "портрет49")
            scenario.onActivity {
                val settings = it.showTerminalSettings()
                requireNotNull(settings.findViewById<View>(R.id.terminalExtraKeys)).performClick()
                assertSize(it, 10)
                requireNotNull(settings.findViewById<View>(R.id.btnTerminalZoomIn)).performClick()
                settings.dismiss()
                assertSize(it, 11)
            }
            scenario.recreate()
            waitUi(scenario, "explicit extra keys restored") {
                it.findViewById<View>(R.id.terminalTools).isShown &&
                    it.findViewById<View>(R.id.terminalMoreKeys).isShown
            }
            scenario.onActivity {
                assertSize(it, 11)
                val settings = it.showTerminalSettings()
                requireNotNull(settings.findViewById<View>(R.id.btnTerminalZoomOut)).performClick()
                assertSize(it, 10)
                requireNotNull(settings.findViewById<View>(R.id.terminalExtraKeys)).performClick()
                settings.dismiss()
            }
            scenario.onActivity { command(it, "fastboot -S invalid_пересоздание49 getvar product") }
            checkRenderedCommand(scenario, "пересоздание49")
            AndroidUiCapture.save(scenario, "terminal-rotated-command-portrait.png")

            // Material's real Parcelable restore changes its state silently.
            // Reproduce that boundary and check a no-op Open catches up rows.
            var savedSheet: android.os.Parcelable? = null
            scenario.onActivity { activity ->
                val panel = activity.findViewById<View>(R.id.consolePanel)
                val parent = activity.findViewById<CoordinatorLayout>(R.id.rootCoordinator)
                val behavior = BottomSheetBehavior.from(panel)
                savedSheet = behavior.onSaveInstanceState(parent, panel)
                (field(activity, "consoleDockController") as ConsoleDockController).collapse()
            }
            waitUi(scenario, "terminal collapsed before restoring Material state") {
                BottomSheetBehavior.from(it.findViewById<View>(R.id.consolePanel)).state == BottomSheetBehavior.STATE_COLLAPSED
            }
            scenario.onActivity { activity ->
                val panel = activity.findViewById<View>(R.id.consolePanel)
                val parent = activity.findViewById<CoordinatorLayout>(R.id.rootCoordinator)
                BottomSheetBehavior.from(panel).onRestoreInstanceState(parent, panel, requireNotNull(savedSheet))
                activity.findViewById<View>(R.id.btnTerminalOpen).performClick()
                command(activity, "fastboot -S invalid_восстановление49 getvar product")
            }
            checkRenderedCommand(scenario, "восстановление49")
        }
    }

    @Test fun terminalControlsRemainReachableWithImeRotationAndLargeFont() {
        // Reading Settings through the instrumentation package throws a UID
        // ownership SecurityException on API 26; shell is valid across APIs.
        val oldScale = shell("settings get system font_scale").toFloatOrNull() ?: 1f
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            try {
                scenario.onActivity { activity ->
                    val route = activity.getString(R.string.terminal_welcome_transport)
                    assertTrue(vm().terminalSnapshot().first().contains(route))
                }
                setFontScaleForTest(1.3f)
                waitUi(scenario) { it.resources.configuration.fontScale >= 1.29f }
                scenario.onActivity { it.findViewById<View>(R.id.btnTerminalOpen).performClick() }
                waitUi(scenario, "terminal expanded with visible IME") {
                    expanded(it) && ViewCompat.getRootWindowInsets(it.findViewById(R.id.rootCoordinator))
                        ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                }
                scenario.onActivity {
                    visible(it.findViewById(R.id.btnConsoleClose)); visible(it.findViewById(R.id.etCommand)); visible(it.findViewById(R.id.terminalPrompt))
                    val editor = it.findViewById<PtyInputEditText>(R.id.etCommand)
                    val info = EditorInfo()
                    assertNotNull("Command input connection missing", editor.onCreateInputConnection(info))
                    assertTrue("IME must not open a separate fullscreen editor",
                        info.imeOptions and EditorInfo.IME_FLAG_NO_EXTRACT_UI != 0)
                    assertTrue("IME must remain inline on rotation",
                        info.imeOptions and EditorInfo.IME_FLAG_NO_FULLSCREEN != 0)
                    editor.setText("adb shell echo draft")
                }
                scenario.onActivity { activity ->
                    val warning = activity.getString(R.string.battery_long_operation_hint)
                    assertTrue("Font changes must not repeat the battery warning",
                        vm().terminalSnapshot().count { it == warning } <= 1)
                }
                AndroidUiCapture.save(scenario, "terminal-keyboard.png")
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                waitUi(scenario) { ViewCompat.getRootWindowInsets(it.findViewById(R.id.rootCoordinator))?.isVisible(WindowInsetsCompat.Type.ime()) != true }
                scenario.recreate()
                waitUi(scenario, "terminal restored with dismissed IME") {
                    expanded(it) && it.hasWindowFocus() &&
                        ViewCompat.getRootWindowInsets(it.findViewById(R.id.rootCoordinator))
                            ?.isVisible(WindowInsetsCompat.Type.ime()) == false
                }
                scenario.onActivity {
                    assertEquals("adb shell echo draft", it.findViewById<EditText>(R.id.etCommand).text.toString())
                    it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                }
                waitUi(scenario, "expanded landscape terminal") {
                    expanded(it) && it.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                }
                waitUi(scenario, "landscape terminal uses full height") { activity ->
                    activity.findViewById<View>(R.id.consolePanel).top == 0
                }
                // API34 can report LANDSCAPE and STATE_EXPANDED before its
                // final system-bar/IME inset frame. Preserve the strict full
                // visibility assertion, but wait for the final viewport.
                var landscapeVisibility = "not measured"
                waitUi(scenario, { "landscape terminal controls fully visible [$landscapeVisibility]" }) { activity ->
                    val root = activity.findViewById<View>(R.id.rootCoordinator)
                    val panel = activity.findViewById<View>(R.id.consolePanel)
                    val body = activity.findViewById<View>(R.id.consoleBody)
                    val inputBar = activity.findViewById<View>(R.id.consoleInputBar)
                    val controls = listOf(
                        activity.findViewById<View>(R.id.btnConsoleClose),
                        activity.findViewById<View>(R.id.etCommand),
                        activity.findViewById<View>(R.id.terminalPrompt)
                    )
                    val visibility = controls.map { view ->
                        val rect = Rect()
                        val fullyVisible = view.isShown && view.getGlobalVisibleRect(rect) &&
                            rect.width() == view.width && rect.height() == view.height
                        "${activity.resources.getResourceEntryName(view.id)}=${fullyVisible}" +
                            "(${view.width}x${view.height}, visible=${rect.width()}x${rect.height()})"
                    }
                    landscapeVisibility = "root=${root.width}x${root.height}, " +
                        "panelTop=${panel.top}, usbBottom=${activity.findViewById<View>(R.id.usbHeader).bottom}, " +
                        "panel=${panel.width}x${panel.height}, body=${body.top}..${body.bottom}/h${body.height}, " +
                        "input=${inputBar.top}..${inputBar.bottom}/h${inputBar.height}, " + visibility.joinToString()
                    controls.all { view ->
                        val rect = Rect()
                        view.isShown && view.getGlobalVisibleRect(rect) &&
                            rect.width() == view.width && rect.height() == view.height
                    }
                }
                scenario.onActivity {
                    visible(it.findViewById(R.id.btnConsoleClose))
                    assertEquals("Rotation must preserve a dismissed keyboard", false,
                        ViewCompat.getRootWindowInsets(it.findViewById(R.id.rootCoordinator))
                            ?.isVisible(WindowInsetsCompat.Type.ime()))
                    val editor = it.findViewById<PtyInputEditText>(R.id.etCommand)
                    visible(editor)
                    assertEquals("Draft must survive rotation", "adb shell echo draft", editor.text.toString())
                    val info = EditorInfo()
                    assertNotNull(editor.onCreateInputConnection(info))
                    assertTrue(info.imeOptions and EditorInfo.IME_FLAG_NO_EXTRACT_UI != 0)
                    assertTrue(info.imeOptions and EditorInfo.IME_FLAG_NO_FULLSCREEN != 0)
                }
                AndroidUiCapture.save(scenario, "terminal-landscape.png")
                scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
                waitUi(scenario, "portrait restored") {
                    it.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
                }
                // Regression: a focused command editor must not reopen the
                // collapsed sheet from a delayed focus/insets notification.
                scenario.onActivity {
                    val editor = it.findViewById<EditText>(R.id.etCommand)
                    assertEquals("adb shell echo draft", editor.text.toString())
                    editor.requestFocus()
                    it.findViewById<View>(R.id.btnConsoleClose).performClick()
                }
                waitUi(scenario, "explicit terminal close") {
                    BottomSheetBehavior.from(it.findViewById<View>(R.id.consolePanel))
                        .state == BottomSheetBehavior.STATE_COLLAPSED
                }
                Thread.sleep(350)
                scenario.onActivity {
                    assertFalse("Terminal reopened after IME focus callback", expanded(it))
                    assertFalse("Close must relinquish editor focus",
                        it.findViewById<EditText>(R.id.etCommand).hasFocus())
                    assertEquals("Draft must not be cleared by Close",
                        "adb shell echo draft", it.findViewById<EditText>(R.id.etCommand).text.toString())
                }

                // Repeated explicit open/close immediately after rotation used
                // to race with bottom-sheet layout and delayed IME callbacks.
                // This is a state regression, not an emulator jank benchmark.
                repeat(3) { cycle ->
                    scenario.onActivity { it.findViewById<View>(R.id.btnTerminalOpen).performClick() }
                    waitUi(scenario, "REV34 terminal reopen cycle $cycle") { expanded(it) }
                    scenario.onActivity {
                        visible(it.findViewById(R.id.btnConsoleClose))
                        visible(it.findViewById(R.id.etCommand))
                        assertEquals("Draft changed on reopening", "adb shell echo draft",
                            it.findViewById<EditText>(R.id.etCommand).text.toString())
                        it.findViewById<View>(R.id.btnConsoleClose).performClick()
                    }
                    waitUi(scenario, "REV34 terminal close cycle $cycle") {
                        BottomSheetBehavior.from(it.findViewById<View>(R.id.consolePanel))
                            .state == BottomSheetBehavior.STATE_COLLAPSED &&
                            !it.findViewById<EditText>(R.id.etCommand).hasFocus()
                    }
                }
                Thread.sleep(350)
                scenario.onActivity {
                    assertFalse("Late IME callback reopened terminal after repeated Close", expanded(it))
                    assertEquals("Command draft changed after repeated Close", "adb shell echo draft",
                        it.findViewById<EditText>(R.id.etCommand).text.toString())
                }
            } finally {
                setFontScaleForTest(oldScale)
                waitUi(scenario) { kotlin.math.abs(it.resources.configuration.fontScale - oldScale) < 0.02f }
            }
        }
    }
    @Test fun keyboardClipboardDoesNotSubmitAndEnterOnlyRunsOneLine() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.findViewById<View>(R.id.btnTerminalOpen).performClick() }
            waitUi(scenario) { expanded(it) && it.findViewById<View>(R.id.etCommand).hasFocus() }
            val first = "local echo paste-first"
            val second = "local echo paste-second"
            scenario.onActivity { activity ->
                val editor = activity.findViewById<PtyInputEditText>(R.id.etCommand)
                val ime = requireNotNull(editor.onCreateInputConnection(EditorInfo()))
                val submit = editor.submitLine
                var submissions = 0
                editor.submitLine = { submissions++ }
                try {
                    assertTrue(ime.commitText("$first\r\n", 1))
                    assertTrue(ime.commitText("\r", 1))
                    assertTrue(ime.commitText("\n", 1))
                    assertEquals(first, editor.text.toString())
                    editor.selectAll()
                    ime.beginBatchEdit()
                    try {
                        assertTrue(ime.commitText(first, 1))
                        assertTrue(ime.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
                        assertTrue(ime.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)))
                        assertTrue(ime.performEditorAction(EditorInfo.IME_ACTION_SEND))
                    } finally {
                        ime.endBatchEdit()
                    }
                    assertEquals(first, editor.text.toString())
                    if (Build.VERSION.SDK_INT >= 33) {
                        editor.selectAll()
                        assertTrue(ime.setComposingText("echo проверка\n", 1, null))
                        assertTrue(ime.commitText("$first\n", 1, null))
                        assertEquals(first, editor.text.toString())
                    }
                    if (Build.VERSION.SDK_INT >= 34) {
                        assertTrue(ime.replaceText(0, first.length, "$first\r\n", 1, null))
                        assertEquals(first, editor.text.toString())
                    }
                    editor.selectAll()
                    assertTrue(ime.commitText("$first\r\n$second\n", 1))
                    assertEquals("$first\n$second", editor.text.toString())
                    assertEquals(0, submissions)
                } finally {
                    editor.submitLine = submit
                }
                assertTrue(ime.performEditorAction(EditorInfo.IME_ACTION_SEND))
                assertEquals(second, editor.text.toString())
            }
            waitUntil("only the first pasted command") {
                vm().localTerminalRunning.value != true && vm().terminalSnapshot().contains("> [Local] paste-first")
            }
            scenario.onActivity { activity ->
                assertEquals(1, vm().terminalSnapshot().count { it == "> [Local] paste-first" })
                assertFalse(vm().terminalSnapshot().any { "paste-second" in it })
                assertEquals(second, activity.findViewById<EditText>(R.id.etCommand).text.toString())
            }
        }
    }

    @Test fun ptyImeComposingDeletionUnicodeAndPasteDoNotRequireUsb() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.findViewById<View>(R.id.btnTerminalOpen).performClick() }
            waitUi(scenario, "REV38 PTY editor visible") { expanded(it) }
            scenario.onActivity { activity ->
                val editor = activity.findViewById<PtyInputEditText>(R.id.etCommand)
                val sent = mutableListOf<ByteArray>()
                editor.configurePty(
                    rawMode = { true },
                    sink = { bytes -> sent.add(bytes.copyOf()); true }
                )
                try {
                    val input = requireNotNull(editor.onCreateInputConnection(EditorInfo()))
                    assertTrue(input.setComposingText("прив", 1))
                    assertTrue(input.deleteSurroundingTextInCodePoints(1, 0))
                    assertTrue(input.setComposingText("при", 1))
                    assertTrue(input.commitText("привет 🌙", 1))
                    assertEquals(3, sent.size)
                    assertArrayEquals("прив".toByteArray(Charsets.UTF_8), sent[0])
                    assertArrayEquals(byteArrayOf(PtyInputDelta.DEL.toByte()), sent[1])
                    assertArrayEquals("вет 🌙".toByteArray(Charsets.UTF_8), sent[2])

                    // Both sides of the cursor must be processed, and an
                    // emoji is one code point even if it spans two UTF-16 units.
                    assertTrue(input.setComposingText("🌙", 1))
                    assertTrue(input.deleteSurroundingText(1, 2))
                    assertArrayEquals(byteArrayOf(PtyInputDelta.DEL.toByte()) +
                        "\u001B[3~\u001B[3~".toByteArray(Charsets.US_ASCII), sent.last())
                    assertTrue(input.commitText("✨", 1))
                    assertArrayEquals("✨".toByteArray(Charsets.UTF_8), sent.last())

                    // Test the actual Android context-menu paste route,
                    // not only IME commitText. Never read the user's clipboard.
                    val clipboard = activity.getSystemService(ClipboardManager::class.java)
                    clipboard.setPrimaryClip(ClipData.newPlainText("REV38 fixture", "echo Байт"))
                    assertTrue(editor.onTextContextMenuItem(android.R.id.paste))
                    assertArrayEquals("echo Байт".toByteArray(Charsets.UTF_8), sent.last())
                    clipboard.setPrimaryClip(ClipData.newPlainText("fixture", "echo Байт\r\n"))
                    assertTrue(editor.onTextContextMenuItem(android.R.id.paste))
                    assertArrayEquals("echo Байт".toByteArray(), sent.last())
                    assertTrue(input.commitText("pwd\n", 1))
                    assertArrayEquals("pwd".toByteArray(), sent.last())
                    assertTrue(input.setComposingText("ls\r\n", 1))
                    assertArrayEquals("ls".toByteArray(), sent.last())
                    val count = sent.size
                    assertTrue(input.commitText("ls\r\n", 1))
                    assertTrue(input.commitText("\n", 1))
                    assertTrue(input.commitText("id\r\npwd", 1))
                    assertTrue(input.setComposingText("echo\u0003", 1))
                    assertEquals("No clipboard Enter or control bytes", count, sent.size)
                    val pending = activity.findViewById<TextView>(R.id.terminalActivityLine)
                    assertTrue(pending.performClick())
                    assertArrayEquals("id".toByteArray(), sent.last())
                    assertTrue(pending.performClick())
                    assertArrayEquals("pwd".toByteArray(), sent.last())
                    assertEquals(count + 2, sent.size)
                    assertEquals(View.GONE, pending.visibility)
                    clipboard.setPrimaryClip(ClipData.newPlainText("fixture", "echo one\necho two\n"))
                    assertTrue(editor.onTextContextMenuItem(android.R.id.paste))
                    assertTrue(pending.performLongClick())
                    assertEquals(View.GONE, pending.visibility)
                    assertEquals(count + 2, sent.size)
                    if (Build.VERSION.SDK_INT >= 28) clipboard.clearPrimaryClip()
                    else clipboard.setPrimaryClip(ClipData.newPlainText("", ""))

                    assertTrue(input.performEditorAction(EditorInfo.IME_ACTION_SEND))
                    assertArrayEquals(byteArrayOf('\n'.code.toByte()), sent.last())
                    assertTrue(input.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP)))
                    assertArrayEquals("\u001B[A".toByteArray(Charsets.UTF_8), sent.last())
                    assertTrue("Raw input must not leave a host command draft", editor.text.isNullOrEmpty())

                    // A rejected write must not advance the IME composition.
                    editor.configurePty(rawMode = { true }, sink = { false })
                    val rejected = requireNotNull(editor.onCreateInputConnection(EditorInfo()))
                    assertFalse(rejected.setComposingText("пароль", 1))
                    editor.configurePty(rawMode = { true },
                        sink = { bytes -> sent.add(bytes.copyOf()); true })
                    assertTrue(rejected.commitText("пароль", 1))
                    assertArrayEquals("пароль".toByteArray(Charsets.UTF_8), sent.last())

                    // When raw mode ends, the same connection remains a
                    // normal Android EditText, not a phantom remote PTY.
                    editor.configurePty(rawMode = { false }, sink = { false })
                    assertTrue(rejected.commitText("local", 1))
                    assertTrue(editor.text.toString().contains("local"))
                } finally {
                    editor.configurePty(
                        rawMode = { vm().interactiveIdentity() != null },
                        sink = { bytes -> vm().sendTerminalKeys(bytes) }
                    )
                    editor.text?.clear()
                }
            }

            // A paste stays editable in the real field. The command palette is independent.
            lateinit var dialog: AlertDialog
            fun rows() = (dialog.window!!.decorView as android.view.ViewGroup).descendants
                .filterIsInstance<android.widget.ListView>().first { it.adapter != null && it.isShown }
            val before = vm().terminalSnapshot().count { it == "> adb shell id" }
            scenario.onActivity { activity ->
                val editor = activity.findViewById<PtyInputEditText>(R.id.etCommand)
                editor.setText("adb xx id")
                editor.setSelection(4, 6)
                val clipboard = activity.getSystemService(ClipboardManager::class.java)
                clipboard.setPrimaryClip(ClipData.newPlainText("fixture", "shell\r\n"))
                assertTrue(editor.onTextContextMenuItem(android.R.id.pasteAsPlainText))
                assertEquals(9, editor.selectionEnd)
                if (Build.VERSION.SDK_INT >= 28) clipboard.clearPrimaryClip()
                else clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
            }
            AndroidUiCapture.save(scenario, "terminal-paste.png")
            scenario.onActivity { activity ->
                val editor = activity.findViewById<EditText>(R.id.etCommand)
                assertTrue(editor.hasWindowFocus())
                assertEquals("adb shell id", editor.text.toString())
                assertEquals(activity.getString(R.string.status_no_device), activity.findViewById<TextView>(R.id.terminalTarget).text.toString())
                editor.setText("adb shell")
                dialog = (field(activity, "terminalControls") as TerminalControls).search()
            }
            AndroidUiCapture.save(scenario, "terminal-palette.png")
            scenario.onActivity { activity ->
                val list = rows()
                val index = (0 until list.count).first { list.getItemAtPosition(it) == "adb shell id" }
                assertTrue(list.performItemClick(list.getChildAt(index - list.firstVisiblePosition), index, index.toLong()))
                assertEquals("adb shell id", activity.findViewById<EditText>(R.id.etCommand).text.toString())
                assertEquals(before, vm().terminalSnapshot().count { it == "> adb shell id" })
            }
        }
    }

    @Test fun providerImportPreservesExistingFileAndCopiesExactBytes() {
        // Cancel a real 512 MiB expansion after the first write, before publication.
        val large = File(workspace, "cancel-512.img")
        AndroidSparseImage.Writer(large, 4096, 131072L).use { writer ->
            writer.fill(0x04030201, 131072L)
            writer.finish()
        }
        val cancel = ImportCancellation()
        val cancelled = File(workspace, "cancel-512-raw.img")
        val failure = runCatching {
            WorkspaceFileImporter.importFile(workspace, context.packageName, cancelled.name, null, cancel,
                openInput = { large.inputStream() }, availableSpace = { it.usableSpace }, isolated = true,
                transform = { source, staged ->
                    SparseConversion.run(File(context.applicationInfo.nativeLibraryDir, "libneko_simg2img.so"),
                        source, staged, cancel, {}) { done, total ->
                        if (done in 1L until total) cancel.cancel()
                    }
                })
        }.exceptionOrNull()
        assertTrue("Expected a cancelled conversion, got $failure",
            failure is java.util.concurrent.CancellationException)
        assertFalse(cancelled.exists())
        assertFalse(File(workspace, ".nekoflash-import-${context.packageName}")
            .listFiles().orEmpty().any { it.name.startsWith("batch-") })

        // A native tool may already have handed a complete image to Java when a
        // cancellation wins the outer publication gate. Hold a real FD on this
        // inode; merely removing the pathname would leave its blocks allocated.
        val prior = File(workspace, "preserved.img").apply { writeText("keep prior bytes") }
        val lateCancel = ImportCancellation()
        var held: java.io.RandomAccessFile? = null
        try {
            val lateError = runCatching {
                WorkspaceFileImporter.importFile(workspace, context.packageName, prior.name, null, lateCancel,
                    openInput = { ByteArray(1).inputStream() }, availableSpace = { it.usableSpace },
                    directory = true, isolated = true, discardBatchEntry = ::discardImageStagingEntry,
                    transform = { _, staged ->
                        check(staged.mkdir())
                        val image = File(staged, "raw.img").apply { writeBytes(ByteArray(1024 * 1024) { 1 }) }
                        held = java.io.RandomAccessFile(image, "r")
                        // Rollback must preserve an earlier result through links.
                        // The installed runner is deliberately unprivileged: SELinux may
                        // forbid app_data_file hard links (observed on API 26 and 34).
                        // Exercise the real hard link whenever permitted; the host JVM
                        // and native regressions always cover multi-link ownership.
                        val hard = File(staged, "hard.img")
                        try {
                            android.system.Os.link(prior.path, hard.path)
                            assertTrue(android.system.Os.stat(prior.path).st_nlink > 1L)
                        } catch (error: android.system.ErrnoException) {
                            if (error.errno != android.system.OsConstants.EACCES &&
                                error.errno != android.system.OsConstants.EPERM) throw error
                            android.util.Log.i("NekoFlashTest", "Hard-link fixture denied by platform: errno=" + error.errno +
                                "; host ownership regressions remain mandatory")
                            assertFalse(hard.exists())
                        }
                        android.system.Os.symlink(prior.path, File(staged, "sym.img").path)
                        check(lateCancel.cancel())
                        image.length()
                    })
            }.exceptionOrNull()
            assertTrue("Expected cancel after successful fixture setup; got " + lateError?.stackTraceToString(),
                lateError is java.util.concurrent.CancellationException && lateError.suppressed.isEmpty())
            val stat = android.system.Os.fstat(requireNotNull(held).fd)
            assertEquals(0L, stat.st_size)
            // Some filesystems account for inode metadata even on an empty file.
            val empty = File.createTempFile("empty-reference-", ".img", workspace)
            try { assertTrue(stat.st_blocks <= android.system.Os.stat(empty.path).st_blocks) }
            finally { empty.delete() }
            assertEquals("keep prior bytes", prior.readText())
            assertFalse(File(workspace, ".nekoflash-import-${context.packageName}")
                .listFiles().orEmpty().any { it.name.startsWith("batch-") })
        } finally { held?.close() }

        val sparse = File(workspace, "sample.img")
        AndroidSparseImage.Writer(sparse, 4096, 2).use { writer ->
            writer.fill(0x04030201, 1)
            writer.skip(1)
            writer.finish()
        }
        val original = File(workspace, "sample_raw.img").apply { writeText("keep") }
        instrumentation.runOnMainSync {
            assertTrue(vm().importWorkspaceFile(Uri.fromFile(sparse), workspace, sparse = true))
        }
        waitUntil { !vm().workspaceImport.isBusy }
        assertEquals("keep", original.readText())
        assertArrayEquals(ByteArray(4096) { (it % 4 + 1).toByte() } + ByteArray(4096),
            File(workspace, "sample_raw-1.img").readBytes())

        assertEquals(8192L, sparse.inputStream().use(SparseHeader::expandedSize))
        instrumentation.runOnMainSync {
            assertTrue(vm().importWorkspaceFile(Uri.fromFile(sparse), workspace, sparse = true, outputName = "custom.img"))
        }
        waitUntil { !vm().workspaceImport.isBusy }
        assertArrayEquals(File(workspace, "sample_raw-1.img").readBytes(), File(workspace, "custom.img").readBytes())
        // The controller transports the actual post-cleanup measurement, not an
        // inferred delta; the UI may have rotated or stayed in the background.
        fun verifyFinalSample(phase: WorkspaceImportController.Phase) {
            waitUntil { !vm().workspaceImport.isBusy && vm().workspaceImport.state.value?.phase == phase }
            val sample = requireNotNull(vm().workspaceImport.state.value?.finalSpace)
            assertEquals(workspace, sample.folder)
            assertTrue(sample.writable)
            assertTrue(requireNotNull(sample.availableBytes) >= 0L)
            assertFalse(File(workspace, ".nekoflash-import-${context.packageName}").listFiles().orEmpty()
                .any { it.name.startsWith("batch-") || it.name == "pending.part" })
            assertEquals("keep", original.readText())
        }
        verifyFinalSample(WorkspaceImportController.Phase.COMPLETED)
        val broken = File(workspace, "bad-sparse.img").apply { writeBytes(ByteArray(28)) }
        instrumentation.runOnMainSync {
            assertTrue(vm().importWorkspaceFile(Uri.fromFile(broken), workspace, sparse = true, outputName = "custom.img"))
        }
        verifyFinalSample(WorkspaceImportController.Phase.FAILED)
        // The pipe delivers one RAW block, then holds EOF until explicitly released.
        // Wait for this open (not just admission) before asking to cancel.
        val opens = resolver.call(uri, "stats", null, null)!!.getInt("opens")
        instrumentation.runOnMainSync {
            assertTrue(vm().importWorkspaceFile(uri.buildUpon().path("slow").build(), workspace, sparse = true,
                outputName = "cancel-encode.img", image = ImageTask(ImageTool.ENCODE)))
        }
        waitUntil { resolver.call(uri, "stats", null, null)!!.getInt("opens") > opens }
        instrumentation.runOnMainSync { vm().workspaceImport.cancel() }
        verifyFinalSample(WorkspaceImportController.Phase.CANCELLED)
        assertFalse(File(workspace, "cancel-encode.img").exists())
        resolver.call(uri, "release", null, null)
        val payload = ImageFixtures.payload(workspace)
        val all = payload.inputStream().use {
            ImageTask(ImageTool.PAYLOAD).inspect(context.applicationInfo.nativeLibraryDir, it, ImportCancellation())
        }
        assertEquals(mapOf("boot" to 16384L, "dtbo" to 4096L), all)
        instrumentation.runOnMainSync {
            assertTrue(vm().importWorkspaceFile(Uri.fromFile(payload), workspace, sparse = true,
                outputName = "images", image = ImageTask(ImageTool.PAYLOAD, payload.length(), all)))
        }
        waitUntil { !vm().workspaceImport.isBusy }
        assertArrayEquals(ByteArray(4096) { it.toByte() }, File(workspace, "images/dtbo.img").readBytes())
        assertEquals(16384L, File(workspace, "images/boot.img").length())
        File(workspace, "provider_image.img").writeText("old image")
        instrumentation.runOnMainSync { assertTrue(vm().importWorkspaceFile(uri, workspace)) }
        waitUntil { !vm().workspaceImport.isBusy }
        assertEquals(WorkspaceImportController.Phase.COMPLETED, vm().workspaceImport.state.value!!.phase)
        assertEquals("old image", File(workspace, "provider_image.img").readText())
        assertArrayEquals(ByteArray(8192) { (it % 251).toByte() }, File(workspace, "provider_image-1.img").readBytes())
        assertFalse(File(workspace, ".nekoflash-import-${context.packageName}/pending.part").exists())
    }
    @Test fun incorrectProviderSizeFailsWithoutPublishingPartialFile() {
        instrumentation.runOnMainSync { assertTrue(vm().importWorkspaceFile(uri.buildUpon().path("image").build(), workspace)) }
        waitUntil { !vm().workspaceImport.isBusy }
        assertEquals(WorkspaceImportController.Phase.FAILED, vm().workspaceImport.state.value!!.phase)
        assertFalse(File(workspace, "provider_image.img").exists())
        assertFalse(File(workspace, ".nekoflash-import-${context.packageName}/pending.part").exists())
    }
    @Test fun slowPipeImportSurvivesRotationAndCancelsWithoutReopeningSource() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { assertTrue(vm().importWorkspaceFile(uri.buildUpon().path("slow").build(), workspace)) }
            waitUntil { vm().workspaceImport.state.value?.copied == 4096L }
            scenario.onActivity { assertFalse(vm().runWorkspaceMaintenanceIfIdle { fail("Cleanup ran during import") }) }
            scenario.recreate()
            waitUi(scenario) { (field(it, "importDialog") as? AlertDialog)?.isShowing == true }
            assertEquals(1, resolver.call(uri, "stats", null, null)!!.getInt("opens"))
            AndroidUiCapture.save(scenario, "import-copying.png")
            scenario.onActivity { (field(it, "importDialog") as AlertDialog).getButton(DialogInterface.BUTTON_NEGATIVE).performClick() }
            waitUntil { !vm().workspaceImport.isBusy }
            assertEquals(WorkspaceImportController.Phase.CANCELLED, vm().workspaceImport.state.value!!.phase)
            assertFalse(File(workspace, "provider_image.img").exists())
            assertFalse(File(workspace, ".nekoflash-import-${context.packageName}/pending.part").exists())
            AndroidUiCapture.save(scenario, "import-cancelled.png")
            scenario.onActivity {
                assertTrue(vm().runWorkspaceMaintenanceIfIdle { })
                (field(it, "importDialog") as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            }
            waitUntil { vm().workspaceImport.state.value == null }
        }
    }
}
