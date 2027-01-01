package ru.forum.adbfastboottool

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.util.Log
import android.provider.OpenableColumns
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class DocumentInfo(val name: String?, val bytes: Long?)

internal fun queryDocumentInfo(resolver: ContentResolver, uri: Uri, signal: CancellationSignal): DocumentInfo {
    var name: String? = null
    var bytes: Long? = null
    try {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null, signal)?.use {
            if (it.moveToFirst()) {
                val n = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val b = it.getColumnIndex(OpenableColumns.SIZE)
                if (n >= 0 && !it.isNull(n)) name = it.getString(n)
                if (b >= 0 && !it.isNull(b)) bytes = it.getLong(b).takeIf { value -> value >= 0 }
            }
        }
    } catch (_: Exception) {
        // Metadata is optional, but never turn cancellation into a fallback.
        signal.throwIfCanceled()
    }
    signal.throwIfCanceled()
    return DocumentInfo(name ?: uri.lastPathSegment?.substringAfterLast('/'), bytes)
}

/** Main-thread owner. Key independent pickers/partitions separately; only the latest can publish. */
internal class DocumentSelectionReader(private val scope: CoroutineScope, private val resolver: ContentResolver) {
    private class Request(val uri: Uri, val signal: CancellationSignal = CancellationSignal(), var job: Job? = null)
    private val pending = mutableMapOf<String, Request>()
    /** Only unsettled choices, never an fd, a permission grant, or an instruction to write. */
    fun snapshotPending(): Map<String, Uri> = pending.mapValues { it.value.uri }
    fun loading(key: String) = pending.containsKey(key)
    fun loadingMass() = pending.keys.any { it.startsWith("mass:") }
    fun cancel(key: String) {
        val old = pending.remove(key) ?: return
        old.job?.cancel()
        Dispatchers.IO.dispatch(EmptyCoroutineContext, Runnable {
            // A provider's cancellation listener/remote callback runs here, not in
            // our coroutine. It must not turn a requested stop into a process crash.
            try { old.signal.cancel() } catch (error: Exception) {
                // Avoid provider details (URI, account or authorization data) in logs.
                Log.w("NekoFlash", "Document cancellation callback failed: ${error.javaClass.simpleName}")
            }
        })
    }
    fun close() = pending.keys.toList().forEach(::cancel)
    fun read(key: String, uri: Uri, failed: ((Exception) -> Unit)? = null, ready: (DocumentInfo, Boolean) -> Unit) {
        readChecked(key, uri, { info, grant, _ -> info to grant }, failed) { (info, grant) -> ready(info, grant) }
    }
    /** Optional IO validation is part of the same cancellable, generation-fenced selection. */
    fun <T> readChecked(key: String, uri: Uri, check: (DocumentInfo, Boolean, CancellationSignal) -> T,
                        failed: ((Exception) -> Unit)? = null, ready: (T) -> Unit) {
        cancel(key)
        val current = Request(uri)
        pending[key] = current
        current.job = scope.launch {
            try {
                val checked = try { withContext(Dispatchers.IO) {
                    try {
                        val metadata = queryDocumentInfo(resolver, uri, current.signal)
                        current.signal.throwIfCanceled()
                        ensureActive()
                        val grant = runCatching {
                            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }.isSuccess
                        check(metadata, grant, current.signal)
                    } catch (error: OperationCanceledException) {
                        // Android's OperationCanceledException is not a coroutine
                        // cancellation. A normal SAF stop can otherwise escape a
                        // cancelled launch (and crash the Activity's process).
                        if (current.signal.isCanceled || !isActive) {
                            throw CancellationException("Document selection cancelled").apply { initCause(error) }
                        }
                        throw error
                    }
                } } catch (error: Exception) {
                    // Cancellation belongs to the owner (rotation, clear or replacement).
                    // Report only a genuine failure of this still-current read.
                    ensureActive()
                    if (pending[key] !== current) return@launch
                    if (failed == null) throw error
                    pending.remove(key)
                    failed(error)
                    return@launch
                }
                if (pending[key] === current) {
                    pending.remove(key)
                    ready(checked)
                }
            } finally {
                if (pending[key] === current) pending.remove(key)
            }
        }
    }
}
