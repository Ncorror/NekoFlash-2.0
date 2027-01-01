package ru.forum.adbfastboottool

import android.app.Application
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Build
import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 34])
class FirmwareSelectionLifecycleTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    class GateLauncherFixture : ComponentActivity()
    class Screen : ComponentActivity() {
        lateinit var session: DeviceViewModel
        internal var seen: QuickFlashSourceState? = null
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            session = DeviceSessionStore.attachUi(application, savedInstanceState?.getString("form"))
            session.quickFlashSource.observe(this) { seen = it }
        }
        override fun onSaveInstanceState(out: Bundle) { out.putString("form", session.formOwner); super.onSaveInstanceState(out) }
        override fun onDestroy() { DeviceSessionStore.detachUi(); super.onDestroy() }
    }
    private fun image(name: String = "selected.img") = File(app.filesDir, name).apply { writeBytes(ByteArray(8192) { 7 }) }
    @Suppress("DEPRECATION")
    @Before fun grantMergedPermissionOnOldRobolectric() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        if (Build.VERSION.SDK_INT < 33) {
            val permission = "${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
            val info = app.packageManager.getPermissionInfo(permission, 0)
            assertEquals(PermissionInfo.PROTECTION_SIGNATURE, info.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE)
            assertTrue(app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
                .requestedPermissions.orEmpty().contains(permission))
            shadowOf(app).grantPermissions(permission)
        }
    }
    private fun journal(vm: DeviceViewModel): OrderedIo =
        DeviceViewModel::class.java.getDeclaredField("checkpointWriter").apply { isAccessible = true }.get(vm) as OrderedIo

    private fun finishReads(vm: DeviceViewModel, drainUi: Boolean = true) {
        val field = DeviceViewModel::class.java.getDeclaredField("transportScope").apply { isAccessible = true }
        val scope = field.get(vm) as CoroutineScope
        runBlocking { withTimeout(5000) { scope.coroutineContext[Job]!!.children.toList().joinAll() } }
        if (drainUi) {
            shadowOf(Looper.getMainLooper()).idle()
            // The UI can stage queue changes, but readiness is acknowledged after FIFO fsync.
            journal(vm).barrier()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
    @After fun clearSession() {
        DeviceSessionStore.viewModelStore.clear()
        DeviceSessionStore.checkpointWriter.barrier()
        shadowOf(Looper.getMainLooper()).idle()
    }
    @Test fun recreatedScreenObservesTheSameVerifiedSelection() {
        val first = Robolectric.buildActivity(Screen::class.java).setup()
        val vm = first.get().session
        vm.selectQuickFlashSource(FirmwareSource.WorkspaceFile(image()))
        finishReads(vm)
        val expected = first.get().seen!!.selection
        first.recreate()
        try {
            assertSame(vm, first.get().session)
            assertEquals(expected, first.get().seen!!.selection)
            assertTrue(first.get().seen!!.ready)
            assertNull(shadowOf(app).nextStartedService)
        } finally { first.pause().stop().destroy() }
    }
    @Test fun sameProcessOwnerReplacementRevalidatesWithoutSubmittingAnOperation() {
        val first = DeviceSessionStore.get(app)
        first.selectQuickFlashSource(FirmwareSource.WorkspaceFile(image()))
        finishReads(first)
        val expected = first.currentQuickFlashSelection()
        DeviceSessionStore.viewModelStore.clear()
        val restored = DeviceSessionStore.get(app)
        finishReads(restored)
        assertEquals(expected, restored.currentQuickFlashSelection())
        assertFalse(restored.operationActive.value!!)
        assertNull(shadowOf(app).nextStartedService)
    }
    @Test fun changedFileAfterRestartKeepsNameButCannotBecomeReady() {
        val vm = DeviceSessionStore.get(app); val file = image()
        vm.selectQuickFlashSource(FirmwareSource.WorkspaceFile(file)); finishReads(vm)
        DeviceSessionStore.viewModelStore.clear(); file.appendText("changed")
        val restored = DeviceSessionStore.get(app); finishReads(restored)
        assertNull(restored.currentQuickFlashSelection())
        assertEquals(file.name, restored.quickFlashSource.value!!.selection!!.displayName)
        assertNotNull(restored.quickFlashSource.value!!.error)
        assertNull(shadowOf(app).nextStartedService)
    }
    @Test fun independentLaunchInSameProcessDiscardsTemporaryFormsButNeverTheSourceOrHistory() {
        val first = Robolectric.buildActivity(Screen::class.java).setup()
        val vm = first.get().session
        val file = image("independent.img")
        vm.selectQuickFlashSource(FirmwareSource.WorkspaceFile(file))
        vm.addFlashQueueFile("boot", file)
        finishReads(vm)
        val store = OperationRecoveryStore(File(app.filesDir, "execution-state"))
        val previous = PersistedOperation("previous", "flash", "finished", 123, 100, PersistedOperationPhase.SUCCESS)
        store.writeOperation(previous)
        first.pause().stop().destroy()
        val next = Robolectric.buildActivity(Screen::class.java).setup()
        try {
            assertSame(vm, next.get().session)
            assertNull(vm.currentQuickFlashSelection())
            assertTrue(vm.currentFlashOperationDraft().isEmpty)
            finishReads(vm)
            assertNull(store.readQuickSource())
            assertNull(store.readDraft())
            assertEquals(previous, store.readOperation())
            assertEquals(8192L, file.length())
            assertNull(shadowOf(app).nextStartedService)
        } finally { next.pause().stop().destroy() }
    }

    @Test fun savedTaskRecoversScopedMetadataAndRechecksSourceAfterActualOwnerLoss() {
        val vm = DeviceSessionStore.get(app)
        val file = image("saved-task.img")
        val owner = java.util.UUID.randomUUID().toString()
        val store = OperationRecoveryStore(File(app.filesDir, "execution-state"))
        val selection = FirmwareSelection.from(FirmwareSource.WorkspaceFile(file)).verify()
        val draft = FlashOperationDraft(listOf(selection.queueItem("recovery")))
        store.writeDraft(draft, owner); store.writeQuickSource(selection, owner)
        vm.attachForm(owner, resumeQuick = true, resumeMass = true)
        journal(vm).barrier(); shadowOf(Looper.getMainLooper()).idle()
        finishReads(vm)
        assertEquals(selection, vm.currentQuickFlashSelection())
        assertEquals(draft.items, vm.currentFlashOperationDraft().items)
        assertFalse(vm.operationActive.value!!)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun coldProcessMustPassWelcomeWithoutLosingSameAndroidTasksSavedForm() {
        val owner = java.util.UUID.randomUUID().toString()
        val file = image("resume-after-welcome.img")
        val item = FirmwareSelection.from(FirmwareSource.WorkspaceFile(file)).verify()
        val store = OperationRecoveryStore(File(app.filesDir, "execution-state"))
        store.writeQuickSource(item, owner)
        // Preserve a platform request that predates process death. Its result arrives while
        // the gate holder deliberately has no screen callbacks registered for this key.
        val key = "test.pending-document"
        val contract = androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
        val old = Robolectric.buildActivity(GateLauncherFixture::class.java).setup()
        val state = Bundle()
        val code = try {
            val a = old.get()
            a.activityResultRegistry.register(key, contract) { fail("unexpected old Activity callback") }
                .launch(android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT).setType("*/*"))
            requireNotNull(shadowOf(a).nextStartedActivityForResult).requestCode
        } finally { old.pause().saveInstanceState(state).stop().destroy() }
        state.putString("stage5.form.owner", owner)
        state.putBoolean("stage5.form.quick", true)
        OnboardingGate.endSession()
        val holder = Robolectric.buildActivity(MainActivity::class.java).create(state).start().resume().visible()
        val deferred = Bundle()
        try {
            val request = requireNotNull(shadowOf(holder.get()).nextStartedActivityForResult)
            assertEquals(WelcomeActivity::class.java.name, request.intent.component!!.className)
            assertFalse("finishing loses the pending SAF target", holder.get().isFinishing)
            assertNull(holder.get().findViewById<android.view.View>(R.id.btnQuickExecute))
            assertNull(shadowOf(app).nextStartedService)
            val picked = android.content.Intent().setData(android.net.Uri.parse("content://qa/chosen"))
            assertTrue(holder.get().activityResultRegistry.dispatchResult(code, android.app.Activity.RESULT_OK, picked))
            holder.pause().saveInstanceState(deferred).stop()
        } finally { holder.destroy() }
        // Also simulate a second process death while the mandatory gate was on top.
        OnboardingGate.complete()
        val reopened = Robolectric.buildActivity(MainActivity::class.java).create(deferred).start().resume().visible()
        try {
            val vm = DeviceSessionStore.get(app)
            journal(vm).barrier(); shadowOf(Looper.getMainLooper()).idle(); finishReads(vm)
            assertEquals(owner, vm.formOwner)
            assertEquals(item, vm.currentQuickFlashSelection())
            assertFalse(vm.operationActive.value!!)
            val deliveries = mutableListOf<String>()
            reopened.get().activityResultRegistry.register(key, contract) { deliveries += it.data?.data.toString() }
            assertEquals(listOf("content://qa/chosen"), deliveries)
        } finally { reopened.pause().stop().destroy() }
    }

    @Test fun cancelWelcomeDiscardsSuspendedMainWithoutStartingWork() {
        OnboardingGate.endSession()
        val state = Bundle().apply { putString("stage5.form.owner", java.util.UUID.randomUUID().toString()) }
        val screen = Robolectric.buildActivity(MainActivity::class.java).create(state).start().resume().visible()
        try {
            val activity = screen.get()
            val request = requireNotNull(shadowOf(activity).nextStartedActivityForResult)
            assertTrue(activity.activityResultRegistry.dispatchResult(request.requestCode, android.app.Activity.RESULT_CANCELED, null))
            assertTrue(activity.isFinishing)
            assertFalse(OnboardingGate.canEnterMain())
            assertNull(shadowOf(app).nextStartedService)
        } finally { screen.pause().stop().destroy() }
    }

    @Test fun explicitClearWhileVerificationIsQueuedCannotReviveFileAndOlderTaskCannotRestoreIt() {
        val vm = DeviceSessionStore.get(app)
        val file = image("clear-me.img")
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        journal(vm).submit { entered.countDown(); check(release.await(10, java.util.concurrent.TimeUnit.SECONDS)) }
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            vm.selectQuickFlashSource(FirmwareSource.WorkspaceFile(file))
            vm.clearQuickFlashSource()
            assertNull(vm.quickFlashSource.value!!.selection)
            assertFalse(vm.quickFlashSource.value!!.checking)
        } finally { release.countDown() }
        finishReads(vm)
        assertNull(vm.currentQuickFlashSelection())
        assertNull(OperationRecoveryStore(File(app.filesDir, "execution-state")).readQuickSource())
        assertEquals(8192L, file.length())
    }

    @Test fun returningSourceCanBeRevalidatedWithoutDiscardingItsMetadata() {
        val vm = DeviceSessionStore.get(app); val file = image()
        vm.selectQuickFlashSource(FirmwareSource.WorkspaceFile(file)); finishReads(vm)
        assertTrue(file.delete()); vm.refreshQuickFlashSource(); finishReads(vm)
        assertNull(vm.currentQuickFlashSelection())
        image(); vm.refreshQuickFlashSource(); finishReads(vm)
        assertTrue(vm.quickFlashSource.value!!.ready)
        assertNull(shadowOf(app).nextStartedService)
    }
    @Test fun oldQueuedCallbackCannotRestoreAnEarlierQuickChoice() {
        val vm = DeviceSessionStore.get(app)
        vm.selectQuickFlashSource(FirmwareSource.WorkspaceFile(image("old.img")))
        finishReads(vm, drainUi = false)
        vm.selectQuickFlashSource(FirmwareSource.WorkspaceFile(image("new.img")))
        finishReads(vm)
        assertEquals("new.img", vm.quickFlashSource.value!!.selection!!.displayName)
        assertEquals("new.img", OperationRecoveryStore(File(app.filesDir, "execution-state")).readQuickSource()!!.displayName)
    }
    @Test fun blockedJournalNeverBlocksNewChoicesOrPublishesUndurableReadiness() {
        val vm = DeviceSessionStore.get(app)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val slow = journal(vm).submit {
            entered.countDown()
            check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
        }
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            vm.addFlashQueueFile("boot", image("boot.img"))
            vm.setFlashQueueSlot("b")
            vm.selectQuickFlashSource(FirmwareSource.WorkspaceFile(image("previous.img")))
            vm.selectQuickFlashSource(FirmwareSource.WorkspaceFile(image("latest.img")))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(vm.queueSourceState.value!!.saving)
            assertFalse(slow.isDone)
            assertNull(vm.currentQuickFlashSelection())
            assertNull(OperationRecoveryStore(File(app.filesDir, "execution-state")).readDraft())
        } finally { release.countDown() }
        finishReads(vm)
        val store = OperationRecoveryStore(File(app.filesDir, "execution-state"))
        assertFalse(vm.queueSourceState.value!!.saving)
        assertNull(vm.queueSourceState.value!!.saveError)
        assertEquals("b", store.readDraft()!!.slot)
        assertEquals("latest.img", store.readQuickSource()!!.displayName)
        assertEquals("latest.img", vm.currentQuickFlashSelection()!!.displayName)
    }

    @Test fun realActivityRotationRetainsPendingDraftWithoutSubmittingIt() {
        OnboardingGate.complete()
        val screen = Robolectric.buildActivity(MainActivity::class.java).setup()
        val vm = DeviceSessionStore.get(app)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        journal(vm).submit { entered.countDown(); check(release.await(15, java.util.concurrent.TimeUnit.SECONDS)) }
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            vm.addFlashQueueFile("recovery", image("rotation.img"))
            assertTrue(vm.queueSourceState.value!!.saving)
            screen.recreate()
            val retained = DeviceSessionStore.get(screen.get().application)
            assertSame(vm, retained)
            assertTrue(retained.queueSourceState.value!!.saving)
            assertEquals("rotation.img", retained.currentFlashOperationDraft().items.single().displayName)
            assertFalse(screen.get().findViewById<android.view.View>(R.id.btnMassExecute).isEnabled)
            assertFalse(retained.operationActive.value!!)
        } finally {
            release.countDown()
            journal(vm).barrier()
            screen.pause().stop().destroy()
        }
    }

    @Test fun failedQueuePersistenceIsVisibleAndRetryRestoresLatestChoiceWithoutExecuting() {
        val vm = DeviceSessionStore.get(app)
        finishReads(vm) // Drain pre-existing work before installing the isolated journal.
        // Use a private real journal and a non-empty conflicting target. An unchecked
        // mkdirs() on a normal journal left by a neighbouring lifecycle test does
        // not actually inject a failed save.
        val storeDir = java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(), "draft-error-").toFile()
        val isolated = OperationRecoveryStore(storeDir)
        org.robolectric.util.ReflectionHelpers.setField(vm, "recoveryStore", isolated)
        val obstruct = File(storeDir, "flash-draft.txt")
        assertTrue("fixture must really obstruct the draft target", obstruct.mkdir())
        val sentinel = File(obstruct, "keep").apply { writeText("existing") }
        vm.addFlashQueueFile("boot", image("boot.img"))
        finishReads(vm)
        assertFalse(vm.queueSourceState.value!!.saving)
        assertNotNull(vm.queueSourceState.value!!.saveError)
        assertEquals("existing", sentinel.readText())
        assertTrue(sentinel.delete())
        assertTrue(obstruct.delete())
        vm.retryFailedDraftSave()
        finishReads(vm)
        assertNull(vm.queueSourceState.value!!.saveError)
        assertEquals("boot", OperationRecoveryStore(storeDir).readDraft()!!.items.single().partition)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun removingPendingQueueSourceCannotResurrectItOrStartWork() {
        val vm = DeviceSessionStore.get(app)
        vm.addFlashQueueSource("boot_a", FirmwareSource.WorkspaceFile(image()))
        vm.executeFlashQueueDraft()
        assertNull(shadowOf(app).nextStartedService)
        vm.removeFlashQueueDraftItem("boot_a")
        finishReads(vm)
        assertTrue(vm.currentFlashOperationDraft().isEmpty)
        assertTrue(vm.queueSourceState.value!!.pending.isEmpty())
    }
    @Test fun laterWorkspaceChoiceWinsOverPendingProviderStyleSelection() {
        val vm = DeviceSessionStore.get(app)
        vm.addFlashQueueSource("boot_b", FirmwareSource.WorkspaceFile(image("old.img")))
        vm.addFlashQueueFile("boot_b", image("new.img"))
        finishReads(vm)
        assertEquals("new.img", vm.currentFlashOperationDraft().items.single().displayName)
        assertTrue(vm.queueSourceState.value!!.pending.isEmpty())
    }

    @Test fun multipleSelectionsKeepOrderAndReplaceAnExistingTargetInPlace() {
        val vm = DeviceSessionStore.get(app)
        vm.addFlashQueueFile("vendor_boot", image("old-vendor.img"))
        vm.addFlashQueueSources(listOf(
            "dtbo" to FirmwareSource.WorkspaceFile(image("dtbo.img")),
            "vendor_boot" to FirmwareSource.WorkspaceFile(image("new-vendor.img")),
            "boot_a" to FirmwareSource.WorkspaceFile(image("boot.img"))
        ))
        finishReads(vm)
        val items = vm.currentFlashOperationDraft().items
        assertEquals(listOf("vendor_boot", "dtbo", "boot_a"), items.map { it.partition })
        assertEquals(listOf("new-vendor.img", "dtbo.img", "boot.img"), items.map { it.displayName })
        assertEquals(items, OperationRecoveryStore(File(app.filesDir, "execution-state")).readDraft()?.items)
        assertTrue(vm.queueSourceState.value!!.pending.isEmpty())
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun aBatchDoesNotReviveRemovedRowsOrUndoANewerChoice() {
        val vm = DeviceSessionStore.get(app)
        vm.addFlashQueueSources(listOf(
            "recovery" to FirmwareSource.WorkspaceFile(image("recovery.img")),
            "boot" to FirmwareSource.WorkspaceFile(image("old-boot.img")),
            "dtbo" to FirmwareSource.WorkspaceFile(File(app.filesDir, "missing.img"))
        ))
        vm.removeFlashQueueDraftItem("recovery")
        vm.addFlashQueueFile("boot", image("new-boot.img"))
        finishReads(vm)
        assertEquals("new-boot.img", vm.currentFlashOperationDraft().items.single().displayName)
        assertTrue(vm.queueSourceState.value!!.pending.isEmpty())
        assertNotNull(vm.queueSourceState.value!!.error)
    }
}
