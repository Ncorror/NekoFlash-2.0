package ru.forum.adbfastboottool

import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.Closeable
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** Never truncate an inode with another published name (e.g. an earlier result hard-linked into staging). */
internal fun mayReclaimImageStagingBlocks(linkCount: Long): Boolean = linkCount == 1L

/** Called only in the newly allocated, unpublished batch for this run, never on a user result. */
internal fun discardImageStagingEntry(entry: Path) {
    if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
        Files.deleteIfExists(entry) // directory or link: never follow it
        return
    }
    val path = entry.toString()
    // O_CLOEXEC was exposed by the Java API in 27, but the Linux flag is
    // identical (octal 02000000) on all four supported NDK API26 ABIs.
    // Keep close-on-exec atomic even on Oreo rather than open then fcntl.
    val closeOnExec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) OsConstants.O_CLOEXEC else 0x80000
    val fd = try {
        Os.open(path, OsConstants.O_WRONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK or
            closeOnExec, 0)
    } catch (_: ErrnoException) {
        Files.deleteIfExists(entry) // no verified writable handle: no truncation
        return
    }
    fun same(a: StructStat, b: StructStat) = a.st_dev == b.st_dev && a.st_ino == b.st_ino
    var identity: StructStat? = null
    var failure: Exception? = null
    try {
        Closeable { Os.close(fd) }.use {
            val owned = Os.fstat(fd)
            if (!OsConstants.S_ISREG(owned.st_mode) || !same(owned, Os.lstat(path)))
                throw IOException("Image staging entry changed during cleanup")
            identity = owned
            // No other name may refer to this inode (e.g. a hard link to an earlier
            // result). No path is opened with O_TRUNC. Reclaim *before* removing
            // the name: Android shared storage can reject I/O on open unlinked FDs.
            if (mayReclaimImageStagingBlocks(owned.st_nlink)) Os.ftruncate(fd, 0)
        }
    } catch (e: Exception) {
        failure = e
        throw e
    } finally {
        identity?.let { old ->
            try {
                if (!same(old, Os.lstat(path))) throw IOException("Image staging entry changed during cleanup")
                Files.deleteIfExists(entry)
            } catch (error: Exception) {
                if (failure != null) failure.addSuppressed(error) else throw error
            }
        }
    }
}
