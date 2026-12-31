package ru.forum.adbfastboottool

import android.app.Application
import android.content.res.Resources
import android.net.Uri
import android.os.CancellationSignal
import android.os.StatFs
import android.provider.OpenableColumns
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.util.concurrent.CancellationException
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Keep the last two digits for Russian plurals without making 101 singular in English. */
internal fun Resources.firmwareSourceSize(bytes: Long): String {
    val quantity = if (bytes <= Int.MAX_VALUE) bytes.toInt() else 100 + (bytes % 100L).toInt()
    return getQuantityString(R.plurals.rev11_import_expected_size, quantity, bytes)
}

/** Process-session owner, without an Activity reference or replay on rotation. */
internal class WorkspaceImportController(private val application: Application, private val log: (String) -> Unit) {
    enum class Phase { COPYING, CANCELLING, COMPLETED, CANCELLED, FAILED }
    data class State(val sparse: Boolean = false, val name: String = "", val copied: Long = 0, val expected: Long? = null,
                     val phase: Phase = Phase.COPYING, val target: String? = null,
                     val error: String? = null, val required: Long? = null, val available: Long? = null,
                     val bytesPerSecond: Long = 0, val tool: ImageTool = ImageTool.DECODE,
                     val finalSpace: ImageOutputSpace? = null, val targetDirectory: Boolean = false) {
        val finished: Boolean get() = phase in setOf(Phase.COMPLETED, Phase.CANCELLED, Phase.FAILED)
    }
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableLiveData<State?>(null)
    val state: LiveData<State?> = _state
    private var snapshot: State? = null
    private var control: ImportCancellation? = null
    val isBusy: Boolean get() = synchronized(lock) { control != null }

    fun start(uri: Uri, workspace: File, sparse: Boolean = false, outputName: String? = null, image: ImageTask? = null): Boolean = synchronized(lock) {
        if (control != null) return false
        val cancellation = ImportCancellation { close ->
            // Provider close can block; never close on the UI thread or as a
            // child of the cancelled job whose read it must unblock.
            Dispatchers.IO.dispatch(EmptyCoroutineContext, Runnable { close() })
        }
        val task = image ?: ImageTask(ImageTool.DECODE)
        control = cancellation
        publish(State(sparse = sparse, tool = task.tool))
        scope.launch {
            var current = State(sparse = sparse, tool = task.tool)
            try {
                val resolver = application.contentResolver
                val signal = CancellationSignal()
                cancellation.attachInputAbort(signal::cancel)
                try {
                    val cursor = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                        null, null, null, signal)
                    if (cursor != null) {
                        try {
                            if (cursor.moveToFirst()) {
                                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                                current = current.copy(
                                    name = if (nameIndex >= 0 && !cursor.isNull(nameIndex)) cursor.getString(nameIndex) else "",
                                    expected = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) cursor.getLong(sizeIndex).takeIf { it >= 0 } else null)
                            }
                        } finally {
                            cursor.close()
                        }
                    }
                } catch (_: Exception) {
                    // Metadata is optional; stream access may still be supported.
                    cancellation.check()
                }
                cancellation.check()
                current = current.copy(name = WorkspaceImportNaming.sanitizeImportedFileName(
                    current.name.ifBlank { uri.lastPathSegment?.substringAfterLast('/') ?: "imported-${System.currentTimeMillis()}" }))
                if (sparse) {
                    val local = application.withAppLanguage()
                    log(if (task.tool == ImageTool.DECODE) local.getString(R.string.sparse_started, current.name)
                        else local.getString(R.string.image_started, task.tool.command, current.name))
                    current = current.copy(name = outputName ?: SparseHeader.outputName(current.name), expected = null)
                } else {
                    log(application.getString(R.string.rev11_import_started, current.name, workspace.absolutePath))
                    current.expected?.let { log(application.resources.firmwareSourceSize(it)) }
                }
                publish(current)
                var lastProgressAt = 0L
                val target = WorkspaceFileImporter.importFile(workspace, application.packageName,
                    current.name, current.expected, cancellation,
                    openInput = imageInput@{
                        task.fragments?.let { return@imageInput it.open(cancellation::check) }
                        val descriptor = resolver.openAssetFileDescriptor(uri, "r", signal)
                            ?: throw IOException("Could not open source document")
                        val stream = try { descriptor.createInputStream() }
                            catch (error: Throwable) { descriptor.close(); throw error }
                        val owned = object : FilterInputStream(stream) {
                            override fun close() { try { super.close() } finally { descriptor.close() } }
                        }
                        try { cancellation.attachInputAbort { try { signal.cancel() } finally { owned.close() } } }
                        catch (error: Throwable) { owned.close(); throw error }
                        // Poll the underlying provider FD before each read. On API 26,
                        // closing a blocked pipe read from another thread may not wake it.
                        CancellableProviderInputStream(owned, descriptor.fileDescriptor, cancellation::check)
                    },
                    onProgress = { copied ->
                        current = current.copy(copied = copied)
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - lastProgressAt >= 100L) { publish(current); lastProgressAt = now }
                    },
                    availableSpace = { StatFs(it.absolutePath).availableBytes },
                    privateLockFile = File(application.filesDir, "workspace-import.lock"),
                    directory = task.directory, isolated = sparse, discardBatchEntry = ::discardImageStagingEntry,
                    transform = if (!sparse) null else { input, staged ->
                        val started = android.os.SystemClock.elapsedRealtime()
                        task.run(application, input, staged, cancellation, signal::cancel) { done, total ->
                            val elapsed = android.os.SystemClock.elapsedRealtime() - started
                            val speed = if (elapsed < 250) 0L else (done * 1000.0 / elapsed).toLong()
                            current = current.copy(copied = done, expected = total.takeIf { it > 0L }, bytesPerSecond = speed)
                            publish(current)
                        }
                    })
                current = current.copy(phase = Phase.COMPLETED, target = target.absolutePath,
                    copied = if (sparse && !task.directory) target.length() else current.copied,
                    targetDirectory = task.directory)
                if (!sparse) log("✅ " + application.getString(R.string.rev11_import_finished, target.absolutePath, "${target.length()} B"))
            } catch (error: Exception) {
                val cancelled = try { cancellation.check(); false } catch (_: CancellationException) { true }
                current = if (cancelled && error.suppressed.isEmpty()) current.copy(phase = Phase.CANCELLED)
                else current.copy(phase = Phase.FAILED, error = error.message ?: error.javaClass.simpleName,
                    required = (error as? LocalFileCopy.NotEnoughSpace)?.required,
                    available = (error as? LocalFileCopy.NotEnoughSpace)?.available)
                if (!sparse) log(if (current.phase == Phase.CANCELLED) application.getString(R.string.rev26_import_cancelled)
                    else "❌ " + application.getString(R.string.rev11_import_failed, current.error.orEmpty()))
            } finally {
                // importFile has closed its inputs, reaped the native writer and removed its batch
                // on every outcome. Sample here on IO, before exposing a terminal state or
                // allowing a new import. Do not retain an Activity or guess a byte delta.
                cancellation.finishInput()
                if (sparse && current.finished) current = current.copy(finalSpace =
                    ImageOutputSpace.read(workspace) { application.getExternalFilesDir(null) })
                synchronized(lock) { if (control === cancellation) { control = null; publish(current) } }
                if (sparse && current.finished) {
                    val mark = when (current.phase) {
                        Phase.COMPLETED -> "✅ "
                        Phase.FAILED -> "❌ "
                        else -> ""
                    }
                    val localized = application.withAppLanguage()
                    val result = localized.sparseResult(current)
                    log(mark + if (task.tool == ImageTool.DECODE) localized.getString(R.string.sparse_logged, result)
                        else localized.getString(R.string.image_started, task.tool.command, result))
                }
            }
        }
        true
    }
    fun cancel() = synchronized(lock) {
        if (control?.cancel() == true) snapshot?.let { publish(it.copy(phase = Phase.CANCELLING)) }
    }
    fun dismissResult() = synchronized(lock) { if (control == null) { snapshot = null; _state.postValue(null) } }
    fun close() { cancel(); scope.cancel() }
    private fun publish(next: State) = synchronized(lock) {
        val value = if (snapshot?.phase == Phase.CANCELLING && next.phase == Phase.COPYING) next.copy(phase = Phase.CANCELLING) else next
        snapshot = value
        _state.postValue(value)
    }
}
