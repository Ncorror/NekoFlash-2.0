package ru.forum.adbfastboottool

import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.edit
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog

/** Kept outside the editor so a settings change never replaces the live input connection. */
internal class TerminalSettings(
    private val screen: AppCompatActivity,
    private val prefs: SharedPreferences,
    private val current: () -> Float,
    private val zoom: (Float) -> Unit,
    private val defaultSize: Float,
    private val range: ClosedFloatingPointRange<Float>,
    private val showKeys: (Boolean) -> Unit,
    private val copy: () -> Unit,
    private val select: () -> Unit,
    private val clear: () -> Unit,
    private val history: (() -> Unit)?,
    private val logs: () -> Unit,
) {
    companion object {
        const val ENGINE = "terminal_vt_screen"
        const val KEYS = "terminal_extra_keys"
        const val WELCOME = "terminal_welcome_on_start"
    }

    private val ui = ConnectionUi(screen)

    fun show(): BottomSheetDialog {
        val dialog = BottomSheetDialog(screen)
        val root = LinearLayout(screen).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(12))
            setBackgroundResource(R.drawable.bg_connection_dialog)
            addView(ui.header(R.string.terminal_settings, R.drawable.ic_terminal_settings) { dialog.dismiss() })
        }
        val body = LinearLayout(screen).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(screen).apply { addView(body) },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1f))

        fun sizeButton(viewId: Int, symbol: Int, description: Int) = TextView(screen).apply {
            id = viewId
            setText(symbol)
            setTextColor(screen.getColor(R.color.accent))
            textSize = 21f
            gravity = Gravity.CENTER
            contentDescription = screen.getString(description)
            setBackgroundResource(R.drawable.bg_connection_icon)
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(ui.dp(48), ui.dp(48))
        }
        val smaller = sizeButton(R.id.btnTerminalZoomOut, R.string.terminal_zoom_out_symbol, R.string.terminal_zoom_out)
        val larger = sizeButton(R.id.btnTerminalZoomIn, R.string.terminal_zoom_in_symbol, R.string.terminal_zoom_in)
        val preview = TextView(screen).apply {
            id = R.id.tvTerminalTextSize
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setTextColor(screen.getColor(R.color.text_primary))
        }
        fun refreshSize() {
            val size = current()
            preview.textSize = size
            preview.text = screen.getString(R.string.terminal_size_preview, size.toInt())
            smaller.isEnabled = size > range.start
            larger.isEnabled = size < range.endInclusive
            for (button in listOf(smaller, larger)) button.alpha = if (button.isEnabled) 1f else 0.4f
        }
        smaller.setOnClickListener { zoom(-1f); refreshSize() }
        larger.setOnClickListener { zoom(1f); refreshSize() }
        refreshSize()
        body.addView(ui.label(R.string.terminal_font))
        body.addView(LinearLayout(screen).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(smaller)
            addView(preview, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(larger)
        })
        fun option(viewId: Int, title: Int, key: String, initial: Boolean) = SwitchCompat(screen).apply {
            id = viewId
            setText(title)
            setTextColor(screen.getColor(R.color.text_primary))
            textSize = 15f
            switchPadding = ui.dp(10)
            minHeight = ui.dp(50)
            isChecked = prefs.getBoolean(key, initial)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit { putBoolean(key, checked) }
                if (key == KEYS) showKeys(checked)
            }
        }.also { body.addView(it, MATCH_PARENT, WRAP_CONTENT) }
        val keys = option(R.id.terminalExtraKeys, R.string.terminal_extras, KEYS, false)
        val engine = option(R.id.terminalEngine, R.string.terminal_engine, ENGINE, false)
        val welcome = option(R.id.terminalStartup, R.string.terminal_startup, WELCOME, true)
        body.addView(ui.action(R.string.terminal_reset, icon = R.drawable.ic_panel_reboot) {
            engine.isChecked = false
            keys.isChecked = false
            welcome.isChecked = true
            zoom(defaultSize - current())
            refreshSize()
        })
        body.addView(ui.label(R.string.terminal_actions))
        fun action(label: Int, icon: Int, callback: () -> Unit) =
            ui.action(label, icon = icon) { dialog.dismiss(); callback() }.also { body.addView(it) }
        action(R.string.terminal_copy_short, R.drawable.ic_terminal_copy, copy).apply {
            contentDescription = screen.getString(R.string.terminal_copy_description)
            setOnLongClickListener { dialog.dismiss(); select(); true }
        }
        action(R.string.terminal_select, R.drawable.ic_panel_list, select)
        history?.let { action(R.string.terminal_palette, R.drawable.ic_terminal_search, it) }
        action(R.string.terminal_logs, R.drawable.ic_nf_reports, logs)
        action(R.string.terminal_welcome_title, R.drawable.ic_panel_info) { TerminalWelcomeMessage.showReference(screen) }
        action(R.string.terminal_clear, R.drawable.ic_panel_trash, clear).setTextColor(screen.getColor(R.color.log_error))
        dialog.setContentView(root)
        dialog.behavior.apply {
            skipCollapsed = true
            state = BottomSheetBehavior.STATE_EXPANDED
        }
        dialog.show()
        (root.parent as? android.view.View)?.setBackgroundColor(Color.TRANSPARENT)
        return dialog
    }
}
