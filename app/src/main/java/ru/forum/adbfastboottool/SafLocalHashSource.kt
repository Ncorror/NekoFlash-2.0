package ru.forum.adbfastboottool

import android.content.ContentResolver
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * One read-only SAF descriptor per explicit operation. A provider may expose a pipe: do not
 * seek, infer paths or copy it to disk. Call [cancel] off Main (it can talk to the provider).
 * A provider can ignore cancellation; admission remains held until the I/O body actually exits.
 */
internal class SafLocalHashSource(
    private val resolver: ContentResolver,
    private val uri: Uri,
) {
    private val opened = AtomicBoolean()
    private val cancelRequested = AtomicBoolean()
    private val signal = CancellationSignal()
    private val active = AtomicReference<OpenLocalHashFile?>()

    fun open(): OpenLocalHashFile {
        check(opened.compareAndSet(false, true)) { "Hash source can be opened only once" }
        checkCancellation()
        val asset = try {
            resolver.openAssetFileDescriptor(uri, "r", signal)
                ?: throw IOException("SAF provider returned no file")
        } catch (error: OperationCanceledException) {
            throw CancellationException("Document open cancelled").also { it.initCause(error) }
        }
        val file = try {
            val bytes = asset.length.takeIf { it >= 0L }
            OpenLocalHashFile(asset.createInputStream(), bytes) { active.compareAndSet(it, null) }
        } catch (error: Exception) {
            runCatching { asset.close() }.exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
        active.set(file)
        if (cancelRequested.get()) {
            val cancelled = CancellationException("Document read cancelled")
            active.compareAndSet(file, null)
            runCatching { file.close() }.exceptionOrNull()?.let(cancelled::addSuppressed)
            throw cancelled
        }
        return file
    }

    fun cancel() {
        if (!cancelRequested.compareAndSet(false, true)) return
        // Do not wait on a provider-backed close before signalling an in-flight open.
        // The resolver detaches its remote cancellation after open returns. Neither
        // signal nor close is a promise that a misbehaving provider has drained.
        try {
            signal.cancel()
        } finally {
            active.getAndSet(null)?.close()
        }
    }

    private fun checkCancellation() {
        if (cancelRequested.get()) throw CancellationException("Document read cancelled")
    }
}
