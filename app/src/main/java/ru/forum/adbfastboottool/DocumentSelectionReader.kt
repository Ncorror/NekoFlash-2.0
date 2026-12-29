package ru.forum.adbfastboottool

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.CancellationSignal
import android.provider.OpenableColumns
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
    private class Request(val signal: CancellationSignal = CancellationSignal(), var job: Job? = null)
    private val pending = mutableMapOf<String, Request>()
    fun loading(key: String) = pending.containsKey(key)
    fun loadingMass() = pending.keys.any { it.startsWith("mass:") }
    fun cancel(key: String) {
        val old = pending.remove(key) ?: return
        old.job?.cancel()
        Dispatchers.IO.dispatch(EmptyCoroutineContext, Runnable { old.signal.cancel() })
    }
    fun close() = pending.keys.toList().forEach(::cancel)
    fun read(key: String, uri: Uri, ready: (DocumentInfo, Boolean) -> Unit) {
        cancel(key)
        val current = Request()
        pending[key] = current
        current.job = scope.launch {
            try {
                val (info, grant) = withContext(Dispatchers.IO) {
                    val metadata = queryDocumentInfo(resolver, uri, current.signal)
                    current.signal.throwIfCanceled()
                    metadata to runCatching {
                        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }.isSuccess
                }
                if (pending[key] === current) {
                    pending.remove(key)
                    ready(info, grant)
                }
            } finally {
                if (pending[key] === current) pending.remove(key)
            }
        }
    }
}
