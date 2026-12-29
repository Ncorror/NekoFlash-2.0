package ru.forum.adbfastboottool

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [FastbootSlotTargetsTest.ScriptedUsbConnection::class])
class FastbootSlotTargetsTest {
    @Test fun aOnlyPartitionStaysLiteralForEverySlotChoice() {
        assertLiteralPartition("OKAYno")
    }

    @Test fun unsupportedHasSlotDoesNotRequireSlotTopology() {
        assertLiteralPartition("FAILunknown variable")
    }

    @Test fun mixedPartitionsResolveIndependentlyAndOtherUsesTheLiveSlot() {
        withProtocol(
            "getvar:has-slot:boot" to "OKAYyes",
            "getvar:slot-count" to "OKAY2",
            "getvar:current-slot" to "OKAYa",
            "getvar:has-slot:super" to "OKAYno",
            "getvar:has-slot:boot" to "OKAYyes",
            "getvar:slot-count" to "OKAY2",
            "getvar:current-slot" to "OKAYb",
            "getvar:has-slot:boot" to "OKAYyes",
            "getvar:slot-count" to "OKAY2"
        ) { protocol ->
            assertEquals(listOf("boot_b"), protocol.resolveSlotPartitionTargets("boot", "other"))
            assertEquals(listOf("super"), protocol.resolveSlotPartitionTargets("super", "all"))
            assertEquals(listOf("boot_a"), protocol.resolveSlotPartitionTargets("boot", "other"))
            assertEquals(listOf("boot_a", "boot_b"), protocol.resolveSlotPartitionTargets("boot", "all"))
        }
    }

    @Test fun scriptEraseConfirmsAndSendsOnlyFrozenTargets() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        val app = RuntimeEnvironment.getApplication()
        val vm = DeviceViewModel(app)
        ReflectionHelpers.setField(vm, "localScriptExecutionActive", true)
        val invoke = DeviceViewModel::class.java.getDeclaredMethod("executeScriptFastbootCommand",
            List::class.java, java.io.File::class.java, FastbootProtocol::class.java, Function0::class.java)
            .also { it.isAccessible = true }
        try {
            fun scenario(slot: String, partition: String, targets: List<String>, query: List<Pair<String, String>>,
                approve: Boolean) {
                val mutations = if (approve) targets.map { "erase:$it" to "OKAY" } else emptyList()
                withProtocol(*(query + mutations).toTypedArray()) { protocol ->
                    val task = java.util.concurrent.FutureTask {
                        invoke.invoke(vm, listOf("--slot=$slot", "erase", partition), app.cacheDir, protocol, {})
                            as FastbootShellBridge.Result
                    }
                    Thread(task).apply { isDaemon = true }.start()
                    try {
                        val deadline = System.nanoTime() + 5_000_000_000L
                        var request: DeviceViewModel.LocalScriptConfirmationRequest? = null
                        do {
                            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                            request = vm.localScriptConfirmation.value
                            if (request == null && !task.isDone) Thread.sleep(5)
                        } while (request == null && !task.isDone && System.nanoTime() < deadline)
                        val actual = requireNotNull(request)
                        assertEquals(app.getString(R.string.rom_script_erase, targets.joinToString(", ")), actual.message)
                        vm.answerLocalScriptConfirmation(actual, approve)
                        assertEquals(if (approve) 0 else 130, task.get(5, java.util.concurrent.TimeUnit.SECONDS).exitCode)
                        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                    } finally { task.cancel(true) }
                }
            }
            val ab = listOf("getvar:has-slot:boot" to "OKAYyes", "getvar:slot-count" to "OKAY2")
            scenario("b", "boot", listOf("boot_b"), ab, true)
            scenario("all", "boot", listOf("boot_a", "boot_b"), ab, true)
            scenario("other", "boot", listOf("boot_b"), ab + ("getvar:current-slot" to "OKAYa"), false)
            scenario("all", "boot_a", listOf("boot_a"), emptyList(), true)
            scenario("b", "userdata", listOf("userdata"), listOf("getvar:has-slot:userdata" to "OKAYno"), true)
            withProtocol("getvar:has-slot:boot" to "FAILunsupported") { protocol ->
                val result = invoke.invoke(vm, listOf("--slot=b", "erase", "boot"), app.cacheDir, protocol, {})
                    as FastbootShellBridge.Result
                assertEquals(1, result.exitCode)
            }
        } finally {
            ReflectionHelpers.setField(vm, "localScriptExecutionActive", false)
            ReflectionHelpers.callInstanceMethod<Void>(vm, "onCleared")
        }
    }

    @Test fun recordingBulkTransportGetsOnlyThePinnedProviderImage() {
        val dir = RuntimeEnvironment.getApplication().cacheDir
        val external = java.io.File.createTempFile("mutable", ".img", dir)
        try {
            external.writeText("alpha")
            var opens = 0
            PreparedFlashSource.prepare("provider", dir, 1024, 0, 5, {}) {
                if (++opens > 1) external.writeText("different image and size")
                FirmwareSource.WorkspaceFile(external).open()
            }.use { prepared ->
                external.writeText("other")
                withProtocol("getvar:max-download-size" to "OKAY1024", "download:00000005" to "DATA00000005",
                    "alpha" to "OKAY", "flash:boot_b" to "OKAY") { protocol ->
                    protocol.dataTransportMode = FastbootProtocol.DataTransportMode.SYNC_BULK
                    assertEquals(true, protocol.flashPartitionDetailed("boot_b", prepared).success)
                }
                assertEquals(1, opens)
            }
        } finally { external.delete() }
    }

    private fun assertLiteralPartition(response: String) {
        val choices = listOf(null, "a", "b", "all", "other")
        val exchanges = choices.map { "getvar:has-slot:recovery" to response }.toTypedArray()
        withProtocol(*exchanges) { protocol ->
            for (choice in choices) {
                assertEquals(listOf("recovery"), protocol.resolveSlotPartitionTargets("recovery", choice))
            }
        }
    }

    private fun withProtocol(vararg exchanges: Pair<String, String>, test: (FastbootProtocol) -> Unit) {
        val connection = Shadow.newInstanceOf(UsbDeviceConnection::class.java)
        val script = Shadow.extract<ScriptedUsbConnection>(connection)
        script.exchanges.addAll(exchanges)
        val usbManager = RuntimeEnvironment.getApplication().getSystemService(UsbManager::class.java)
        val protocol = FastbootProtocol(usbManager, Shadow.newInstanceOf(UsbDevice::class.java), {})

        // Start with an open synthetic session and exercise production GETVAR parsing and sequencing.
        ReflectionHelpers.setField(protocol, "connection", connection)
        ReflectionHelpers.setField(protocol, "endpointIn", endpoint(0x81))
        ReflectionHelpers.setField(protocol, "endpointOut", endpoint(0x01))
        ReflectionHelpers.setField(protocol, "fastbootInterface", Shadow.newInstanceOf(UsbInterface::class.java))
        ReflectionHelpers.setField(protocol, "sessionState", FastbootProtocol.SessionState.IDLE)

        test(protocol)
        assertEquals(emptyList<Pair<String, String>>(), script.exchanges.toList())
        assertEquals(null, script.pendingResponse)
        assertEquals(FastbootProtocol.SessionState.IDLE, protocol.currentSessionState)
    }

    private fun endpoint(address: Int): UsbEndpoint = ReflectionHelpers.callConstructor(
        UsbEndpoint::class.java,
        ClassParameter.from(Int::class.javaPrimitiveType, address),
        ClassParameter.from(Int::class.javaPrimitiveType, UsbConstants.USB_ENDPOINT_XFER_BULK),
        ClassParameter.from(Int::class.javaPrimitiveType, 64),
        ClassParameter.from(Int::class.javaPrimitiveType, 0)
    )

    @Implements(UsbDeviceConnection::class)
    class ScriptedUsbConnection {
        val exchanges = ArrayDeque<Pair<String, String>>()
        var pendingResponse: String? = null
            private set

        @Implementation
        protected fun bulkTransfer(endpoint: UsbEndpoint, buffer: ByteArray, length: Int, timeout: Int): Int =
            bulkTransfer(endpoint, buffer, 0, length, timeout)

        @Implementation
        protected fun bulkTransfer(endpoint: UsbEndpoint, buffer: ByteArray, offset: Int, length: Int, timeout: Int): Int {
            if (endpoint.direction == UsbConstants.USB_DIR_OUT) {
                check(pendingResponse == null) { "Previous USB response was not read" }
                val command = String(buffer, offset, length, Charsets.US_ASCII)
                val (expected, response) = checkNotNull(exchanges.removeFirstOrNull()) { "Unexpected USB command: $command" }
                assertEquals(expected, command)
                pendingResponse = response
                return length
            }

            val response = checkNotNull(pendingResponse) { "USB IN read without a command" }
            val bytes = response.toByteArray(Charsets.US_ASCII)
            check(bytes.size <= length)
            bytes.copyInto(buffer, destinationOffset = offset)
            pendingResponse = null
            return bytes.size
        }
    }
}
