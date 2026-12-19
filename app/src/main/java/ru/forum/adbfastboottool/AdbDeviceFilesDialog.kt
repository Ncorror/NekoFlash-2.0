package ru.forum.adbfastboottool

import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class AdbDeviceFilesDialog(
    private val activity: AppCompatActivity,
    initialDirectory: String,
    private val list: suspend (String) -> List<AdbDeviceDirectory.Entry>?,
    private val pull: (String) -> Boolean,
    private val send: (String) -> Unit,
    private val onDirectoryChanged: (String) -> Unit = {}
) {
    private val ui = ConnectionUi(activity)
    private fun dp(value: Int) = ui.dp(value)
    private var directory = initialDirectory
    private var entries: List<AdbDeviceDirectory.Entry>? = null
    private var selectedFile: String? = null
    private var loadJob: Job? = null
    private var loadGeneration = 0L
    private var confirmation: AlertDialog? = null
    private val location = ui.label(R.string.adb_device_files).apply {
        typeface = Typeface.MONOSPACE
        textSize = 13f
        setSingleLine()
        ellipsize = TextUtils.TruncateAt.START
        setPaddingRelative(0, 0, dp(8), 0)
    }
    private val up = ui.iconButton(R.drawable.ic_queue_up, R.string.adb_device_files_up) {
        AdbDeviceDirectory.parent(directory)?.let(::open)
    }
    private val destination = ui.label(R.string.adb_device_files_download_destination).apply {
        id = R.id.transferDestination
        textSize = 13f
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val sendButton = ui.action(R.string.adb_device_files_push_here, true, R.drawable.ic_send) {
        if (entries != null && selectedFile == null) send(directory)
    }.apply { id = R.id.transferAction }
    private val downloadButton = ui.action(R.string.adb_device_files_pull_file, true, R.drawable.ic_nav_sideload) {
        selectedFile?.let { download(AdbDeviceDirectory.child(directory, it)) }
    }.apply { id = R.id.transferDownload }
    private val alternative = ui.action(R.string.adb_device_files_pull_directory) {
        when {
            entries == null -> open(directory)
            selectedFile == null -> confirmFolderDownload()
            else -> select(null)
        }
    }.apply { id = R.id.transferAlternative }

    private val adapter = object : ArrayAdapter<String>(activity, android.R.layout.simple_list_item_1) {
        override fun isEnabled(position: Int) = entries?.getOrNull(position) != null
        override fun areAllItemsEnabled() = false
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = super.getView(position, convertView, parent) as TextView
            val entry = entries?.getOrNull(position)
            val chosen = entry != null && entry.name == selectedFile
            return row.apply {
                textSize = 14f
                setSingleLine(false)
                maxLines = if (entry == null) 5 else 2
                ellipsize = TextUtils.TruncateAt.END
                minHeight = dp(52)
                setPaddingRelative(dp(12), dp(8), dp(12), dp(8))
                compoundDrawablePadding = dp(10)
                isSelected = chosen
                setTextColor(activity.getColor(when {
                    chosen -> R.color.accent_soft
                    entry == null -> R.color.text_secondary
                    else -> R.color.text_primary
                }))
                setBackgroundColor(activity.getColor(if (chosen) R.color.bg_elevated else android.R.color.transparent))
                val icon = when {
                    entry == null -> 0
                    entry.isDirectory -> R.drawable.ic_device_folder
                    chosen -> R.drawable.ic_status_check_green
                    else -> R.drawable.ic_device_file
                }
                setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
                contentDescription = when {
                    entry == null -> null
                    entry.isDirectory -> activity.getString(R.string.adb_device_files_folder, entry.name)
                    else -> entry.name
                }
                layoutParams?.height = WRAP_CONTENT
            }
        }
    }
    private val rows = ListView(activity).apply {
        id = R.id.deviceEntries
        setBackgroundColor(activity.getColor(R.color.bg_base))
        adapter = this@AdbDeviceFilesDialog.adapter
        setOnItemClickListener { _, _, position, _ ->
            val entry = entries?.getOrNull(position) ?: return@setOnItemClickListener
            if (entry.isDirectory) open(AdbDeviceDirectory.child(directory, entry.name))
            else select(entry.name.takeUnless { it == selectedFile })
        }
    }

    // AlertDialog measures custom content with AT_MOST even in a fixed-height window.
    // Fill that space so the actions stay put when the folder or selection changes.
    private val root = object : LinearLayout(activity) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val heightSpec = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.AT_MOST) {
                MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(heightMeasureSpec), MeasureSpec.EXACTLY)
            } else heightMeasureSpec
            super.onMeasure(widthMeasureSpec, heightSpec)
        }
    }.apply {
        orientation = LinearLayout.VERTICAL
        setPaddingRelative(dp(16), dp(6), dp(16), dp(12))
    }
    private val dialog = ui.dialog().setView(root).create()

    // Match names, not offsets in a directory that can change while the UI is recreated.
    private var restoring: android.os.Bundle? = null
    fun savePosition() = restoring ?: android.os.Bundle().apply {
        putString("directory", directory)
        putString("selected", selectedFile)
        putString("anchor", entries?.getOrNull(rows.firstVisiblePosition)?.name)
    }

    fun show(position: android.os.Bundle? = null): AlertDialog {
        root.addView(ui.header(R.string.adb_device_files, R.drawable.ic_device_folder, ::dismiss))
        val config = activity.resources.configuration
        val short = config.screenHeightDp < 480 && config.screenWidthDp >= 480
        val body = LinearLayout(activity).apply {
            orientation = if (short) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        }
        root.addView(body, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        val browser = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(activity.getColor(R.color.bg_elevated))
                addView(up)
                addView(location, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            })
            addView(rows, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        body.addView(browser, if (short) LinearLayout.LayoutParams(0, MATCH_PARENT, 1f)
            else LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(if (short) dp(12) else 0, dp(8), 0, 0)
            addView(destination)
            addView(sendButton)
            addView(downloadButton)
            addView(alternative)
        }
        val controls = ScrollView(activity).apply { addView(actions) }
        body.addView(controls, if (short) LinearLayout.LayoutParams(0, MATCH_PARENT, 1f)
            else LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        dialog.setOnDismissListener {
            loadGeneration++
            loadJob?.cancel()
            confirmation?.dismiss()
        }
        dialog.show()
        dialog.window?.setLayout(dp(config.screenWidthDp.coerceAtMost(720)),
            dp((config.screenHeightDp * 0.94f).toInt().coerceAtMost(850)))
        restoring = position?.takeIf { it.getString("directory") == directory }
        open(directory)
        return dialog
    }

    fun dismiss() = dialog.dismiss()
    val isShowing: Boolean get() = dialog.isShowing

    private fun select(name: String?) {
        selectedFile = name
        destination.text = if (name == null) activity.getString(R.string.adb_device_files_download_destination)
            else activity.getString(R.string.adb_device_files_selected, name)
        destination.tooltipText = destination.text
        sendButton.isVisible = name == null
        downloadButton.isVisible = name != null
        alternative.setText(if (name == null) R.string.adb_device_files_pull_directory
            else R.string.adb_device_files_clear)
        adapter.notifyDataSetChanged()
    }

    private fun download(path: String) {
        if (entries != null && dialog.isShowing && pull(path)) dialog.dismiss()
    }

    private fun confirmFolderDownload() {
        if (entries.isNullOrEmpty() || confirmation?.isShowing == true) return
        val path = directory.trimEnd('/') + "/"
        confirmation = ui.dialog()
            .setMessage(activity.getString(R.string.adb_device_files_confirm, path))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.adb_device_files_pull_directory) { _, _ -> download(path) }
            .showPanel(activity.getString(R.string.adb_device_files_pull_directory), R.drawable.ic_device_folder)
    }

    private fun open(path: String) {
        loadJob?.cancel()
        val generation = ++loadGeneration
        directory = path
        entries = null
        select(null)
        onDirectoryChanged(path)
        location.text = path
        location.contentDescription = activity.getString(R.string.adb_device_files_location, path)
        location.tooltipText = path
        up.isEnabled = false
        destination.isVisible = false
        alternative.isVisible = false
        alternative.isEnabled = false
        sendButton.isEnabled = false
        replaceRows(listOf(activity.getString(R.string.adb_device_files_loading)))
        loadJob = activity.lifecycleScope.launch {
            val listing = list(path)
            if (generation != loadGeneration || !dialog.isShowing) return@launch
            entries = listing
            replaceRows(when {
                listing == null -> listOf(activity.getString(R.string.adb_device_files_unavailable))
                listing.isEmpty() -> listOf(activity.getString(R.string.adb_device_files_no_entries))
                else -> listing.map { it.name }
            })
            up.isEnabled = AdbDeviceDirectory.parent(path) != null
            up.alpha = if (up.isEnabled) 1f else 0.4f
            destination.isVisible = !listing.isNullOrEmpty()
            if (listing == null) alternative.setText(R.string.adb_device_files_retry)
            alternative.isVisible = listing == null || listing.isNotEmpty()
            alternative.isEnabled = alternative.isVisible
            sendButton.isVisible = listing != null
            sendButton.isEnabled = listing != null
            val position = restoring
            restoring = null
            if (position != null && !listing.isNullOrEmpty()) {
                val name = position.getString("selected")
                if (name != null && listing.any { !it.isDirectory && it.name == name }) select(name)
                val anchor = position.getString("anchor")
                val index = listing.indexOfFirst { it.name == anchor }
                if (index >= 0) rows.setSelection(index)
            }
        }
    }

    private fun replaceRows(names: List<String>) {
        adapter.setNotifyOnChange(false)
        adapter.clear()
        adapter.addAll(names)
        adapter.notifyDataSetChanged()
        rows.setSelection(0)
    }
}
