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

    @Test fun failedSecondOperationOnSameTransportKeepsItsOwnPartialReceipt() {
        val lostUsb = Cause(Link.USB_ADB_STOPPED)
        notices.start(15, "first", Action.TRANSFER)
        notices.failed("first", Evidence(lostUsb))
        assertEquals(lostUsb, notices.finish("first", true, false)?.related?.cause)
        notices.start(15, "second", Action.TRANSFER)
        assertNull(notices.observe(15, lostUsb)) // Late first callback.
        val other = Evidence(Cause(Link.USB_OUT_UNCONFIRMED), 2, 4)
        notices.failed("second", other)
        assertEquals(other, notices.finish("second", true, false)?.related)
    }

    @Test fun independentUsbOutFailuresDoNotConsumeLaterPhysicalUnplug() {
        val out = Cause(Link.USB_OUT_UNCONFIRMED)
        for (i in 0..1) {
            val id = "write$i"
            notices.start(16, id, Action.TRANSFER)
            notices.failed(id, Evidence(out, i, 3))
            assertEquals(i, notices.finish(id, true, false)?.related?.completed)
        }
        val unplug = Cause(Link.USB_DETACHED)
        assertEquals(unplug, notices.observe(16, unplug))
        assertNull(notices.observe(16, unplug))
    }

    @Test fun shellExitZeroOrLaterIndependentExitNeverTurnsLostBootloaderReceiptIntoSuccess() {
        for (exit in listOf(0, 17)) {
            val receipt = ScriptTransportReceipt()
            assertNull(receipt.atExit(exit) { "exit $it" })
            val first = Evidence(Cause(Link.FASTBOOT_STOPPED, true), stepSummary = "A confirmed; B unresolved.")
            receipt.record(first)
            receipt.record(Evidence(Cause(Link.USB_DETACHED)))
            val evidence = requireNotNull(receipt.atExit(exit) { "Script exit $it." })
            assertEquals(first.cause, evidence.cause)
            assertEquals("A confirmed; B unresolved. Script exit $exit.", evidence.stepSummary)
        }
    }
}
