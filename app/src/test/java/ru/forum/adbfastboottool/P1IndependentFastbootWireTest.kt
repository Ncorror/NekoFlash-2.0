package ru.forum.adbfastboottool

import android.app.Application
import android.hardware.usb.*
import android.os.Looper
import java.io.File
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.CRC32
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Job
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** Uses only a scripted USB shadow; no manager.openDevice or real device. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [P1IndependentFastbootWireTest.Peer::class])
class P1IndependentFastbootWireTest {
    @get:Rule val tmp = TemporaryFolder()

    @Implements(UsbDeviceConnection::class)
    class Peer {
        var size = "00001000"
        val source = ByteArray(4096) { ((it * 31 + it / 257) and 255).toByte() }
        val commands = CopyOnWriteArrayList<String>()
        val ranges = mutableListOf<IntRange>()
        var failAfter: Int? = null
        var onCommand: (String) -> Unit = {}
        var onResponseRead: () -> Unit = {}
        var onData: () -> Unit = {}
        var nextCommandWriteResult: Int? = null
        var liveReplyOverride: String? = null
        var nextReadException: RuntimeException? = null
        val variables = mutableMapOf<String, String>()
        // Null for every existing test. When enabled ONLY the listed getvars are accepted.
        var inventoryReplies: Map<String, List<String>>? = null
        var maxDownload = 8192
        val transfers = mutableListOf<ByteArray>()
        private var remaining = 0
        private val data = ByteArrayOutputStream()
        private val rx = ArrayDeque<ByteArray>()
        private fun text(s: String) { rx.addLast(s.toByteArray(Charsets.US_ASCII)) }
        private fun number(s: String) = if (s.startsWith("0x", true)) s.drop(2).toInt(16) else s.toInt()
        private fun write(cmd: String) {
            commands += cmd
            onCommand(cmd)
            inventoryReplies?.let { script ->
                check(cmd.startsWith("getvar:") && cmd in script) { "Unexpected inventory wire request: $cmd" }
                script.getValue(cmd).forEach(::text)
                return
            }
            when {
                cmd == "getvar:partition-size:boot" -> text("OKAY" + size)
                cmd.startsWith("download:") -> {
                    remaining = cmd.substringAfter(':').toInt(16)
                    check(remaining in 1..maxDownload)
                    data.reset()
                    text("DATA%08x".format(remaining))
                }
                cmd.startsWith("flash:") -> text("OKAY")
                cmd == "getvar:max-download-size" -> text("OKAY0x" + maxDownload.toString(16))
                cmd == "getvar:slot-count" -> text("OKAY2")
                cmd == "getvar:current-slot" -> text("OKAY" + (variables["current-slot"] ?: "a"))
                cmd == "getvar:has-slot:boot" -> text("OKAYyes")
                cmd.startsWith("getvar:") -> text(variables[cmd.removePrefix("getvar:")]?.let { "OKAY$it" } ?: "FAILunknown")
                cmd.startsWith("erase:") -> text("OKAY")
                cmd.startsWith("fetch:boot") -> {
                    val fields = cmd.split(':')
                    val off = fields.getOrNull(2)?.let(::number) ?: 0
                    val len = fields.getOrNull(3)?.let(::number) ?: source.size
                    check(off >= 0 && len > 0 && off + len <= source.size)
                    ranges += off until off + len
                    if (failAfter?.let { off >= it } == true) { text("FAILread"); return }
                    text("DATA%08x".format(len))
                    rx.addLast(source.copyOfRange(off, off+len))
                    text("OKAY")
                }
                else -> error("unexpected mutation or command: " + cmd)
            }
        }
        @Implementation protected fun bulkTransfer(ep: UsbEndpoint, buf: ByteArray, len: Int, timeout: Int): Int =
            bulkTransfer(ep, buf, 0, len, timeout)
        @Implementation protected fun bulkTransfer(ep: UsbEndpoint, buf: ByteArray, off: Int, len: Int, timeout: Int): Int {
            if (ep.direction == UsbConstants.USB_DIR_OUT) {
                check(rx.isEmpty())
                if (remaining > 0) {
                    check(len <= remaining)
                    data.write(buf,off,len)
                    onData()
                    remaining -= len
                    if (remaining == 0) { transfers += data.toByteArray(); text("OKAY") }
                    return len
                }
                nextCommandWriteResult?.let {
                    nextCommandWriteResult = null
                    commands += String(buf, off, len, Charsets.US_ASCII)
                    return it
                }
                liveReplyOverride?.let {
                    liveReplyOverride = null
                    commands += String(buf, off, len, Charsets.US_ASCII)
                    text(it)
                    return len
                }
                write(String(buf, off, len, Charsets.US_ASCII))
                return len
            }
            onResponseRead()
            nextReadException?.let { nextReadException = null; throw it }
            val next = rx.removeFirst()
            val n = minOf(next.size, len)
            next.copyInto(buf, off, 0, n)
            if (n < next.size) rx.addFirst(next.copyOfRange(n, next.size))
            return n
        }
    }

    private fun fixture(
        user: (String) -> Unit = {},
        trace: (String) -> Unit = {},
        failed: ((FastbootProtocol.SessionFailure) -> Unit)? = null,
        progress: (NativeTransferProgress.Metrics) -> Unit = {},
        writing: (String) -> Unit = {},
        clockNs: () -> Long = System::nanoTime
    ): Pair<FastbootProtocol, Peer> {
        val c = Shadow.newInstanceOf(UsbDeviceConnection::class.java)
        val p = FastbootProtocol(RuntimeEnvironment.getApplication().getSystemService(UsbManager::class.java),
            Shadow.newInstanceOf(UsbDevice::class.java), user, onLogVerbose = trace, onSessionFailure = failed,
            onProgress = progress, onWritingPartition = writing, dataClockNs = clockNs)
        fun ep(addr: Int): UsbEndpoint = ReflectionHelpers.callConstructor(UsbEndpoint::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType, addr),
            ClassParameter.from(Int::class.javaPrimitiveType, UsbConstants.USB_ENDPOINT_XFER_BULK),
            ClassParameter.from(Int::class.javaPrimitiveType, 64),
            ClassParameter.from(Int::class.javaPrimitiveType, 0))
        ReflectionHelpers.setField(p, "connection", c)
        ReflectionHelpers.setField(p, "endpointIn", ep(0x81))
        ReflectionHelpers.setField(p, "endpointOut", ep(0x01))
        ReflectionHelpers.setField(p, "fastbootInterface", Shadow.newInstanceOf(UsbInterface::class.java))
        ReflectionHelpers.setField(p, "sessionState", FastbootProtocol.SessionState.IDLE)
        ReflectionHelpers.setField(p, "cachedDiagnostics", FastbootProtocol.DeviceDiagnostics(
            currentSlot="a", slotCount="2", isUserspace="yes", unlocked="yes", maxFetchSizeBytes=512))
        p.dataTransportMode = FastbootProtocol.DataTransportMode.SYNC_BULK
        return p to Shadow.extract<Peer>(c)
    }

    @Test fun partialGetvarAllRetainsItsWireFailureAfterAReadOnlyBackfill() {
        val (p, peer) = fixture()
        peer.inventoryReplies = mapOf(
            "getvar:all" to listOf("INFOpartition-type:boot: raw", "TEXTis-logical:boot: no",
                "INFOhas-slot:boot: no", "FAILnot all variables are available"),
            "getvar:partition-size:boot" to listOf("OKAY100000000")
        )
        val inventory = requireNotNull(p.collectPartitionInventory(FastbootProtocol.DeviceDiagnostics()))
        assertFalse(inventory.complete)
        assertEquals("FAIL", inventory.finalStatus)
        assertEquals("not all variables are available", inventory.finalMessage)
        assertEquals(4294967296L, inventory.partition("boot")?.sizeBytes)
        assertEquals(1, inventory.pointQueryCount)
        assertEquals(listOf("getvar:all", "getvar:partition-size:boot"), peer.commands)
    }

    @Test fun outrightGetvarAllFailureDoesNotStartFallbackDiscovery() {
        val (p, peer) = fixture()
        peer.inventoryReplies = mapOf("getvar:all" to listOf("FAILunknown variable"))
        assertNull(p.collectPartitionInventory(FastbootProtocol.DeviceDiagnostics()))
        assertEquals(listOf("getvar:all"), peer.commands)
        assertFalse("a bootloader FAIL is not a broken transport", p.isSessionBroken)
    }

    @Test fun cancellingAnInflightInventoryProbeNeverSendsTheNextProbeOrReturnsASnapshot() {
        val (p, peer) = fixture()
        peer.inventoryReplies = mapOf(
            "getvar:all" to listOf("INFOpartition-type:boot: raw", "OKAY"),
            "getvar:partition-size:boot" to listOf("OKAY100000000")
        )
        var cancelledDuringRead = false
        peer.onResponseRead = {
            if (peer.commands.last() == "getvar:partition-size:boot") {
                cancelledDuringRead = true
                p.cancel()
            }
        }
        assertNull(p.collectPartitionInventory(FastbootProtocol.DeviceDiagnostics()))
        assertTrue("fixture must cancel while the first point query is in flight", cancelledDuringRead)
        assertEquals(listOf("getvar:all", "getvar:partition-size:boot"), peer.commands)
    }

    @Test fun onlyConfirmedRebootIsAnExpectedDetachForRawAndTerminalPaths() {
        for (terminal in listOf(false, true)) {
            val (p, peer) = fixture()
            peer.liveReplyOverride = "OKAY"
            assertTrue(if (terminal) p.runTerminalCommand("reboot-recovery") else p.sendCommand("reboot-recovery"))
            assertEquals("reboot-recovery", p.rebootDetach.detach())
            assertNull("receipt is consumed only once", p.rebootDetach.detach())
            assertFalse("a detached session cannot send another command", p.sendCommand("reboot"))
            assertEquals(listOf("reboot-recovery"), peer.commands)
        }
    }

    @Test fun unsupportedGetVarDoesNotDisqualifyFastbootAndARejectedRebootIsNotExpectedDetach() {
        val (p, peer) = fixture()
        peer.liveReplyOverride = "FAILunsupported product"
        assertEquals("", p.qualifyConnection(settleMs = 0))
        peer.liveReplyOverride = "FAILnot supported"
        assertFalse(p.runTerminalCommand("reboot-recovery"))
        assertNull(p.rebootDetach.detach())
    }

    @Test fun validWireHeaderStillAcceptsOemPayloadPadding() {
        val (p, peer) = fixture()
        peer.liveReplyOverride = "OKAYvayu\u0000\u0000 \r\n"
        assertEquals("vayu", p.qualifyConnection(settleMs = 0))
    }

    @Test fun malformedWirePrefixMustNotBecomeAnOkayAfterTextCleanup() {
        for (invalid in listOf(" OKAYvayu", "O\u0000KAYvayu")) {
            val (p, peer) = fixture()
            peer.liveReplyOverride = invalid
            // No other reply exists. The fake peer throws on that next read; it must
            // not be incorrectly qualified by treating a malformed header as OKAY.
            assertTrue(runCatching { p.qualifyConnection(settleMs = 0) }.isFailure)
            assertTrue(p.isSessionBroken)
        }
    }

    @Test fun unrelatedNextCommandInvalidatesRebootReceipt() {
        val (p, peer) = fixture()
        peer.liveReplyOverride = "OKAY"
        assertTrue(p.sendCommand("reboot-fastboot"))
        peer.liveReplyOverride = "OKAYvayu"
        assertEquals("vayu", p.getVar("product"))
        assertNull(p.rebootDetach.detach())
    }

    @Test fun dataCompletionPrecedesPartitionWriteAndIsNotASuccessReceipt() {
        for (acceptWrite in listOf(false, true)) {
            val events = mutableListOf<String>()
            var now = 0L
            val (p, peer) = fixture(progress = { if (it.percent == 100) events += "data:${it.confirmedBytes}" },
                writing = { events += "write:$it"; now += 20_000_000_000L }, clockNs = { now })
            peer.onData = {
                now += 3_000_000_000L
                if (!acceptWrite) peer.liveReplyOverride = "FAILpartition is read-only"
            }
            val payload = tmp.newFile().also { it.writeBytes(ByteArray(4096)) }
            val result = p.flashPartitionDetailed("recovery", payload)
            assertEquals(listOf("data:4096", "write:recovery"), events)
            assertEquals(acceptWrite, result.success)
            assertEquals(4096L, result.dataBytesTransferred)
            if (acceptWrite) assertEquals(3_000_000_000L, result.dataElapsedNs) else
                assertEquals(FastbootProtocol.FlashFailureKind.PROTOCOL, result.failureKind)
        }
    }

    @Test fun detachDoesNotReleaseUsbHandleUnderAnInFlightReadOnlyPreview() {
        val (p, peer) = fixture()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val closing = java.util.concurrent.atomic.AtomicReference<Boolean>()
        val lock = ReflectionHelpers.getField<java.util.concurrent.locks.ReentrantLock>(p, "transactionLock")
        peer.variables["has-slot:boot"] = "yes"
        peer.onResponseRead = {
            entered.countDown()
            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
        }
        val preview = Thread { p.getVar("has-slot:boot") }
        val closer = Thread { closing.set(p.disconnect()) }
        preview.start()
        try {
            assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS))
            closer.start()
            val until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
            while (closer.isAlive && !lock.hasQueuedThread(closer) && System.nanoTime() < until) Thread.yield()
            assertTrue("Should await actual Java USB read, not only native drain", lock.hasQueuedThread(closer))
            assertTrue(p.isConnected)
        } finally {
            release.countDown()
            preview.join(5_000)
            closer.join(5_000)
        }
        assertEquals(true, closing.get())
        assertFalse(p.isConnected)
        assertEquals(listOf("getvar:has-slot:boot"), peer.commands)
    }

    @Test fun ambiguousCommandSendPublishesOneIncidentAndKeepsTechnicalDetailOffTranscript() {
        val user = mutableListOf<String>()
        val trace = mutableListOf<String>()
        val incidents = mutableListOf<FastbootProtocol.SessionFailure>()
        val (p, peer) = fixture(user::add, trace::add, incidents::add)
        peer.nextCommandWriteResult = -1
        assertFalse(p.runTerminalCommand("getvar:product"))
        assertFalse(p.runTerminalCommand("getvar:product"))
        assertEquals(listOf("getvar:product"), peer.commands)
        assertEquals(FastbootProtocol.BrokenReasonCode.SHORT_WRITE, incidents.single().code)
        assertTrue(incidents.single().commandMayHaveRun)
        assertEquals(incidents.single(), p.sessionFailure)
        assertTrue("lower layer must not print its own user error: $user", user.isEmpty())
        assertTrue(trace.any { it.contains("ambiguous: -1/") })
        assertTrue(trace.any { it.contains("FASTBOOT SESSION BROKEN") })
    }

    @Test fun bootloaderFailRemainsVisibleAndDoesNotBreakTransport() {
        val user = mutableListOf<String>()
        val trace = mutableListOf<String>()
        val incidents = mutableListOf<FastbootProtocol.SessionFailure>()
        val (p, peer) = fixture(user::add, trace::add, incidents::add)
        peer.liveReplyOverride = "FAILdata read timeout while reading property"
        assertFalse(p.runTerminalCommand("getvar:product"))
        assertEquals(listOf("❌ Fastboot FAIL: data read timeout while reading property"), user)
        assertTrue(incidents.isEmpty())
        assertNull(p.sessionFailure)
        peer.liveReplyOverride = "OKAYvayu"
        assertTrue(p.runTerminalCommand("getvar:product"))
    }

    @Test fun thrownUsbReadRetainsCauseInTraceWithoutMisreportingPhysicalDetachOrReplaying() {
        val user = mutableListOf<String>()
        val trace = mutableListOf<String>()
        val incidents = mutableListOf<FastbootProtocol.SessionFailure>()
        val (p, peer) = fixture(user::add, trace::add, incidents::add)
        val fault = IllegalStateException("wire", IllegalArgumentException("driver detail"))
        peer.nextReadException = fault
        assertSame(fault, runCatching { p.runTerminalCommand("getvar:product") }.exceptionOrNull())
        assertEquals(FastbootProtocol.BrokenReasonCode.USB_IO_ERROR, incidents.single().code)
        assertTrue(incidents.single().commandMayHaveRun)
        assertSame(incidents.single(), p.sessionFailureFor(fault))
        assertSame(incidents.single(), p.sessionFailureFor(IllegalStateException("wrapped", fault)))
        assertNull(p.sessionFailureFor(IllegalStateException("wire", IllegalArgumentException("driver detail"))))
        val circular = IllegalStateException("independent")
        val nested = IllegalArgumentException(circular)
        circular.initCause(nested)
        assertNull(p.sessionFailureFor(circular))
        assertTrue(trace.any { it.contains("IllegalStateException: wire") && it.contains("driver detail") })
        assertTrue(user.isEmpty())
        assertEquals(listOf("getvar:product"), peer.commands)
    }

    @Test fun logicalInspectionCannotSucceedWithEmptyFieldsAfterSessionBreak() {
        val incidents = mutableListOf<FastbootProtocol.SessionFailure>()
        val (p, peer) = fixture(failed = incidents::add)
        peer.nextCommandWriteResult = -1
        assertNull(p.inspectLogicalPartition("boot"))
        assertEquals(listOf("getvar:is-logical:boot"), peer.commands)
        assertEquals(1, incidents.size)
    }

    @Test fun actualCancellationDuringFakeDataIsNotAReportedUsbFault() {
        val incidents = mutableListOf<FastbootProtocol.SessionFailure>()
        val (p, peer) = fixture(failed = incidents::add)
        peer.maxDownload = 128 * 1024
        peer.onData = { p.cancel() }
        val payload = tmp.newFile().also { it.writeBytes(ByteArray(64 * 1024)) }
        val result = p.flashPartitionDetailed("boot", payload)
        assertFalse(result.success)
        assertEquals(FastbootProtocol.FlashFailureKind.CANCELLED, result.failureKind)
        assertTrue("accepted fake bytes stay visible", result.dataBytesTransferred > 0)
        assertTrue(incidents.isEmpty())
        assertNull(p.sessionFailure)
        assertFalse(peer.commands.any { it.startsWith("flash:") })
    }

    @Test fun independentLocalFileFailureIsNotReportedAsDisconnect() {
        val trace = mutableListOf<String>()
        val incidents = mutableListOf<FastbootProtocol.SessionFailure>()
        val (p, peer) = fixture(trace = trace::add, failed = incidents::add)
        val payload = tmp.newFile().also { it.writeBytes(ByteArray(4096)) }
        peer.onCommand = { if (it.startsWith("download:")) check(payload.delete()) }
        val result = p.flashPartitionDetailed("boot", payload)
        assertFalse(result.success)
        assertTrue(result.message, result.message.contains(payload.name))
        assertTrue(trace.any { it.contains("FileNotFoundException") || it.contains("NoSuchFileException") })
        assertTrue(incidents.isEmpty())
        assertNull(p.sessionFailure)
        assertFalse(peer.commands.any { it.startsWith("flash:") })
    }

    @Test fun exactBackupFromNumericOnlyAndPrefixedHex() {
        for (size in listOf("00001000", "0x00001000")) {
            val (p, peer) = fixture()
            peer.size = size
            val dest = File(tmp.root, size).also { it.writeText("previous") }
            assertTrue(size, p.fetchPartition("boot", dest))
            assertArrayEquals(size, peer.source, dest.readBytes())
            assertEquals((0 until peer.source.size).toList(), peer.ranges.flatMap { it.toList() })
        }
    }
    @Test fun malformedSizeOrPeerFailureLeavesOldBackupUntouched() {
        for (malformed in listOf(true, false)) {
            val (p, peer) = fixture()
            if (malformed) peer.size = "not-a-size" else peer.failAfter = 512
            val dest = File(tmp.root, "old").also { it.writeText("previous") }
            assertFalse(p.fetchPartition("boot", dest))
            assertEquals("previous", dest.readText())
        }
    }

    @Test fun scriptEraseConfirmationListsExactlyWhatIsSentIncludingAllAndSuffix() {
        val app: Application = RuntimeEnvironment.getApplication()
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        val vm = DeviceSessionStore.get(app)
        val exec = DeviceViewModel::class.java.declaredMethods.single { it.name == "executeScriptFastbootCommand" }
            .apply { isAccessible = true }
        val executor = Executors.newSingleThreadExecutor()
        try {
            for ((slot, part, expected) in listOf(
                Triple("b", "boot", listOf("boot_b")), Triple("all", "boot", listOf("boot_a","boot_b")),
                Triple("all", "boot_b", listOf("boot_b"))
            )) for (approve in listOf(false, true)) {
                val (p, peer) = fixture()
                shadowOf(Looper.getMainLooper()).idle()
                val future = executor.submit<FastbootShellBridge.Result> {
                    val lifetime = Job()
                    try {
                        exec.invoke(vm, listOf("--slot=" + slot, "erase", part), tmp.root, p, lifetime, { Unit }) as FastbootShellBridge.Result
                    } finally { lifetime.cancel() }
                }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (vm.localScriptConfirmation.value == null && !future.isDone && System.nanoTime() < deadline) {
                    shadowOf(Looper.getMainLooper()).idle()
                    Thread.sleep(2)
                }
                val request = requireNotNull(vm.localScriptConfirmation.value) { "Script did not request approval" }
                val before = peer.commands.filter { it.startsWith("erase:") }
                vm.answerLocalScriptConfirmation(request, approve)
                val result = future.get(5, TimeUnit.SECONDS)
                assertTrue(before.isEmpty())
                assertEquals(approve, result.exitCode == 0)
                assertEquals(if (approve) expected.map { "erase:" + it } else emptyList(),
                             peer.commands.filter { it.startsWith("erase:") })
                assertEquals("Dialog: " + request.message, expected,
                    Regex("""\bboot(?:_[a-z])?\b""").findAll(request.message).map { it.value }.distinct().toList())
            }
        } finally {
            vm.localScriptConfirmation.value?.let { vm.answerLocalScriptConfirmation(it, false) }
            executor.shutdownNow()
            DeviceSessionStore.viewModelStore.clear()
        }
    }
    @Test fun scriptShortAndLongSparseLimitsConstrainEveryActualDownload() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        val vm = DeviceSessionStore.get(RuntimeEnvironment.getApplication())
        val exec = DeviceViewModel::class.java.declaredMethods.single { it.name == "executeScriptFastbootCommand" }
            .apply { isAccessible = true }
        val payload = tmp.newFile("test.img").apply { writeBytes(ByteArray(64 * 1024) { (it * 17).toByte() }) }
        fun script(args: List<String>, proto: FastbootProtocol): FastbootShellBridge.Result {
            val lifetime = Job()
            return try {
                exec.invoke(vm, args + listOf("flash", "boot_b", payload.name), tmp.root, proto, lifetime, { Unit })
                    as FastbootShellBridge.Result
            } finally { lifetime.cancel() }
        }
        try {
            for (option in listOf(listOf("-S", "9K"), listOf("-S9K"), listOf("--sparse-limit", "9K"),
                                  listOf("--sparse-limit=9K"))) {
                val (p, peer) = fixture()
                // Device accepts the whole raw file; only the script's -S can force splitting.
                peer.maxDownload = 128 * 1024
                val result = script(option, p)
                assertEquals(result.lines.toString(), 0, result.exitCode)
                assertTrue(peer.transfers.size > 1)
                assertTrue(peer.transfers.all { it.size in 1..(9 * 1024) })
                assertEquals(peer.transfers.size, peer.commands.count { it == "flash:boot_b" })
            }
            val (p, peer) = fixture()
            assertNotEquals(0, script(listOf("--sparse-limit=bad"), p).exitCode)
            assertTrue(peer.commands.isEmpty())
        } finally { DeviceSessionStore.viewModelStore.clear(); shadowOf(Looper.getMainLooper()).idle() }
    }

    @Test fun wipeScriptUsesSameBoundedDownloadsAsInteractivePlan() = withQueuePeer { vm, peer ->
        val file = tmp.newFile("script.img").apply { writeBytes(ByteArray(64 * 1024) { (it * 17).toByte() }) }
        peer.maxDownload = 128 * 1024
        // Model a bootloader exposing erase-only raw userdata; no native mkfs is required.
        peer.variables["partition-type:userdata"] = "raw"
        execute(vm) { vm.runFastbootTerminalPlan(listOf(FastbootExecutionStep.Flash("boot_b", file, null)), sparseLimit = 9L * 1024) }
        val interactive = peer.transfers.map { it.size }
        assertTrue(interactive.size > 1)
        assertTrue(interactive.all { it in 1..(9 * 1024) })
        peer.transfers.clear()
        peer.commands.clear()
        val p = requireNotNull(vm.fastbootProtocol)
        val exec = DeviceViewModel::class.java.declaredMethods.single { it.name == "executeScriptFastbootCommand" }
            .apply { isAccessible = true }
        val pool = Executors.newSingleThreadExecutor()
        val lifetime = Job()
        try {
            val result = pool.submit<FastbootShellBridge.Result> {
                exec.invoke(vm, listOf("-S9K", "-w", "flash", "boot_b", file.name), tmp.root, p, lifetime, { Unit })
                    as FastbootShellBridge.Result
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (vm.localScriptConfirmation.value == null && !result.isDone && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(2)
            }
            val confirmation = requireNotNull(vm.localScriptConfirmation.value)
            assertFalse(peer.commands.any { it.startsWith("download:") || it.startsWith("erase:") })
            vm.answerLocalScriptConfirmation(confirmation, true)
            val actual = result.get(5, TimeUnit.SECONDS)
            assertEquals(actual.lines.toString(), 0, actual.exitCode)
            assertEquals(interactive, peer.transfers.map { it.size })
            assertTrue("requested erase-only userdata", "erase:userdata" in peer.commands)
        } finally {
            lifetime.cancel()
            vm.localScriptConfirmation.value?.let { vm.answerLocalScriptConfirmation(it, false) }
            pool.shutdownNow()
        }
    }

    private fun withQueuePeer(test: (DeviceViewModel, Peer) -> Unit) {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        val vm = DeviceSessionStore.get(RuntimeEnvironment.getApplication())
        val (p, peer) = fixture()
        vm.bindSyntheticFastboot(p)
        try { test(vm, peer) } finally {
            vm.clearSyntheticTransport()
            DeviceSessionStore.viewModelStore.clear()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun execute(vm: DeviceViewModel, launch: () -> Unit): ServiceOwnedOperation {
        launch()
        val task = requireNotNull(ReflectionHelpers.getField<ServiceOwnedOperation?>(vm,"activeServiceOperation"))
        assertTrue("fake transport operation was not admitted", task.acknowledgeForeground())
        runBlocking { withTimeout(8000) { task.finished.await() } }
        shadowOf(Looper.getMainLooper()).idle()
        return task
    }

    @Test fun quickFlashReceiptFollowsBootloaderVerdictInPersistedResultAndUi() = withQueuePeer { vm, peer ->
        val img = tmp.newFile("recovery.img").apply { writeBytes(ByteArray(4096)) }
        for (ok in listOf(false, true)) {
            peer.onData = { if (!ok) peer.liveReplyOverride = "FAILthe device rejected this partition" }
            val task = execute(vm) { vm.runFlash("boot_b", img) }
            val persistent = requireNotNull(vm.lastPersistedOperation(task.id))
            val shown = requireNotNull(vm.operationProgress.value)
            assertEquals(ok, shown.success)
            assertEquals(shown.detail, persistent.detail)
            assertEquals("Flashing boot_b", persistent.title)
            if (ok) {
                assertTrue(shown.detail, "Partition boot_b flashed successfully" in shown.detail)
                assertTrue(shown.detail, "Image: recovery.img" in shown.detail)
            } else {
                assertNull(task.confirmedSuccessMessage)
                assertTrue(shown.detail, "the device rejected this partition" in shown.detail)
            }
        }
    }

    @Test fun rebootReceiptRequiresOkayAndDoesNotConfirmBoot() = withQueuePeer { vm, peer ->
        for (ok in listOf(false, true)) {
            peer.liveReplyOverride = if (ok) "OKAY" else "FAILunsupported"
            val task = execute(vm) { vm.runFastbootCommand("reboot-recovery") }
            assertEquals("Reboot to Recovery", task.title)
            assertEquals(ok, task.confirmedSuccessMessage != null)
            val ui = requireNotNull(vm.operationProgress.value)
            assertEquals(ok, ui.success)
            if (ok) assertEquals("Bootloader accepted the reboot command. Boot not verified.", ui.detail)
        }
    }

    @Test fun foregroundResultNotificationMatchesTheVerifiedFlashReceipt() = withQueuePeer { vm, _ ->
        val app: Application = RuntimeEnvironment.getApplication()
        val image = tmp.newFile("chosen-recovery.img").apply { writeBytes(ByteArray(4096)) }
        vm.runFlash("recovery_a", image)
        val task = requireNotNull(ReflectionHelpers.getField<ServiceOwnedOperation?>(vm, "activeServiceOperation"))
        val intent = requireNotNull(shadowOf(app).nextStartedService)
        val controller = org.robolectric.Robolectric.buildService(FlashOperationService::class.java).create()
        try {
            controller.get().onStartCommand(intent, 0, 1)
            runBlocking { withTimeout(8000) { task.finished.await() } }
            shadowOf(Looper.getMainLooper()).idle()
            val n = requireNotNull(shadowOf(app.getSystemService(android.app.NotificationManager::class.java))
                .getNotification(1401))
            assertTrue(n.extras.getString(android.app.Notification.EXTRA_TITLE).orEmpty().contains("recovery_a"))
            val body = n.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString()
            assertEquals(requireNotNull(vm.operationProgress.value).detail, body)
            assertTrue(body, image.name in body && "flashed successfully" in body)
            assertFalse(body.contains("ETA"))
            assertEquals(0, n.flags and android.app.Notification.FLAG_ONGOING_EVENT)
        } finally { controller.destroy() }
    }

    @Test fun replacementOfCheckedWorkspaceNameCannotChangeWireBytes() = withQueuePeer { vm, peer ->
        val checked = ByteArray(4096) { (it * 17).toByte() }
        val relinked = ByteArray(checked.size) { (it * 17 + 1).toByte() }
        val path = tmp.newFile("boot.img").apply { writeBytes(checked) }
        val different = tmp.newFile("replacement.img").apply { writeBytes(relinked) }
        peer.onCommand = { cmd ->
            if (cmd.startsWith("download:")) Files.move(different.toPath(), path.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
        execute(vm) { vm.runFlash("boot_b", path) }
        // Rejecting a change is OK but sending unverified bytes is not.
        assertTrue("Did not reach controlled replacement", !different.exists())
        assertFalse(peer.transfers.any { it.contentEquals(relinked) })
        if (peer.commands.any { it.startsWith("flash:") }) {
            assertEquals(1, peer.transfers.size)
            assertArrayEquals(checked, peer.transfers.single())
        }
    }

    @Test fun quickReviewResolvesBothSlotsButRejectsUnansweredOverride() = withQueuePeer { vm, peer ->
        val proto = requireNotNull(vm.fastbootProtocol)
        runBlocking {
            assertEquals(listOf("boot_a", "boot_b"), vm.previewQuickFlashTargets(proto, "boot", "all")?.targets)
            assertEquals(listOf("boot_b"), vm.previewQuickFlashTargets(proto, "boot_b", "a")?.targets)
            assertNull(vm.previewQuickFlashTargets(proto, "custom", "b"))
            assertNull("A/B current must not resolve an unknown slot as a literal", vm.previewQuickFlashTargets(proto, "custom", null))
            peer.variables["has-slot:custom"] = "no"
            assertEquals(listOf("custom"), vm.previewQuickFlashTargets(proto, "custom", "b")?.targets)
        }
        assertTrue(peer.transfers.isEmpty())
        assertTrue(peer.commands.none { it.startsWith("download:") || it.startsWith("flash:") })
    }

    @Test fun destructiveToolReviewCannotReachAnotherSession() = withQueuePeer { vm, peer ->
        val stale = ReviewedFlashTargets(fixture().first, listOf("boot_a"))
        vm.runFastbootTerminalPlan(listOf(FastbootExecutionStep.Format("boot")), reviewed = stale)
        vm.runFastbootTerminalPlan(listOf(FastbootExecutionStep.PartitionCommand("erase", "boot", null)), reviewed = stale)
        assertNull(ReflectionHelpers.getField<ServiceOwnedOperation?>(vm, "activeServiceOperation"))
        assertTrue(peer.commands.isEmpty())
    }

    @Test fun reviewedEraseStopsOnSlotDrift() = withQueuePeer { vm, peer ->
        val receipt = runBlocking { requireNotNull(vm.previewToolTargets(requireNotNull(vm.fastbootProtocol), "boot")) }
        assertEquals(listOf("boot_a"), receipt.targets)
        peer.variables["current-slot"] = "b"
        val task = execute(vm) {
            vm.runFastbootTerminalPlan(listOf(FastbootExecutionStep.PartitionCommand("erase", "boot", null)), reviewed = receipt)
        }
        assertEquals(PersistedOperationPhase.FAILED, vm.lastPersistedOperation(task.id)?.phase)
        assertTrue(peer.commands.none { it.startsWith("erase:") })
    }

    @Test fun reviewedFormatStopsBeforeImagePreparationOnSlotDrift() = withQueuePeer { vm, peer ->
        val receipt = runBlocking { requireNotNull(vm.previewToolTargets(requireNotNull(vm.fastbootProtocol), "boot")) }
        peer.variables["current-slot"] = "b"
        val task = execute(vm) { vm.runFastbootTerminalPlan(listOf(FastbootExecutionStep.Format("boot")), reviewed = receipt) }
        assertEquals(PersistedOperationPhase.FAILED, vm.lastPersistedOperation(task.id)?.phase)
        assertTrue(peer.commands.none { it.startsWith("getvar:partition-type:") || it.startsWith("download:") || it.startsWith("flash:") })
    }

    @Test fun typedEraseCannotFallBackToAnUnconfirmedLiteral() = withQueuePeer { vm, peer ->
        val task = execute(vm) {
            vm.runFastbootTerminalPlan(listOf(FastbootExecutionStep.PartitionCommand("erase", "custom", null)))
        }
        assertEquals(PersistedOperationPhase.FAILED, vm.lastPersistedOperation(task.id)?.phase)
        assertTrue(peer.commands.none { it.startsWith("erase:") })
    }

    @Test fun confirmedEraseSendsExactlyOneReviewedName() = withQueuePeer { vm, peer ->
        val receipt = runBlocking { requireNotNull(vm.previewToolTargets(requireNotNull(vm.fastbootProtocol), "boot")) }
        val task = execute(vm) {
            vm.runFastbootTerminalPlan(listOf(FastbootExecutionStep.PartitionCommand("erase", "boot", null)), reviewed = receipt)
        }
        assertEquals(listOf("erase:boot_a"), peer.commands.filter { it.startsWith("erase:") })
        assertEquals(PersistedOperationPhase.SUCCESS, vm.lastPersistedOperation(task.id)?.phase)
    }

    @Test fun reviewedQuickFlashDoesNotWriteIfConcreteTargetsChanged() = withQueuePeer { vm, peer ->
        val file = tmp.newFile().apply { writeBytes(ByteArray(4096)) }
        val mismatch = ReviewedFlashTargets(requireNotNull(vm.fastbootProtocol), listOf("boot_b"))
        execute(vm) { vm.runFlash("boot", FirmwareSource.WorkspaceFile(file), "a",
            expectedSizeBytes = file.length(), reviewed = mismatch) }
        assertTrue(peer.commands.none { it.startsWith("download:") || it.startsWith("flash:") })
    }

    @Test fun reviewedQueueDoesNotReachReplacementSession() = withQueuePeer { vm, peer ->
        val file = tmp.newFile().apply { writeBytes(ByteArray(4096)) }
        vm.addFlashQueueFile("recovery", file)
        val draft = vm.currentFlashOperationDraft()
        vm.executeReviewedFlashQueue(draft, draft, ReviewedFlashTargets(fixture().first, listOf("recovery")))
        assertNull(ReflectionHelpers.getField<ServiceOwnedOperation?>(vm, "activeServiceOperation"))
        assertTrue(peer.commands.isEmpty())
    }

    @Test fun staleQuickConfirmationCannotStartAServiceOrReadTheReplacementDevice() = withQueuePeer { vm, peer ->
        val file = tmp.newFile().apply { writeBytes(ByteArray(4096)) }
        vm.runFlash("boot", FirmwareSource.WorkspaceFile(file), expectedSizeBytes = file.length(),
            reviewed = ReviewedFlashTargets(fixture().first, listOf("boot_a")))
        assertNull(ReflectionHelpers.getField<ServiceOwnedOperation?>(vm, "activeServiceOperation"))
        assertTrue(peer.commands.isEmpty())
    }

    @Test fun staleSideloadReviewIsRejectedBeforeServiceOrMarker() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        val app = RuntimeEnvironment.getApplication()
        val vm = DeviceSessionStore.get(app)
        fun fakeAdb() = AdbProtocol(AdbKeyStore(tmp.newFolder()) {}, "127.0.0.1", 1, {},
            rawShellLogsDir = tmp.newFolder()).also { ReflectionHelpers.setField(it, "wirelessReady", true) }
        val old = fakeAdb()
        val replacement = fakeAdb()
        try {
            vm.bindSyntheticAdb(replacement)
            assertTrue(old.isConnected && replacement.isConnected)
            val packageFile = tmp.newFile().apply { writeBytes(ByteArray(4096)) }
            vm.runSideload(FirmwareSource.WorkspaceFile(packageFile), old)
            assertNull(ReflectionHelpers.getField<ServiceOwnedOperation?>(vm, "activeServiceOperation"))
            assertNull(shadowOf(app).nextStartedService)
            assertNull(OperationRecoveryStore(File(app.filesDir, "execution-state")).readOperation())
        } finally {
            vm.clearSyntheticTransport()
            DeviceSessionStore.viewModelStore.clear()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun invalidSparse(): ByteArray {
        val raw = ByteArray(4096) { (it * 29).toByte() }
        val crc = CRC32().apply { update(raw) }.value.toInt()
        return ByteBuffer.allocate(28+12+raw.size+16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0xed26ff3a.toInt()).putShort(1).putShort(0).putShort(28).putShort(12)
            .putInt(4096).putInt(1).putInt(2).putInt(0)
            .putShort(0xcac1.toShort()).putShort(0).putInt(1).putInt(12+raw.size).put(raw)
            .putShort(0xcac4.toShort()).putShort(0).putInt(0).putInt(16).putInt(crc xor 1).array()
    }

    @Test fun lateBadSparseInQueueEmitsNoDownloadOrFlashAtAll() = withQueuePeer { vm, peer ->
        vm.addFlashQueueFile("boot_b", tmp.newFile().apply { writeBytes(ByteArray(4096) { 0x31 }) })
        vm.addFlashQueueFile("dtbo_b", tmp.newFile().apply { writeBytes(invalidSparse()) })
        val task = execute(vm, vm::executeFlashQueueDraft)
        assertNull(task.confirmedSuccessMessage)
        assertTrue("wire=" + peer.commands, peer.commands.none { it.startsWith("flash:") || it.startsWith("download:") })
        assertTrue(peer.transfers.isEmpty())
    }

    @Test fun cancellationDuringSecondSparseFlashPreservesEvidenceAndUntouchedSiblings() = withQueuePeer { vm, peer ->
        val first = ByteArray(4096) { (it * 53).toByte() }
        val split = ByteArray(4096*8) { (it * 37 + (it ushr 13)).toByte() }
        vm.addFlashQueueFile("boot_b",tmp.newFile().apply { writeBytes(first) })
        vm.addFlashQueueFile("vendor_b",tmp.newFile().apply { writeBytes(split) })
        vm.addFlashQueueFile("dtbo_b",tmp.newFile().apply { writeBytes(first) })
        var packets = 0
        peer.onCommand = { cmd -> if (cmd == "flash:vendor_b" && ++packets == 2) vm.cancelActiveOperation() }
        execute(vm, vm::executeFlashQueueDraft)
        assertEquals(2, packets)
        assertTrue(peer.commands.none { it == "flash:dtbo_b" })
        val steps = requireNotNull(vm.operationSteps.value)
        assertEquals(3,steps.size)
        assertEquals("OK", steps[0].status.name)
        assertTrue("in-flight: " + steps[1], steps[1].status.name in setOf("INTERRUPTED","UNCONFIRMED"))
        assertEquals("SKIPPED", steps[2].status.name)
        // A confirmed packet survives queue finalization, not merely in a debug log.
        assertEquals(1, steps[1].confirmedParts)
        assertTrue(steps[1].totalParts >= 2)
        // Partial success is evidence for the user, never authority to consume the draft.
        assertEquals(listOf("boot_b", "vendor_b", "dtbo_b"),
            vm.currentFlashOperationDraft().items.map { it.partition })
    }


    @Test fun nonWipeRomScriptHonoursExplicitSparseCapForEveryPhysicalDownload() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        val vm = DeviceSessionStore.get(RuntimeEnvironment.getApplication())
        val exec = DeviceViewModel::class.java.declaredMethods.single { it.name == "executeScriptFastbootCommand" }
            .apply { isAccessible = true }
        val executor = Executors.newSingleThreadExecutor()
        val (protocol, peer) = fixture()
        peer.maxDownload = 128 * 1024
        val image = tmp.newFile("system.img").also {
            it.writeBytes(ByteArray(256 * 1024) { n -> (n * 7 + n / 111).toByte() })
        }
        try {
            val result = executor.submit<FastbootShellBridge.Result> {
                val lifetime = Job()
                try {
                    exec.invoke(vm, listOf("-S","32K","flash","system_a",image.name), tmp.root,
                        protocol, lifetime, { Unit }) as FastbootShellBridge.Result
                } finally { lifetime.cancel() }
            }
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            while (!result.isDone && System.nanoTime() < end) {
                shadowOf(Looper.getMainLooper()).idle()
                vm.localScriptConfirmation.value?.let { vm.answerLocalScriptConfirmation(it, true) }
                Thread.sleep(5)
            }
            val actual = result.get(2, TimeUnit.SECONDS)
            assertEquals(actual.toString(), 0, actual.exitCode)
            assertTrue("fixture must exercise multiple downloads", peer.transfers.size > 1)
            assertTrue(peer.transfers.map { it.size }.toString(), peer.transfers.all { it.size in 1..32*1024 })
            assertFalse(peer.commands.any { it.startsWith("erase:") })
        } finally {
            vm.localScriptConfirmation.value?.let { vm.answerLocalScriptConfirmation(it, false) }
            executor.shutdownNow()
            DeviceSessionStore.viewModelStore.clear()
        }
    }

    /** Strict script: no fallback acceptance of unknown or write commands. */
    private fun inventoryScript(final: String = "OKAY"): Map<String, List<String>> = linkedMapOf(
        "getvar:product" to listOf("OKAYqa-fixture"),
        "getvar:current-slot" to listOf("FAILunsupported"),
        "getvar:slot-count" to listOf("FAILunsupported"),
        "getvar:slot-suffix" to listOf("FAILunsupported"),
        "getvar:unlocked" to listOf("FAILunsupported"),
        "getvar:secure" to listOf("FAILunsupported"),
        "getvar:serialno" to listOf("FAILunsupported"),
        "getvar:version-bootloader" to listOf("FAILunsupported"),
        "getvar:anti" to listOf("OKAY0"),
        "getvar:is-userspace" to listOf("FAILunsupported"),
        "getvar:super-partition-name" to listOf("FAILunsupported"),
        "getvar:snapshot-update-status" to listOf("FAILunsupported"),
        "getvar:max-download-size" to listOf("FAILunsupported"),
        "getvar:max-fetch-size" to listOf("FAILunsupported"),
        "getvar:all" to listOf("INFOproduct: qa-fixture", "INFOpartition-size:boot: 100000000",
            "INFOpartition-type:boot: raw", "INFOis-logical:boot: no", "INFOhas-slot:boot: no", final)
    )

    /** Advance the real paused Robolectric main looper to deliver the service receipt. */
    private fun awaitInventoryTask(task: ServiceOwnedOperation) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (!task.finished.isCompleted && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.yield()
        }
        assertTrue("Service receipt was not delivered/finalized", task.finished.isCompleted)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun concurrentGuiAndTerminalInventoryRequestsAdmitExactlyOneRealServiceAndWireRead() = withQueuePeer { vm, peer ->
        val script = inventoryScript()
        peer.inventoryReplies = script
        val racers = Executors.newFixedThreadPool(2)
        val start = java.util.concurrent.CyclicBarrier(3)
        try {
            // Same production entry points used by the GUI button and routed terminal refresh.
            // The lazy FGS must not read the wire before acknowledgement, so no winner can finish
            // (or release admission) until both calls have returned.
            val gui = racers.submit<Boolean> {
                start.await(5, TimeUnit.SECONDS)
                vm.refreshFastbootDiagnostics()
            }
            val terminal = racers.submit<Boolean> {
                start.await(5, TimeUnit.SECONDS)
                vm.withTerminalCommand("FASTBOOT") { vm.refreshFastbootDiagnostics() }
            }
            start.await(5, TimeUnit.SECONDS)
            val won = listOf(gui.get(5, TimeUnit.SECONDS), terminal.get(5, TimeUnit.SECONDS))
            assertEquals("Only one refresh should be admitted", 1, won.count { it })
            val admitted = requireNotNull(ReflectionHelpers.getField<ServiceOwnedOperation?>(vm, "activeServiceOperation"))
            assertTrue("No hardware read before foreground acknowledgement", peer.commands.isEmpty())
            assertTrue(admitted.acknowledgeForeground())
            awaitInventoryTask(admitted)
            val evidence = requireNotNull(vm.currentFastbootPartitionInventory())
            assertEquals(listOf("boot"), evidence.entries.map { it.name })
            assertEquals(4294967296L, evidence.partition("boot")?.sizeBytes)
            assertEquals(script.keys.toList(), peer.commands)
            assertEquals(1, peer.commands.count { it == "getvar:all" })
            assertEquals(PersistedOperationPhase.SUCCESS, vm.lastPersistedOperation(admitted.id)?.phase)
            // Viewing a cached result never starts a second I/O transaction or service.
            repeat(2) { assertSame(evidence, vm.inventoryView().snapshot) }
            assertEquals(script.keys.toList(), peer.commands)
            assertNull(ReflectionHelpers.getField<ServiceOwnedOperation?>(vm, "activeServiceOperation"))
        } finally {
            racers.shutdownNow()
            assertTrue(racers.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun cancelledInventoryBeforeForegroundAcknowledgementNeverTouchesWire() = withQueuePeer { vm, peer ->
        peer.inventoryReplies = emptyMap()
        assertTrue(vm.refreshFastbootDiagnostics())
        val admitted = requireNotNull(ReflectionHelpers.getField<ServiceOwnedOperation?>(vm, "activeServiceOperation"))
        vm.cancelActiveOperation()
        assertFalse(admitted.acknowledgeForeground())
        awaitInventoryTask(admitted)
        assertTrue(peer.commands.isEmpty())
        assertNull(vm.currentFastbootPartitionInventory())
        assertNull(vm.inventoryView().snapshot)
        assertEquals(PersistedOperationPhase.CANCELLED, vm.lastPersistedOperation(admitted.id)?.phase)
    }

    @Test fun failedInventoryReceiptExposesPartialEvidenceWithoutSuccessfulOperationOrWritableTargets() = withQueuePeer { vm, peer ->
        val script = inventoryScript("FAILnot all variables")
        peer.inventoryReplies = script
        assertTrue(vm.withTerminalCommand("FASTBOOT") { vm.refreshFastbootDiagnostics() })
        val admitted = requireNotNull(ReflectionHelpers.getField<ServiceOwnedOperation?>(vm, "activeServiceOperation"))
        assertTrue(admitted.acknowledgeForeground())
        awaitInventoryTask(admitted)
        assertEquals(script.keys.toList(), peer.commands)
        assertEquals(PersistedOperationPhase.FAILED, vm.lastPersistedOperation(admitted.id)?.phase)
        assertNull("Partial inventory cannot authorize target suggestions", vm.currentFastbootPartitionInventory())
        val partial = requireNotNull(vm.inventoryView().snapshot)
        assertFalse(partial.complete)
        assertEquals("FAIL", partial.finalStatus)
        assertEquals("not all variables", partial.finalMessage)
        assertEquals(4294967296L, partial.partition("boot")?.sizeBytes)
        assertEquals(R.string.terminal_inventory_incomplete, vm.inventoryView().notice)
    }


    @Test fun disconnectDuringRealInventoryReadDrainsBeforeNewSessionAndDropsOldEvidence() = withQueuePeer { vm, peer ->
        val firstProtocol = requireNotNull(vm.fastbootProtocol)
        peer.inventoryReplies = inventoryScript()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        peer.onResponseRead = {
            if (peer.commands.last() == "getvar:all") {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        assertTrue(vm.refreshFastbootDiagnostics())
        val oldTask = requireNotNull(ReflectionHelpers.getField<ServiceOwnedOperation?>(vm, "activeServiceOperation"))
        assertTrue(oldTask.acknowledgeForeground())
        try {
            assertTrue("Actual USB peer must reach getvar:all", entered.await(5, TimeUnit.SECONDS))
            vm.disconnectCurrent()
            val closing = requireNotNull(ReflectionHelpers.getField<Job?>(vm, "connectionJob"))
            assertFalse("Physical resource drain cannot finish while the read is blocked", closing.isCompleted)
            assertTrue(firstProtocol.isConnected)
            assertFalse("A newer read is refused during transition", vm.refreshFastbootDiagnostics())
            assertNull(vm.currentFastbootPartitionInventory())
            assertNull(vm.inventoryView().snapshot)
            release.countDown()
            awaitInventoryTask(oldTask)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            while (!closing.isCompleted && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.yield()
            }
            assertTrue("Transport shutdown must finish after reader exit", closing.isCompleted)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(firstProtocol.isConnected)
            assertNull(vm.fastbootProtocol)
            assertNull(vm.inventoryView().snapshot)
            assertEquals(1, peer.commands.count { it == "getvar:all" })
            assertTrue(peer.commands.all { it.startsWith("getvar:") })

            val (replacement, replacementPeer) = fixture()
            vm.bindSyntheticFastboot(replacement)
            replacementPeer.inventoryReplies = inventoryScript()
            assertTrue(vm.refreshFastbootDiagnostics())
            val newTask = requireNotNull(ReflectionHelpers.getField<ServiceOwnedOperation?>(vm, "activeServiceOperation"))
            assertNotEquals(oldTask.id, newTask.id)
            assertTrue(newTask.acknowledgeForeground())
            awaitInventoryTask(newTask)
            assertEquals(4294967296L, vm.currentFastbootPartitionInventory()?.partition("boot")?.sizeBytes)
            assertEquals(PersistedOperationPhase.SUCCESS, vm.lastPersistedOperation(newTask.id)?.phase)
            assertEquals(inventoryScript().keys.toList(), replacementPeer.commands)
        } finally {
            release.countDown()
        }
    }


    @Test fun linkFailureDuringMainDeliveryWithSameGenerationCannotReportSuccessfulInventory() = withQueuePeer { vm, peer ->
        val protocol = requireNotNull(vm.fastbootProtocol)
        peer.inventoryReplies = inventoryScript()
        val generation = vm.syntheticGeneration()
        var failedOnDelivery = false
        val observer = androidx.lifecycle.Observer<FastbootPartitionInventory.Snapshot?> { snapshot ->
            if (snapshot != null && !failedOnDelivery) {
                // The read completed; synchronously simulate a late transport health change
                // at the Main publication boundary, before service finalization. Generation
                // intentionally does not advance (detach/failure delivery can be delayed).
                failedOnDelivery = true
                ReflectionHelpers.setField(protocol, "sessionState", FastbootProtocol.SessionState.BROKEN)
            }
        }
        vm.fastbootPartitionInventory.observeForever(observer)
        try {
            assertTrue(vm.refreshFastbootDiagnostics())
            val admitted = requireNotNull(ReflectionHelpers.getField<ServiceOwnedOperation?>(vm, "activeServiceOperation"))
            assertTrue(admitted.acknowledgeForeground())
            awaitInventoryTask(admitted)
            assertTrue("Actual inventory must reach the synchronous observer", failedOnDelivery)
            assertEquals(generation, vm.syntheticGeneration())
            assertEquals(inventoryScript().keys.toList(), peer.commands)
            assertNull(vm.currentFastbootPartitionInventory())
            assertEquals(R.string.notice_fastboot_lost, vm.inventoryView().notice)
            val phase = requireNotNull(vm.lastPersistedOperation(admitted.id)).phase
            assertTrue("Broken transport was falsely reported as $phase",
                phase == PersistedOperationPhase.FAILED || phase == PersistedOperationPhase.INTERRUPTED)
        } finally {
            vm.fastbootPartitionInventory.removeObserver(observer)
        }
    }

}
