package ru.forum.adbfastboottool

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class ImageInputProbeTest {
    private fun mismatch(bytes: ByteArray, mode: ImageTool): ImageInputProbe.Mismatch {
        val stream = bytes.inputStream().buffered()
        val failure = assertThrows(ImageInputProbe.Mismatch::class.java) {
            ImageInputProbe.check(stream, mode, bytes.size.toLong())
        }
        assertArrayEquals(bytes, stream.readBytes())
        return failure
    }

    @Test fun unknownAlignedInputHasNoAutomaticRawSuggestion() {
        val bytes = ByteArray(8192)
        val stream = bytes.inputStream().buffered()
        ImageInputProbe.check(stream, ImageTool.DECODE, 8192L)
        assertThrows(IOException::class.java) { SparseHeader.expandedSize(stream) }
        assertNull(mismatch("PK\u0003\u0004".toByteArray(), ImageTool.DECODE).next)
        assertNull(mismatch(byteArrayOf(), ImageTool.ENCODE).next)
    }

    @Test fun sparseBeforeAlignmentAndNoRedirectForBrokenHeader() {
        val header = ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0xed26ff3a.toInt()).putShort(1).putShort(0).putShort(28).putShort(12)
            .putInt(4096).putInt(2).putInt(1).putInt(0).array()
        assertEquals(ImageTool.DECODE, mismatch(header, ImageTool.ENCODE).next)
        assertThrows(IOException::class.java) {
            ImageInputProbe.check(header.copyOf(8).inputStream().buffered(), ImageTool.ENCODE, 8L)
        }.also { assertEquals("truncated sparse image", it.message) }
        val stream = header.inputStream().buffered()
        ImageInputProbe.check(stream, ImageTool.SUPER, null)
        assertArrayEquals(header, stream.readBytes())
    }

    @Test fun knownFormatsOfferReinspectionOnly() {
        val ext = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(1024, 17).putShort(1080, 0xef53.toShort()).array()
        assertEquals(ImageTool.ENCODE, mismatch(ext, ImageTool.DECODE).next)
        val superImage = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(4096, 0x616c4467).array()
        assertEquals(ImageTool.SUPER, mismatch(superImage, ImageTool.DECODE).next)
        val ota = ByteBuffer.allocate(24).put("CrAU".toByteArray()).putLong(2).putLong(100).array()
        assertEquals(ImageTool.PAYLOAD, mismatch(ota, ImageTool.SUPER).next)
    }
}
