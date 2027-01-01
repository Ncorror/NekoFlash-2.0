package ru.forum.adbfastboottool

import org.junit.Assert.assertEquals
import org.junit.Test
import ru.forum.adbfastboottool.ConsoleSheetPolicy.Layout

class ConsoleSheetPolicyTest {
    @Test fun smallLandscapeKeyboardLeavesRoomForInputAndOutput() {
        // DEV 966 on API 34: only 100 px remain after adjustResize.
        assertEquals(0, ConsoleSheetPolicy.visibleBodyHeight(100, 68, 68))
        assertEquals(Layout.INLINE, ConsoleSheetPolicy.layout(100, 68, 160))
        assertEquals(52, ConsoleSheetPolicy.visibleBodyHeight(100, 0, 0) - 48)
    }

    @Test fun normalLayoutReturnsAsSoonAsTheKeyboardReleasesSpace() {
        assertEquals(Layout.FULL_HEIGHT, ConsoleSheetPolicy.layout(160, 68, 160))
        assertEquals(Layout.FULL_HEIGHT, ConsoleSheetPolicy.layout(227, 68, 160))
        assertEquals(Layout.DOCKED, ConsoleSheetPolicy.layout(228, 68, 160))
        assertEquals(Layout.DOCKED, ConsoleSheetPolicy.layout(480, 136, 320))
        assertEquals(Layout.INLINE, ConsoleSheetPolicy.layout(200, 136, 320))
    }
}
