package ru.forum.adbfastboottool.candidate

import java.io.File
import java.util.concurrent.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import ru.forum.adbfastboottool.*
import ru.forum.adbfastboottool.engine.operation.*

class ReadHostTest {
    @get:Rule val folder = TemporaryFolder()
    private val pending = ConcurrentLinkedQueue<Runnable>()
    private val executor = Executor { pending.add(it) }
    private fun next() = pending.remove().run()
    private val log by lazy { File(folder.root, "events") }
    private fun start(probe: Probe = FixturePort, journal: OperationEventJournal = RetainedOperationEventJournal(log)) =
        ReadHost(journal, executor, executor, probe) {}.also {
            assertEquals(Admission.Busy, it.inspect())
            next()
        }

    @Test fun oneReadOneReceipt() {
        var calls = 0
        val host = start(object : Probe by FixturePort {
            override fun collectInventory(diagnostics: String) =
                FixturePort.collectInventory(diagnostics).also { calls++ }
        })
        val pool = Executors.newFixedThreadPool(2)
        try {
            val barrier = CyclicBarrier(2)
            val ui = pool.submit<Admission> { barrier.await(); host.inspect() }
            val cli = pool.submit<Admission> { barrier.await(); host.command(":inventory refresh") }
            val id = (ui.get(5, TimeUnit.SECONDS) as Admission.Accepted).id
            assertEquals(Admission.Accepted(id), cli.get(5, TimeUnit.SECONDS))
            next()
            assertEquals(1, calls)
            assertTrue(pending.isEmpty())
            assertEquals(id, host.state.id)
            assertEquals(Phase.DONE, host.state.phase)
            assertTrue(host.state.detail.contains("boot_a"))
            assertEquals(id, start().state.id)
        } finally { pool.shutdownNow() }
    }

    @Test fun lateDeviceResultIsDiscarded() {
        lateinit var host: ReadHost
        host = start(object : Probe by FixturePort {
            override fun collectInventory(diagnostics: String) =
                FixturePort.collectInventory(diagnostics).also { host.disconnect() }
        })
        host.inspect()
        next()
        assertEquals(Phase.STOPPING, host.state.phase)
        next()
        assertEquals(Phase.LOST, host.state.phase)
        assertTrue(host.state.detail.isEmpty())
        assertEquals(Admission.Invalid, host.inspect())
    }

    @Test fun hashAndReopenWithoutReplaying() {
        val host = start()
        host.digest({ OpenLocalHashFile("abc".byteInputStream(), null) }, {})
        assertEquals(Admission.Busy, host.inspect())
        next()
        assertEquals(Phase.DONE, host.state.phase)
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", host.state.detail)
        val old = start().state
        assertEquals(Phase.HISTORY, old.phase)
        assertTrue(old.detail.contains(host.state.detail))
        assertTrue(pending.isEmpty())
    }

    @Test fun shortDocumentFails() {
        val host = start()
        host.digest({ OpenLocalHashFile("abc".byteInputStream(), 4L) }, {})
        next()
        assertEquals(Phase.FAILED, host.state.phase)
        assertEquals("LENGTH_MISMATCH", host.state.detail)
    }

    @Test fun cancellationWaitsForBothWorkers() {
        val host = start()
        var stops = 0
        host.digest({ error("must not open") }, { stops++ })
        host.cancel()
        host.cancel()
        next()
        assertEquals(Admission.Busy, host.inspect())
        next()
        assertEquals(1, stops)
        assertEquals(Phase.CANCELLED, host.state.phase)
        assertTrue(host.inspect() is Admission.Accepted)
    }

    @Test fun interruptedReadIsOnlyHistory() {
        val ledger = OperationLedger(RetainedOperationEventJournal(log))
        assertTrue(ledger.beginRead(AttemptKey("read", "attempt", "session", 1L)))
        val host = start()
        assertEquals(Phase.HISTORY, host.state.phase)
        assertFalse(host.state.detail.contains("READ_COMPLETE"))
        assertTrue(pending.isEmpty())
    }

    @Test fun fullJournalNeverPublishesSuccess() {
        val host = start(journal = RetainedOperationEventJournal(log, FileOperationEventJournal.Limits(records = 1)))
        host.inspect()
        next()
        assertEquals(Phase.FAILED, host.state.phase)
    }

    @Test fun unknownCommandsNeverReachPort() {
        val host = start()
        assertEquals(Admission.Invalid, host.command(":inventory refresh; reboot"))
        assertTrue(pending.isEmpty())
    }
}
