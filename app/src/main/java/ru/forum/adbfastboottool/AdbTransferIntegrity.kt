package ru.forum.adbfastboottool

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException

/** Cancellation and final local rename share one ordering point. No USB, hash or fsync under this lock. */
internal class AdbTransferGate {
    @Volatile var cancelled: Boolean = false
        set(value) { synchronized(this) { field = value } }

    fun check(external: () -> Unit) {
        external()
        if (cancelled) throw CancellationException("ADB transfer cancelled")
    }

    @Synchronized fun commit(external: () -> Unit, publish: () -> Unit) {
        check(external)
        publish()
    }
}

internal object AdbTransferIntegrity {
    /** Reject excess *before* DATA, truncation *before* DONE. Null is a genuinely unknown size. */
    fun copyForSync(input: InputStream, expected: Long?, chunkSize: Int, check: () -> Unit,
                    send: (ByteArray, Int) -> Boolean, progress: (Long) -> Unit): Long {
        require(expected == null || expected >= 0)
        val buffer = ByteArray(chunkSize)
        var sent = 0L
        while (true) {
            check()
            val n = input.read(buffer)
            check()
            if (n < 0) break
            if (n == 0) throw IOException("Input made no progress")
            if (expected != null && n > expected - sent) throw IOException("Source exceeds declared size ($expected bytes)")
            if (!send(buffer, n)) throw IOException("SYNC DATA transfer failed")
            sent = Math.addExact(sent, n.toLong())
            progress(sent)
        }
        if (expected != null && sent != expected) throw IOException("Source ended at $sent/$expected bytes")
        return sent
    }

    /** A replace uses only a private sibling until DATA, exact length, DONE and OKAY have
     * all succeeded. A missing shell receipt is not a reason to retry a possibly completed mv. */
    fun publishPush(destination: String, directNew: Boolean, transfer: (String) -> Long?,
                    publish: (String, String) -> Boolean, clean: (String) -> Unit): Long? {
        if (directNew) return transfer(destination)
        val stage = stagedSibling(destination)
        var published = false
        try {
            val bytes = transfer(stage) ?: return null
            published = publish(stage, destination)
            return bytes.takeIf { published }
        } finally {
            if (!published) clean(stage)
        }
    }

    fun stagedSibling(destination: String, token: UUID = UUID.randomUUID()): String {
        require(destination.substringAfterLast('/') !in setOf("", ".", "..")) { "Destination must be a file" }
        return destination.substringBeforeLast('/', "").let { parent ->
            (if ('/' in destination) "$parent/" else "") + ".nekoflash-push-$token.part"
        }
    }

    fun sha256(file: File, check: () -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(256 * 1024)
        file.inputStream().use { input ->
            while (true) {
                check()
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        check()
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
