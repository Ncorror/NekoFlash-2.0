package ru.forum.adbfastboottool

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ProtocolBoundaryTest {
    @Test fun partitionMetadataAndFetchUseTheSameRadix() {
        for (size in listOf("1000", "0X1000", "10000abc", "100000000")) {
            val snapshot = FastbootGetVarAllParser.parse(listOf("INFOpartition-size:boot: $size"))
            assertEquals(FastbootHostSyntax.hexSize(size), requireNotNull(snapshot.partition("boot")?.sizeBytes))
        }
        assertEquals(0L, requireNotNull(FastbootHostSyntax.partitionBytes("0000")))
        assertThrows(IllegalArgumentException::class.java) { FastbootHostSyntax.hexSize("0000") }
        for (bad in listOf(null, "0x", "1000 bytes", "-1", "+1", "8000000000000000"))
            assertNull(FastbootHostSyntax.partitionBytes(bad))
        assertEquals(1000L, requireNotNull(FastbootGetVarAllParser.parseSizeValue("1000")))
    }

    @Test fun adbWireLayoutKeepsHighBitsAndDoesNotRepairBadMagic() {
        val cmd = 0xff123456L
        val expected = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(cmd.toInt()).putInt(-1).putInt(2).putInt(65536).putInt(-3).putInt(cmd.inv().toInt()).array()
        val actual = ByteArray(24)
        AdbHeader.encode(actual, cmd, -1, 2, 65536, -3)
        assertArrayEquals(expected, actual)
        assertEquals(AdbHeader(cmd, -1, 2, 65536, -3, cmd.inv().toInt()), AdbHeader.decode(actual))
        actual[20] = 0
        assertNotEquals(cmd.inv().toInt(), AdbHeader.decode(actual).magic)
    }

    @Test fun hostFlagsNeverReinterpretRawArguments() {
        val messages = mutableListOf<Int>()
        val parser = FastbootOptionParser { id, _ -> messages.add(id) }
        fun parse(input: String) = parser.parse(FastbootCommandLine.tokenize(input))
        val request = requireNotNull(parse("-s A -S2M --slot=_B raw oem 'a b' --wipe"))
        assertEquals("b", request.slot)
        assertEquals("A", request.serial)
        assertEquals(2L shl 20, requireNotNull(request.sparseLimit))
        assertEquals("raw oem 'a b' --wipe", request.wireCommand)
        assertFalse(request.wipe)
        assertNull(parse("-s A -s B getvar product"))
        assertEquals(listOf(R.string.notice_serial_conflict), messages)
    }
}
