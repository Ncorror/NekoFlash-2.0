package ru.forum.adbfastboottool

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class FastbootVerifiedFetchTest {
    @Test fun implicitAndExplicitHexReturnAllBytesAcrossChunks() {
        val bytes = ByteArray(4096) { (it * 127 + it / 257).toByte() }
        for (size in listOf("00001000", "0x1000", "0X1000")) {
            val dir = Files.createTempDirectory("fetch").toFile()
            try {
                val target = dir.resolve("boot.img").apply { writeText("old") }
                val commands = mutableListOf<String>()
                assertTrue(FastbootFetchPolicy.saveVerified("boot", size, 1536, target, { false }, {}) { cmd, out, offset, total, count ->
                    commands += cmd
                    assertEquals(bytes.size.toLong(), total)
                    val fields = cmd.split(':')
                    val start = Integer.decode(fields[2]); val length = Integer.decode(fields[3])
                    assertEquals(offset, start.toLong()); assertEquals(count, length.toLong())
                    out.write(bytes, start, length); length.toLong()
                })
                assertArrayEquals(bytes, target.readBytes())
                assertEquals(listOf("fetch:boot:0x00000000:0x00000600",
                    "fetch:boot:0x00000600:0x00000600", "fetch:boot:0x00000c00:0x00000400"), commands)
            } finally { dir.deleteRecursively() }
        }
    }

    @Test fun badSizeOrIncompleteWireOrOutputPreservesOriginalBackup() {
        val dir = Files.createTempDirectory("fetch").toFile()
        try {
            val target = dir.resolve("boot.img").apply { writeText("previous good backup") }
            for (size in listOf(null, "bogus", "10z", "0x0X100", "8000000000000000", "0", "123 bytes")) {
                assertFalse(FastbootFetchPolicy.saveVerified("boot", size, null, target, { false }, {}) { _, _, _, _, _ ->
                    error("No wire request allowed with size=$size")
                })
            }
            for (reported in listOf(1L, 4096L, null)) {
                assertFalse(FastbootFetchPolicy.saveVerified("boot", "1000", null, target, { false }, {}) { cmd, out, _, _, _ ->
                    assertEquals("fetch:boot", cmd); out.write(42); reported
                })
                assertEquals("previous good backup", target.readText())
            }
        } finally { dir.deleteRecursively() }
    }
}
