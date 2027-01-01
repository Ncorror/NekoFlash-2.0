package ru.forum.adbfastboottool

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SparseHeaderTest {
    private fun header(block: Int, count: Int) = ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(0xed26ff3a.toInt()).putShort(1).putShort(0).putShort(32).putShort(16)
        .putInt(block).putInt(count).putInt(1).putInt(0).array().inputStream()

    @Test fun previewReadsOnlyFixedHeaderAndPreservesLargeSizes() {
        assertEquals(536870912L, SparseHeader.expandedSize(header(4096, 131072)))
        assertEquals(4294971392L, SparseHeader.expandedSize(header(4096, 1048577)))
        assertEquals("system.ext4_raw.img", SparseHeader.outputName("system.ext4.img"))
    }

    @Test fun rejectsShortHeadersInvalidBlocksAndUnsignedOverflow() {
        assertThrows(IOException::class.java) { SparseHeader.expandedSize(ByteArray(27).inputStream()) }
        assertThrows(IOException::class.java) { SparseHeader.expandedSize(header(0, 1)) }
        assertThrows(IOException::class.java) { SparseHeader.expandedSize(header(-4, -1)) }
    }
}
