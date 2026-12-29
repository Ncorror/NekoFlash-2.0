package ru.forum.adbfastboottool

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class UsbDisconnectTransitionTest {
    @Test fun queuedOldDisconnectCannotTouchNewTransport() = runBlocking {
        var generation = 1L
        val delayed: suspend () -> Unit = {
            disconnectIfLatest(1, { generation }, { error("closed new transport") }, { error("posted NONE") })
        }
        generation = 2L // new connect enters mutex first
        delayed()
    }
    @Test fun reconnectDuringDrainOwnsNextPublishedState() = runBlocking {
        var generation = 1L
        var publications = 0
        disconnectIfLatest(1, { generation }, { generation++; true }, { publications++ })
        assertEquals(0, publications)
        disconnectIfLatest(2, { generation }, { true }, { publications++ })
        assertEquals(1, publications)
    }
}
