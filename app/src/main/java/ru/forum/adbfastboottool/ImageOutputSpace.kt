package ru.forum.adbfastboottool

import android.os.StatFs
import java.io.File

/** An actual measurement for one selected folder; never infer reclaimed bytes from progress. */
internal data class ImageOutputSpace(val folder: File, val writable: Boolean, val availableBytes: Long?) {
    companion object {
        /** Call on the IO worker, including when sampling after staging cleanup. */
        fun read(folder: File, fallback: () -> File?): ImageOutputSpace {
            val writable = try { folder.isDirectory && folder.canWrite() } catch (_: SecurityException) { false }
            val space = try {
                // All picker destinations are on primary external storage. Before permission,
                // read the same volume via the app's external files directory where available.
                val volume = if (writable) folder else fallback()
                volume?.let { StatFs(it.absolutePath).availableBytes }
            } catch (_: RuntimeException) { null }
            return ImageOutputSpace(folder, writable, space)
        }
    }
}
