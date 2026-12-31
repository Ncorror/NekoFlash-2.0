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
    private fun visibleScreenRect(editor: EditText, out: Rect): Boolean {
        if (!editor.getLocalVisibleRect(out)) return false
        val pos = IntArray(2)
        editor.getLocationOnScreen(pos)
        out.offset(pos[0], pos[1])
        return true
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
                waitForUi(s, "real keyboard after tapping first editor") {
                    fields().first().hasFocus() &&
                        ViewCompat.getRootWindowInsets(root())?.isVisible(WindowInsetsCompat.Type.ime()) == true
                }
                ins.sendStringSync("boot")
                s.onActivity {
                    assertEquals("boot", fields().first().text.toString())
                    val last = fields().last()
                    last.requestRectangleOnScreen(Rect(0, 0, last.width, last.height), true)
                }
                waitForUi(s, "last editor scrolls above visible keyboard") {
                    root().descendants.filterIsInstance<ScrollView>().any { it.scrollY > 0 } &&
                        visibleScreenRect(fields().last(), rect) && rect.height() >= fields().last().height - 1
                }
                tap(rect.exactCenterX(), rect.exactCenterY())
                ins.sendStringSync("vendor")
                s.onActivity {
                    assertEquals("vendor", fields().last().text.toString())
                    assertEquals("boot", fields().first().text.toString())
                }
                AndroidUiCapture.saveDisplay("mass-mapping-ime.png")
            } finally { s.onActivity { dialog.dismissNow() } }
        }
    }
}
