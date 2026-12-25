package ru.forum.adbfastboottool

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 34])
class VtScreenTest {
    @Test fun splitUtf8CarriageReturnAndAlternateScreen() {
        val vt = VtScreen {}
        fun emit(s: String) = s.toByteArray().forEach { vt.append(byteArrayOf(it), 1) }
        emit("old\rПривет")
        assertEquals("Привет", vt.text())
        emit("\u001b[?1049h\u001b[Htop")
        assertEquals("top", vt.text())
        emit("\u001b[?1049l")
        assertEquals("Привет", vt.text())
    }

    @Test fun resizedCursorReportGoesToTheOwningPty() {
        val replies = StringBuilder()
        val vt = VtScreen { replies.append(String(it)) }
        vt.resize(VtScreen.Grid(42, 12, 9, 18))
        val bytes = "\u001b[99;99H\u001b[6n".toByteArray()
        vt.append(bytes, bytes.size)
        assertEquals("\u001b[12;42R", replies.toString())
    }
}
