package ru.forum.adbfastboottool

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Preview only. The native decoder checks the complete stream again at conversion time. */
internal object SparseHeader {
    fun outputName(name: String) = WorkspaceImportNaming.sanitizeImportedFileName(
        name.substringBeforeLast('.').ifBlank { "image" } + "_raw.img"
    )

    fun expandedSize(input: InputStream): Long {
        val bytes = ByteArray(28)
        try {
            DataInputStream(input).readFully(bytes)
        } catch (_: EOFException) {
            throw IOException("truncated sparse image")
        }
        val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        fun u16() = header.short.toInt() and 0xffff
        fun u32() = header.int.toLong() and 0xffff_ffffL
        if (u32() != 0xed26ff3aL || u16() != 1) throw IOException("expected Android sparse v1")
        u16()
        val fileSize = u16()
        val chunkSize = u16()
        val block = u32()
        val blocks = u32()
        if (fileSize < 28 || chunkSize < 12 || block == 0L || block % 4 != 0L ||
            blocks == 0L || u32() == 0L || blocks > Long.MAX_VALUE / block) {
            throw IOException("invalid sparse header")
        }
        return block * blocks
    }
}
