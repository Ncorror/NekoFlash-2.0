package ru.forum.adbfastboottool

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.view.inputmethod.InputMethodManager
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import androidx.appcompat.widget.AppCompatEditText
import java.nio.charset.StandardCharsets

/**
 * One input field, two contracts:
 * - HOST CLI: ordinary editable line with an IME action.
 * - explicit adb shell PTY: committed IME bytes are forwarded immediately.
 *
 * Raw PTY input is never echoed into diagnostic logs by this widget, so typing
 * a password in a remote shell does not create a host-side plaintext log entry.
 */
internal class PtyInputEditText @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.editTextStyle
) : AppCompatEditText(context, attrs, defStyleAttr) {

    var submitLine: (() -> Unit)? = null
    var shortcut: ((Int) -> Boolean)? = null
    private var live: Any? = null
    val displayedSession: Any? get() = live
    private var echo = ""
    private var echoLayout: StaticLayout? = null
    private val cursorPaint = Paint().apply { color = context.getColor(R.color.accent) }

    /** Only the shell's returned preview is painted. It never becomes an Editable,
     * a saved draft, an accessibility edit event, or input for the next command. */
    fun display(session: Any?, preview: String) {
        if (live !== session) {
            live = session
            composing = ""
            previousRawMode = null
            if (isFocused) context.getSystemService(InputMethodManager::class.java)?.restartInput(this)
        }
        val value = if (session == null) "" else preview
        if (value != echo || (session != null) != (echoLayout != null)) {
            echo = value
            echoLayout = null
            requestLayout()
            invalidate()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (live == null || measuredWidth <= 0) return
        val w = measuredWidth.coerceAtLeast(1)
        val block = StaticLayout.Builder.obtain(echo, 0, echo.length, paint, w)
            .setIncludePad(false).setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE).build()
        echoLayout = block
        val needed = maxOf(lineHeight, block.height).coerceAtMost(lineHeight * maxLines.coerceIn(1, 6))
        setMeasuredDimension(w, resolveSize(needed, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val raw = live != null
        if (!raw) super.onDraw(canvas)
        val rows = (if (raw) echoLayout else layout) ?: return
        val y = if (raw) minOf(0, height - rows.height) else extendedPaddingTop
        if (raw) {
            val checkpoint = canvas.save()
            canvas.translate(0f, y.toFloat())
            paint.color = currentTextColor
            rows.draw(canvas)
            canvas.restoreToCount(checkpoint)
        }
        if (!isFocused || !isEnabled || (!raw && hasSelection())) return
        val caret = (if (raw) echo.length else selectionStart).coerceIn(0, rows.text.length)
        val line = rows.getLineForOffset(caret)
        val widthPx = paint.measureText("0")
        val x = rows.getPrimaryHorizontal(caret).coerceIn(0f, (width - widthPx).coerceAtLeast(0f))
        val phase = SystemClock.uptimeMillis() % 1000L
        if (phase < 550) {
            cursorPaint.alpha = if (caret < rows.text.length) 120 else 230
            canvas.drawRect(x, (y + rows.getLineTop(line)).toFloat(), x + widthPx,
                (y + rows.getLineBottom(line)).toFloat(), cursorPaint)
        }
        postInvalidateDelayed(if (phase < 550) 550 - phase else 1000 - phase)
    }

    var sessionIdentity: (() -> Any?)? = null
    private fun current() = sessionIdentity?.let { it() === live } ?: true

    fun sendControl(code: Int): Boolean {
        if (!current() || !raw()) return false
        composing = ""
        return emit(byteArrayOf(code.toByte()))
    }

    fun enter(): Boolean {
        if (!current()) return true
        if (raw()) {
            composing = ""
            return emit(byteArrayOf('\n'.code.toByte()))
        }
        submitLine?.invoke()
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            return event.repeatCount != 0 || enter()
        }
        if (!current()) return true
        if (raw()) {
            if (event.isCtrlPressed && keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) {
                composing = ""
                return emit(byteArrayOf((keyCode - KeyEvent.KEYCODE_A + 1).toByte()))
            }
            val payload = when (keyCode) {
                KeyEvent.KEYCODE_DEL -> "\u007f"
                KeyEvent.KEYCODE_FORWARD_DEL -> "\u001B[3~"
                KeyEvent.KEYCODE_TAB -> "\t"
                KeyEvent.KEYCODE_ESCAPE -> "\u001B"
                KeyEvent.KEYCODE_DPAD_UP -> "\u001B[A"
                KeyEvent.KEYCODE_DPAD_DOWN -> "\u001B[B"
                KeyEvent.KEYCODE_DPAD_LEFT -> "\u001B[D"
                KeyEvent.KEYCODE_DPAD_RIGHT -> "\u001B[C"
                KeyEvent.KEYCODE_MOVE_HOME -> "\u001B[H"
                KeyEvent.KEYCODE_MOVE_END -> "\u001B[F"
                KeyEvent.KEYCODE_PAGE_UP -> "\u001B[5~"
                KeyEvent.KEYCODE_PAGE_DOWN -> "\u001B[6~"
                else -> event.unicodeChar.takeIf { it > 0 && Character.isValidCodePoint(it) }
                    ?.let { String(Character.toChars(it)) } ?: return super.onKeyDown(keyCode, event)
            }
            composing = ""
            emitText(payload)
            return true
        }
        if (event.hasNoModifiers() && shortcut?.invoke(keyCode) == true) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) return true
        return super.onKeyUp(keyCode, event)
    }

    private var rawMode: () -> Boolean = { false }
    private var sink: (ByteArray) -> Boolean = { false }
    // Shared by the view's InputConnection wrappers and the paste menu.
    var reviewPaste: ((String) -> Unit)? = null
    private fun needsReview(text: CharSequence?): Boolean {
        val content = text?.toString() ?: return false
        if ('\n' !in content && '\r' !in content) return false
        val review = reviewPaste ?: return false
        review(content)
        return true
    }
    private var composing: String = ""
    private var previousRawMode: Boolean? = null

    fun configurePty(rawMode: () -> Boolean, sink: (ByteArray) -> Boolean) {
        this.rawMode = rawMode
        this.sink = sink
        composing = ""
        previousRawMode = null
    }

    private fun raw(): Boolean {
        val current = runCatching(rawMode).getOrDefault(false)
        if (previousRawMode != current) {
            composing = ""
            previousRawMode = current
        }
        return current
    }

    private fun emit(bytes: ByteArray): Boolean {
        if (!current()) return false
        if (bytes.isEmpty()) return true
        return runCatching { sink(bytes) }.getOrDefault(false)
    }

    private fun emitText(text: CharSequence?): Boolean =
        emit(text?.toString().orEmpty().toByteArray(StandardCharsets.UTF_8))

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val base = super.onCreateInputConnection(outAttrs) ?: return null
        // A wrapping Android editor must still offer one Send action in both orientations.
        outAttrs.imeOptions = (outAttrs.imeOptions and
            (EditorInfo.IME_MASK_ACTION or EditorInfo.IME_FLAG_NO_ENTER_ACTION).inv()) or
            EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        val owner = live
        return object : InputConnectionWrapper(base, true) {

            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (owner !== live || !current()) return false
                if (needsReview(text)) return true
                if (!raw()) {
                    composing = ""
                    return super.setComposingText(text, newCursorPosition)
                }
                val next = text?.toString().orEmpty()
                val ok = emit(PtyInputDelta.rewrite(composing, next))
                if (ok) composing = next
                return ok
            }

            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (owner !== live || !current()) return false
                if (text?.toString() == "\n" || text?.toString() == "\r") return enter()
                if (needsReview(text)) return true
                if (!raw()) {
                    composing = ""
                    return super.commitText(text, newCursorPosition)
                }
                val next = text?.toString().orEmpty()
                val bytes = if (composing.isEmpty()) {
                    next.toByteArray(StandardCharsets.UTF_8)
                } else {
                    PtyInputDelta.rewrite(composing, next)
                }
                val ok = emit(bytes)
                if (ok) composing = ""
                return ok
            }

            override fun finishComposingText(): Boolean {
                if (owner !== live || !current()) return false
                if (!raw()) {
                    composing = ""
                    return super.finishComposingText()
                }
                composing = ""
                return true
            }

            private fun deletePtyText(
                beforeLength: Int, afterLength: Int, inCodePoints: Boolean
            ): Boolean {
                if (owner !== live || !current() || beforeLength < 0 || afterLength < 0) return false
                val planned = PtyInputDelta.deletion(
                    composing, beforeLength, afterLength, inCodePoints
                )
                val ok = emit(planned.bytes)
                // Do not advance composition when the PTY session rejected
                // this write: the next IME update must not lose input.
                if (ok) composing = planned.remainingComposition
                return ok
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (owner !== live || !current()) return false
                if (!raw()) {
                    composing = ""
                    return super.deleteSurroundingText(beforeLength, afterLength)
                }
                return deletePtyText(beforeLength, afterLength, inCodePoints = false)
            }

            override fun deleteSurroundingTextInCodePoints(
                beforeLength: Int,
                afterLength: Int
            ): Boolean {
                if (owner !== live || !current()) return false
                if (!raw()) {
                    composing = ""
                    return super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
                }
                return deletePtyText(beforeLength, afterLength, inCodePoints = true)
            }

            override fun performEditorAction(actionCode: Int): Boolean {
                if (owner !== live || !current()) return false
                if (!raw()) {
                    composing = ""
                    return if (actionCode == EditorInfo.IME_ACTION_SEND ||
                        actionCode == EditorInfo.IME_ACTION_DONE) enter()
                    else super.performEditorAction(actionCode)
                }
                val ok = emit(byteArrayOf('\n'.code.toByte()))
                if (ok) composing = ""
                return ok
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (owner !== live || !current()) return false
                if (!raw()) {
                    composing = ""
                    return super.sendKeyEvent(event)
                }
                if (event.action != KeyEvent.ACTION_DOWN) return true
                if (event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                    return event.repeatCount != 0 || enter()
                }
                val accepted = when (event.keyCode) {
                    KeyEvent.KEYCODE_DEL -> deletePtyText(1, 0, inCodePoints = true)
                    KeyEvent.KEYCODE_TAB -> emit(byteArrayOf('\t'.code.toByte()))
                    KeyEvent.KEYCODE_DPAD_UP -> emit("\u001B[A".toByteArray())
                    KeyEvent.KEYCODE_DPAD_DOWN -> emit("\u001B[B".toByteArray())
                    KeyEvent.KEYCODE_DPAD_RIGHT -> emit("\u001B[C".toByteArray())
                    KeyEvent.KEYCODE_DPAD_LEFT -> emit("\u001B[D".toByteArray())
                    else -> {
                        val unicode = event.unicodeChar
                        if (unicode == 0) super.sendKeyEvent(event)
                        else emit(String(Character.toChars(unicode)).toByteArray(StandardCharsets.UTF_8))
                    }
                }
                // Enter, navigation and hardware text terminate composing
                // input. Backspace is the exception: its prefix survives.
                if (accepted && event.keyCode != KeyEvent.KEYCODE_DEL) composing = ""
                return accepted
            }
        }
    }

    override fun onTextContextMenuItem(id: Int): Boolean {
        if (!current()) return false
        if (id == android.R.id.paste || id == android.R.id.pasteAsPlainText) {
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            val clip = clipboard?.primaryClip
            val text = clip?.getItemAt(0)?.coerceToText(context)
            if (needsReview(text)) return true
            if (!raw()) return super.onTextContextMenuItem(id)
            if (text == null || !emitText(text)) return false
            composing = ""
            return true
        }
        return super.onTextContextMenuItem(id)
    }
}
