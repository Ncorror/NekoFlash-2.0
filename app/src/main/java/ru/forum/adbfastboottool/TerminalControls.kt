package ru.forum.adbfastboottool

import android.graphics.Typeface
import android.view.KeyEvent
import android.view.inputmethod.InputMethodManager
import androidx.recyclerview.widget.RecyclerView
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** View-only controls. Selecting a suggestion must never dispatch a command. */
internal class TerminalControls(
    private val screen: AppCompatActivity,
    private val vm: DeviceViewModel,
    private val editor: PtyInputEditText,
    private val history: List<String>,
    private val navigate: (Int) -> Unit,
) {
    private val ui = ConnectionUi(screen)
    private val target = screen.findViewById<TextView>(R.id.terminalTarget)
    private val palette = screen.findViewById<View>(R.id.btnTerminalPalette)
    private val tools = screen.findViewById<HorizontalScrollView>(R.id.terminalTools)
    private val prompt = screen.findViewById<TextView>(R.id.terminalPrompt)
    private val stop = screen.findViewById<TextView>(R.id.btnTerminalStop)
    private val keys = screen.findViewById<LinearLayout>(R.id.terminalKeys)
    private val output = screen.findViewById<RecyclerView>(R.id.rvConsoleOutput)
    private var lastSession: Any? = null
    private val keysForShell = mutableListOf<View>()

    init {
        target.setOnClickListener {
            val session = vm.interactiveIdentity()
            AppPanel(screen, R.string.terminal_mode, R.drawable.ic_panel_terminal).apply {
                info(target.text, vm.connectionInfo.value ?: vm.connectionState.value.toString())
                if (session == null) info(screen.getText(R.string.terminal_local_path), vm.localShell.prompt())
                if (session != null) {
                    row("Ctrl+C", R.drawable.ic_terminal_keys) { sendControl(session, 3) }
                    row("Ctrl+D", R.drawable.ic_terminal_keys) { sendControl(session, 4) }
                }
            }.show()
        }
        palette.setOnClickListener { if (vm.interactiveTarget() == null) search() }
        editor.doAfterTextChanged { render() }
        editor.reviewPaste = { review(it) }
        editor.shortcut = shortcutHandler@ { code ->
            when (code) {
                KeyEvent.KEYCODE_DPAD_UP -> navigate(-1)
                KeyEvent.KEYCODE_DPAD_DOWN -> navigate(1)
                KeyEvent.KEYCODE_TAB -> complete()
                else -> return@shortcutHandler false
            }
            true
        }
        for ((key, code) in listOf(
            "Esc" to KeyEvent.KEYCODE_ESCAPE, "Tab" to KeyEvent.KEYCODE_TAB,
            "Ctrl+C" to KeyEvent.KEYCODE_C, "Ctrl+D" to KeyEvent.KEYCODE_D,
            "←" to KeyEvent.KEYCODE_DPAD_LEFT, "↑" to KeyEvent.KEYCODE_DPAD_UP,
            "↓" to KeyEvent.KEYCODE_DPAD_DOWN, "→" to KeyEvent.KEYCODE_DPAD_RIGHT,
            "Home" to KeyEvent.KEYCODE_MOVE_HOME, "End" to KeyEvent.KEYCODE_MOVE_END,
            "PgUp" to KeyEvent.KEYCODE_PAGE_UP, "PgDn" to KeyEvent.KEYCODE_PAGE_DOWN
        )) {
            val control = code == KeyEvent.KEYCODE_C || code == KeyEvent.KEYCODE_D
            val button = TextView(screen).apply {
                text = key
                if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    contentDescription = screen.getString(if (code == KeyEvent.KEYCODE_DPAD_UP)
                        R.string.rev18_history_previous else R.string.rev18_history_next)
                }
                gravity = Gravity.CENTER
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                textSize = 13f
                setTextColor(screen.getColor(R.color.accent))
                setPaddingRelative(ui.dp(10), 0, ui.dp(10), 0)
                minimumWidth = ui.dp(48)
                minimumHeight = ui.dp(48)
                setBackgroundResource(R.drawable.bg_connection_icon)
                isFocusable = true
                setOnClickListener {
                    if (lastSession !== vm.interactiveIdentity()) return@setOnClickListener
                    if (control) sendControl(lastSession, if (code == KeyEvent.KEYCODE_C) 3 else 4)
                    else keyPress(code)
                }
            }
            if (control) keysForShell.add(button)
            keys.addView(button, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = ui.dp(4) })
        }
        render()
    }

    private fun sendControl(owner: Any?, code: Int) {
        if (owner != null && owner === vm.interactiveIdentity()) {
            editor.sendControl(code)
        }
    }

    private fun keyPress(code: Int) {
        editor.requestFocus()
        if (lastSession != null) {
            editor.onKeyDown(code, KeyEvent(KeyEvent.ACTION_DOWN, code))
            return
        }
        val text = editor.text ?: return
        val cursor = editor.selectionEnd.coerceIn(0, text.length)
        when (code) {
            KeyEvent.KEYCODE_ESCAPE -> screen.getSystemService(InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(editor.windowToken, 0)
            KeyEvent.KEYCODE_MOVE_HOME -> editor.setSelection(0)
            KeyEvent.KEYCODE_MOVE_END -> editor.setSelection(text.length)
            KeyEvent.KEYCODE_DPAD_LEFT -> if (cursor > 0) {
                editor.setSelection(Character.offsetByCodePoints(text, cursor, -1))
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (cursor < text.length) {
                editor.setSelection(Character.offsetByCodePoints(text, cursor, 1))
            }
            KeyEvent.KEYCODE_PAGE_UP -> output.scrollBy(0, -output.height)
            KeyEvent.KEYCODE_PAGE_DOWN -> output.scrollBy(0, output.height)
            else -> editor.shortcut?.invoke(code)
        }
    }

    private fun complete() {
        val value = TerminalInput.completion(editor.text.toString(), history)
        if (value == null) search() else insert(value)
    }

    fun render() {
        val session = vm.interactiveIdentity()
        val label = vm.interactiveTarget() ?: TerminalInput.target(editor.text.toString())
        if (target.text.toString() != label) {
            target.text = label
            target.setTextColor(screen.getColor(if (label.contains("SU?")) R.color.log_warning else R.color.accent))
        }
        palette.isVisible = session == null
        prompt.isVisible = session == null
        if (session == null) {
            val value = TerminalInput.prompt(label, vm.localShell.prompt())
            if (prompt.text.toString() != value) prompt.text = value
        }
        keysForShell.forEach { it.isVisible = session != null }
        if (session !== lastSession) {
            lastSession = session
            stop.setText(if (session == null) R.string.terminal_stop_button else R.string.terminal_keys_exit)
            stop.contentDescription = screen.getText(
                if (session == null) R.string.layout_operation_cancel else R.string.terminal_keys_exit
            )
            tools.scrollTo(0, 0)
        }
    }

    private fun insert(line: String) {
        if (vm.interactiveTarget() != null) return
        editor.setText(line)
        editor.setSelection(line.length)
        editor.requestFocus()
    }

    fun review(input: String): AlertDialog? {
        val lines = TerminalInput.lines(input)
        if (lines.isEmpty()) return null
        // Bind a deferred paste to the exact session that received it.
        val session = vm.interactiveIdentity()
        val label = vm.interactiveTarget()
        val title = if (label == null) screen.getString(R.string.terminal_insert)
            else screen.getString(R.string.terminal_paste_raw, label)
        val choices = CommandRows(screen)
        choices.replace(lines.map { line -> (label ?: TerminalInput.target(line)) + "  ·  " + line })
        val list = ListView(screen).apply { adapter = choices }
        val content = column()
        content.addView(ui.label(R.string.terminal_insert).apply { text = title })
        content.addView(list, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1f))
        val dialog = ui.dialog().setView(content)
            .showPanel(screen.getText(R.string.terminal_paste), R.drawable.ic_panel_list)
        list.setOnItemClickListener { _, _, index, _ ->
            dialog.dismiss()
            val line = lines[index]
            if (session !== vm.interactiveIdentity()) return@setOnItemClickListener
            if (session == null) insert(line)
            else if (line.none { it.isISOControl() }) vm.sendTerminalKeys(line.toByteArray())
            else vm.appendLocalTerminalOutput(screen.getString(R.string.terminal_input_rejected))
        }
        return dialog
    }

    private fun column() = LinearLayout(screen).apply {
        orientation = LinearLayout.VERTICAL
        setPaddingRelative(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(12))
    }

    internal fun search(): AlertDialog {
        val field = EditText(screen).apply {
            hint = screen.getText(R.string.terminal_search_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_DONE
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setSingleLine()
            setText(editor.text?.toString())
            setSelection(length())
            setTextColor(screen.getColor(R.color.text_primary))
            setHintTextColor(screen.getColor(R.color.text_muted))
            setBackgroundResource(R.drawable.bg_console_input)
            setPaddingRelative(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8))
            minimumHeight = ui.dp(48)
            textSize = 15f
        }
        val content = column()
        val results = CommandRows(screen)
        val empty = ui.label(R.string.terminal_no_command)
        val list = ListView(screen).apply { adapter = results }
        content.addView(field, MATCH_PARENT, WRAP_CONTENT)
        content.addView(empty)
        content.addView(list, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1f))
        list.emptyView = empty
        val dialog = ui.dialog().setView(content)
            .createPanel(screen.getText(R.string.terminal_palette), R.drawable.ic_terminal_search)
        var lookup: Job? = null
        fun update() {
            lookup?.cancel()
            val query = field.text.toString()
            val matches = TerminalInput.suggestions(query, history)
            results.replace(matches)
            val cwd = vm.localShell.workingDirectory ?: return
            lookup = screen.lifecycleScope.launch {
                delay(120)
                val paths = withContext(Dispatchers.IO) {
                    runCatching { TerminalInput.paths(query, cwd, vm.localTerminalHome) }.getOrDefault(emptyList())
                }
                if (paths.isNotEmpty() && field.text.toString() == query) results.replace((paths + matches).distinct())
            }
        }
        list.setOnItemClickListener { _, _, index, _ ->
            val selected = results.getItem(index)
            dialog.dismiss()
            insert(selected)
        }
        field.doAfterTextChanged { update() }
        dialog.setOnDismissListener { lookup?.cancel() }
        update()
        dialog.show()
        return dialog
    }

    private class CommandRows(private val screen: AppCompatActivity) : BaseAdapter() {
        private var items = listOf<String>()
        fun replace(next: List<String>) {
            items = next
            notifyDataSetChanged()
        }
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView as? TextView ?: TextView(screen).apply {
                val ui = ConnectionUi(screen)
                setTextColor(screen.getColor(R.color.text_primary))
                typeface = Typeface.MONOSPACE
                gravity = Gravity.CENTER_VERTICAL
                textSize = 14f
                minimumHeight = ui.dp(50)
                setPaddingRelative(ui.dp(8), ui.dp(10), ui.dp(8), ui.dp(10))
            }
            row.text = items[position]
            return row
        }
    }
}
