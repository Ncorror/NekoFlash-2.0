package ru.forum.adbfastboottool

import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.ScrollView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.descendants
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real AVD IME + physical screen coordinate tap; never send data to a device. */
@RunWith(AndroidJUnit4::class)
class Stage5MappingImeAndroidTest {
    private val ins get() = InstrumentationRegistry.getInstrumentation()
    private fun waitForUi(s: ActivityScenario<MainActivity>, label: String, ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        do {
            var ok = false
            s.onActivity { ok = ready() }
            if (ok) return
            SystemClock.sleep(40)
        } while (SystemClock.uptimeMillis() < deadline)
        fail("Did not observe $label")
    }
    /** Android 8 dialog decor has no reliable AndroidX IME inset visibility.
     * The platform InputMethodManagerService must independently confirm that the
     * IME window is actually shown. Run dumpsys off the activity/main thread. */
    private fun platformImeShown(): Boolean {
        val pfd = ins.uiAutomation.executeShellCommand("dumpsys input_method")
        // API 26 UiAutomationConnection treats EPIPE in its shell-output
        // copier as fatal. Drain the complete finite dumpsys response before
        // closing the descriptor, even when the matching line appears early.
        val dump = android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd)
            .bufferedReader().use { it.readText() }
        return dump.lineSequence().any { it.contains("mInputShown=true") }
    }

    private fun visibleScreenRect(editor: EditText, out: Rect): Boolean {
        if (!editor.getLocalVisibleRect(out)) return false
        val pos = IntArray(2)
        editor.getLocationOnScreen(pos)
        out.offset(pos[0], pos[1])
        // The app-visible frame excludes the IME and system bars; local view
        // clipping alone can still report an editor below a moving IME.
        val frame = Rect()
        editor.getWindowVisibleDisplayFrame(frame)
        return out.intersect(frame)
    }

    private fun tap(x: Float, y: Float) {
        val t = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(t, SystemClock.uptimeMillis(), action, x, y, 0)
            try { ins.sendPointerSync(event) } finally { event.recycle() }
        }
        ins.waitForIdleSync()
    }

    @Test fun delayedMappingEditorsAcceptARealTapAndScrollWithKeyboardOpen() {
        ins.runOnMainSync { OnboardingGate.complete() }
        ActivityScenario.launch(MainActivity::class.java).use { s ->
            val count = 10
            lateinit var dialog: MassFlashImageMappingDialog
            fun root() = dialog.requireDialog().window!!.decorView as ViewGroup
            fun fields() = root().descendants.filterIsInstance<EditText>().toList()
            s.onActivity { a ->
                dialog = MassFlashImageMappingDialog.create((1..count).map { Uri.parse("file:///unknown-$it.img") },
                    listOf("boot", "recovery"))
                dialog.showNow(a.supportFragmentManager, "stage5-ime")
            }
            try {
                waitForUi(s, "mapping editors ready") {
                    fields().let { it.size == count && it.all { e -> e.isEnabled } } && root().hasWindowFocus()
                }
                val rect = Rect()
                s.onActivity {
                    val flags = dialog.requireDialog().window!!.attributes.flags
                    assertEquals("mapping window must allow an IME", 0,
                        flags and WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
                    assertTrue(visibleScreenRect(fields().first(), rect))
                }
                tap(rect.exactCenterX(), rect.exactCenterY())
                val imeDeadline = SystemClock.uptimeMillis() + 15_000
                var keyboardVisible = false
                do {
                    var focused = false
                    var insetVisible = false
                    s.onActivity {
                        focused = fields().first().hasFocus() && fields().first().hasWindowFocus()
                        insetVisible = ViewCompat.getRootWindowInsets(root())
                            ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                    }
                    keyboardVisible = focused && (insetVisible || platformImeShown())
                    if (!keyboardVisible) SystemClock.sleep(40)
                } while (!keyboardVisible && SystemClock.uptimeMillis() < imeDeadline)
                assertTrue("Real keyboard not shown for the focused mapping editor after tap", keyboardVisible)
                ins.sendStringSync("boot")
                // IME visibility becomes true before Android finishes animating
                // the dialog's resized window. A tap at a stale screen position
                // can hit outside the dialog (API 34 logcat: HIDE_UNSPECIFIED_WINDOW).
                // Require a stable, actually visible target across layout frames,
                // rather than using a fixed sleep or injecting focus.
                var previous = Rect()
                var stableSince = 0L
                waitForUi(s, "last editor scrolls above visible keyboard and settles") {
                    assertEquals("boot", fields().first().text.toString())
                    val last = fields().last()
                    last.requestRectangleOnScreen(Rect(0, 0, last.width, last.height), true)
                    val visible = root().hasWindowFocus() &&
                        root().descendants.filterIsInstance<ScrollView>().any { it.scrollY > 0 } &&
                        visibleScreenRect(last, rect) &&
                        rect.height() >= last.height - 1 && rect.width() >= last.width - 1
                    val now = SystemClock.uptimeMillis()
                    if (!visible || previous != rect) {
                        previous = Rect(rect)
                        stableSince = now
                    }
                    visible && now - stableSince >= 400L
                }
                tap(rect.exactCenterX(), rect.exactCenterY())
                waitForUi(s, "last editor focused and served after physical tap") {
                    val last = fields().last()
                    val ime = last.context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                        as android.view.inputmethod.InputMethodManager
                    last.hasFocus() && last.hasWindowFocus() && ime.isActive(last)
                }
                ins.sendStringSync("vendor")
                s.onActivity {
                    assertEquals("vendor", fields().last().text.toString())
                    assertEquals("boot", fields().first().text.toString())
                }
                var insetsVisible = false
                s.onActivity {
                    insetsVisible = ViewCompat.getRootWindowInsets(root())
                        ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                }
                assertTrue("IME must remain visible after scrolling and typing",
                    insetsVisible || platformImeShown())
                AndroidUiCapture.saveDisplay("mass-mapping-ime.png")
            } finally { s.onActivity { dialog.dismissNow() } }
        }
    }
}
