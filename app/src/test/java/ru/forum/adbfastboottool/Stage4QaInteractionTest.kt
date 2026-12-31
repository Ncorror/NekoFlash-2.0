package ru.forum.adbfastboottool

import android.app.Application
import android.hardware.usb.*
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import com.google.android.material.bottomsheet.BottomSheetDialog
import android.widget.TextView
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** Independent acceptance fixture. Every USB call is intercepted. Writes other than
 * getvar, our simulated reboot/temporary boot commands and our exact in-memory flash are rejected. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en", shadows = [Stage4QaInteractionTest.Manager::class, Stage4QaInteractionTest.Wire::class])
class Stage4QaInteractionTest {
    @get:Rule val temp = TemporaryFolder()

    @Implements(UsbManager::class)
    class Manager {
        @Implementation protected fun openDevice(device: UsbDevice): UsbDeviceConnection {
            check(device.deviceName.startsWith("/dev/bus/usb/qa"))
            return Shadow.newInstanceOf(UsbDeviceConnection::class.java)
        }
    }

    @Implements(UsbDeviceConnection::class)
    class Wire {
        companion object {
            @Volatile var rebootReply = "OKAY"
            @Volatile var boots = 0
            @Volatile var flashReply = "OKAY"
            @Volatile var product = "qa-board"
            @Volatile var slots: Boolean? = true
            @Volatile var virtualAb = false
        }
        private val rx = ArrayDeque<String>()
        private var remain = 0
        @Implementation protected fun claimInterface(iface: UsbInterface, force: Boolean) = force && iface.id == 0
        @Implementation protected fun releaseInterface(iface: UsbInterface) = iface.id == 0
        @Implementation protected fun close() = Unit
        @Implementation protected fun bulkTransfer(ep: UsbEndpoint, buf: ByteArray, len: Int, timeout: Int) =
            bulkTransfer(ep, buf, 0, len, timeout)
        @Implementation protected fun bulkTransfer(ep: UsbEndpoint, buf: ByteArray, off: Int, len: Int, timeout: Int): Int {
            check(timeout >= 0)
            if (ep.direction == UsbConstants.USB_DIR_OUT) {
                if (remain > 0) {
                    check(len <= remain && (off until off + len).all { buf[it] == 0x4e.toByte() })
                    remain -= len
                    if (remain == 0) rx.addLast("OKAY")
                    return len
                }
                val command = String(buf, off, len, Charsets.US_ASCII)
                rx.addLast(when (command) {
                    "getvar:product" -> "OKAY$product"
                    "getvar:serialno" -> "OKAYqa-serial"
                    "getvar:is-userspace" -> "OKAYno"
                    "getvar:slot-count" -> if (slots == true) "OKAY2" else "FAILunknown variable"
                    "getvar:current-slot" -> if (slots == true) "OKAYa" else "FAILunknown variable"
                    "getvar:has-slot:boot" -> when (slots) { true -> "OKAYyes"; false -> "OKAYno"; null -> "FAILunknown variable" }
                    "getvar:partition-size:boot" -> "OKAY0x04000000"
                    "getvar:snapshot-update-status" -> if (virtualAb) "OKAYnone" else "FAILunknown variable"
                    "getvar:max-download-size" -> "OKAY0x02000000"
                    "reboot-recovery" -> rebootReply
                    "boot" -> { boots++; "OKAY" }
                    "download:00010000" -> { remain = 65536; "DATA00010000" }
                    "flash:recovery_a" -> flashReply
                    else -> { check(command.startsWith("getvar:")) { "unexpected virtual command: $command" }; "FAILunsupported" }
                })
                return len
            }
            val reply = rx.removeFirst().toByteArray(Charsets.US_ASCII)
            check(reply.size <= len)
            reply.copyInto(buf, off)
            return reply.size
        }
    }

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val vm: DeviceViewModel get() = DeviceSessionStore.get(app)

    private fun until(reason: String, ok: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (ok()) return
            Thread.sleep(5)
        } while (System.nanoTime() < deadline)
        fail(reason + ": " + vm.logSnapshot().takeLast(10))
    }

    private fun device(name: String, sub: Int = 0x42, protocol: Int = 3): UsbDevice {
        fun endpoint(address: Int): UsbEndpoint = ReflectionHelpers.callConstructor(UsbEndpoint::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType, address),
            ClassParameter.from(Int::class.javaPrimitiveType, UsbConstants.USB_ENDPOINT_XFER_BULK),
            ClassParameter.from(Int::class.javaPrimitiveType, 64),
            ClassParameter.from(Int::class.javaPrimitiveType, 0))
        val iface = Shadow.newInstanceOf(UsbInterface::class.java).apply {
            ReflectionHelpers.setField(this, "mClass", 255)
            ReflectionHelpers.setField(this, "mSubclass", sub)
            ReflectionHelpers.setField(this, "mProtocol", protocol)
            ReflectionHelpers.setField(this, "mEndpoints", arrayOf(endpoint(0x81), endpoint(1)))
        }
        return Shadow.newInstanceOf(UsbDevice::class.java).apply {
            ReflectionHelpers.setField(this, "mName", "/dev/bus/usb/qa$name")
            ReflectionHelpers.setField(this, "mVendorId", 0x0a9d)
            ReflectionHelpers.setField(this, "mProductId", 0xff40)
            ReflectionHelpers.setField(this, "mProductName", "Virtual QA peer")
            ReflectionHelpers.setField(this, "mInterfaces", arrayOf(iface))
        }
    }

    private fun connect(d: UsbDevice) {
        vm.connectDevice(app.getSystemService(UsbManager::class.java), requireNotNull(UsbDeviceInspector.selectPrimaryCandidate(d)))
        until("virtual Fastboot handshake") {
            vm.connectionState.value == DeviceViewModel.ConnectionState.FASTBOOT && vm.runWorkspaceMaintenanceIfIdle {}
        }
    }

    private fun clear() { DeviceSessionStore.viewModelStore.clear(); shadowOf(Looper.getMainLooper()).idle() }

    /** A system picker and NekoFlash may both be visible in multi-window. No write is submitted. */
    @Test fun outstandingReplacementSuspendsExecutionButBackRestoresTheSameVerifiedForms() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        OnboardingGate.complete()
        val screen = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val a = screen.get()
            val f = temp.newFile("multiwindow.img").apply { writeBytes(ByteArray(4096) { 0x4e }) }
            vm.selectQuickFlashSource(FirmwareSource.WorkspaceFile(f))
            vm.addFlashQueueFile("boot", f)
            connect(device("stage5-multiwindow"))
            fun exercise(field: View, action: View, label: String) {
                until("$label baseline ready") { action.isEnabled }
                assertTrue(field.performClick())
                val request = requireNotNull(shadowOf(a).nextStartedActivityForResult)
                assertEquals(android.content.Intent.ACTION_OPEN_DOCUMENT, request.intent.action)
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse("$label cannot start with a pending source change", action.isEnabled)
                assertTrue(a.activityResultRegistry.dispatchResult(request.requestCode, android.app.Activity.RESULT_CANCELED, null))
                until("$label ready again after picker Back") { action.isEnabled }
            }
            exercise(a.findViewById(R.id.btnQuickSelectImage), a.findViewById(R.id.btnQuickExecute), "Quick")
            a.findViewById<View>(R.id.tabFastboot).performClick()
            a.findViewById<View>(R.id.btnFastbootSectionMass).performClick()
            val queue = ReflectionHelpers.getField<MassFlashQueueUi>(a, "massQueueUi")
            exercise(queue.header.findViewById(R.id.btnMassSelectImage), queue.execute, "Mass")
            val old = vm.currentFlashOperationDraft().items.single()
            assertEquals(f.name, old.displayName)
            assertEquals(f.name, vm.currentQuickFlashSelection()?.displayName)
            assertFalse(vm.operationActive.value == true)
            assertFalse(generateSequence { shadowOf(app).nextStartedService }
                .any { it.component?.className == FlashOperationService::class.java.name })
        } finally { screen.pause().stop().destroy(); clear() }
    }

    @Test fun startupDoesNotAutoProbeGenericPrinterStyleBulkPairButKeepsCanonicalDevice() {
        val generic = device("1", 255, 0)
        val canonical = device("2")
        assertTrue("unrelated vendor pair must not be auto-probed as Fastboot",
            UsbDeviceInspector.findAutoConnectCandidates(listOf(generic)).isEmpty())
        val auto = UsbDeviceInspector.findAutoConnectCandidates(listOf(generic, canonical))
        assertEquals(listOf(canonical.deviceName), auto.map { it.device.deviceName })
    }

    @Test fun selectionSurvivesRecreationAndReplacementWithoutDuplicatingTheName() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        OnboardingGate.complete()
        val screen = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            fun select(name: String) {
                val file = temp.newFile(name).apply { writeBytes(ByteArray(4096) { 0x4e }) }
                vm.selectQuickFlashSource(FirmwareSource.WorkspaceFile(file))
                until("source asynchronously verified") { vm.quickFlashSource.value?.let { it.ready && it.selection?.displayName == name } == true }
            }
            fun inspect(name: String) {
                val activity = screen.get()
                val picker = activity.findViewById<TextView>(R.id.btnQuickSelectImage)
                assertEquals("file name inside picker, not hidden below it", name, picker.text.toString())
                assertTrue("offline replacement remains available", picker.isEnabled)
                val below = activity.findViewById<TextView>(R.id.tvQuickSelectedImage)
                assertFalse("metadata must not duplicate the file name", below?.text?.contains(name) == true)
                assertTrue("verified size should remain visible below the field", below?.text?.let { '4' in it } == true)
            }
            val name = "recovery-" + "long-".repeat(12) + "original.img"
            select(name); inspect(name)
            screen.recreate()
            until("selection still verified after rotation") { vm.quickFlashSource.value?.ready == true }
            inspect(name)
            select("replacement.img"); inspect("replacement.img")
        } finally { screen.pause().stop().destroy(); clear() }
    }

    @Test fun readySourceAndPreparedQueueRemainSelectableButNotExecutableAfterDetach() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        OnboardingGate.complete()
        val screen = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val a = screen.get()
            val f = temp.newFile("qa-boot.img").apply { writeBytes(ByteArray(128) { 0x4e }) }
            vm.selectQuickFlashSource(FirmwareSource.WorkspaceFile(f))
            vm.addFlashQueueFile("boot", f)
            until("sources ready") { vm.quickFlashSource.value?.ready == true && vm.currentFlashOperationDraft().items.size == 1 }
            fun guards(online: Boolean) {
                for (id in listOf(R.id.btnQuickExecute, R.id.btnMassExecute, R.id.btnQuickReboot, R.id.btnMassReboot)) {
                    assertEquals(a.resources.getResourceEntryName(id), online, a.findViewById<View>(id).isEnabled)
                }
                assertTrue(a.findViewById<View>(R.id.btnQuickSelectImage).isEnabled)
            }
            val d = device("12")
            connect(d); guards(true)
            assertTrue(vm.disconnectIfCurrentUsbDevice(d))
            until("actual detach") { vm.connectionState.value == DeviceViewModel.ConnectionState.NONE }
            guards(false)
            assertEquals(f.name, vm.currentQuickFlashSelection()?.displayName)
            assertEquals(1, vm.currentFlashOperationDraft().items.size)
        } finally { screen.pause().stop().destroy(); clear() }
    }

    @Test fun aPendingQuickConfirmationCannotFlashAfterTargetFileOrUsbSessionChanges() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        OnboardingGate.complete()
        val screen = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val a = screen.get()
            val partition = a.findViewById<android.widget.Spinner>(R.id.spinQuickPartition)
            val boot = (0 until partition.count).single { partition.getItemAtPosition(it).toString() == "boot" }
            val recovery = (0 until partition.count).single { partition.getItemAtPosition(it).toString() == "recovery" }
            partition.setSelection(boot)
            fun select(name: String) {
                val f = temp.newFile(name).apply { writeBytes(ByteArray(65536) { 0x4e }) }
                vm.selectQuickFlashSource(FirmwareSource.WorkspaceFile(f))
                until("selected $name") { vm.currentQuickFlashSelection()?.displayName == name }
            }
            select("original.img")
            val first = device("55")
            connect(first)
            fun ask(): androidx.appcompat.app.AlertDialog {
                val flash = a.findViewById<View>(R.id.btnQuickExecute)
                until("flash form ready") { flash.isEnabled }
                assertTrue(flash.performClick())
                fun shown(): androidx.appcompat.app.AlertDialog? = ReflectionHelpers.getField(a, "flashConfirmationDialog")
                until("read-only target preview reached confirmation") { shown()?.isShowing == true }
                return requireNotNull(shown())
            }
            fun mustNotSubmit(dialog: androidx.appcompat.app.AlertDialog) {
                dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
                shadowOf(Looper.getMainLooper()).idle()
                val intents = generateSequence { shadowOf(app).nextStartedService }
                assertFalse("a stale confirmation must not hand off to the service",
                    intents.any { it.component?.className == FlashOperationService::class.java.name })
                assertTrue("no prepared operation or USB transfer", vm.runWorkspaceMaintenanceIfIdle {})
            }
            val oldFile = ask()
            select("replacement.img")
            mustNotSubmit(oldFile)
            val oldTarget = ask()
            partition.setSelection(recovery)
            mustNotSubmit(oldTarget)
            partition.setSelection(boot)
            val oldPeer = ask()
            detach(first)
            // Even another device with identical getvar:serialno/product must not inherit consent.
            connect(device("56"))
            mustNotSubmit(oldPeer)
        } finally { screen.pause().stop().destroy(); clear() }
    }

    @Test fun temporaryBootUsesDirectSafChecksOriginalPeerAndRequiresPositiveReview() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        OnboardingGate.complete()
        Wire.boots = 0
        val auth = "qa.neko.stage5.boot"
        val provider = Stage2QaUiBehaviorTest.Provider().also {
            it.content = temp.newFile("qa-boot.img").apply { writeBytes(ByteArray(65536) { 0x4e }) }
            it.attachInfo(app, android.content.pm.ProviderInfo().apply { authority = auth })
        }
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(auth, provider)
        val data = android.content.Intent().setData(android.net.Uri.parse("content://$auth/img"))
        val screen = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val a = screen.get()
            val boot = a.findViewById<View>(R.id.btnToolBoot)
            assertFalse(boot.isEnabled)
            val first = device("57"); connect(first)
            fun open(): Int {
                until("boot form enabled on virtual peer") { boot.isEnabled }
                assertTrue(boot.performClick())
                val request = requireNotNull(shadowOf(a).nextStartedActivityForResult)
                assertEquals(android.content.Intent.ACTION_OPEN_DOCUMENT, request.intent.action)
                assertTrue(request.intent.hasCategory(android.content.Intent.CATEGORY_OPENABLE))
                return request.requestCode
            }
            fun respond(code: Int, result: Int) {
                assertTrue(a.activityResultRegistry.dispatchResult(code, result, data))
                shadowOf(Looper.getMainLooper()).idle()
            }
            respond(open(), android.app.Activity.RESULT_CANCELED)
            val stale = open()
            detach(first); connect(device("58"))
            respond(stale, android.app.Activity.RESULT_OK)
            assertTrue("untrusted replacement peer cannot even open the selected URI", provider.queries.isEmpty())
            assertEquals(0, Wire.boots)
            fun dialog(): androidx.appcompat.app.AlertDialog? = ReflectionHelpers.getField(a, "flashConfirmationDialog")
            // If access expires after the picker, an error must not strand the next request.
            val file = requireNotNull(provider.content)
            provider.content = null
            respond(open(), android.app.Activity.RESULT_OK)
            val state = androidx.lifecycle.ViewModelProvider(a)[OneShotImageReview::class.java]
            until("failed SAF read clears the one-shot request") { state.pending == null }
            assertEquals(0, Wire.boots)
            assertNull(dialog())
            provider.content = file
            respond(open(), android.app.Activity.RESULT_OK)
            until("document metadata verified and review visible") { dialog()?.isShowing == true }
            assertEquals("no DATA/boot until confirmation", 0, Wire.boots)
            vm.fastbootProtocol!!.dataTransportMode = FastbootProtocol.DataTransportMode.SYNC_BULK
            val result = runThroughService {
                assertTrue(requireNotNull(dialog()).getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick())
                shadowOf(Looper.getMainLooper()).idle() // AlertDialog dispatches its listener on main
            }
            assertTrue("virtual DATA and boot should be accepted: $result", result.success)
            assertEquals(1, Wire.boots)
            assertEquals(65536L, provider.content!!.length())
        } finally { screen.pause().stop().destroy(); clear() }
    }

    @Test fun vayuSlotUiIsNotInheritedByAnUnknownOrVirtualAbPeer() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        OnboardingGate.complete()
        val screen = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val a = screen.get()
            fun profile(name: String, product: String, slots: Boolean?, virtualAb: Boolean, expectShown: Boolean) {
                Wire.product = product; Wire.slots = slots; Wire.virtualAb = virtualAb
                val d = device(name)
                connect(d)
                val quick = a.findViewById<View>(R.id.btnQuickSlot)
                val mass = a.findViewById<View>(R.id.btnMassSlot)
                // Renderability within each page. A wrapper may validly hide the selector.
                fun onPage(control: View, pageId: Int): Boolean {
                    val chain = generateSequence(control) { it.parent as? View }.takeWhile { it.id != pageId }
                    return chain.all { it.visibility == View.VISIBLE }
                }
                assertEquals("quick: $product, slotted=$slots", expectShown, onPage(quick, R.id.fastbootQuickSection))
                assertEquals("mass: $product, slotted=$slots", expectShown, onPage(mass, R.id.fastbootMassSection))
                assertTrue(vm.disconnectIfCurrentUsbDevice(d))
                until("detached between profiles") { vm.connectionState.value == DeviceViewModel.ConnectionState.NONE &&
                    vm.runWorkspaceMaintenanceIfIdle {} }
            }
            profile("21", "vayu", false, false, false)
            profile("22", "unknown-product", null, false, true)
            profile("23", "qa-ab", true, false, true)
            profile("24", "qa-virtual-ab", true, true, true)
            profile("25", "vayu", true, false, true) // positive A/B evidence wins over a product-name hint
        } finally {
            Wire.product = "qa-board"; Wire.slots = true; Wire.virtualAb = false
            screen.pause().stop().destroy(); clear()
        }
    }

    private fun runThroughService(command: () -> Unit): DeviceViewModel.OperationProgress {
        val controller = Robolectric.buildService(FlashOperationService::class.java).create()
        try {
            command()
            val intent = generateSequence { shadowOf(app).nextStartedService }
                .first { it.component?.className == FlashOperationService::class.java.name }
            controller.get().onStartCommand(intent, 0, 1)
            until("service operation has drained") {
                vm.operationProgress.value?.finished == true && vm.operationActive.value == false &&
                    vm.runWorkspaceMaintenanceIfIdle {}
            }
            return requireNotNull(vm.operationProgress.value)
        } finally { controller.destroy() }
    }

    private fun detach(drop: UsbDevice): List<String> {
        val before = vm.logSnapshot().size
        assertTrue(vm.disconnectIfCurrentUsbDevice(drop))
        until("detached") { vm.connectionState.value == DeviceViewModel.ConnectionState.NONE && vm.runWorkspaceMaintenanceIfIdle {} }
        return vm.logSnapshot().drop(before)
    }

    @Test fun acknowledgedRebootSuppressesOnlyItsOwnCableWarning() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        try {
            val first = device("13"); connect(first)
            Wire.rebootReply = "OKAY"
            assertTrue(runThroughService { vm.runFastbootCommand("reboot-recovery") }.success)
            val cableWarning = app.getString(R.string.link_usb_detached)
            val rebootDetach = detach(first)
            assertFalse(rebootDetach.toString(), rebootDetach.any { cableWarning in it })
            val second = device("14"); connect(second)
            val realDetach = detach(second)
            assertTrue("previous receipt leaked to a different generation: $realDetach", realDetach.any { cableWarning in it })
        } finally { clear() }
    }

    @Test fun rejectedRebootNeverSuppressesARealUnplugAndNeverReportsSuccess() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        try {
            val d = device("15"); connect(d)
            Wire.rebootReply = "FAILoperator-denied"
            val rejected = runThroughService { vm.runFastbootCommand("reboot-recovery") }
            assertFalse(rejected.toString(), rejected.success)
            assertEquals(DeviceViewModel.OperationOutcomeKind.FAILED, rejected.outcome)
            val realDetach = detach(d)
            assertTrue(realDetach.toString(), realDetach.any { app.getString(R.string.link_usb_detached) in it })
        } finally { Wire.rebootReply = "OKAY"; clear() }
    }

    @Test fun flashOnlyConsumesReviewedInputsAfterAllRequiredFinalReceipts() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        try {
            connect(device("17"))
            val f = temp.newFile("recovery_a.img").apply { writeBytes(ByteArray(65536) { 0x4e }) }
            val source = FirmwareSource.WorkspaceFile(f)
            val proto = requireNotNull(vm.fastbootProtocol)
            proto.dataTransportMode = FastbootProtocol.DataTransportMode.SYNC_BULK
            val review = ReviewedFlashTargets(proto, listOf("recovery_a"))
            vm.selectQuickFlashSource(source)
            until("quick ready") { vm.currentQuickFlashSelection() != null }
            val selection = requireNotNull(vm.currentQuickFlashSelection())
            fun quick() = runThroughService {
                vm.runFlash("recovery_a", source, expectedSizeBytes = selection.expectedSizeBytes,
                    reviewed = review, consumeSelection = selection)
            }
            Wire.flashReply = "FAILoperator-refused"
            assertFalse(quick().success)
            assertSame(selection, vm.currentQuickFlashSelection())
            Wire.flashReply = "OKAY"
            assertTrue(quick().success)
            until("consumed Quick input") { vm.quickFlashSource.value?.selection == null }
            assertTrue(f.exists())

            vm.addFlashQueueFile("recovery_a", f)
            until("queue durable") { vm.queueSourceState.value?.saving == false }
            val draft = vm.currentFlashOperationDraft()
            fun mass() = runThroughService { vm.executeReviewedFlashQueue(draft, draft, review) }
            Wire.flashReply = "FAILoperator-refused"
            assertFalse(mass().success)
            assertEquals(draft, vm.currentFlashOperationDraft())
            Wire.flashReply = "OKAY"
            assertTrue(mass().success)
            until("consumed Mass row") { vm.currentFlashOperationDraft().isEmpty }
            assertEquals(65536L, f.length())
        } finally { Wire.flashReply = "OKAY"; clear() }
    }

    @Test fun terminalFlashReceiptIdentifiesExactPartitionAndImageButNotTransportInternals() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        OnboardingGate.complete()
        val screen = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            connect(device("16"))
            // In-memory sink: exactly 64 KiB of a fixed pattern; never touches a real endpoint.
            val f = temp.newFile("qa-signed-image.img").apply { writeBytes(ByteArray(65536) { 0x4e }) }
            vm.fastbootProtocol!!.dataTransportMode = FastbootProtocol.DataTransportMode.SYNC_BULK
            Wire.flashReply = "OKAY"
            val receipt = runThroughService { vm.runFlash("recovery_a", f) }
            assertTrue(receipt.toString(), receipt.success)
            val a = screen.get()
            val strip = a.findViewById<View>(R.id.cardOperationStrip)
            until("completion card visible") { strip.visibility == View.VISIBLE }
            assertTrue(strip.performClick())
            val sheet = ReflectionHelpers.getField<BottomSheetDialog>(a, "operationCenterDialog")
            assertTrue("completion sheet visible", sheet.isShowing)
            fun visibleText(view: View): String {
                if (view.visibility != View.VISIBLE) return ""
                if (view is TextView) return view.text.toString()
                return if (view is ViewGroup) (0 until view.childCount).joinToString("\n") { visibleText(view.getChildAt(it)) } else ""
            }
            val presentation = visibleText(requireNotNull(sheet.window).decorView)
            assertTrue("missing concrete target: $presentation", "recovery_a" in presentation)
            assertTrue("missing image identity: $presentation", f.name in presentation)
            for (technical in listOf("USBFS", "bulkTransfer", "pipeline")) {
                assertFalse(presentation, presentation.contains(technical, ignoreCase = true))
            }
            assertFalse(presentation, Regex("""\bETA\b""", RegexOption.IGNORE_CASE).containsMatchIn(presentation))
            sheet.dismiss()
            Wire.flashReply = "FAILwrite-refused"
            val failure = runThroughService { vm.runFlash("recovery_a", f) }
            assertFalse(failure.toString(), failure.success)
            assertEquals(DeviceViewModel.OperationOutcomeKind.FAILED, failure.outcome)
        } finally { Wire.flashReply = "OKAY"; screen.pause().stop().destroy(); clear() }
    }
}
