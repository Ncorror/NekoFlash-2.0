package ru.forum.adbfastboottool

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.text.StaticLayout
import android.view.inputmethod.InputMethodManager
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.TextAttribute
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.appcompat.widget.AppCompatEditText
import androidx.core.graphics.withTranslation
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
    var modified: ((String, Boolean, Boolean) -> Boolean)? = null
    var resetModifiers: (() -> Unit)? = null

    fun typeSymbol(symbol: String) {
        if (!current()) return
        composing = ""
        if (raw()) emitText(symbol) else {
            val value = text ?: return
            val start = selectionStart.coerceIn(0, value.length)
            val end = selectionEnd.coerceIn(0, value.length)
            value.replace(minOf(start, end), maxOf(start, end), symbol)
        }
    }

    fun sendShortcut(bytes: ByteArray) {
        if (!current() || !raw()) return
        composing = ""
        emit(bytes)
    }

    fun sendModifiedNavigation(code: Int, control: Boolean, alt: Boolean) {
        val suffix = when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> "A"
            KeyEvent.KEYCODE_DPAD_DOWN -> "B"
            KeyEvent.KEYCODE_DPAD_RIGHT -> "C"
            KeyEvent.KEYCODE_DPAD_LEFT -> "D"
            KeyEvent.KEYCODE_MOVE_HOME -> "H"
            KeyEvent.KEYCODE_MOVE_END -> "F"
            KeyEvent.KEYCODE_PAGE_UP -> "5~"
            KeyEvent.KEYCODE_PAGE_DOWN -> "6~"
            else -> {
                if (alt) sendShortcut(byteArrayOf(27))
                onKeyDown(code, KeyEvent(KeyEvent.ACTION_DOWN, code))
                return
            }
        }
        val mod = if (control && alt) 7 else if (control) 5 else 3
        val sequence = if (suffix.endsWith('~')) suffix.take(1) + ";" + mod + "~" else "1;" + mod + suffix
        sendShortcut(("\u001b[" + sequence).toByteArray())
    }

    private fun handleModifier(event: KeyEvent): Boolean {
        if (event.keyCode !in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) return false
        val key = event.getUnicodeChar(event.metaState and KeyEvent.META_SHIFT_ON)
        if (key == 0) return false
        return modified?.invoke(String(Character.toChars(key)), event.isCtrlPressed, event.isAltPressed) == true
    }
    var waiting = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }
    private var live: Any? = null
    private var generation = 0L

    // Two command editors both have null PTY identity. Retire the old IME anyway.
    fun switchEditor() {
        generation++
        discardPaste()
        composing = ""
        previousRawMode = null
        resetModifiers?.invoke()
        if (isFocused) context.getSystemService(InputMethodManager::class.java)?.restartInput(this)
    }
    val displayedSession: Any? get() = live
    private var echo: CharSequence = ""
    private var echoCaret = 0
    private var echoLayout: StaticLayout? = null
    private val cursorPaint = Paint().apply { color = context.getColor(R.color.accent) }

    /** Only the shell's returned preview is painted. It never becomes an Editable,
     * a saved draft, an accessibility edit event, or input for the next command. */
    fun display(session: Any?, preview: CharSequence, tail: Int = 0) {
        if (live !== session) {
            discardPaste()
            live = session
            composing = ""
            previousRawMode = null
            if (isFocused) context.getSystemService(InputMethodManager::class.java)?.restartInput(this)
        }
        val value = if (session == null) "" else preview
        val position = (value.length - tail).coerceIn(0, value.length)
        if (position != echoCaret) {
            echoCaret = position
            invalidate()
        }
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
            .setIncludePad(false).build()
        echoLayout = block
        val needed = maxOf(lineHeight, block.height).coerceAtMost(lineHeight * maxLines.coerceIn(1, 6))
        setMeasuredDimension(w, resolveSize(needed, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val raw = live != null
        if (!raw) super.onDraw(canvas)
        val rows = (if (raw) echoLayout else layout) ?: return
        val y = if (raw) {
            val cursorLine = rows.getLineForOffset(echoCaret.coerceAtMost(rows.text.length))
            minOf(0, maxOf(height - rows.height, -rows.getLineTop(cursorLine)))
        } else extendedPaddingTop
        if (raw) {
            canvas.withTranslation(y = y.toFloat()) {
                paint.color = currentTextColor
                rows.draw(this)
            }
        }
        if (!isFocused || !isEnabled || (!raw && (hasSelection() || (waiting && text.isNullOrEmpty())))) return
        val caret = (if (raw) echoCaret else selectionStart).coerceIn(0, rows.text.length)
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
        resetModifiers?.invoke()
        if (!current()) return true
        if (raw()) {
            composing = ""
            return emit(byteArrayOf('\n'.code.toByte()))
        }
        submitLine?.invoke()
        return true
    }

    override fun onKeyShortcut(keyCode: Int, event: KeyEvent): Boolean {
        if (!current() || handleModifier(event)) return true
        return super.onKeyShortcut(keyCode, event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            return event.repeatCount != 0 || enter()
        }
        if (!current()) return true
        if (handleModifier(event)) return true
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
    // A PTY accepts bytes immediately. Never send line separators or terminal controls
    // from a paste, or silently join two unrelated shell commands with a space.
    // Keep multiline clipboard text out of the host draft, logs and Android saved state.
    private val pending = java.util.ArrayDeque<String>()
    var pasteCountChanged: ((Int) -> Unit)? = null

    fun discardPaste() {
        if (pending.isEmpty()) return
        pending.clear()
        pasteCountChanged?.invoke(0)
    }

    fun pasteNext() {
        if (!current() || !raw()) return
        val line = pending.peekFirst() ?: return
        if (!emitText(line)) return
        composing = ""
        pending.removeFirst()
        pasteCountChanged?.invoke(pending.size)
    }

    private fun inputText(value: CharSequence?): String? {
        val original = value?.toString().orEmpty()
        val clean = TerminalInput.pastedText(original)
        if (original.isNotEmpty() && clean.isEmpty()) return null
        if (raw() && clean.any { it != '\n' && it.isISOControl() }) {
            Toast.makeText(context, R.string.terminal_paste_single, Toast.LENGTH_SHORT).show()
            return null
        }
        if (raw() && '\n' in clean) {
            pending.clear()
            clean.lineSequence().filterNot { it.isBlank() }.forEach { pending.addLast(it) }
            pasteCountChanged?.invoke(pending.size)
            return null
        }
        return clean
    }

    private var composing: String = ""
    private var previousRawMode: Boolean? = null

    fun configurePty(rawMode: () -> Boolean, sink: (ByteArray) -> Boolean) {
        discardPaste()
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
        val opened = generation
        return object : InputConnectionWrapper(base, true) {
            // Some keyboards compose the shortcut letter and then commit it again.
            private var swallowed: String? = null
            private fun shortcutText(text: CharSequence?, composingNow: Boolean): Boolean {
                val value = text?.toString().orEmpty()
                if (value.isEmpty()) return false
                val repeat = swallowed == value
                swallowed = null
                if (!repeat && modified?.invoke(value, false, false) != true) return false
                if (composingNow) swallowed = value
                return true
            }

            // Some IMEs split a clipboard entry into text and a synthetic Enter.
            // Limit suppression to the edit transaction, never to a timer after it.
            private var batchDepth = 0
            private var bulkEdit = false

            override fun beginBatchEdit(): Boolean {
                batchDepth++
                return super.beginBatchEdit()
            }

            override fun endBatchEdit(): Boolean {
                if (batchDepth > 0) batchDepth--
                if (batchDepth == 0) bulkEdit = false
                return super.endBatchEdit()
            }

            private fun editedText(text: CharSequence?): String? {
                if (batchDepth > 0 && text != null &&
                    (text.length > 1 || text.contains('\n') || text.contains('\r'))) bulkEdit = true
                return inputText(text)
            }

            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (opened != generation || owner !== live || !current()) return false
                val next = editedText(text) ?: return true
                if (shortcutText(text, true)) return true
                if (!raw()) {
                    composing = ""
                    return super.setComposingText(next, newCursorPosition)
                }
                val ok = emit(PtyInputDelta.rewrite(composing, next))
                if (ok) composing = next
                return ok
            }

            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (opened != generation || owner !== live || !current()) return false
                val next = editedText(text) ?: return true
                if (shortcutText(text, false)) return true
                if (!raw()) {
                    composing = ""
                    return super.commitText(next, newCursorPosition)
                }
                val ok = emit(PtyInputDelta.rewrite(composing, next))
                if (ok) composing = ""
                return ok
            }

            // InputConnectionWrapper otherwise delegates the newer overloads straight to base.
            @RequiresApi(33)
            override fun commitText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?) =
                commitText(text, newCursorPosition)

            @RequiresApi(33)
            override fun setComposingText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?) =
                setComposingText(text, newCursorPosition)

            @RequiresApi(34)
            override fun replaceText(
                start: Int, end: Int, text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?
            ): Boolean {
                if (opened != generation || owner !== live || !current()) return false
                if (raw()) return commitText(text, newCursorPosition)
                val clean = editedText(text) ?: return true
                return super.replaceText(start, end, clean, newCursorPosition, textAttribute)
            }

            override fun performContextMenuAction(id: Int): Boolean {
                if (opened != generation || owner !== live || !current()) return false
                if (id == android.R.id.paste || id == android.R.id.pasteAsPlainText) {
                    if (batchDepth > 0) bulkEdit = true
                    return onTextContextMenuItem(id)
                }
                return super.performContextMenuAction(id)
            }

            override fun finishComposingText(): Boolean {
                swallowed = null
                if (opened != generation || owner !== live || !current()) return false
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
                if (opened != generation || owner !== live || !current() || beforeLength < 0 || afterLength < 0) return false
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
                if (opened != generation || owner !== live || !current()) return false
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
                if (opened != generation || owner !== live || !current()) return false
                if (!raw()) {
                    composing = ""
                    return super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
                }
                return deletePtyText(beforeLength, afterLength, inCodePoints = true)
            }

            override fun performEditorAction(actionCode: Int): Boolean {
                if (opened != generation || owner !== live || !current()) return false
                if (bulkEdit) return true
                if (actionCode == EditorInfo.IME_ACTION_SEND || actionCode == EditorInfo.IME_ACTION_DONE) {
                    return enter()
                }
                return false
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (opened != generation || owner !== live || !current()) return false
                if (event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                    return bulkEdit || event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0 || enter()
                }
                if (!raw()) {
                    composing = ""
                    return super.sendKeyEvent(event)
                }
                if (event.action != KeyEvent.ACTION_DOWN) return true
                if (handleModifier(event)) return true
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
            val clip = clipboard?.primaryClip ?: return false
            val joined = (0 until clip.itemCount).joinToString("\n") { clip.getItemAt(it).coerceToText(context) }
            val value = inputText(joined) ?: return true
            if (value.isEmpty()) return true
            resetModifiers?.invoke()
            if (raw()) {
                if (!emitText(value)) return false
                composing = ""
            } else {
                val draft = text ?: return false
                android.view.inputmethod.BaseInputConnection.removeComposingSpans(draft)
                val start = minOf(selectionStart, selectionEnd).coerceIn(0, draft.length)
                val end = maxOf(selectionStart, selectionEnd).coerceIn(start, draft.length)
                draft.replace(start, end, value)
                setSelection((start + value.length).coerceAtMost(draft.length))
            }
            return true
        }
        return super.onTextContextMenuItem(id)
    }
}
