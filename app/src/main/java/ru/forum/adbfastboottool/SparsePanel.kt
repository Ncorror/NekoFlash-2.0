package ru.forum.adbfastboottool

import android.content.ActivityNotFoundException
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.os.CancellationSignal
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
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
import kotlin.coroutines.EmptyCoroutineContext

// Only the platform ExternalStorageProvider defines primary: relative to this volume.
// A FUSE descriptor can point at a different mount and have a different inode.
internal fun primarySuperPart(root: File, uri: Uri, name: String, bytes: Long?): File? {
    if (uri.scheme != "content" || uri.authority != "com.android.externalstorage.documents" ||
        !SuperParts.matches(name)) return null
    return runCatching {
        val id = android.provider.DocumentsContract.getDocumentId(uri)
        if (!id.startsWith("primary:")) return null
        val relative = id.removePrefix("primary:")
        if (relative.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
        val candidate = File(root.canonicalFile, relative)
        candidate.takeIf { it.name == name && it == it.canonicalFile && it.isFile && it.canRead() &&
            (bytes == null || bytes == it.length()) }
    }.getOrNull()
}

// A folder reselected for a split source is itself a SAF grant. Never treat an arbitrary
// provider's opaque document ID as a filesystem path. The local split scanner supports
// primary storage, as did the old app-owned folder browser.
internal fun splitPartInTree(tree: Uri, part: String): Uri? {
    if (tree.scheme != "content" || tree.authority != "com.android.externalstorage.documents" ||
        !DocumentsContract.isTreeUri(tree) || !SuperParts.matches(part)) return null
    return runCatching {
        val id = DocumentsContract.getTreeDocumentId(tree)
        if (!id.startsWith("primary:")) return null
        val relative = id.removePrefix("primary:")
        if (relative.isNotEmpty() && relative.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
        DocumentsContract.buildDocumentUriUsingTree(tree, if (relative.isEmpty()) id + part else "$id/$part")
    }.getOrNull()
}

/** Local image tools are independent of USB state and never enqueue a flash. */
internal class SparsePanel(
    private val activity: MainActivity,
    saved: Bundle?,
    private val ready: () -> Boolean,
    private val log: (String) -> Unit,
    private val start: (Uri, File, String, ImageTask) -> Boolean
) {
    private val mode = activity.findViewById<Button>(R.id.imageMode)
    private val parts = activity.findViewById<Button>(R.id.imagePartitions)
    private val hint = activity.findViewById<TextView>(R.id.imageHint)
    private val resultFields = activity.findViewById<View>(R.id.imageResultFields)
    private val sizeRow = activity.findViewById<View>(R.id.imageSizeRow)
    private val localNote = activity.findViewById<View>(R.id.imageLocalNote)
    private val label = activity.findViewById<TextView>(R.id.imageNameLabel)
    private var tool = ImageTool.entries.firstOrNull { it.command == saved?.getString("image.mode") } ?: ImageTool.DECODE
    private var inputBytes: Long? = null
    private var partitions = emptyMap<String, Long>()
    private var chosen = emptySet<String>()
    private var inputName = ""
    private class FolderRequired(val part: String) : IOException()
    private var fragments: SuperParts? = null
    private var control: ImportCancellation? = null
    private var options: androidx.appcompat.app.AlertDialog? = null
    private val switchMode = activity.findViewById<Button>(R.id.switchImageMode)
    private var rejected = false
    private var feedbackDetail: CharSequence? = null
    private var pickerProblem: FilePickerProblem? = null
    private var destinationBrowseProblem = false
    private var spaceChecked = false
    private val source = activity.findViewById<Button>(R.id.sparseSource)
    private val clear = activity.findViewById<View>(R.id.btnClearConverterSelection)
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
    private var restoringName: String? = null
    private var restoringParts: Set<String>? = null
    // Keep an invalidated outstanding request until its result is drained, so two requests
    // cannot share a launcher key after clear/mode change in multiwindow or on rotation.
    private var fileOutstanding = false
    private var acceptFile = false
    private var treeOutstanding = false
    private var treePart: String? = null
    private val picker = activity.registerForActivityResult(DocumentPickerContract(multiple = false)) { result ->
        val accept = fileOutstanding && acceptFile
        fileOutstanding = false
        acceptFile = false
        if (accept && result.accepted) {
            val document = result.documents.singleOrNull()
            if (result.malformed || document == null) {
                pickerProblem = FilePickerProblem.NO_DOCUMENT
                update()
            } else select(document)
        } else update()
    }
    // A named registration does not renumber the existing document picker keys on upgrade.
    private val splitPicker = activity.activityResultRegistry.register(
        "image.split.directory", activity, ActivityResultContracts.OpenDocumentTree()
    ) { tree ->
        val part = treePart
        treeOutstanding = false
        treePart = null
        if (part != null && tree != null) {
            val child = splitPartInTree(tree, part)
            if (child != null) select(child) else feedbackDetail = activity.getString(R.string.super_local_tree)
        }
        update()
    }

    init {
        renderMode()
        mode.setOnClickListener {
            val modes = ImageTool.entries
            options = ConnectionUi(activity).dialog()
                .setItems(modes.map {
                    val command = if (it == ImageTool.DECODE) activity.getString(R.string.sparse_tool) else it.command
                    "${activity.getString(it.label)} · $command"
                }.toTypedArray()) { _, index ->
                    changeMode(modes[index])
                }.showPanel(activity.getString(R.string.image_mode), R.drawable.ic_panel_layers)
        }
        parts.setOnClickListener { chooseParts() }
        clear.setOnClickListener { reset(); update() }
        source.setOnClickListener {
            if (fileOutstanding || treeOutstanding) return@setOnClickListener
            fileOutstanding = true
            acceptFile = true
            update()
            try {
                picker.launch(arrayOf("*/*"))
            } catch (_: ActivityNotFoundException) {
                fileOutstanding = false
                acceptFile = false
                pickerProblem = FilePickerProblem.PICKER_UNAVAILABLE
                update()
            }
        }
        destination.setOnClickListener { if (ready()) browse(folder) }
        output.doAfterTextChanged { update() }
        convert.setOnClickListener {
            if (!convert.isEnabled || expanded <= 0) return@setOnClickListener
            val input = uri ?: return@setOnClickListener
            val task = ImageTask(tool, inputBytes, partitions.filterKeys { it in chosen }, fragments)
            if (ready() && writable && !start(input, folder, output.text.toString(), task)) notice(R.string.sparse_busy)
        }
        saved?.getString("sparse.uri")?.let {
            // 1042 stored an empty name even before the preview finished. The new
            // bundle distinguishes pending defaults from a deliberately cleared editor.
            val name = saved.getString("sparse.name")?.takeIf { value ->
                value.isNotEmpty() || saved.containsKey("image.fileOutstanding")
            }
            select(it.toUri(), name, saved.getStringArrayList("image.parts")?.toSet())
        }
        fileOutstanding = saved?.getBoolean("image.fileOutstanding") == true
        acceptFile = saved?.getBoolean("image.acceptFile") == true
        treeOutstanding = saved?.getBoolean("image.treeOutstanding") == true
        treePart = saved?.getString("image.treePart")
        pickerProblem = FilePickerProblem.restore(saved?.getString("image.pickerProblem"))
        destinationBrowseProblem = saved?.getBoolean("image.destinationBrowseProblem") == true
        update()
    }

    fun save(state: Bundle) {
        state.putString("image.mode", tool.command)
        (restoringParts ?: chosen.takeIf { partitions.isNotEmpty() })?.let {
            state.putStringArrayList("image.parts", ArrayList(it))
        }
        state.putBoolean("image.fileOutstanding", fileOutstanding)
        state.putBoolean("image.acceptFile", acceptFile)
        state.putBoolean("image.treeOutstanding", treeOutstanding)
        state.putString("image.treePart", treePart)
        state.putString("image.pickerProblem", pickerProblem?.name)
        state.putBoolean("image.destinationBrowseProblem", destinationBrowseProblem)
        state.putString("sparse.folder", folder.path)
        state.putString("sparse.uri", uri?.toString())
        state.putString("sparse.name", restoringName ?: output.text.toString().takeIf { output.isEnabled })
    }

    private fun notice(id: Int) = Toast.makeText(activity, id, Toast.LENGTH_LONG).show()

    private fun update() {
        val displayedFeedback = listOfNotNull(feedbackDetail?.takeIf { it.isNotEmpty() }?.toString(), pickerProblem?.let { activity.getString(it.label) })
            .distinct().joinToString("\n")
        clear.visibility = if (uri != null || !displayedFeedback.isNullOrEmpty() || acceptFile || treePart != null) View.VISIBLE else View.GONE
        source.isEnabled = !fileOutstanding && !treeOutstanding
        switchMode.isEnabled = source.isEnabled
        val hasResult = expanded > 0
        resultFields.visibility = if (hasResult) View.VISIBLE else View.GONE
        localNote.visibility = if (uri == null && displayedFeedback.isNullOrEmpty()) View.VISIBLE else View.GONE
        hint.visibility = if (tool != ImageTool.DECODE && uri == null && displayedFeedback.isNullOrEmpty()) View.VISIBLE else View.GONE
        val severity = when {
            rejected -> SelectionFeedbackSeverity.ERROR
            pickerProblem != null && expanded > 0L -> SelectionFeedbackSeverity.WARNING
            pickerProblem != null -> SelectionFeedbackSeverity.ERROR
            uri != null && expanded <= 0L && partitions.isEmpty() -> SelectionFeedbackSeverity.CHECKING
            else -> SelectionFeedbackSeverity.INFO
        }
        info.selectionFeedback(displayedFeedback, when {
            rejected -> R.string.selection_problem
            pickerProblem != null -> R.string.selection_picker_problem
            else -> null
        }, source, severity = severity)
        val name = output.text.toString()
        val directory = tool.extract && chosen.size > 1
        val valid = (if (directory) name.isNotEmpty() && !name.startsWith('.') else name.length > 4 && name.endsWith(".img", true)) &&
            name == WorkspaceImportNaming.sanitizeImportedFileName(name)
        val needsPermission = !PermissionGate.hasStorage(activity)
        val insufficient = tool != ImageTool.ENCODE && available?.let { it < expanded } == true
        convert.isEnabled = !fileOutstanding && !treeOutstanding && expanded > 0 && valid && !insufficient && (writable || needsPermission)
        convert.setText(when {
            needsPermission -> R.string.onboarding_storage_grant
            tool.extract -> R.string.image_extract
            else -> R.string.sparse_run
        })
        convert.alpha = if (convert.isEnabled) 1f else 0.55f
        val issue = when {
            !hasResult -> null
            !valid -> if (directory) R.string.image_bad_folder else R.string.sparse_bad_name
            insufficient -> if (tool.extract) R.string.image_space else R.string.sparse_space
            !needsPermission && !writable && spaceChecked -> R.string.sparse_folder_error
            destinationBrowseProblem -> R.string.sparse_folder_error
            else -> null
        }
        val issueTitle = when (issue) {
            R.string.image_bad_folder -> R.string.image_directory
            R.string.sparse_bad_name -> R.string.sparse_save_as
            else -> R.string.selection_output
        }
        warning.selectionFeedback(issue?.let { activity.getString(it) }, issueTitle,
            severity = if (issue == R.string.sparse_folder_error && destinationBrowseProblem && writable)
                SelectionFeedbackSeverity.WARNING else SelectionFeedbackSeverity.ERROR)
    }

    fun refreshSpace(afterCleanup: ImageOutputSpace? = null) {
        spaceJob?.cancel()
        destination.text = folder.relativeTo(root).path.ifEmpty { root.path }
        val target = folder
        if (afterCleanup?.folder == target) showSpace(afterCleanup) else {
            // Do not keep an older folder's numeric value visible while it is being queried.
            spaceChecked = false
            available = null
            writable = false
            free.text = activity.getString(R.string.image_unknown)
            update()
        }
        // A terminal state may be replayed after rotation/time in background; re-read the
        // current folder. A cancelled IO result cannot replace the later folder's sample.
        spaceJob = activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                ImageOutputSpace.read(target) { activity.getExternalFilesDir(null) }
            }
            if (folder == target) showSpace(result)
        }
    }

    private fun showSpace(snapshot: ImageOutputSpace) {
        spaceChecked = true
        writable = snapshot.writable
        available = snapshot.availableBytes
        free.text = available?.let { activity.imageSize(it) } ?: activity.getString(R.string.sparse_folder_error)
        update()
    }

    private fun renderMode() {
        mode.setText(tool.label)
        activity.findViewById<TextView>(R.id.imageHeading)
            .setText(if (tool.extract) R.string.image_extract_title else R.string.sparse_title)
        sizeRow.visibility = if (tool == ImageTool.ENCODE) View.GONE else View.VISIBLE
        activity.findViewById<TextView>(R.id.imageSourceLabel)
            .setText(when {
                tool.extract -> R.string.image_input
                tool == ImageTool.ENCODE -> R.string.image_source_size
                else -> R.string.sparse_source
            })
        activity.findViewById<TextView>(R.id.imageSizeLabel)
            .setText(if (tool.extract) R.string.image_size else R.string.sparse_size)
        when (tool) {
            ImageTool.SUPER -> hint.setText(R.string.image_super_info)
            ImageTool.PAYLOAD -> hint.setText(R.string.image_payload_info)
            ImageTool.ENCODE -> hint.setText(R.string.image_encoder_info)
            ImageTool.DECODE -> Unit
        }
        source.setText(if (tool.extract) R.string.image_select else R.string.flash_rev7_choose_image)
        label.setText(R.string.sparse_save_as)
    }

    fun changeMode(next: ImageTool) {
        if (next == tool) return
        reset()
        tool = next
        renderMode()
        update()
    }

    private fun reset() {
        acceptFile = false
        treePart = null
        options?.dismiss()
        options = null
        probe?.cancel()
        probe = null
        control?.cancel()
        control = null
        restoringName = null
        restoringParts = null
        inputName = ""
        uri = null
        expanded = 0
        inputBytes = null
        fragments = null
        chosen = emptySet()
        partitions = emptyMap()
        parts.visibility = View.GONE
        rejected = false
        pickerProblem = null
        destinationBrowseProblem = false
        switchMode.visibility = View.GONE
        switchMode.setOnClickListener(null)
        source.tooltipText = null
        feedbackDetail = null
        size.text = null
        output.setText("")
        output.isEnabled = false
        renderMode()
    }

    private fun chooseParts() {
        val owner = control ?: return
        val entries = partitions.keys.toList()
        val checks = BooleanArray(entries.size) { entries[it] in chosen }
        val labels = entries.map { name ->
            SpannableString("$name · ${activity.imageSize(partitions.getValue(name))}").apply {
                setSpan(ForegroundColorSpan(activity.getColor(R.color.text_primary)), 0, length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }.toTypedArray()
        fun updateButtons(panel: androidx.appcompat.app.AlertDialog) {
            panel.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).apply {
                setAllCaps(false)
                letterSpacing = 0f
                setText(if (checks.all { it }) R.string.image_clear else R.string.image_all)
            }
            panel.getButton(android.content.DialogInterface.BUTTON_POSITIVE).isEnabled = checks.any { it }
        }
        val dialog = ConnectionUi(activity).dialog()
            .setMultiChoiceItems(labels, checks) { panel, i, on ->
                checks[i] = on
                updateButtons(panel as androidx.appcompat.app.AlertDialog)
            }
            .setNegativeButton(R.string.cancel_upper, null)
            .setNeutralButton(R.string.image_all, null)
            .setPositiveButton(R.string.image_done) { _, _ ->
                if (control !== owner) return@setPositiveButton
                val selection = entries.filterIndexed { i, _ -> checks[i] }.toSet()
                if (selection != chosen) {
                    chosen = selection
                    renderParts(null)
                }
            }.showPanel(activity.getString(R.string.image_pick), R.drawable.ic_panel_layers)
        options = dialog
        updateButtons(dialog)
        dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
            val select = !checks.all { checked -> checked }
            for (i in checks.indices) {
                checks[i] = select
                dialog.listView?.setItemChecked(i, select)
            }
            updateButtons(dialog)
        }
    }

    private fun renderParts(restoredName: String?) {
        parts.visibility = View.VISIBLE
        parts.text = if (chosen.isEmpty()) activity.getString(R.string.image_pick)
            else activity.getString(R.string.image_parts, chosen.size, partitions.size)
        expanded = chosen.sumOf { partitions.getValue(it) }
        size.text = activity.imageSize(expanded)
        label.setText(if (chosen.size > 1) R.string.image_directory else R.string.sparse_save_as)
        val name = when (chosen.size) {
            0 -> ""
            1 -> chosen.first() + ".img"
            else -> WorkspaceImportNaming.sanitizeImportedFileName(inputName.substringBeforeLast('.')) + "_out"
        }
        output.setText(restoredName ?: name)
        output.isEnabled = chosen.isNotEmpty()
        update()
    }

    fun select(input: Uri, restoredName: String? = null, restoredParts: Set<String>? = null) {
        reset()
        uri = input
        restoringName = restoredName
        restoringParts = restoredParts
        feedbackDetail = activity.getString(R.string.sparse_reading)
        update()
        refreshSpace()
        val selected = tool
        val cancel = ImportCancellation { action ->
            Dispatchers.IO.dispatch(EmptyCoroutineContext, Runnable { action() })
        }
        control = cancel
        var display = WorkspaceImportNaming.sourceDisplayName(input.lastPathSegment?.substringAfterLast('/') ?: "image")
        probe = activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try { runCatching { inspect(input, selected, cancel) { display = it } } }
                finally { cancel.finishInput() }
            }
            if (control !== cancel || uri != input || tool != selected) return@launch
            restoringName = null
            restoringParts = null
            source.tooltipText = display
            result.onSuccess { preview ->
                fragments = preview.fragments
                inputName = preview.name
                inputBytes = preview.bytes
                source.text = preview.fragments?.let { activity.getString(R.string.super_set, it.count()) } ?: inputName
                val bytes = preview.bytes?.let { activity.imageSize(it) } ?: activity.getString(R.string.image_unknown)
                if (selected.extract) {
                    feedbackDetail = bytes
                    partitions = preview.parts
                    chosen = restoredParts?.intersect(partitions.keys) ?: partitions.keys.takeIf { it.size == 1 }.orEmpty()
                    renderParts(restoredName)
                } else {
                    val decode = selected == ImageTool.DECODE
                    expanded = preview.raw
                    feedbackDetail = if (decode && preview.bytes == null) activity.getString(R.string.sparse_type)
                        else activity.getString(if (decode) R.string.sparse_format else R.string.image_raw, bytes)
                    size.text = if (decode) activity.imageSize(expanded) else bytes
                    val name = if (decode) SparseHeader.outputName(inputName)
                        else WorkspaceImportNaming.sanitizeImportedFileName(inputName.substringBeforeLast('.') + "_sparse.img")
                    output.setText(restoredName ?: name)
                    output.isEnabled = true
                }
            }.onFailure {
                // Keep the URI only for retry/recreation. reset() cleared all executable state.
                rejected = true
                source.text = display
                if (it is FolderRequired) {
                    val part = it.part
                    val reason = if (DocumentsContract.isTreeUri(input)) R.string.super_local_tree else R.string.super_no_access
                    feedbackDetail = activity.getString(reason)
                    log(activity.getString(reason))
                    switchMode.setText(R.string.super_choose_dir)
                    switchMode.visibility = View.VISIBLE
                    switchMode.setOnClickListener {
                        if (control !== cancel || uri != input || tool != selected || !rejected || fileOutstanding || treeOutstanding || !ready()) return@setOnClickListener
                        treeOutstanding = true
                        treePart = part
                        update()
                        try { splitPicker.launch(null) }
                        catch (_: ActivityNotFoundException) {
                            treeOutstanding = false
                            treePart = null
                            feedbackDetail = activity.getString(R.string.selection_picker_unavailable)
                            update()
                        }
                    }
                    return@onFailure
                }
                val mismatch = it as? ImageInputProbe.Mismatch
                mismatch?.next?.let { next ->
                    switchMode.text = activity.getString(R.string.selection_switch, activity.getString(next.label))
                    switchMode.visibility = View.VISIBLE
                    switchMode.setOnClickListener {
                        if (control === cancel && source.isEnabled && rejected) {
                            changeMode(next)
                            select(input)
                        }
                    }
                }
                val reason = mismatch?.let { problem -> activity.getString(problem.detail) }
                    ?: activity.sparseFailure(it.message)
                val error = if (reason == activity.getString(R.string.sparse_unexpected))
                    activity.getString(R.string.sparse_read_error) else reason
                feedbackDetail = error
                log(activity.getString(R.string.image_started, selected.command, error))
            }
            update()
        }
    }

    private data class Preview(val name: String, val bytes: Long?, val raw: Long = 0,
                               val parts: Map<String, Long> = emptyMap(), val fragments: SuperParts? = null)

    private fun inspect(input: Uri, selected: ImageTool, cancel: ImportCancellation,
                        onName: (String) -> Unit): Preview {
        val resolver = activity.contentResolver
        val signal = CancellationSignal()
        cancel.attachInputAbort(signal::cancel)
        val metadata = queryDocumentInfo(resolver, input, signal)
        var name = metadata.name ?: "image"
        onName(WorkspaceImportNaming.sourceDisplayName(name))
        var bytes = metadata.bytes
        if (input.scheme == "file") bytes = input.path?.let { File(it).length() }
        cancel.check()
        val set = if ((selected == ImageTool.SUPER || selected == ImageTool.DECODE) && SuperParts.matches(name)) {
            val file = primarySuperPart(root, input, name, bytes) ?: runCatching {
                resolver.openFileDescriptor(input, "r", signal)?.use { fd ->
                    val path = android.system.Os.readlink("/proc/self/fd/${fd.fd}")
                    val local = File(path).canonicalFile
                    val original = android.system.Os.fstat(fd.fileDescriptor)
                    val actual = android.system.Os.stat(local.path)
                    local.takeIf { it.name == name && it.isFile && it.canRead() &&
                        original.st_dev == actual.st_dev && original.st_ino == actual.st_ino }
                }
            }.getOrNull() ?: if (input.scheme == "content") throw FolderRequired(name)
                else throw IOException("numbered super part")
            if (input.scheme == "content" && file.parentFile?.canRead() != true) throw FolderRequired(name)
            val indexed = try {
                SuperParts.scan(file, cancel::check)
            } catch (e: java.io.EOFException) {
                throw IOException("invalid super set", e)
            }
            name = "super.img"
            bytes = indexed.bytes()
            indexed
        } else null
        cancel.check()
        return (set?.open(cancel::check) ?: openPreviewStream(resolver, input, signal, cancel)).buffered().use { stream ->
            if (set == null) ImageInputProbe.check(stream, selected, bytes, cancel::check)
            when (selected) {
                ImageTool.DECODE -> Preview(name, bytes, SparseHeader.expandedSize(stream), fragments = set)
                ImageTool.ENCODE -> {
                    if (bytes?.let { it == 0L || it % 4096L != 0L } == true) throw IOException("unaligned raw")
                    Preview(name, bytes, bytes ?: 1L)
                }
                else -> {
                    val entries = ImageTask(selected).inspect(activity.applicationInfo.nativeLibraryDir, stream, cancel)
                    entries.values.fold(0L) { total, n -> Math.addExact(total, n) }
                    Preview(name, bytes, parts = entries, fragments = set)
                }
            }
        }
    }

    private fun openPreviewStream(resolver: android.content.ContentResolver, input: Uri,
                                  signal: CancellationSignal, cancel: ImportCancellation): java.io.InputStream {
        val descriptor = resolver.openAssetFileDescriptor(input, "r", signal) ?: throw IOException("input read error")
        val provider = try { descriptor.createInputStream() } catch (error: Throwable) {
            descriptor.close()
            throw error
        }
        // May be a bounded subsection of a provider file: use the AFD stream,
        // never reconstruct a stream from its underlying FD or ignore its offsets.
        val owned = CancellableProviderInputStream(provider, descriptor.fileDescriptor, cancel::check)
        try { cancel.attachInputAbort { try { signal.cancel() } finally { owned.close() } } }
        catch (error: Throwable) { owned.close(); throw error }
        return owned
    }

    fun close() {
        probe?.cancel()
        spaceJob?.cancel()
        control?.cancel()
        control = null
        acceptFile = false
        treePart = null
        options?.dismiss()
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
            } ?: run {
                destinationBrowseProblem = true
                update()
                return@launch
            }
            val parent = if (directory == root) null else directory.parentFile
            val labels = listOfNotNull(parent?.let { activity.getString(R.string.sparse_up) }) + children.map { it.name }
            val dirs = listOfNotNull(parent) + children
            folderDialog = ConnectionUi(activity).dialog()
                .setItems(labels.toTypedArray()) { _, index -> browse(dirs[index]) }
                .setNegativeButton(R.string.cancel_upper, null)
                .setPositiveButton(R.string.sparse_choose) { _, _ ->
                    folder = directory
                    destinationBrowseProblem = false
                    refreshSpace()
                    update()
                }.showPanel(directory.path, R.drawable.ic_device_folder)
        }
    }
}
