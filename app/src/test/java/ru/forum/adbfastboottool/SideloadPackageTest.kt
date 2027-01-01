package ru.forum.adbfastboottool

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test

class SideloadPackageTest {
    private val marker = "META-INF/com/google/android/update-binary"
    private fun zip(vararg names: String, data: ByteArray = byteArrayOf(1, 2, 3)): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            z.setComment("signed OTA footer may follow")
            for (name in names) {
                z.putNextEntry(ZipEntry(name)); z.write(data); z.closeEntry()
            }
        }
        return out.toByteArray()
    }
    private fun memory(b: ByteArray) = object : FirmwareSource.Opened {
        override val sizeBytes = b.size.toLong()
        override fun readFullyAt(offset: Long, target: ByteArray) {
            b.copyInto(target, 0, offset.toInt(), offset.toInt() + target.size)
        }
        override fun close() {}
    }
    private fun check(b: ByteArray, name: String = "rom.ZIP", hint: Long? = null) =
        SideloadPackage.inspect(name, hint, memory(b))
    private fun reject(why: SideloadPackage.Problem, body: () -> Unit) =
        assertEquals(why, assertThrows(SideloadPackage.Invalid::class.java, body).problem)

    @Test fun recognizesLegacyCustomAndPayloadWithoutRequiringOtaMetadataOrSignature() {
        for (z in listOf(zip(marker), zip("META-INF/com/google/android/updater-script"),
                zip("META-INF/com/google/android/update-script"), zip("payload.bin", "payload_properties.txt"))) {
            assertEquals(z.size.toLong(), check(z).bytes)
            assertEquals(check(z), check(z))
        }
    }
    @Test fun rejectsApkIncludingRenamedAndHybridsAndRejectsUnrelatedArchives() {
        reject(SideloadPackage.Problem.APK) { check(zip(marker), "ROM.ApK") }
        reject(SideloadPackage.Problem.NAME) { check(zip(marker), "ROM") }
        reject(SideloadPackage.Problem.APK) { check(zip(marker, "AndroidManifest.xml", "classes.dex"), "fake.zip") }
        for (z in listOf(zip("photo.png"), zip("payload.bin"), zip("payload_properties.txt")))
            reject(SideloadPackage.Problem.NOT_UPDATE) { check(z) }
        reject(SideloadPackage.Problem.EMPTY) { check(zip(marker, data = byteArrayOf())) }
    }
    @Test fun validatesDeclaredLengthCentralAndLocalStructureNotJustPKPrefix() {
        val z = zip(marker)
        reject(SideloadPackage.Problem.CHANGED) { check(z, hint = z.size + 1L) }
        reject(SideloadPackage.Problem.INVALID) { check(z.copyOf(z.size - 1)) }
        reject(SideloadPackage.Problem.INVALID) { check(z.clone().also { it[0] = 0 }) }
        reject(SideloadPackage.Problem.INVALID) { check(z.clone().also { it[30] = 0 }) }
        val descriptor = (1..z.size - 4).first { z[it] == 80.toByte() && z[it+1] == 75.toByte() &&
            z[it+2] == 7.toByte() && z[it+3] == 8.toByte() }
        reject(SideloadPackage.Problem.INVALID) { check(z.clone().also { it[descriptor + 4] = it[descriptor + 4].inc() }) }
        val e = (1..z.size - 4).first { z[it] == 80.toByte() && z[it+1] == 75.toByte() &&
            z[it+2] == 1.toByte() && z[it+3] == 2.toByte() }
        reject(SideloadPackage.Problem.INVALID) { check(z.clone().also { it[e + 42] = 127 }) }
    }
    @Test fun changedDirectoryReceiptDetectsReplacedArchiveAndCancellationAbortsInspection() {
        assertNotEquals(check(zip(marker)), check(zip(marker, data = byteArrayOf(4, 5, 6))))
        var reads = 0
        assertThrows(CancellationException::class.java) {
            SideloadPackage.inspect("update.zip", null, memory(zip(marker))) {
                if (++reads == 3) throw CancellationException()
            }
        }
        assertEquals(3, reads)
    }
    @Test fun zip64DirectoryOffsetsAndPayloadSizesAboveFourGiBUseBoundedReads() {
        val name = marker.toByteArray()
        val payload = 0x1_0000_0004L
        fun buf(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
        val loc = buf(30 + name.size + 20).apply {
            putInt(0x04034b50); putShort(45); putShort(0); putShort(0); putInt(0); putInt(0)
            putInt(-1); putInt(-1); putShort(name.size.toShort()); putShort(20); put(name)
            putShort(1); putShort(16); putLong(payload); putLong(payload)
        }.array()
        val central = buf(46 + name.size + 20).apply {
            putInt(0x02014b50); putShort(45); putShort(45); putShort(0); putShort(0)
            putInt(0); putInt(0); putInt(-1); putInt(-1); putShort(name.size.toShort()); putShort(20)
            putShort(0); putShort(0); putShort(0); putInt(0); putInt(0); put(name)
            putShort(1); putShort(16); putLong(payload); putLong(payload)
        }.array()
        val cd = payload + loc.size
        val end = cd + central.size
        val trailer = buf(56 + 20 + 22).apply {
            putInt(0x06064b50); putLong(44); putShort(45); putShort(45); putInt(0); putInt(0)
            putLong(1); putLong(1); putLong(central.size.toLong()); putLong(cd)
            putInt(0x07064b50); putInt(0); putLong(end); putInt(1)
            putInt(0x06054b50); putShort(0); putShort(0); putShort(1); putShort(1)
            putInt(central.size); putInt(-1); putShort(0)
        }.array()
        val segments = listOf(0L to loc, cd to central, end to trailer)
        var read = 0L
        val file = object : FirmwareSource.Opened {
            override val sizeBytes = end + trailer.size
            override fun readFullyAt(offset: Long, target: ByteArray) {
                read += target.size
                for ((start, block) in segments) {
                    val lo = maxOf(offset, start); val hi = minOf(offset + target.size, start + block.size)
                    if (hi > lo) block.copyInto(target, (lo-offset).toInt(), (lo-start).toInt(), (hi-start).toInt())
                }
            }
            override fun close() {}
        }
        assertEquals(file.sizeBytes, SideloadPackage.inspect("ota.zip", file.sizeBytes, file).bytes)
        assertTrue("Should not scan/copy the 4 GiB payload", read < 100_000)
    }
}
