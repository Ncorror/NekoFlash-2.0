package ru.forum.adbfastboottool

import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class SideloadPacketWaitTest {
    @Test fun liveRecoveryPausesForElevenSecondsThenSuppliesTheNextRequest() {
        var clock = 0L
        val packet = SideloadPacketWait.await(SideloadPacketWait.Phase.RECOVERY_REQUEST,
            { false }, { false }, { clock }) { slice ->
            clock += slice * 1_000_000L
            if (clock >= 11_000_000_000L) "00000001" else null
        }
        assertEquals("00000001", packet)
    }

    @Test fun trueSilenceDeadlineIsNotACloseOrSuccessfulVerification() {
        for (phase in SideloadPacketWait.Phase.values()) {
            var clock = 0L
            assertThrows(SideloadPacketWait.Expired::class.java) {
                SideloadPacketWait.await<Unit>(phase, { false }, { false }, { clock }) {
                    clock += it * 1_000_000L; null
                }
            }
            assertEquals(phase.budgetMs * 1_000_000L, clock)
        }
    }

    @Test fun repeatedPacketsDoNotExtendTheWholeSessionBudget() {
        var clock = SideloadPacketWait.sessionBudgetNs - 2_000_000L
        assertThrows(SideloadPacketWait.SessionExpired::class.java) {
            SideloadPacketWait.await<Unit>(SideloadPacketWait.Phase.RECOVERY_REQUEST, { false }, { false },
                { clock }, sessionStartNs = 0L) {
                assertEquals(2, it)
                clock += it * 1_000_000L
                null
            }
        }
    }

    @Test fun detachCancelAndQueuedEvidenceAfterDisconnectHaveDistinctOutcomes() {
        val phase = SideloadPacketWait.Phase.RECOVERY_REQUEST
        assertThrows(CancellationException::class.java) {
            SideloadPacketWait.await<Unit>(phase, { true }, { false }) { fail("Unexpected read"); null }
        }
        assertThrows(SideloadPacketWait.Disconnected::class.java) {
            SideloadPacketWait.await<Unit>(phase, { true }, { true }) { assertEquals(0, it); null }
        }
        assertEquals("DONEDONE", SideloadPacketWait.await(phase, { true }, { true }) { "DONEDONE" })
    }
}
