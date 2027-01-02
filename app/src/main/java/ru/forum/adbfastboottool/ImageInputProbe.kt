package ru.forum.adbfastboottool

import java.io.BufferedInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Evidence from a bounded prefix. Recognized does not imply a validated body or authorization. */
internal object ImageInputProbe {
    enum class Format { SPARSE, PAYLOAD, ZIP, RAW_SUPER, RAW_BOOT, RAW_EXT, RAW_F2FS }
    enum class Status { UNKNOWN, EMPTY, RECOGNIZED, TRUNCATED, DAMAGED, UNSUPPORTED }
    data class Finding(val status: Status, val format: Format? = null, val observedLength: Long? = null)
    class Mismatch(val detail: Int, val next: ImageTool? = null, val finding: Finding? = null) : IOException()

    private const val PREFIX_LIMIT = 8192
    private const val PAYLOAD_MANIFEST_LIMIT = 64L * 1024 * 1024
    private const val SUPER_GEOMETRY = 4096
    private const val SUPER_METADATA_START = 12288L

    /** Leaves logical stream position unchanged, including on routine failure or cancellation. */
    fun inspect(input: BufferedInputStream, lengthHint: Long?, checkCancelled: () -> Unit = {},
                detectRaw: Boolean = true): Finding {
        val prefix = ByteArray(PREFIX_LIMIT)
        val le = ByteBuffer.wrap(prefix).order(ByteOrder.LITTLE_ENDIAN)
        var used = 0
        var eof = false
        fun have(size: Int): Boolean {
            check(size in 0..PREFIX_LIMIT)
            while (used < size && !eof) {
                checkCancelled()
                val read = input.read(prefix, used, size - used)
                checkCancelled()
                when {
                    read < 0 -> eof = true
                    read == 0 -> throw IOException("input read error")
                    else -> used += read
                }
            }
            return used >= size
        }
        fun shorterThan(minimum: Long): Boolean = (if (eof) used.toLong() else lengthHint?.takeIf { it >= used })
            ?.let { it < minimum } == true
        fun u16(offset: Int) = le.getShort(offset).toInt() and 0xffff
        fun u32(offset: Int) = le.getInt(offset).toLong() and 0xffff_ffffL
        fun recognized(format: Format) = Finding(Status.RECOGNIZED, format, used.toLong().takeIf { eof })
        fun truncated(format: Format) = Finding(Status.TRUNCATED, format)
        fun damaged(format: Format) = Finding(Status.DAMAGED, format)
        fun unsupported(format: Format) = Finding(Status.UNSUPPORTED, format)

        fun sparse(): Finding {
            val format = Format.SPARSE
            if (!have(28)) return truncated(format)
            if (u16(4) != 1) return unsupported(format)
            val fileHeader = u16(8)
            val chunkHeader = u16(10)
            val block = u32(12)
            val blocks = u32(16)
            val chunks = u32(20)
            if (fileHeader < 28 || chunkHeader < 12 || block == 0L || block % 4 != 0L ||
                blocks == 0L || chunks == 0L || blocks > Long.MAX_VALUE / block) return damaged(format)
            if (shorterThan(fileHeader + chunkHeader.toLong() * chunks)) return truncated(format)
            // v1 permits extended headers; the native parser checks the complete stream.
            if (fileHeader == 28 && chunkHeader == 12) {
                if (!have(40)) return truncated(format)
                val count = u32(32)
                if (count > blocks) return damaged(format)
                val data = when (u16(28)) {
                    0xcac1 -> count * block
                    0xcac2 -> 4L
                    0xcac3 -> 0L
                    0xcac4 -> if (count == 0L) 4L else return damaged(format)
                    else -> return damaged(format)
                }
                val total = u32(36)
                if (total - chunkHeader != data) return damaged(format)
                if (shorterThan(fileHeader + total + chunkHeader.toLong() * (chunks - 1))) return truncated(format)
                if ((u16(28) == 0xcac2 || u16(28) == 0xcac4) && !have(44)) return truncated(format)
                if (u16(28) == 0xcac1 && data > 0 && !have(41)) return truncated(format)
            }
            return recognized(format)
        }

        fun payload(): Finding {
            val format = Format.PAYLOAD
            if (!have(12)) return truncated(format)
            val be = le.duplicate().order(ByteOrder.BIG_ENDIAN)
            if (be.getLong(4) != 2L) return unsupported(format)
            if (!have(24)) return truncated(format)
            val manifest = be.getLong(12)
            if (manifest == 0L) return damaged(format)
            if (manifest < 0L || manifest > PAYLOAD_MANIFEST_LIMIT) return unsupported(format)
            val signature = be.getInt(20).toLong() and 0xffff_ffffL
            if (shorterThan(24 + manifest + signature) || !have(25)) return truncated(format)
            return recognized(format)
        }

        fun zip(minimum: Int): Finding = if (have(minimum)) recognized(Format.ZIP) else truncated(Format.ZIP)

        fun raw(): Finding {
            if (have(8)) {
                val magic = String(prefix, 0, 8, Charsets.US_ASCII)
                if (magic == "ANDROID!" && have(44)) {
                    val version = u32(40)
                    val page = u32(36)
                    if (u32(8) > 0 && ((version <= 2 && page in 2048L..65536L && (page and (page - 1)) == 0L) ||
                            (version in 3L..4L && u32(20) in 1580L..1584L))) return recognized(Format.RAW_BOOT)
                }
                if (magic == "VNDRBOOT" && have(28)) {
                    val page = u32(12)
                    if (u32(8) in 3L..4L && page in 2048L..65536L && (page and (page - 1)) == 0L)
                        return recognized(Format.RAW_BOOT)
                }
            }
            if (have(4100) && u32(SUPER_GEOMETRY) == 0x616c4467L) {
                val format = Format.RAW_SUPER
                if (!have(SUPER_GEOMETRY + 52)) return truncated(format)
                val size = u32(SUPER_GEOMETRY + 4)
                val max = u32(SUPER_GEOMETRY + 40)
                val slots = u32(SUPER_GEOMETRY + 44)
                if (size !in 52L..4096L || max !in 128L..PAYLOAD_MANIFEST_LIMIT || slots !in 1L..32L)
                    return damaged(format)
                if (shorterThan(SUPER_METADATA_START + 128)) return truncated(format)
                return recognized(format)
            }
            if (have(1082) && u16(1080) == 0xef53 && u32(1024) > 0 && u32(1028) > 0 && u32(1048) in 0L..6L)
                return recognized(Format.RAW_EXT)
            if (have(1048) && u32(1024) == 0xf2f52010L && u16(1028) > 0 &&
                u32(1032) in 9L..12L && u32(1036) in 0L..7L && u32(1032) + u32(1036) == u32(1040) &&
                u32(1040) in 12L..16L && u32(1044) == 9L) return recognized(Format.RAW_F2FS)
            return Finding(Status.UNKNOWN)
        }
        checkCancelled()
        input.mark(PREFIX_LIMIT)
        var failure: Throwable? = null
        try {
            if (!have(4)) return Finding(if (used == 0) Status.EMPTY else Status.TRUNCATED)
            return when (u32(0)) {
                0xed26ff3aL -> sparse()
                0x55417243L -> payload()
                0x04034b50L -> zip(30)
                0x06054b50L -> zip(22)
                else -> if (detectRaw) raw() else Finding(Status.UNKNOWN)
            }
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            try {
                input.reset()
            } catch (reset: IOException) {
                if (failure == null) throw reset
                if (failure !== reset) failure.addSuppressed(reset)
            }
        }
    }

    fun check(input: BufferedInputStream, mode: ImageTool, bytes: Long?, checkCancelled: () -> Unit = {}) {
        val finding = inspect(input, bytes, checkCancelled, detectRaw = mode != ImageTool.ENCODE)
        val (status, format) = finding
        val actualOrHint = finding.observedLength ?: bytes
        fun mismatch(detail: Int, next: ImageTool? = null): Nothing = throw Mismatch(detail, next, finding)
        when (status) {
            Status.EMPTY -> mismatch(R.string.selection_empty)
            Status.UNKNOWN -> return // The selected tool owns validation of unknown input.
            Status.TRUNCATED -> mismatch(if (format == Format.SPARSE) R.string.sparse_truncated else R.string.image_truncated)
            Status.DAMAGED -> mismatch(when (format) {
                Format.SPARSE -> R.string.sparse_header
                Format.PAYLOAD -> R.string.selection_damaged_payload
                else -> R.string.selection_damaged_super
            })
            Status.UNSUPPORTED -> mismatch(R.string.selection_unsupported_format)
            Status.RECOGNIZED -> Unit
        }
        when (format) {
            Format.SPARSE -> if (mode == ImageTool.ENCODE || mode == ImageTool.PAYLOAD)
                mismatch(R.string.image_sparse_input, ImageTool.DECODE)
            Format.PAYLOAD -> if (mode != ImageTool.PAYLOAD) mismatch(R.string.selection_payload, ImageTool.PAYLOAD)
            Format.ZIP -> mismatch(R.string.selection_zip)
            Format.RAW_SUPER -> if (mode != ImageTool.ENCODE && mode != ImageTool.SUPER)
                mismatch(R.string.selection_super, ImageTool.SUPER)
            Format.RAW_BOOT, Format.RAW_EXT, Format.RAW_F2FS ->
                if (mode == ImageTool.DECODE || mode == ImageTool.PAYLOAD || mode == ImageTool.SUPER)
                    mismatch(if (mode == ImageTool.DECODE) R.string.selection_raw else R.string.selection_raw_wrong_tool,
                        ImageTool.ENCODE.takeIf { actualOrHint == null || actualOrHint > 0 && actualOrHint % 4096L == 0L })
            null -> error("Recognized image without a format")
        }
    }
}
