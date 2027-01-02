package ru.forum.adbfastboottool

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class ImageInputProbeTest {
    private val probe = ImageInputProbe

    private fun sparse(blocks: Int = 2): ByteArray = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(0xed26ff3a.toInt()).putShort(1).putShort(0).putShort(28).putShort(12)
        .putInt(4096).putInt(blocks).putInt(1).putInt(0)
        .putShort(0xcac2.toShort()).putShort(0).putInt(blocks).putInt(16).putInt(0).array()

    private fun payload(): ByteArray = ByteBuffer.allocate(29).put("CrAU".toByteArray())
        .putLong(2).putLong(3).putInt(2).put(byteArrayOf(8, 1, 0, 0, 0)).array()

    private fun mismatch(bytes: ByteArray, tool: ImageTool, length: Long? = bytes.size.toLong()): ImageInputProbe.Mismatch {
        val stream = bytes.inputStream().buffered()
        val error = assertThrows(ImageInputProbe.Mismatch::class.java) { probe.check(stream, tool, length) }
        assertArrayEquals(bytes, stream.readBytes())
        return error
    }

    @Test fun unknownAlignedRawIsNotSuggestedAndEmptyIsDistinct() {
        val unknown = ByteArray(8192)
        val stream = unknown.inputStream().buffered()
        assertEquals(ImageInputProbe.Finding(ImageInputProbe.Status.UNKNOWN), probe.inspect(stream, 8192L))
        probe.check(stream, ImageTool.ENCODE, 8192L)
        assertArrayEquals(unknown, stream.readBytes())
        assertEquals(ImageInputProbe.Status.EMPTY, mismatch(byteArrayOf(), ImageTool.ENCODE).finding?.status)
        val short = mismatch(byteArrayOf(1, 2), ImageTool.ENCODE, null)
        assertEquals(ImageInputProbe.Status.TRUNCATED, short.finding?.status)
        assertNull(short.next)
    }

    @Test fun sparseRoutingKeepsPrefixAndDoesNotConfirmTruncatedOrUnsupported() {
        val good = sparse(1_310_720) // 5 GiB expanded, only 44 bytes of stored data.
        assertEquals(ImageTool.DECODE, mismatch(good, ImageTool.ENCODE).next)
        val inSuper = good.inputStream().buffered()
        probe.check(inSuper, ImageTool.SUPER, null)
        assertArrayEquals(good, inSuper.readBytes())
        val bad = mismatch(good.copyOf(28), ImageTool.ENCODE)
        assertEquals(ImageInputProbe.Status.TRUNCATED, bad.finding?.status)
        assertNull(bad.next)
        val future = good.copyOf().also { it[4] = 2 }
        assertEquals(ImageInputProbe.Status.UNSUPPORTED, mismatch(future, ImageTool.DECODE).finding?.status)
        val corrupt = good.copyOf().also { it[36] = 15 }
        assertEquals(ImageInputProbe.Status.DAMAGED, mismatch(corrupt, ImageTool.DECODE).finding?.status)
        assertEquals(ImageInputProbe.Status.TRUNCATED, mismatch(good.copyOf(40), ImageTool.ENCODE, null).finding?.status)
    }

    @Test fun payloadHeaderChecksAlsoApplyInsidePayloadModeAndCountUnsignedSignature() {
        val ota = payload()
        assertEquals(ImageTool.PAYLOAD, mismatch(ota, ImageTool.SUPER).next)
        val accepted = ota.inputStream().buffered()
        probe.check(accepted, ImageTool.PAYLOAD, 7L shl 30)
        assertArrayEquals(ota, accepted.readBytes())
        val noManifest = ota.copyOf(24)
        val error = mismatch(noManifest, ImageTool.PAYLOAD)
        assertEquals(ImageInputProbe.Status.TRUNCATED, error.finding?.status)
        assertNull(error.next)
        assertEquals(ImageInputProbe.Status.TRUNCATED, mismatch(noManifest, ImageTool.PAYLOAD, null).finding?.status)
        val oversizedSignature = ota.copyOf().also { ByteBuffer.wrap(it).putInt(20, -1) }
        assertEquals(ImageInputProbe.Status.TRUNCATED, mismatch(oversizedSignature, ImageTool.PAYLOAD).finding?.status)
    }

    @Test fun contentEvidenceEnablesSuggestionWithoutReportedLengthButIncompatibleLengthDoesNot() {
        val ext = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(1024, 17).putInt(1028, 2).putShort(1080, 0xef53.toShort()).array()
        assertEquals(ImageTool.ENCODE, mismatch(ext, ImageTool.DECODE, null).next)
        assertNull(mismatch(ext, ImageTool.DECODE, 8191L).next)
        assertNull(mismatch(ext.copyOf(1082), ImageTool.DECODE, null).next)
        val rawSuper = ByteBuffer.allocate(16384).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(4096, 0x616c4467).putInt(4100, 52).putInt(4136, 1024).putInt(4140, 2).array()
        assertEquals(ImageTool.SUPER, mismatch(rawSuper, ImageTool.DECODE).next)
        val marker = rawSuper.copyOf().also { ByteBuffer.wrap(it).putInt(4100, 0) }
        assertNull(mismatch(marker, ImageTool.DECODE).next)
        assertEquals(ImageInputProbe.Status.DAMAGED, mismatch(marker, ImageTool.DECODE).finding?.status)
        val zipBytes = java.io.ByteArrayOutputStream().also { data ->
            java.util.zip.ZipOutputStream(data).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("test.txt")); zip.write(byteArrayOf(1)); zip.closeEntry()
            }
        }.toByteArray()
        assertEquals(ImageInputProbe.Format.ZIP, mismatch(zipBytes, ImageTool.DECODE).finding?.format)
        assertNull(mismatch(zipBytes, ImageTool.DECODE).next)
    }

    @Test fun fragmentedNonSeekableStreamCanBeCancelledAndRewound() {
        val bytes = sparse()
        var cursor = 0
        val source = object : InputStream() {
            override fun read(): Int = if (cursor < bytes.size) bytes[cursor++].toInt() and 0xff else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (cursor == bytes.size) return -1
                val count = minOf(bytes.size - cursor, len, 2)
                bytes.copyInto(b, off, cursor, cursor + count)
                cursor += count
                return count
            }
        }
        val stream = source.buffered(2)
        assertThrows(CancellationException::class.java) {
            probe.inspect(stream, null, { if (cursor >= 8) throw CancellationException("cancel probe") })
        }
        assertEquals(8, cursor)
        assertEquals(ImageInputProbe.Status.RECOGNIZED, probe.inspect(stream, null).status)
        assertArrayEquals(bytes, stream.readBytes())
    }

    @Test fun failedResetDoesNotMaskProviderException() {
        val provider = IOException("provider failed")
        val reset = IOException("reset failed")
        val stream = object : BufferedInputStream(ByteArray(0).inputStream()) {
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw provider
            override fun reset() { throw reset }
        }
        assertSame(provider, assertThrows(IOException::class.java) { probe.inspect(stream, null) })
        assertEquals(listOf(reset), provider.suppressed.toList())
    }
}
