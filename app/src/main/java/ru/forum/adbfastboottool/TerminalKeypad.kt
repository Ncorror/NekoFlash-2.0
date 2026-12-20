package ru.forum.adbfastboottool

import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/** Two fixed groups. Modifiers belong to one keystroke in the same session. */
internal class TerminalKeypad(
    private val screen: AppCompatActivity,
    private val editor: PtyInputEditText,
    private val current: () -> Boolean,
    private val interrupt: () -> Boolean,
    private val keyPress: (Int) -> Unit,
) {
    private val ctrl = key("Ctrl")
    private val alt = key("Alt")
    private val active get() = ctrl.isSelected || alt.isSelected

    init {
        val more = screen.findViewById<LinearLayout>(R.id.terminalMoreKeys)
        val base = screen.findViewById<LinearLayout>(R.id.terminalKeys)
        fun add(row: LinearLayout, view: TextView, action: () -> Unit) {
            view.setOnClickListener {
                if (current()) {
                    editor.requestFocus()
                    action()
                } else reset()
            }
            row.addView(view, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        }
        fun special(row: LinearLayout, name: String, code: Int) = add(row, key(name)) {
            val control = ctrl.isSelected
            val meta = alt.isSelected
            reset()
            if (editor.displayedSession != null && (control || meta)) {
                editor.sendModifiedNavigation(code, control, meta)
            } else if ((control || meta) && code == KeyEvent.KEYCODE_DPAD_LEFT) {
                moveWord(false)
            } else if ((control || meta) && code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                moveWord(true)
            } else keyPress(code)
        }
        special(more, "Esc", KeyEvent.KEYCODE_ESCAPE)
        for (symbol in listOf("/", "-")) add(more, key(symbol)) {
            if (!modified(symbol, false, false)) editor.typeSymbol(symbol)
        }
        special(more, "Home", KeyEvent.KEYCODE_MOVE_HOME)
        special(more, "↑", KeyEvent.KEYCODE_DPAD_UP)
        special(more, "End", KeyEvent.KEYCODE_MOVE_END)
        special(more, "PgUp", KeyEvent.KEYCODE_PAGE_UP)

        special(base, "Tab", KeyEvent.KEYCODE_TAB)
        add(base, ctrl) { select(ctrl, !ctrl.isSelected) }
        add(base, alt) { select(alt, !alt.isSelected) }
        special(base, "←", KeyEvent.KEYCODE_DPAD_LEFT)
        special(base, "↑", KeyEvent.KEYCODE_DPAD_UP)
        base.getChildAt(4).visibility = android.view.View.GONE
        special(base, "↓", KeyEvent.KEYCODE_DPAD_DOWN)
        special(base, "→", KeyEvent.KEYCODE_DPAD_RIGHT)
        special(base, "PgDn", KeyEvent.KEYCODE_PAGE_DOWN)
        editor.modified = ::modified
        editor.resetModifiers = ::reset
    }

    private fun key(label: String) = TextView(screen).apply {
        text = label
        when (label) {
            "↑" -> contentDescription = screen.getString(R.string.rev18_history_previous)
            "↓" -> contentDescription = screen.getString(R.string.rev18_history_next)
        }
        gravity = Gravity.CENTER
        setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        setSingleLine()
        setHorizontallyScrolling(false)
        includeFontPadding = false
        setAutoSizeTextTypeUniformWithConfiguration(8, 13, 1, TypedValue.COMPLEX_UNIT_SP)
        setTextColor(screen.getColor(R.color.accent))
        setBackgroundResource(R.drawable.bg_connection_icon)
        setPadding(0, 0, 0, 0)
        isFocusable = true
    }

    private fun select(button: TextView, enabled: Boolean) {
        if (button.isSelected == enabled) return
        button.isSelected = enabled
        button.setTextColor(screen.getColor(if (enabled) R.color.bg_console else R.color.accent))
        if (enabled) button.setBackgroundColor(screen.getColor(R.color.accent))
        else button.setBackgroundResource(R.drawable.bg_connection_icon)
    }

    fun reset() {
        select(ctrl, false)
        select(alt, false)
    }

    private fun moveWord(forward: Boolean) {
        val text = editor.text ?: return
        var position = editor.selectionEnd.coerceIn(0, text.length)
        if (forward) {
            while (position < text.length && text[position].isWhitespace()) position++
            while (position < text.length && !text[position].isWhitespace()) position++
        } else {
            while (position > 0 && text[position - 1].isWhitespace()) position--
            while (position > 0 && !text[position - 1].isWhitespace()) position--
        }
        editor.setSelection(position)
    }

    private fun modified(value: String, hardwareCtrl: Boolean, hardwareAlt: Boolean): Boolean {
        if (!active && !hardwareCtrl && !hardwareAlt) return false
        val control = ctrl.isSelected || hardwareCtrl
        val meta = alt.isSelected || hardwareAlt
        reset()
        if (!current()) return true
        // Never reinterpret a paste as a sequence of shortcuts.
        val letter = value.singleOrNull()?.lowercaseChar() ?: return false
        val key = if (control && letter == 'с') 'c' else letter // Cyrillic keyboard
        if (editor.displayedSession != null) {
            val bytes = TerminalInput.modifiedBytes(key, value, control, meta) ?: return false
            editor.sendShortcut(bytes)
            return true
        }
        if (control && key == 'c' && interrupt()) return true
        val text = editor.text ?: return false
        val pos = editor.selectionEnd.coerceIn(0, text.length)
        when {
            control && key == 'a' -> editor.setSelection(0)
            control && key == 'e' -> editor.setSelection(text.length)
            control && key == 'u' -> text.delete(0, pos)
            control && key == 'k' -> text.delete(pos, text.length)
            control && key == 'c' && editor.hasSelection() -> editor.onTextContextMenuItem(android.R.id.copy)
            control && key == 'c' -> text.clear()
            meta && key == 'b' -> moveWord(false)
            meta && key == 'f' -> moveWord(true)
            else -> return false
        }
        return true
    }
}
