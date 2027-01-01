package ru.forum.adbfastboottool

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AdbPullCursorAndroidTest {
    @Test fun canSyncAndAtomicallyAdvanceResumeCursorOnAndroidExternalStorage() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(requireNotNull(ctx.getExternalFilesDir(null)).toPath(), "pull-cursor-").toFile()
        try {
            val part = File(root, "fixture.part")
            val unit = 256L * 1024
            val size = 8 * unit
            RandomAccessFile(part, "rw").use { file ->
                val cursor = AdbPullCursor(part, size)
                assertEquals(0L, cursor.recover(file.length()))
                file.setLength(unit)
                file.fd.sync()
                cursor.persist(unit)
                file.setLength(3 * unit) // process lost while writing a later range
                file.fd.sync()
            }
            RandomAccessFile(part, "rw").use { file ->
                val cursor = AdbPullCursor(part, size)
                val safe = cursor.recover(file.length())
                assertEquals(unit, safe)
                file.setLength(safe)
                file.fd.sync()
                cursor.clear()
            }
            assertEquals(unit, part.length())
            assertEquals(listOf("fixture.part"), root.list()!!.toList())
        } finally { root.deleteRecursively() }
    }
}
