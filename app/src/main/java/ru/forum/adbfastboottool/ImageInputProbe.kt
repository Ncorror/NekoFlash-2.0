package ru.forum.adbfastboottool

import java.io.BufferedInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Bounded preview for non-seekable SAF streams. A suggestion never authorizes conversion. */
internal object ImageInputProbe {
    class Mismatch(val detail: Int, val next: ImageTool? = null) : IOException()

    fun check(input: BufferedInputStream, mode: ImageTool, bytes: Long?) {
        val prefix = ByteArray(4100)
        val data = ByteBuffer.wrap(prefix).order(ByteOrder.LITTLE_ENDIAN)
        var used = 0
        fun have(size: Int): Boolean {
            while (used < size) {
                val n = input.read(prefix, used, size - used)
                if (n <= 0) return false
                used += n
            }
            return true
        }
        input.mark(prefix.size)
        try {
            if (!have(4)) {
                if (used == 0) throw Mismatch(R.string.selection_empty)
                throw IOException("truncated input")
            }
            when (data.getInt(0)) {
                0xed26ff3a.toInt() -> {
                    if (mode == ImageTool.ENCODE || mode == ImageTool.PAYLOAD) {
                        input.reset()
                        SparseHeader.expandedSize(input)
                        throw Mismatch(R.string.image_sparse_input, ImageTool.DECODE)
                    }
                    return // Sparse Super is valid input to the native LP reader.
                }
                0x04034b50, 0x06054b50 -> throw Mismatch(R.string.selection_zip)
                0x55417243 -> {
                    if (mode == ImageTool.PAYLOAD) return
                    if (!have(24)) throw IOException("truncated input")
                    val header = data.order(ByteOrder.BIG_ENDIAN)
                    if (header.getLong(4) != 2L || header.getLong(12) <= 0) throw IOException("invalid payload")
                    throw Mismatch(R.string.selection_payload, ImageTool.PAYLOAD)
                }
            }
            if (mode != ImageTool.DECODE) return
            val aligned = bytes != null && bytes > 0 && bytes % 4096L == 0L
            val boot = have(8) && String(prefix, 0, 8, Charsets.US_ASCII) in listOf("ANDROID!", "VNDRBOOT")
            if (aligned && boot) throw Mismatch(R.string.selection_raw, ImageTool.ENCODE)
            if (aligned && bytes != null && bytes >= 4100 && have(4100) && data.getInt(4096) == 0x616c4467)
                throw Mismatch(R.string.selection_super, ImageTool.SUPER)
            if (aligned) have(1082)
            val ext = used >= 1082 && (data.getShort(1080).toInt() and 0xffff) == 0xef53 &&
                data.getInt(1024) != 0 && data.getInt(1048) in 0..6
            val f2fs = used >= 1028 && data.getInt(1024) == 0xf2f52010.toInt()
            if (aligned && (ext || f2fs)) throw Mismatch(R.string.selection_raw, ImageTool.ENCODE)
        } finally {
            input.reset()
        }
    }
}
