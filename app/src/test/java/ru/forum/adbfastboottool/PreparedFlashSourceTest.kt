package ru.forum.adbfastboottool

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PreparedFlashSourceTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun alternatingProviderAndInPlaceWritesCannotChangeValidatedData() {
        val a = temp.newFile().also { it.writeText("alpha") }
        val b = temp.newFile().also { it.writeText("different size too") }
        val cache = temp.newFolder()
        var opens = 0
        PreparedFlashSource.prepare("provider", cache, 1024, 0, 5, {}) {
            FirmwareSource.WorkspaceFile(if (opens++ == 0) a else b).open()
        }.use { prepared ->
            a.writeText("other") // Same size, same inode.
            assertFalse(prepared.image.needsResparse)
            val sent = ByteArray(5)
            assertEquals(5, prepared.channel.read(ByteBuffer.wrap(sent), 0L))
            assertEquals("alpha", String(sent))
            assertEquals(1, opens)
            assertTrue(cache.listFiles()!!.isEmpty()) // Snapshot never hangs around after a crash.
        }
    }

    @Test fun cancellationAndBadSparseHeaderNeverYieldAPreparedSource() {
        val source = temp.newFile().also { it.writeBytes(byteArrayOf(0x3a, 0xff.toByte(), 0x26, 0xed.toByte())) }
        val cache = temp.newFolder()
        assertThrows(IllegalArgumentException::class.java) {
            PreparedFlashSource.prepare("bad", cache, null, 0, 4, {}) { FirmwareSource.WorkspaceFile(source).open() }
        }
        var checks = 0
        assertThrows(IllegalStateException::class.java) {
            PreparedFlashSource.prepare("cancel", cache, null, 0, 4, { check(++checks < 2) }) {
                FirmwareSource.WorkspaceFile(source).open()
            }
        }
        assertTrue(cache.listFiles()!!.isEmpty())
    }
}
