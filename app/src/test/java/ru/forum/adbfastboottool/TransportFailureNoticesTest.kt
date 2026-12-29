package ru.forum.adbfastboottool

import org.junit.Assert.*
import org.junit.Test
import ru.forum.adbfastboottool.TransportFailureNotices.Action
import ru.forum.adbfastboottool.TransportFailureNotices.Cause
import ru.forum.adbfastboottool.TransportFailureNotices.Evidence
import ru.forum.adbfastboottool.TransportFailureNotices.Link

class TransportFailureNoticesTest {
    private val notices = TransportFailureNotices()
    private val lost = Cause(Link.WIFI_LOST)
    private val facts = Evidence(lost, completed = 1, total = 3, publicationUnconfirmed = true)

    @Test fun failedWaiterBeforeReaderCallbackKeepsPartialReceiptAndReportsOnlyOnce() {
        notices.start(1, "push", Action.TRANSFER)
        notices.failed("push", facts)
        val resolution = notices.finish("push", failed = true, cancelled = false)
        assertEquals(facts, resolution?.related)
        assertEquals(Action.TRANSFER, resolution?.action)
        assertNull(notices.observe(1, lost))
        assertNull(notices.observe(1, lost))
    }

    @Test fun callbackBeforeWireFailureBelongsToSameOperationOnly() {
        notices.start(1, "pull", Action.TRANSFER)
        assertNull(notices.observe(1, lost))
        notices.failed("pull", Evidence(lost))
        assertEquals(lost, notices.finish("pull", true, false)?.related?.cause)
        notices.start(2, "shell", Action.SHELL)
        assertNull(notices.observe(1, lost))
        assertNull(notices.finish("pull", false, false))
        assertNull(notices.finish("shell", false, false))
        assertEquals(lost, notices.observe(2, lost))
    }

    @Test fun independentlyFailedUserCommandAndReaderLossAreNotOneEvent() {
        notices.start(8, "shell", Action.SHELL)
        assertNull(notices.observe(8, lost))
        val r = notices.finish("shell", failed = true, cancelled = false)
        assertEquals(lost, r?.independent)
        assertNull(r?.related)
    }

    @Test fun successfulReceiptAndExplicitCtrlCRemainAuthoritative() {
        for (cancelled in listOf(false, true)) {
            val ledger = TransportFailureNotices()
            ledger.start(9, "job", Action.SHELL)
            ledger.observe(9, lost)
            val r = ledger.finish("job", false, cancelled)
            assertNull(r?.related)
            assertEquals(lost, r?.independent)
        }
    }

    @Test fun actualDetachOverridesProtocolGuessAndPreservesUnconfirmedCommand() {
        val usb = Cause(Link.USB_DETACHED)
        val fastboot = Cause(Link.FASTBOOT_STOPPED, commandUnconfirmed = true)
        notices.start(11, "job", Action.FASTBOOT)
        notices.observe(11, usb, detachCancelsOwner = true)
        notices.observe(11, fastboot)
        notices.failed("job", Evidence(fastboot, stepSummary = "A confirmed, B unresolved, C skipped"))
        val r = notices.finish("job", failed = false, cancelled = true)!!.related!!
        assertEquals(Cause(Link.USB_DETACHED, true), r.cause)
        assertEquals("A confirmed, B unresolved, C skipped", r.stepSummary)
    }

    @Test fun staleTaskCannotAssignErrorToNewerOperation() {
        notices.start(1, "old", Action.SHELL)
        notices.finish("old", false, false)
        notices.start(1, "new", Action.TRANSFER)
        notices.failed("old", facts)
        assertNull(notices.finish("new", false, false))
        assertEquals(lost, notices.observe(1, lost))
    }

    @Test fun alreadyCancelledJobIsNotReclassifiedAsPhysicalLoss() {
        notices.start(2, "local-stop", Action.SHELL)
        val usb = Cause(Link.USB_DETACHED)
        notices.observe(2, usb, detachCancelsOwner = false)
        assertEquals(usb, notices.finish("local-stop", false, true)?.independent)
    }
}
