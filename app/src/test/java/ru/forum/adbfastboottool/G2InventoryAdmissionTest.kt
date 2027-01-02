package ru.forum.adbfastboottool

import android.app.Application
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Looper
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import ru.forum.adbfastboottool.device.FastbootInventoryReader
import ru.forum.adbfastboottool.engine.operation.OperationLedger
import ru.forum.adbfastboottool.engine.operation.OperationResult
import ru.forum.adbfastboottool.engine.operation.OperationFact
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** Real VM / service reservation and protocol, scripted USB only. No physical target. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [P1IndependentFastbootWireTest.Peer::class])
class G2InventoryAdmissionTest {
    private lateinit var vm: DeviceViewModel
    private lateinit var peer: P1IndependentFastbootWireTest.Peer

    @Before fun bindReadOnlyPeer() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        val app: Application = RuntimeEnvironment.getApplication()
        vm = DeviceSessionStore.get(app)
        val protocol = FastbootProtocol(app.getSystemService(UsbManager::class.java),
            Shadow.newInstanceOf(UsbDevice::class.java), {})
        val connection = Shadow.newInstanceOf(UsbDeviceConnection::class.java)
        fun endpoint(address: Int): UsbEndpoint = ReflectionHelpers.callConstructor(UsbEndpoint::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType, address),
            ClassParameter.from(Int::class.javaPrimitiveType, UsbConstants.USB_ENDPOINT_XFER_BULK),
            ClassParameter.from(Int::class.javaPrimitiveType, 64),
            ClassParameter.from(Int::class.javaPrimitiveType, 0))
        ReflectionHelpers.setField(protocol, "connection", connection)
        ReflectionHelpers.setField(protocol, "endpointIn", endpoint(0x81))
        ReflectionHelpers.setField(protocol, "endpointOut", endpoint(1))
        ReflectionHelpers.setField(protocol, "fastbootInterface", Shadow.newInstanceOf(UsbInterface::class.java))
        ReflectionHelpers.setField(protocol, "sessionState", FastbootProtocol.SessionState.IDLE)
        peer = Shadow.extract(connection)
        // Reject any unlisted command. No scripted peer mutation branch is reachable.
        peer.inventoryReplies = emptyMap()
        vm.bindSyntheticFastboot(protocol)
    }

    private fun task(): ServiceOwnedOperation =
        requireNotNull(ReflectionHelpers.getField<ServiceOwnedOperation?>(vm, "activeServiceOperation"))

    private fun await(task: ServiceOwnedOperation) {
        // The real IO worker posts its guarded inventory delivery to the real paused Main.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (!task.finished.isCompleted && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.yield()
        }
        assertTrue("Service did not finish and release the reservation", task.finished.isCompleted)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After fun retire() {
        vm.clearSyntheticTransport()
        DeviceSessionStore.viewModelStore.clear()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun cancelBeforeForegroundAckHoldsReservationUntilFinalCheckpointDrains() {
        assertTrue(vm.refreshFastbootDiagnostics())
        val first = task()
        // Both G2 read types share admission before a local document can be opened.
        assertFalse(vm.startLocalFileHash(android.net.Uri.parse("content://fixture/not-opened"), null))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blocker = DeviceSessionStore.checkpointWriter.submit {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            vm.cancelActiveOperation()
            assertTrue("lazy execution is cancelled without ever touching the wire", first.job.isCompleted)
            assertFalse("job completion must not release a draining reservation", first.finished.isCompleted)
            assertFalse(first.acknowledgeForeground())
            assertFalse(vm.withTerminalCommand("FASTBOOT") { vm.refreshFastbootDiagnostics() })
            assertTrue(peer.commands.isEmpty())
        } finally {
            release.countDown()
            blocker.get(5, TimeUnit.SECONDS)
            await(first)
        }
        assertTrue(vm.withTerminalCommand("FASTBOOT") { vm.refreshFastbootDiagnostics() })
        val next = task()
        try {
            assertNotEquals(first.id, next.id)
            assertFalse("stale task cannot be acknowledged after the next admission", first.acknowledgeForeground())
            assertFalse(next.job.isActive)
            assertTrue(peer.commands.isEmpty())
        } finally {
            vm.cancelActiveOperation()
            await(next)
        }
    }

    @Test fun unusableEvidenceDestinationRejectsBeforeFirstReadWithoutDroppingLease() {
        val app: Application = RuntimeEnvironment.getApplication()
        val key = vm.syntheticGeneration()
        val bound = requireNotNull(vm.fastbootProtocol)
        // The legacy UI checkpoint remains writable. A nonempty directory at ONLY the evidence
        // filename gives deterministic EISDIR independent of uid and filesystem capacity.
        val obstruction = File(app.filesDir, "execution-state/g2-inventory.events")
        check(obstruction.mkdirs())
        val sentinel = File(obstruction, "keep").apply { writeText("fixture") }
        val started = vm.refreshFastbootDiagnostics()
        assertTrue("Foreground admission is distinct from actually starting device I/O", started)
        val admitted = task()
        try {
            assertTrue(admitted.acknowledgeForeground())
            await(admitted)
            assertEquals(PersistedOperationPhase.FAILED, vm.lastPersistedOperation(admitted.id)?.phase)
            assertNull(vm.currentFastbootPartitionInventory())
            assertTrue("Failed write-ahead evidence must prevent every USB query", peer.commands.isEmpty())
            assertSame(bound, vm.fastbootProtocol)
            assertEquals(key, vm.syntheticGeneration())
            assertTrue(bound.isConnected)
            assertTrue(vm.runWorkspaceMaintenanceIfIdle {})
        } finally {
            check(sentinel.delete())
            check(obstruction.delete())
        }
        // Repair of a pre-write failure is not an implicit retry. An explicit fresh operation
        // must, however, work on the *same* transport without restarting the VM or the app.
        peer.inventoryReplies = listOf("product", "current-slot", "slot-count", "slot-suffix", "unlocked",
            "secure", "serialno", "version-bootloader", "anti", "is-userspace", "super-partition-name",
            "snapshot-update-status", "max-download-size", "max-fetch-size").associate {
            "getvar:$it" to listOf(if (it == "anti") "OKAY0" else "FAILunsupported")
        } + ("getvar:all" to listOf("INFOpartition-size:boot: 100000000", "INFOpartition-type:boot: raw",
            "INFOis-logical:boot: no", "INFOhas-slot:boot: no", "OKAY"))
        assertTrue(peer.commands.isEmpty())
        assertTrue(vm.refreshFastbootDiagnostics())
        val next = task()
        assertTrue(next.acknowledgeForeground())
        await(next)
        assertNotEquals(admitted.id, next.id)
        assertSame(bound, vm.fastbootProtocol)
        assertEquals(1, peer.commands.count { it == "getvar:all" })
        assertEquals(4294967296L, vm.currentFastbootPartitionInventory()?.partition("boot")?.sizeBytes)
        assertEquals(PersistedOperationPhase.SUCCESS, vm.lastPersistedOperation(next.id)?.phase)
    }
}

/** Actual competing writer, at a deterministic point before the very first port call. */
class InventoryEvidenceCancellationRaceTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun cancellationCommittedBetweenLivenessCheckAndItemStart_doesNotPoisonNextAttempt() {
        val journal = FileOperationEventJournal(File(tmp.root, "evidence"))
        val adapter = InventoryOperationEvidence(journal)
        val count = AtomicInteger()
        val port = object : FastbootInventoryReader.Port<String> {
            override fun refreshDiagnostics() = "fixture".also { count.incrementAndGet() }
            override fun collectInventory(diagnostics: String): FastbootPartitionInventory.Snapshot? = null
            override fun transportHealthy() = true
        }
        val executor = Executors.newSingleThreadExecutor()
        var checked = false
        try {
            try {
                adapter.read("old", "session", 1, { true }, {
                    if (!checked) {
                        // This successful liveness check is immediately made stale before ITEM_STARTED.
                        checked = true
                        executor.submit { adapter.recordCancelRequest("old") }.get(5, TimeUnit.SECONDS)
                    } else throw CancellationException("user interrupt")
                }, port)
                fail("cancelled attempt returned normally")
            } catch (_: CancellationException) { /* expected, not a storage error */ }
            assertEquals(0, count.get())
            val cancelled = OperationLedger.recover(journal).snapshot
            assertEquals(OperationResult.CANCELLED, cancelled?.outcome)
            assertFalse(OperationFact.ITEM_STARTED in requireNotNull(cancelled).items.single().facts)
            // A new explicit read on the same connection must reach the actual port. No service restart.
            var lateCancelSent = false
            val next = adapter.read("next", "session", 1, { true }, {
                if (!lateCancelSent) {
                    lateCancelSent = true
                    // Simulate the old checkpoint callback finally getting its turn *after*
                    // the replacement has been admitted on the very same lease/generation.
                    executor.submit { adapter.recordCancelRequest("old") }.get(5, TimeUnit.SECONDS)
                }
            }, port)
            assertTrue(lateCancelSent)
            assertEquals(FastbootInventoryReader.Status.UNAVAILABLE, next.status)
            assertEquals(1, count.get())
            val latest = requireNotNull(OperationLedger.recover(journal).snapshot)
            assertEquals("next", latest.key.operationId)
            assertFalse("Late old cancellation must not mark the new operation", latest.cancelRequested)
        } finally {
            executor.shutdownNow()
        }
    }
}
