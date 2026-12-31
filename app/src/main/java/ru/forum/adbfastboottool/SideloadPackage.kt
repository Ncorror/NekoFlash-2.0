package ru.forum.adbfastboottool

import java.io.IOException
import java.security.MessageDigest

/** Read-only structural preflight; Recovery remains the authority on signature, payload and device compatibility.
 * No inflate/copy of an OTA, including a multi-GiB payload. Directory and local-header arithmetic is 64 bit. */
internal object SideloadPackage {
    enum class Problem { NAME, EMPTY, INVALID, APK, NOT_UPDATE, CHANGED, UNREADABLE }
    class Invalid(val problem: Problem) : IOException(problem.name)
    data class Review(val bytes: Long, val directoryHash: String)
    data class Choice(val id: String, val review: Review)
    private const val U32 = 0xffffffffL
    private fun invalid(): Nothing = throw Invalid(Problem.INVALID)
    private fun requireZip(ok: Boolean) { if (!ok) invalid() }
    private fun ByteArray.u16(i: Int) = (this[i].toInt() and 255) or ((this[i + 1].toInt() and 255) shl 8)
    private fun ByteArray.u32(i: Int): Long = u16(i).toLong() or (u16(i + 2).toLong() shl 16)
    private fun ByteArray.u64(i: Int): Long = (u32(i) or (u32(i + 4) shl 32)).also { requireZip(it >= 0) }

    fun checkName(name: String) {
        if (!name.endsWith(".zip", true)) throw Invalid(if (name.endsWith(".apk", true)) Problem.APK else Problem.NAME)
    }

    fun inspect(
        name: String, declaredSize: Long?, opened: FirmwareSource.Opened, checkActive: () -> Unit = {}
    ): Review {
        checkName(name)
        val size = opened.sizeBytes
        if (size <= 0L) throw Invalid(Problem.EMPTY)
        if (declaredSize != null && declaredSize != size) throw Invalid(Problem.CHANGED)
        fun bytes(at: Long, n: Int): ByteArray {
            checkActive()
            requireZip(at >= 0 && n >= 0 && at <= size - n)
            return ByteArray(n).also { opened.readFullyAt(at, it) }
        }
        // EOCD can have a 65535-byte comment (including the OTA signing footer).
        val tail = bytes((size - 65557).coerceAtLeast(0), minOf(size, 65557).toInt())
        val e = (tail.size - 22 downTo 0).firstOrNull {
            tail.u32(it) == 0x06054b50L && it + 22 + tail.u16(it + 20) == tail.size
        } ?: invalid()
        var end = size - tail.size + e
        requireZip(tail.u16(e + 4) == 0 && tail.u16(e + 6) == 0 && tail.u16(e + 8) == tail.u16(e + 10))
        var count = tail.u16(e + 10).toLong()
        var cdSize = tail.u32(e + 12)
        var cd = tail.u32(e + 16)
        // ZIP64 locator, record and single-disk directory. 65535 may also be an exact ZIP32 count.
        if (end >= 20 && (count == 65535L || cd == U32 || cdSize == U32)) {
            val loc = bytes(end - 20, 20)
            if (loc.u32(0) == 0x07064b50L) {
                requireZip(loc.u32(4) == 0L && loc.u32(16) == 1L)
                val pos = loc.u64(8)
                val z = bytes(pos, 56)
                requireZip(z.u32(0) == 0x06064b50L && z.u64(4) == end - 20 - pos - 12 &&
                    z.u32(16) == 0L && z.u32(20) == 0L && z.u64(24) == z.u64(32))
                count = z.u64(32); cdSize = z.u64(40); cd = z.u64(48); end = pos
            }
        }
        requireZip(count > 0 && cd <= end && cdSize == end - cd && count <= cdSize / 46)
        val digest = MessageDigest.getInstance("SHA-256")
        var pos = cd
        var apk = false
        var hasContent = false
        var recovery = false
        var payload = false
        var properties = false
        var index = 0L
        while (index++ < count) {
            requireZip(pos <= end - 46)
            val h = bytes(pos, 46)
            requireZip(h.u32(0) == 0x02014b50L && h.u16(34) == 0)
            val flags = h.u16(8)
            requireZip(flags and 1 == 0) // encrypted payloads cannot be installed by recovery
            val n = h.u16(28); val x = h.u16(30); val c = h.u16(32)
            requireZip(n > 0 && pos <= end - 46 - n - x - c)
            val variable = bytes(pos + 46, n + x + c)
            digest.update(h); digest.update(variable)
            val filename = String(variable, 0, n, Charsets.UTF_8)
            var compressed = h.u32(20); var original = h.u32(24); var local = h.u32(42)
            if (compressed == U32 || original == U32 || local == U32) {
                var off = n
                var resolved = false
                while (off + 4 <= n + x) {
                    val id = variable.u16(off); val len = variable.u16(off + 2)
                    off += 4
                    requireZip(off + len <= n + x)
                    if (id == 1) {
                        val limit = off + len
                        fun next(): Long {
                            requireZip(off + 8 <= limit)
                            return variable.u64(off).also { off += 8 }
                        }
                        if (original == U32) original = next()
                        if (compressed == U32) compressed = next()
                        if (local == U32) local = next()
                        resolved = true; break
                    }
                    off += len
                }
                requireZip(resolved)
            }
            requireZip(local <= cd - 30)
            val l = bytes(local, 30)
            requireZip(l.u32(0) == 0x04034b50L && l.u16(6) == flags && l.u16(8) == h.u16(10) && l.u16(26) == n)
            val headerSize = 30L + n + l.u16(28)
            requireZip(headerSize <= cd - local && compressed <= cd - local - headerSize)
            if (h.u16(10) == 0) requireZip(compressed == original) // STORED has no compression
            val localName = bytes(local + 30, n)
            requireZip(localName.indices.all { localName[it] == variable[it] })
            if (flags and 8 == 0) {
                requireZip(l.u32(14) == h.u32(16))
                requireZip(l.u32(18) == U32 || l.u32(18) == compressed)
                requireZip(l.u32(22) == U32 || l.u32(22) == original)
            } else {
                // A data descriptor follows the member; it may be signed or unsigned. Bound
                // its size by the directory and match the actual fields, including ZIP64.
                val start = local + headerSize + compressed
                val wide = h.u32(20) == U32 || h.u32(24) == U32 || l.u32(18) == U32 || l.u32(22) == U32
                val length = if (wide) 20 else 12
                requireZip(start <= cd - length)
                val dd = bytes(start, minOf(cd - start, length + 4L).toInt())
                fun matches(at: Int): Boolean = at + length <= dd.size && dd.u32(at) == h.u32(16) &&
                    (if (wide) dd.u64(at + 4) == compressed && dd.u64(at + 12) == original
                     else dd.u32(at + 4) == compressed && dd.u32(at + 8) == original)
                requireZip((dd.u32(0) == 0x08074b50L && matches(4)) || matches(0))
            }
            if (filename == "AndroidManifest.xml") apk = true
            if (!filename.endsWith("/") && original > 0 && compressed > 0) {
                hasContent = true
                when (filename) {
                    "META-INF/com/google/android/update-binary", "META-INF/com/google/android/updater-script",
                    "META-INF/com/google/android/update-script" -> recovery = true
                    "payload.bin" -> payload = true
                    "payload_properties.txt" -> properties = true
                }
            }
            pos += 46L + n + x + c
        }
        requireZip(pos == end)
        if (apk) throw Invalid(Problem.APK)
        if (!hasContent) throw Invalid(Problem.EMPTY)
        if (!recovery && !(payload && properties)) throw Invalid(Problem.NOT_UPDATE)
        checkActive()
        return Review(size, digest.digest().joinToString("") { "%02x".format(it) })
    }
}
