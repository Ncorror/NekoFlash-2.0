package ru.forum.adbfastboottool

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SparseSuperIntegrityAndroidTest {
    @Test fun mergedFragmentsExtractAndFailClosedOnProviderReadError() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val dir = Files.createTempDirectory(app.cacheDir.toPath(), "sparse-proof-").toFile()
        try {
            val raw = ImageFixtures.superImage(dir).readBytes()
            val block = 4096
            val first = File(dir, "super.img.0")
            AndroidSparseImage.Writer(first, block, 16L).use {
                it.raw(raw, 8 * block)
                it.skip(8)
                it.finish()
            }
            AndroidSparseImage.Writer(File(dir, "super.img.1"), block, 16L).use {
                it.skip(8)
                it.raw(raw.copyOfRange(8 * block, raw.size))
                it.finish()
            }
            val cancellation = ImportCancellation()
            val parts = SuperParts.scan(first, cancellation::check)
            val task = ImageTask(ImageTool.SUPER, partitions = mapOf("vendor_a" to block.toLong()))
            fun extract(input: java.io.InputStream, staged: File) = input.use {
                task.run(app, it, staged, cancellation, {}) { _, _ -> }
            }
            val joined = parts.open(cancellation::check).use { it.readBytes() }
            val selected = File(dir, "vendor.img")
            assertEquals(block.toLong(), extract(parts.open(cancellation::check), selected))
            assertArrayEquals(raw.copyOfRange(11 * block, 12 * block), selected.readBytes())

            // The producer has supplied exactly one valid sparse image, but cannot
            // report true EOF. On a pipe, this must not become successful extraction.
            val unreadable = object : ByteArrayInputStream(joined) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (available() == 0) throw IOException("provider read failed")
                    return super.read(b, off, len)
                }
            }
            val out = File(dir, "failed.img")
            val error = runCatching { extract(unreadable, out) }.exceptionOrNull()
            assertTrue(error is IOException && error.message == "input read error")
            assertFalse(out.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
