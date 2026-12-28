package ru.forum.adbfastboottool

import android.content.ActivityNotFoundException
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Local image tools are independent of USB state and never enqueue a flash. */
internal class SparsePanel(
    private val activity: MainActivity,
    saved: Bundle?,
    private val ready: () -> Boolean,
    private val log: (String) -> Unit,
    private val start: (Uri, File, String) -> Boolean
) {
    private val source = activity.findViewById<Button>(R.id.sparseSource)
    private val info = activity.findViewById<TextView>(R.id.sparseInfo)
    private val output = activity.findViewById<EditText>(R.id.sparseOutput)
    private val destination = activity.findViewById<Button>(R.id.sparseDestination)
    private val size = activity.findViewById<TextView>(R.id.sparseSize)
    private val free = activity.findViewById<TextView>(R.id.sparseFree)
    private val warning = activity.findViewById<TextView>(R.id.sparseWarning)
    private val convert = activity.findViewById<Button>(R.id.sparseConvert)
    private val root = Environment.getExternalStorageDirectory()
    private var folder = saved?.getString("sparse.folder")?.let { File(it) }
        ?: File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "NekoFlash")
    private var uri: Uri? = null
    private var expanded = 0L
    private var available: Long? = null
    private var writable = false
    private var folderDialog: androidx.appcompat.app.AlertDialog? = null
    private var probe: Job? = null
    private var spaceJob: Job? = null
    private val picker = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) select(it)
    }

    init {
        source.setOnClickListener {
            try {
                picker.launch(arrayOf("*/*"))
            } catch (_: ActivityNotFoundException) {
                notice(R.string.sparse_read_error)
            }
        }
        destination.setOnClickListener { if (ready()) browse(folder) }
        output.doAfterTextChanged { update() }
        convert.setOnClickListener {
            val input = uri ?: return@setOnClickListener
            if (ready() && writable && !start(input, folder, output.text.toString())) notice(R.string.sparse_busy)
        }
        saved?.getString("sparse.uri")?.let { select(it.toUri(), saved.getString("sparse.name")) }
        update()
    }

    fun save(state: Bundle) {
        state.putString("sparse.folder", folder.path)
        state.putString("sparse.uri", uri?.toString())
        state.putString("sparse.name", output.text.toString())
    }

    private fun notice(id: Int) = Toast.makeText(activity, id, Toast.LENGTH_LONG).show()

    private fun update() {
        val name = output.text.toString()
        val valid = name.length > 4 && name.endsWith(".img", true) &&
            name == WorkspaceImportNaming.sanitizeImportedFileName(name)
        output.error = if (valid || name.isEmpty()) null else activity.getString(R.string.sparse_bad_name)
        val needsPermission = !PermissionGate.hasStorage(activity)
        val insufficient = available?.let { it < expanded } == true
        convert.isEnabled = expanded > 0 && valid && !insufficient && (writable || needsPermission)
        convert.setText(if (needsPermission) R.string.onboarding_storage_grant else R.string.sparse_run)
        convert.alpha = if (convert.isEnabled) 1f else 0.55f
        val issue = when {
            insufficient -> R.string.sparse_space
            !needsPermission && !writable && available != null -> R.string.sparse_folder_error
            else -> null
        }
        warning.visibility = if (issue == null) android.view.View.GONE else android.view.View.VISIBLE
        if (issue != null) warning.setText(issue)
    }

    fun refreshSpace() {
        spaceJob?.cancel()
        destination.text = folder.relativeTo(root).path.ifEmpty { root.path }
        available = null
        writable = false
        update()
        val target = folder
        spaceJob = activity.lifecycleScope.launch {
            val (canWrite, space) = withContext(Dispatchers.IO) {
                val accessible = target.isDirectory && target.canWrite()
                // Until permission is granted, show space on the same primary volume.
                val volume = if (accessible) target else activity.getExternalFilesDir(null)
                accessible to runCatching { volume?.let { android.os.StatFs(it.absolutePath).availableBytes } }.getOrNull()
            }
            writable = canWrite
            available = space
            free.text = space?.let { activity.imageSize(it) } ?: activity.getString(R.string.sparse_folder_error)
            update()
        }
    }

    fun select(input: Uri, restoredName: String? = null) {
        probe?.cancel()
        uri = input
        expanded = 0
        source.setText(R.string.flash_rev7_choose_image)
        info.setText(R.string.sparse_reading)
        size.text = null
        output.setText(restoredName.orEmpty())
        output.isEnabled = false
        refreshSpace()
        probe = activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { inspect(input) } }
            result.onSuccess { (name, bytes, raw) ->
                expanded = raw
                source.text = name
                info.text = bytes?.let { activity.getString(R.string.sparse_format, activity.imageSize(it)) }
                    ?: activity.getString(R.string.sparse_type)
                size.text = activity.imageSize(raw)
                output.setText(restoredName ?: SparseHeader.outputName(name))
                output.isEnabled = true
            }.onFailure {
                uri = null
                val error = if (it.message in listOf("truncated sparse image", "expected Android sparse v1", "invalid sparse header"))
                    activity.sparseFailure(it.message) else activity.getString(R.string.sparse_read_error)
                info.text = error
                log(activity.getString(R.string.sparse_logged, error))
            }
            update()
        }
    }

    private fun inspect(input: Uri): Triple<String, Long?, Long> {
        val resolver = activity.contentResolver
        var name = input.lastPathSegment?.substringAfterLast('/') ?: "image"
        var bytes: Long? = null
        // Some providers support streams without OpenableColumns.
        runCatching {
            resolver.query(input, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst()) {
                    val n = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val b = it.getColumnIndex(OpenableColumns.SIZE)
                    if (n >= 0 && !it.isNull(n)) name = it.getString(n)
                    if (b >= 0 && !it.isNull(b)) bytes = it.getLong(b).takeIf { value -> value >= 0 }
                }
            }
        }
        if (input.scheme == "file") bytes = input.path?.let { File(it).length() }
        val raw = resolver.openInputStream(input)?.use(SparseHeader::expandedSize) ?: throw IOException()
        return Triple(name, bytes, raw)
    }

    fun close() {
        folderDialog?.dismiss()
        folderDialog = null
    }

    // Same-filesystem staging and no-replace publication require a local directory.
    private fun browse(directory: File) {
        activity.lifecycleScope.launch {
            val children = withContext(Dispatchers.IO) {
                runCatching {
                    directory.listFiles()?.filter { it.isDirectory && !it.isHidden && it.canonicalFile == it }
                        ?.sortedBy { it.name.lowercase() }
                }.getOrNull()
            } ?: return@launch notice(R.string.sparse_folder_error)
            val parent = if (directory == root) null else directory.parentFile
            val labels = listOfNotNull(parent?.let { activity.getString(R.string.sparse_up) }) + children.map { it.name }
            val dirs = listOfNotNull(parent) + children
            folderDialog = ConnectionUi(activity).dialog()
                .setItems(labels.toTypedArray()) { _, index -> browse(dirs[index]) }
                .setNegativeButton(R.string.cancel_upper, null)
                .setPositiveButton(R.string.sparse_choose) { _, _ ->
                    folder = directory
                    refreshSpace()
                }.showPanel(directory.path, R.drawable.ic_device_folder)
        }
    }
}
