package ru.forum.adbfastboottool

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Build
import android.os.Looper
import androidx.lifecycle.MutableLiveData
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import org.robolectric.annotation.Config
import java.util.UUID
import java.io.File
import java.net.Socket
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Framework lifecycle simulation; no claim of physical USB or OEM power-manager coverage. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 34])
class ForegroundServiceLifecycleTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private fun intent(task: ServiceOwnedOperation) = Intent(app, FlashOperationService::class.java)
        .putExtra("operation_id", task.id)
    private fun operation(id: String = UUID.randomUUID().toString(), body: () -> Unit) = ServiceOwnedOperation(
        id, "flash", "boot.img", true, {},
        { task, _ -> FlashOperationService.complete(task.id) }
    ) { body() }

    /**
     * Exercise service lifecycle independently of USB admission. Robolectric
     * has no real USB device to authorize; injecting an admitted task into the
     * real service is what the lifecycle tests have always intended to test.
     */
    private fun seededState(session: DeviceViewModel, record: PersistedOperation) {
        val field = DeviceViewModel::class.java.getDeclaredField("persistedOperation")
        field.isAccessible = true
        field.set(session, record)
    }
    private fun awaitFinished(task: ServiceOwnedOperation) = runBlocking {
        withTimeout(5000) { task.finished.await() }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Suppress("DEPRECATION") // API 26 has no PermissionInfo.getProtection().
    @Before fun grantMergedSignaturePermissionInSimulator() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        if (Build.VERSION.SDK_INT < 33) {
            // Robolectric #9124: the simulator does not grant this merged
            // AndroidX signature permission automatically on API 26–32.
            // Verify the production manifest first; never hide a missing entry.
            val permission = "${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
            val info = app.packageManager.getPermissionInfo(permission, 0)
            assertEquals(PermissionInfo.PROTECTION_SIGNATURE,
                info.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE)
            assertTrue(app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
                .requestedPermissions.orEmpty().contains(permission))
            shadowOf(app).grantPermissions(permission)
        }
    }

    @After fun clearSession() {
        DeviceSessionStore.viewModelStore.clear()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun startupRecoveryIsQueuedAndCannotOverwriteNewerWork() {
        val writer = DeviceSessionStore.checkpointWriter
        writer.barrier()
        val store = OperationRecoveryStore(File(app.filesDir, "execution-state"))
        val old = PersistedOperation("old", "old", "sending", 1L, 30, PersistedOperationPhase.RUNNING)
        val newer = old.copy(id = "new", title = "new", phase = PersistedOperationPhase.PREPARING)
        store.writeOperation(old)
        val release = CountDownLatch(1)
        val held = writer.submit { check(release.await(10, TimeUnit.SECONDS)) }
        val vm = try {
            DeviceSessionStore.get(app).also {
                assertNull(it.lastPersistedOperation(old.id))
                assertEquals(old, store.readOperation())
                seededState(it, newer)
                writer.submit { store.writeOperation(newer) }
            }
        } finally {
            release.countDown()
        }
        held.get()
        writer.barrier()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(newer, store.readOperation())
        assertEquals(newer, vm.lastPersistedOperation(newer.id))
        assertNull(vm.operationProgress.value)
    }

    @Test fun startupTransitionIsDurableBeforeSingleNotice() {
        val store = OperationRecoveryStore(File(app.filesDir, "execution-state"))
        store.writeOperation(PersistedOperation("old", "old", "sending", 1L, 30, PersistedOperationPhase.RUNNING))
        val vm = DeviceSessionStore.get(app)
        DeviceSessionStore.checkpointWriter.barrier()
        assertEquals(PersistedOperationPhase.INTERRUPTED, store.readOperation()?.phase)
        shadowOf(Looper.getMainLooper()).idle()
        val progress = requireNotNull(vm.operationProgress.value)
        assertEquals(DeviceViewModel.OperationOutcomeKind.INTERRUPTED, progress.outcome)
        assertTrue(vm.takeRestartNotice(progress))
        assertFalse(vm.takeRestartNotice(progress))
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun connectionStaysForegroundWithoutAnActivityUntilTheTransportEnds() {
        val session = DeviceSessionStore.get(app)
        val field = DeviceViewModel::class.java.getDeclaredField("_connectionState").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val state = field.get(session) as MutableLiveData<DeviceViewModel.ConnectionState>
        val controller = Robolectric.buildService(DeviceConnectionService::class.java).create()
        try {
            state.value = DeviceViewModel.ConnectionState.CONNECTING
            val service = controller.get()
            service.onStartCommand(Intent(), 0, 1)
            assertNotNull(shadowOf(service).lastForegroundNotification)
            state.value = DeviceViewModel.ConnectionState.ADB
            assertFalse(shadowOf(service).isStoppedBySelf)
            state.value = DeviceViewModel.ConnectionState.CONNECTING
            state.value = DeviceViewModel.ConnectionState.FASTBOOT
            assertFalse(shadowOf(service).isStoppedBySelf)
            state.value = DeviceViewModel.ConnectionState.NONE
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            controller.destroy()
        }
    }

    @Test fun foregroundPromotionFailurePreventsAnyExecution() {
        val calls = AtomicInteger()
        val task = operation { calls.incrementAndGet() }
        FlashOperationService.submit(app, task)
        val controller = Robolectric.buildService(FlashOperationService::class.java).create()
        val service = controller.get()
        shadowOf(service).setThrowInStartForeground(SecurityException("permission denied"))
        try {
            assertEquals(android.app.Service.START_NOT_STICKY, service.onStartCommand(intent(task), 0, 1))
            awaitFinished(task)
            assertEquals(0, calls.get())
            assertNotNull(task.startupFailure)
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally { controller.destroy() }
    }

    @Test fun serviceCreationAloneDoesNotAcknowledgeExecution() {
        val calls = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val task = operation {
            calls.incrementAndGet()
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        FlashOperationService.submit(app, task)
        val controller = Robolectric.buildService(FlashOperationService::class.java).create()
        try {
            assertEquals(0, calls.get())
            assertFalse(task.job.isActive)
            controller.get().onStartCommand(intent(task), 0, 1)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(1, calls.get())
            assertNotNull(shadowOf(controller.get()).lastForegroundNotification)
        } finally {
            release.countDown()
            awaitFinished(task)
            controller.destroy()
        }
    }

    @Test fun realViewModelNoUsbFailsAdmissionWithoutStartingServiceOrPersistingOperation() {
        val session = DeviceSessionStore.get(app)
        val journal = OperationRecoveryStore(File(app.filesDir, "execution-state"))
        val previous = journal.readOperation()
        session.runFastbootCommand("getvar:product")
        shadowOf(Looper.getMainLooper()).idle()

        // No physical USB and no real Fastboot protocol: never start a
        // connectedDevice FGS. No PREPARING checkpoint or fake result card.
        assertNull(shadowOf(app).nextStartedService)
        assertEquals(previous, journal.readOperation())
        assertFalse(session.operationActive.value!!)
        val strings = app.withAppLanguage()
        val rejected = strings.getString(R.string.notice_command_rejected,
            strings.getString(R.string.error_no_fastboot).trimEnd('.'))
        assertTrue(session.logSnapshot().any { it.contains(rejected) })
    }

    @Test fun sameTaskViewModelRecreationRestoresDraftWithoutSubmittingWork() {
        val first = DeviceSessionStore.get(app)
        first.attachForm(null, resumeQuick = false, resumeMass = false)
        val savedOwner = first.formOwner
        val image = File(app.filesDir, "queue image.img").apply { writeText("test image") }
        first.addFlashQueueFile("boot_b", image)
        first.addFlashQueueFile("boot_a", image)
        DeviceSessionStore.viewModelStore.clear()
        val restored = DeviceSessionStore.get(app)
        assertNotSame(first, restored)
        restored.attachForm(savedOwner, resumeQuick = false, resumeMass = true)
        assertEquals(listOf("boot_b", "boot_a"), restored.currentFlashOperationDraft().items.map { it.partition })
        assertNull(shadowOf(app).nextStartedService)
        assertFalse(restored.operationActive.value!!)
    }

    @Test fun replacementCannotExecutePendingDraftAndItsLaterEditWinsTheSharedJournal() {
        val first = DeviceSessionStore.get(app)
        val writer = ReflectionHelpers.getField<OrderedIo>(first, "checkpointWriter")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val hold = writer.submit { entered.countDown(); check(release.await(10, TimeUnit.SECONDS)) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val oldImage = File(app.filesDir, "previous.img").apply { writeText("old") }
            val newImage = File(app.filesDir, "replacement.img").apply { writeText("new") }
            first.addFlashQueueFile("boot", oldImage)
            DeviceSessionStore.viewModelStore.clear()
            val next = DeviceSessionStore.get(app)
            val snapshot = next.currentFlashOperationDraft()
            assertEquals("previous.img", snapshot.items.single().displayName)
            assertTrue(next.queueSourceState.value!!.saving)
            val connected = installSyntheticFastboot(next)
            next.executeReviewedFlashQueue(snapshot, snapshot, ReviewedFlashTargets(connected, listOf("boot")))
            assertNull(shadowOf(app).nextStartedService)
            assertFalse(next.operationActive.value!!)
            next.clearSyntheticTransport()
            next.addFlashQueueFile("boot", newImage)
            // Even a stale reference cannot enqueue a late edit over the new owner's decision.
            first.addFlashQueueFile("boot", oldImage)
            assertFalse(hold.isDone)
            release.countDown()
            writer.barrier()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(next.queueSourceState.value!!.saving)
            assertNull(next.queueSourceState.value!!.saveError)
            val persisted = OperationRecoveryStore(File(app.filesDir, "execution-state")).readDraft()!!
            assertEquals("replacement.img", persisted.items.single().displayName)
            assertNull(shadowOf(app).nextStartedService)
        } finally { release.countDown() }
    }

    @Test fun serviceCompletionLeavesDismissibleResultNotificationForAnAdmittedOperation() {
        // A simulated *admitted* service task verifies the notification
        // lifecycle. This does not pretend that Robolectric has a USB target.
        val id = UUID.randomUUID().toString()
        val journal = OperationRecoveryStore(File(app.filesDir, "execution-state"))
        val final = PersistedOperation(id, "Fastboot operation", "Transport unavailable",
            System.currentTimeMillis(), -1, PersistedOperationPhase.FAILED)
        journal.writeOperation(final)
        val session = DeviceSessionStore.get(app)
        // A cold session now reads on the checkpoint FIFO, then publishes on Main.
        // Settle both before injecting a simulated task with that same restored ID.
        DeviceSessionStore.checkpointWriter.barrier()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(final, session.lastPersistedOperation(id))
        val task = operation(body = {}, id = id)
        FlashOperationService.submit(app, task)
        val start = requireNotNull(shadowOf(app).nextStartedService)
        val controller = Robolectric.buildService(FlashOperationService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(start, 0, 1)
            awaitFinished(task)
            assertEquals(PersistedOperationPhase.FAILED, journal.readOperation()?.phase)
            val notification = requireNotNull(shadowOf(app.getSystemService(NotificationManager::class.java))
                .getNotification(1401))
            assertEquals(0, notification.flags and Notification.FLAG_ONGOING_EVENT)
            assertNotEquals(0, notification.flags and Notification.FLAG_AUTO_CANCEL)
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally { controller.destroy() }
    }

    @Test fun nextRequestTimeoutStopsCompletedPreviousService() {
        val session = DeviceSessionStore.get(app)
        val first = operation(body = {})
        FlashOperationService.submit(app, first)
        val firstStart = requireNotNull(shadowOf(app).nextStartedService)
        val controller = Robolectric.buildService(FlashOperationService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(firstStart, 0, 1)
            // Do not drain the main queue yet: preserve the real scenario in
            // which an old task finished while a new FGS start was pending.
            runBlocking { withTimeout(5000) { first.finished.await() } }

            val id = UUID.randomUUID().toString()
            val journal = OperationRecoveryStore(File(app.filesDir, "execution-state"))
            val pending = PersistedOperation(id, "Next admitted operation", "Preparing",
                System.currentTimeMillis(), -1, PersistedOperationPhase.PREPARING)
            journal.writeOperation(pending)
            seededState(session, pending)
            val next = ServiceOwnedOperation(
                id, "Next admitted operation", "Preparing", true, {},
                { task, _ ->
                    val result = pending.copy(phase = PersistedOperationPhase.FAILED,
                        detail = task.startupFailure ?: "Service start failed")
                    journal.writeOperation(result)
                    seededState(session, result)
                    FlashOperationService.complete(task.id)
                }
            ) { error("Unacknowledged FGS task must never execute") }
            FlashOperationService.submit(app, next)
            val nextStart = requireNotNull(shadowOf(app).nextStartedService)
            assertEquals(next.id, nextStart.getStringExtra("operation_id"))
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(shadowOf(service).isStoppedBySelf)
            // The second start intent is intentionally never delivered.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
            runBlocking { withTimeout(5000) { next.finished.await() } }
            shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(next.startupFailure)
            val result = requireNotNull(journal.readOperation())
            assertEquals(next.id, result.id)
            assertEquals(PersistedOperationPhase.FAILED, result.phase)
            assertTrue(shadowOf(service).isStoppedBySelf)
            val notification = requireNotNull(shadowOf(app.getSystemService(NotificationManager::class.java))
                .getNotification(1401))
            assertEquals(result.detail, notification.extras.getString(Notification.EXTRA_TEXT))
        } finally { controller.destroy() }
    }

    private fun installSyntheticFastboot(vm: DeviceViewModel): FastbootProtocol {
        val fake = FastbootProtocol(app.getSystemService(UsbManager::class.java), Shadow.newInstanceOf(UsbDevice::class.java), {})
        ReflectionHelpers.setField(fake, "connection", Shadow.newInstanceOf(UsbDeviceConnection::class.java))
        ReflectionHelpers.setField(fake, "endpointIn", Shadow.newInstanceOf(UsbEndpoint::class.java))
        ReflectionHelpers.setField(fake, "endpointOut", Shadow.newInstanceOf(UsbEndpoint::class.java))
        ReflectionHelpers.setField(fake, "fastbootInterface", Shadow.newInstanceOf(UsbInterface::class.java))
        vm.bindSyntheticFastboot(fake)
        return fake
    }

    @Test fun immediateReenumerationDrainsAcceptedRebootEvenWhenItSupersedesDetachJob() {
        val vm = DeviceSessionStore.get(app)
        vm.configureLogDirectory(File(app.filesDir, "reboot-test-logs"))
        val proto = installSyntheticFastboot(vm)
        fun device(path: String) = Shadow.newInstanceOf(UsbDevice::class.java).apply {
            ReflectionHelpers.setField(this, "mName", path)
            ReflectionHelpers.setField(this, "mProductName", "qa")
            ReflectionHelpers.setField(this, "mInterfaces", emptyArray<UsbInterface>())
        }
        val old = device("/dev/bus/usb/001/001")
        val next = device("/dev/bus/usb/001/002")
        ReflectionHelpers.setField(vm, "requestedUsbDevice", old)
        assertSame(proto, vm.fastbootProtocol) // installation qualified this synthetic session
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        lateinit var task: ServiceOwnedOperation
        task = ServiceOwnedOperation("reboot-task", "reboot", "test", true, {},
            { _, _ -> ReflectionHelpers.setField(vm, "activeServiceOperation", null) }) {
            entered.complete(Unit)
            release.await() // ACK received; operation has not yet finished persisting the result.
            check(task.confirmSuccess("reboot accepted, boot not verified"))
        }
        ReflectionHelpers.setField(vm, "operationJob", task.job)
        ReflectionHelpers.setField(vm, "activeServiceOperation", task)
        assertTrue(task.acknowledgeForeground())
        runBlocking { withTimeout(5_000) { entered.await() } }
        proto.rebootDetach.accepted("reboot-recovery")
        val mutex = ReflectionHelpers.getField<kotlinx.coroutines.sync.Mutex>(vm, "transportTransitionMutex")
        runBlocking { mutex.lock() }
        try {
            assertTrue(vm.disconnectIfCurrentUsbDevice(old))
            val candidate = UsbDeviceInspector.Candidate(next, UsbDeviceInspector.Mode.FASTBOOT, 0,
                0x81, 1, UsbDeviceInspector.MatchKind.CANONICAL, 255, 0x42, 3)
            vm.connectDevice(app.getSystemService(UsbManager::class.java), candidate)
        } finally { mutex.unlock() }
        val replacement = requireNotNull(ReflectionHelpers.getField<Job?>(vm, "connectionJob"))
        try {
            runBlocking {
                withTimeout(5_000) {
                    while (true) {
                        vm.awaitDiagnosticWrites()
                        if (vm.currentTraceLogFiles().any {
                            it.isFile && "Awaiting Fastboot reboot finalization: reboot-recovery; new USB generation=" in it.readText()
                        }) break
                        check(!task.job.isCancelled) { "new attachment cancelled a wire-confirmed reboot" }
                        delay(5)
                    }
                }
            }
            assertFalse(task.job.isCompleted)
            release.complete(Unit)
            awaitFinished(task)
            assertFalse(task.job.isCancelled)
            assertEquals("reboot accepted, boot not verified", task.confirmedSuccessMessage)
        } finally {
            release.complete(Unit)
            runBlocking { withTimeout(5_000) { replacement.join() } }
        }
    }

    @Test fun operationCannotBeAdmittedToRetiredUsbProtocolOrAReplacedMenuSession() {
        val vm = DeviceSessionStore.get(app)
        val former = installSyntheticFastboot(vm)
        val current = installSyntheticFastboot(vm)
        vm.runFastbootCommand("reboot", expectedProtocol = former)
        assertNull(ReflectionHelpers.getField<ServiceOwnedOperation?>(vm, "activeServiceOperation"))
        current.rebootDetach.detach()
        vm.runFastbootCommand("reboot", expectedProtocol = current)
        assertNull(ReflectionHelpers.getField<ServiceOwnedOperation?>(vm, "activeServiceOperation"))
        assertNull(shadowOf(app).nextStartedService)
        vm.clearSyntheticTransport()
    }

    @Test fun slowJournalDoesNotBlockMainOrLetConnectedDeviceCommandRunBeforePersistence() {
        val vm = DeviceSessionStore.get(app)
        installSyntheticFastboot(vm)
        val folder = File(app.filesDir, "slow-journal")
        val slow = CountDownLatch(1)
        val entered = CountDownLatch(2)
        val journal = OperationRecoveryStore(File(app.filesDir, "execution-state"))
        for (field in listOf("checkpointWriter", "diagnosticWriter")) {
            ReflectionHelpers.getField<OrderedIo>(vm, field).submit {
                entered.countDown()
                check(slow.await(10, TimeUnit.SECONDS))
            }
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val before = journal.readOperation()
        var operation: ServiceOwnedOperation? = null
        try {
            vm.configureLogDirectory(folder)
            vm.configureLogDirectory(folder) // rotation before storage opens must not duplicate a prologue
            vm.log("fixture-before-open")
            assertFalse(folder.exists())
            assertTrue(vm.currentLogFiles().isEmpty())
            assertTrue(vm.currentTraceLogFiles().isEmpty())
            vm.flushDiagnostics("ACTIVITY_BACKGROUND_FLUSH")
            vm.runFastbootCommand("getvar:product")
            val task = requireNotNull(ReflectionHelpers.getField<ServiceOwnedOperation?>(vm, "activeServiceOperation"))
            operation = task
            assertEquals(PersistedOperationPhase.PREPARING, vm.lastPersistedOperation(task.id)?.phase)
            assertTrue(task.acknowledgeForeground())
            assertFalse(task.job.isCompleted)
            assertEquals(before, journal.readOperation())
            // Cancel during PREPARING. No Fastboot request can pass the blocked journal.
            task.cancel("cancel before first command")
        } finally {
            slow.countDown()
            operation?.let { awaitFinished(it) }
            vm.clearSyntheticTransport()
        }
        assertEquals(PersistedOperationPhase.CANCELLED, journal.readOperation()?.phase)
        runBlocking { withTimeout(5_000) { vm.awaitDiagnosticWrites() } }
        val compact = vm.currentLogFiles().single().readText()
        assertTrue(compact.startsWith("# NekoFlash compact log"))
        assertTrue(compact.contains("fixture-before-open"))
        assertTrue(vm.currentTraceLogFiles().single().readText().contains("ACTIVITY_BACKGROUND_FLUSH"))
        assertTrue(vm.currentSessionSummaryFile()?.isFile == true)
    }

    @Test fun destroyingLastMainActivityKeepsRomScriptRunningUntilStopFromReopenedTab() {
        OnboardingGate.complete()
        val screen = Robolectric.buildActivity(MainActivity::class.java).setup()
        val vm = DeviceSessionStore.get(app)
        val home = vm.localTerminalHome
        val controller = Robolectric.buildService(FlashOperationService::class.java).create()
        // Only fake an attached Fastboot endpoint for admission. The script runs entirely on
        // the host, sends no USB command, and exits by itself even if an assertion fails.
        installSyntheticFastboot(vm)
        ReflectionHelpers.setField(vm.localShell, "shellExecutable", File("/bin/sh"))
        val bin = File(home, "bin").apply { mkdirs() }
        Files.createSymbolicLink(File(bin, "sh").toPath(), File("/bin/sh").toPath())
        val release = File(home, "release-script")
        File(home, "test-rom.sh").writeText("""
            : > script-started
            i=0
            while [ ! -f release-script ] && [ "${'$'}i" -lt 600 ]; do
                echo waiting
                /bin/sleep 0.1
                i=${'$'}((i+1))
            done
        """.trimIndent())

        var destroyed = false
        var operation: ServiceOwnedOperation? = null
        try {
            screen.get().findViewById<PtyInputEditText>(R.id.etCommand).apply {
                setText("sh test-rom.sh")
                enter()
            }
            val task = requireNotNull(ReflectionHelpers.getField<ServiceOwnedOperation?>(vm, "activeServiceOperation"))
            operation = task
            controller.get().onStartCommand(intent(task), 0, 1)
            runBlocking { withTimeout(5_000) { while (!File(home, "script-started").exists()) delay(10) } }
            val originalTab = requireNotNull(vm.terminalRun)
            val unrelatedImage = File(home, "offline-selected.img").apply { writeBytes(ByteArray(512)) }
            vm.selectQuickFlashSource(FirmwareSource.WorkspaceFile(unrelatedImage))
            vm.addFlashQueueFile("recovery", unrelatedImage)
            assertTrue(vm.hasQuickFlashSelection())
            assertEquals(1, vm.currentFlashOperationDraft().items.size)
            screen.pause().stop().destroy()
            destroyed = true
            assertTrue(task.job.isActive)
            assertFalse(shadowOf(controller.get()).isStoppedBySelf)
            OnboardingGate.complete() // returning through Welcome, same process
            val replacement = Robolectric.buildActivity(MainActivity::class.java).setup()
            try {
                assertSame(vm, DeviceSessionStore.get(replacement.get().application))
                assertSame(originalTab, vm.terminalRun)
                assertFalse(vm.hasQuickFlashSelection())
                assertTrue(vm.currentFlashOperationDraft().isEmpty)
                assertTrue(unrelatedImage.isFile)
                assertTrue(task.job.isActive)
                vm.interruptTerminal(originalTab) // explicit Ctrl+C in the reopened tab
                awaitFinished(task)
                assertEquals(PersistedOperationPhase.CANCELLED, vm.lastPersistedOperation(task.id)?.phase)
                assertNull(vm.terminalRun)
            } finally { replacement.pause().stop().destroy() }
        } finally {
            release.createNewFile()
            operation?.let { it.cancel("test cleanup"); awaitFinished(it) }
            if (!destroyed) screen.pause().stop().destroy()
            controller.destroy()
            vm.clearSyntheticTransport()
        }
    }

    @Test fun serviceDestructionDefersActualDisconnectUntilBridgeCallbackReturns() {
        val session = DeviceSessionStore.get(app)
        val protocol = installSyntheticFastboot(session)
        val owner = ReflectionHelpers.getField<ru.forum.adbfastboottool.device.DeviceSessionOwner<FastbootProtocol, AdbProtocol>>(session, "deviceSessions")
        val entered = CountDownLatch(1)
        val closing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val ready = CompletableDeferred<FastbootShellBridge>()
        val task = ServiceOwnedOperation("teardown", "ROM script", "test", true, protocol::cancel,
            { completed, _ -> FlashOperationService.complete(completed.id) }) {
            val bridge = FastbootShellBridge(coroutineContext[Job], closing::countDown) { _, _, _ ->
                entered.countDown()
                while (true) {
                    try { check(release.await(10, TimeUnit.SECONDS)); break }
                    catch (_: InterruptedException) { /* Model a blocking Java bulkTransfer. */ }
                }
                FastbootShellBridge.Result(0)
            }
            try { ready.complete(bridge); awaitCancellation() } finally { bridge.closeAndAwait() }
        }
        // Seed the same reservation the real submit path owns. No USB calls are issued.
        ReflectionHelpers.setField(session, "operationJob", task.job)
        ReflectionHelpers.setField(session, "activeServiceOperation", task)
        FlashOperationService.submit(app, task)
        val controller = Robolectric.buildService(FlashOperationService::class.java).create()
        var destroyed = false
        try {
            controller.get().onStartCommand(intent(task), 0, 1)
            val bridge = runBlocking { withTimeout(5_000) { ready.await() } }
            Socket("127.0.0.1", bridge.port).use { client ->
                client.getOutputStream().write("${bridge.authToken}\n.\ngetvar\nproduct\n".toByteArray())
                client.shutdownOutput()
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                controller.destroy() // calls cancel + the production disconnectCurrent()
                destroyed = true
                assertTrue(closing.await(2, TimeUnit.SECONDS))
                assertTrue(task.serviceLost)
                assertTrue(task.job.isCancelled)
                assertFalse(task.finished.isCompleted)
                // Invalidated admission must not expose the old transport, but the owner
                // must retain the physical handle until the blocked callback has drained.
                assertNull(session.fastbootProtocol)
                assertSame(protocol, owner.heldResources().fastboot)
                assertTrue(protocol.isConnected)
                val disconnect = requireNotNull(ReflectionHelpers.getField<Job?>(session, "connectionJob"))
                assertFalse(disconnect.isCompleted)
                release.countDown()
                awaitFinished(task)
                runBlocking { withTimeout(5_000) { disconnect.join() } }
                assertFalse(protocol.isConnected)
                assertNull(session.fastbootProtocol)
                assertNull(owner.heldResources().fastboot)
            }
        } finally {
            release.countDown()
            if (!destroyed) controller.destroy()
            awaitFinished(task)
            ReflectionHelpers.setField(session, "activeServiceOperation", null)
        }
    }

    @Test fun lateStartOfCancelledTokenCannotStartOrStopTheNextTask() {
        val stale = operation { error("Cancelled request must never run") }
        FlashOperationService.submit(app, stale)
        stale.cancel("cancel before arrival")
        awaitFinished(stale)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val current = operation { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
        FlashOperationService.submit(app, current)
        val controller = Robolectric.buildService(FlashOperationService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(intent(stale), 0, 1)
            assertFalse(current.job.isActive)
            service.onStartCommand(intent(current), 0, 2)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            service.onStartCommand(intent(stale), 0, 3)
            assertTrue(current.job.isActive)
            assertFalse(shadowOf(service).isStoppedBySelf)
        } finally {
            release.countDown()
            awaitFinished(current)
            controller.destroy()
        }
    }
}
