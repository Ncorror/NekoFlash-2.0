package ru.forum.adbfastboottool

import android.app.Application
import android.hardware.usb.*
import android.os.Looper
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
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

/** Uses the VM's real callback wiring + real foreground service. The virtual peer accepts
 * only read-only getvar commands, not flash, erase or reboot. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en", shadows = [Stage3QaFastbootTerminalTest.Manager::class, Stage3QaFastbootTerminalTest.Wire::class])
class Stage3QaFastbootTerminalTest {
    @get:Rule val temp = TemporaryFolder()

    @Implements(UsbManager::class)
    class Manager {
        @Implementation protected fun openDevice(device: UsbDevice): UsbDeviceConnection {
            check(device.deviceName == "/dev/bus/usb/qa")
            return Shadow.newInstanceOf(UsbDeviceConnection::class.java)
        }
    }

    @Implements(UsbDeviceConnection::class)
    class Wire {
        private val rx = ArrayDeque<String>()
        private var breakRead = false
        @Implementation protected fun claimInterface(iface: UsbInterface, force: Boolean) = force && iface.id == 0
        @Implementation protected fun releaseInterface(iface: UsbInterface) = iface.id == 0
        @Implementation protected fun close() = Unit
        @Implementation protected fun bulkTransfer(ep: UsbEndpoint, buf: ByteArray, len: Int, timeout: Int) =
            bulkTransfer(ep, buf, 0, len, timeout)
        @Implementation protected fun bulkTransfer(ep: UsbEndpoint, buf: ByteArray, off: Int, len: Int, timeout: Int): Int {
            check(timeout >= 0)
            if (ep.direction == UsbConstants.USB_DIR_OUT) {
                val cmd = String(buf, off, len, Charsets.US_ASCII)
                check(cmd.startsWith("getvar:")) { "read-only fixture: $cmd" }
                when (cmd) {
                    "getvar:qa-missing" -> rx.addAll(listOf("INFOsame device line", "INFOsame device line", "FAILqa-vendor-rejected"))
                    "getvar:qa-offline" -> breakRead = true
                    "getvar:product" -> rx.addLast("OKAYqa-product")
                    "getvar:serialno" -> rx.addLast("OKAYqa-serial")
                    else -> rx.addLast("FAILunsupported")
                }
                return len
            }
            if (breakRead) throw IllegalStateException("qa-USB-driver-disconnect")
            val reply = rx.removeFirst().toByteArray(Charsets.US_ASCII)
            check(reply.size <= len)
            reply.copyInto(buf, off)
            return reply.size
        }
    }

    private fun until(reason: String, ok: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (ok()) return
            Thread.sleep(5)
        } while (System.nanoTime() < deadline)
        fail(reason)
    }

    @Test fun peerOutputAndEachOperationOutcomeSurviveAnUnacknowledgedReadOnlyCommand() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        val app: Application = RuntimeEnvironment.getApplication()
        val vm = DeviceSessionStore.get(app)
        val root = temp.newFolder()
        vm.configureLogDirectory(root)
        val service = Robolectric.buildService(FlashOperationService::class.java).create()
        try {
            fun endpoint(addr: Int): UsbEndpoint = ReflectionHelpers.callConstructor(UsbEndpoint::class.java,
                ClassParameter.from(Int::class.javaPrimitiveType, addr),
                ClassParameter.from(Int::class.javaPrimitiveType, UsbConstants.USB_ENDPOINT_XFER_BULK),
                ClassParameter.from(Int::class.javaPrimitiveType, 64),
                ClassParameter.from(Int::class.javaPrimitiveType, 0))
            val iface = Shadow.newInstanceOf(UsbInterface::class.java).apply {
                ReflectionHelpers.setField(this, "mClass", 255)
                ReflectionHelpers.setField(this, "mSubclass", 0x42)
                ReflectionHelpers.setField(this, "mProtocol", 3)
                ReflectionHelpers.setField(this, "mEndpoints", arrayOf(endpoint(0x81), endpoint(1)))
            }
            val device = Shadow.newInstanceOf(UsbDevice::class.java).apply {
                ReflectionHelpers.setField(this, "mName", "/dev/bus/usb/qa")
                ReflectionHelpers.setField(this, "mProductName", "QA")
                ReflectionHelpers.setField(this, "mInterfaces", arrayOf(iface))
            }
            vm.connectDevice(app.getSystemService(UsbManager::class.java),
                requireNotNull(UsbDeviceInspector.selectPrimaryCandidate(device)))
            until("virtual Fastboot handshake: " + vm.logSnapshot()) {
                vm.connectionState.value == DeviceViewModel.ConnectionState.FASTBOOT && vm.runWorkspaceMaintenanceIfIdle {}
            }
            fun command(id: Int, name: String) {
                vm.withTerminalCommand("FASTBOOT") { vm.runFastbootCommand(name, heavy = false) }
                val intent = generateSequence { shadowOf(app).nextStartedService }
                    .first { it.component?.className == FlashOperationService::class.java.name }
                service.get().onStartCommand(intent, 0, id)
                until("result for $name") { vm.terminalRun == null && vm.operationProgress.value?.finished == true &&
                    vm.operationActive.value == false && vm.runWorkspaceMaintenanceIfIdle {} }
            }
            command(1, "getvar:qa-missing")
            val first = vm.terminalSnapshot()
            assertEquals(first.toString(), 2, first.count { "same device line" in it })
            assertTrue(first.toString(), first.any { "qa-vendor-rejected" in it })
            assertEquals(DeviceViewModel.OperationOutcomeKind.FAILED, vm.operationProgress.value!!.outcome)
            command(2, "getvar:qa-offline")
            val rows = vm.terminalSnapshot().drop(first.size)
            val actual = vm.operationProgress.value!!
            assertEquals(rows.toString(), DeviceViewModel.OperationOutcomeKind.INTERRUPTED, actual.outcome)
            assertFalse(actual.success)
            assertEquals(rows.toString(), 1, rows.count { line -> line.contains(actual.detail) })
            assertTrue(actual.detail, actual.detail.contains("connect", ignoreCase = true))
            assertFalse(rows.toString(), rows.any { "qa-USB-driver-disconnect" in it || "USB_IO_ERROR" in it || "SESSION BROKEN" in it })
            runBlocking { vm.awaitDiagnosticWrites() }
            val journal = root.walkTopDown().filter { it.isFile && it.extension == "txt" }.joinToString("\n") { it.readText() }
            assertTrue("lost original driver exception", "IllegalStateException: qa-USB-driver-disconnect" in journal)
        } finally {
            service.destroy()
            DeviceSessionStore.viewModelStore.clear()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
