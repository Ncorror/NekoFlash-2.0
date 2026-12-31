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
import android.widget.Toast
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
    private val connection: () -> Unit,
) {
    private val ui = ConnectionUi(screen)
    private val target = screen.findViewById<TextView>(R.id.terminalTarget)
    private val palette = screen.findViewById<View>(R.id.btnTerminalPalette)
    private val activityLine = screen.findViewById<TextView>(R.id.terminalActivityLine)
    private val prompt = screen.findViewById<TextView>(R.id.terminalPrompt)
    private val keypad: TerminalKeypad
    private val output = screen.findViewById<RecyclerView>(R.id.rvConsoleOutput)
    private var lastSession: Any? = null
    private var ticking: DeviceViewModel.TerminalRun? = null
    private var timer: Job? = null
    private var busyNotice: Toast? = null

    init {
        editor.pasteCountChanged = { count ->
            if (count > 0) {
                activityLine.text = screen.getString(R.string.terminal_paste_next, count)
                activityLine.minimumHeight = ui.dp(40)
                activityLine.setOnClickListener { editor.pasteNext() }
                activityLine.setOnLongClickListener { editor.discardPaste(); true }
                activityLine.isVisible = true
            } else {
                activityLine.setOnClickListener(null)
                activityLine.setOnLongClickListener(null)
                activityLine.isClickable = false
                activityLine.isLongClickable = false
                activityLine.minimumHeight = 0
                activityLine.isVisible = false
            }
        }
        target.setOnClickListener {
            val session = vm.interactiveIdentity()
            if (session == null && vm.terminalRun == null) {
                connection()
                return@setOnClickListener
            }
            AppPanel(screen, R.string.terminal_mode, R.drawable.ic_panel_terminal).apply {
                info(target.text, vm.connectionInfo.value ?: vm.connectionState.value.toString())
                row(screen.getString(R.string.shell_usb_details_title), R.drawable.ic_connection_usb) { connection() }
                if (session == null) info(screen.getText(R.string.terminal_local_path), vm.localShell.prompt())
                if (session == null) vm.terminalRun?.let { owner ->
                    row("Ctrl+C", R.drawable.ic_terminal_keys) { vm.interruptTerminal(owner) }
                }
                if (session != null) {
                    row("Ctrl+C", R.drawable.ic_terminal_keys) { sendControl(session, 3) }
                    row("Ctrl+D", R.drawable.ic_terminal_keys) { sendControl(session, 4) }
                }
            }.show()
        }
        palette.setOnClickListener { if (vm.interactiveTarget() == null) search() }
        editor.doAfterTextChanged { render() }
        editor.shortcut = shortcutHandler@ { code ->
            when (code) {
                KeyEvent.KEYCODE_DPAD_UP -> navigate(-1)
                KeyEvent.KEYCODE_DPAD_DOWN -> navigate(1)
                KeyEvent.KEYCODE_TAB -> complete()
                else -> return@shortcutHandler false
            }
            true
        }
        keypad = TerminalKeypad(screen, editor,
            current = { lastSession === vm.interactiveIdentity() && editor.displayedSession === lastSession },
            interrupt = {
                val owner = vm.terminalRun
                if (owner != null) vm.interruptTerminal(owner)
                owner != null
            },
            keyPress = ::keyPress
        )
        render()
    }

    fun switching() {
        completionJob?.cancel()
        busyNotice?.cancel()
        keypad.reset()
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
            KeyEvent.KEYCODE_MOVE_HOME -> editor.setSelection(text.lastIndexOf('\n', cursor - 1) + 1)
            KeyEvent.KEYCODE_MOVE_END -> editor.setSelection(text.indexOf('\n', cursor).let { if (it < 0) text.length else it })
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                val left = code == KeyEvent.KEYCODE_DPAD_LEFT
                val other = editor.selectionStart.coerceIn(0, text.length)
                when {
                    other != cursor -> editor.setSelection(if (left) minOf(cursor, other) else maxOf(cursor, other))
                    left && cursor > 0 -> editor.setSelection(Character.offsetByCodePoints(text, cursor, -1))
                    !left && cursor < text.length -> editor.setSelection(Character.offsetByCodePoints(text, cursor, 1))
                }
            }
            KeyEvent.KEYCODE_PAGE_UP -> output.scrollBy(0, -output.height)
            KeyEvent.KEYCODE_PAGE_DOWN -> output.scrollBy(0, output.height)
            else -> editor.shortcut?.invoke(code)
        }
    }

    private var completionJob: Job? = null
    private fun draft() = TerminalInput.Edit(editor.text.toString(), editor.selectionStart, editor.selectionEnd)

    private fun complete() {
        completionJob?.cancel()
        val tab = vm.terminalId
        val edit = draft()
        val prefix = edit.prefix
        val cwd = vm.localShell.workingDirectory
        val candidate = TerminalInput.completion(prefix, history)
        if (cwd == null || ' ' !in prefix || prefix.startsWith("adb ") && !prefix.startsWith("adb push ") ||
            prefix.startsWith("fastboot ") && !prefix.startsWith("fastboot flash ")) {
            if (candidate == null) search(edit, true) else insert(edit, candidate, true)
            return
        }
        completionJob = screen.lifecycleScope.launch {
            val paths = withContext(Dispatchers.IO) {
                runCatching { TerminalInput.paths(prefix, cwd, vm.localTerminalHome) }.getOrDefault(emptyList())
            }
            if (vm.terminalId != tab || draft() != edit || vm.interactiveIdentity() != null || !editor.isShown ||
                vm.localShell.workingDirectory != cwd || !screen.hasWindowFocus()) return@launch
            val value = if (paths.isEmpty()) candidate else if (paths.size == 1) paths.single()
                else if (paths.size >= 20) null
                else TerminalInput.expand(prefix, paths)
            if (value == null || value == prefix) search(edit, true) else insert(edit, value, true)
        }
    }

    fun busy() {
        busyNotice?.cancel()
        busyNotice = Toast.makeText(screen, R.string.terminal_busy_draft, Toast.LENGTH_SHORT)
        busyNotice?.show()
    }

    // One ephemeral line per command, independent of the transcript and copy buffer.
    private fun track(owner: DeviceViewModel.TerminalRun?) {
        if (owner === ticking) return
        busyNotice?.cancel()
        busyNotice = null
        ticking = owner
        timer?.cancel()
        activityLine.isVisible = false
        if (owner == null) return
        timer = screen.lifecycleScope.launch {
            delay((400L - owner.elapsedMs()).coerceAtLeast(0L))
            val frames = "⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏"
            while (vm.terminalRun === owner && vm.interactiveIdentity() == null) {
                val ms = owner.elapsedMs()
                val copy = vm.localTerminalCopyProgress.value.takeIf { owner.local }
                val transfer = owner.transfer.sample(ms)
                // Narrow phones may wrap the single live status. No transcript or copy-buffer rows.
                val max = if (transfer == null) 1 else 2
                if (activityLine.maxLines != max) activityLine.maxLines = max
                val state = when {
                    owner.stopping -> screen.getString(R.string.terminal_stopping)
                    transfer != null -> transferStatus(transfer)
                    copy != null -> screen.getString(R.string.local_terminal_copy_progress,
                        HumanReadable.bytes(copy.copiedBytes), HumanReadable.bytes(copy.totalBytes))
                    else -> screen.getString(R.string.terminal_running)
                }
                activityLine.text = screen.getString(R.string.terminal_running_inline,
                    frames[(ms / 200 % frames.length).toInt()].toString(), state, TerminalInput.clock(ms))
                activityLine.isVisible = true
                delay(200L)
            }
            if (ticking === owner) render()
        }
    }

    private fun transferStatus(s: TerminalTransferMeter.Sample): String = buildString {
        append(if (s.operation == "push") "Push" else "Pull")
        val phase = when (s.phase) {
            "preflight" -> R.string.terminal_transfer_prepare
            "remote_sha256" -> R.string.terminal_transfer_remote_hash
            "local_sha256" -> R.string.terminal_transfer_local_hash
            "publish" -> R.string.terminal_transfer_publish
            else -> R.string.terminal_transfer_data
        }
        append(" · ").append(screen.getString(phase))
        if (s.phase == "transfer") {
            s.percent?.let { append(" ").append(it).append('%') }
            append(" · ").append(TerminalTransferMeter.size(s.bytes))
            s.total?.let { append('/').append(TerminalTransferMeter.size(it)) }
            s.rate?.let { append(" · ").append(screen.getString(R.string.terminal_transfer_rate, TerminalTransferMeter.size(it.toLong()))) }
            s.etaMs?.let { append(" · ").append(screen.getString(R.string.terminal_transfer_eta, TerminalInput.clock(it))) }
        }
    }

    fun render() {
        val session = vm.interactiveIdentity()
        val run = vm.terminalRun.takeIf { session == null }
        track(run)
        val label = TerminalInput.displayTarget(vm.interactiveTarget(), run?.target, editor.text.toString())
        palette.isVisible = session == null
        editor.waiting = run != null
        prompt.isVisible = session == null && (run == null || !editor.text.isNullOrEmpty())
        if (session == null) {
            val value = if (run == null) TerminalInput.prompt(label, vm.localShell.prompt())
                else screen.getString(R.string.terminal_draft)
            if (prompt.text.toString() != value) prompt.text = value
        }
        if (session !== lastSession) {
            lastSession = session
            keypad.reset()
        }
    }

    private fun insert(edit: TerminalInput.Edit, line: String, completing: Boolean) {
        if (vm.interactiveIdentity() != null || editor.text.toString() != edit.draft) return
        val end = if (completing) edit.endFor(line) else edit.lineEnd
        val buffer = editor.text ?: return
        android.view.inputmethod.BaseInputConnection.removeComposingSpans(buffer)
        buffer.replace(edit.start, end, line)
        editor.setSelection((edit.start + line.length).coerceAtMost(buffer.length))
        editor.requestFocus()
    }

    private fun column() = LinearLayout(screen).apply {
        orientation = LinearLayout.VERTICAL
        setPaddingRelative(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(12))
    }

    internal fun search(): AlertDialog {
        completionJob?.cancel()
        return search(draft(), false)
    }

    private fun search(edit: TerminalInput.Edit, completing: Boolean): AlertDialog {
        val tab = vm.terminalId
        val field = EditText(screen).apply {
            hint = screen.getText(R.string.terminal_search_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_DONE
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setSingleLine()
            setText(if (completing) edit.prefix else edit.line)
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
            if (vm.terminalId == tab) insert(edit, selected, completing)
        }
        field.doAfterTextChanged { update() }
        dialog.setOnDismissListener { lookup?.cancel() }
        update()
        dialog.show()
        dialog.enableEditorIme()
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
