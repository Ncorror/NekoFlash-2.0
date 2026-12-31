package ru.forum.adbfastboottool

import android.app.Application
import android.os.Looper
import java.io.DataInputStream
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Actual TCP/TLS ADB transport -> service operation -> transcript, status and diagnostic journal. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
class Stage3QaTerminalLossTest : WirelessDaemonFixture() {
    private fun frame(id: Int, bytes: ByteArray) = byteArrayOf(id.toByte()) +
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(bytes.size).array() + bytes

    private fun nextOpen(input: DataInputStream): Packet {
        while (true) {
            val p = input.readPacket()
            if (p.command == "OPEN") return p
            check(p.command == "CLSE" || p.command == "OKAY") { "unexpected ${p.command}" }
        }
    }

    private fun shellReply(input: DataInputStream, out: OutputStream, command: String, data: ByteArray, stream: Int) {
        val p = nextOpen(input)
        assertTrue(p.payload, p.payload.contains(command))
        out.sendPacket("OKAY", 8, p.arg0)
        val stdin = input.readPacket()
        assertEquals("WRTE", stdin.command)
        out.sendPacket("OKAY", 8, p.arg0)
        out.sendPacket("WRTE", 8, p.arg0, frame(stream, data) + frame(3, byteArrayOf(0)))
        assertEquals("OKAY", input.readPacket().command)
        out.sendPacket("CLSE", 8, p.arg0)
    }

    private fun until(label: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(5)
        } while (System.nanoTime() < deadline)
        fail("timed out: $label")
    }

    @Test fun wifiPushLosesAckAndReportsOnceWithoutFilteringPreviousIdenticalStderr() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        val app: Application = RuntimeEnvironment.getApplication()
        val vm = DeviceSessionStore.get(app)
        val root = temporary.newFolder()
        val source = temporary.newFile("qa.bin").apply { writeBytes(ByteArray(4096) { it.toByte() }) }
        vm.configureLogDirectory(root)
        val marker = "❌ ADB stream: no ACK for WRTE local=COMMAND_STDERR"
        val body = "$marker\n$marker\n".toByteArray()
        val service = Robolectric.buildService(FlashOperationService::class.java).create()
        try {
            withWirelessServer(banner = "device::features=shell_v2", maxdata = 64 * 1024, serve = { input, out ->
                shellReply(input, out, "getprop ro.build.version.release", "12\n".toByteArray(), 1)
                shellReply(input, out, "qa-stderr", body, 2)
                val p = nextOpen(input)
                assertEquals("sync:\u0000", p.payload)
                out.sendPacket("OKAY", 9, p.arg0)
                val send = input.readPacket()
                assertEquals("SEND", String(send.rawPayload, 0, 4))
                assertTrue(send.payload.contains(".nekoflash-push-"))
                out.sendPacket("OKAY", 9, p.arg0)
                val data = input.readPacket()
                assertEquals("WRTE", data.command)
                assertEquals("DATA", String(data.rawPayload, 0, 4))
                // Cut the socket before ACK, and before any final rename can be requested.
            }) { host, port ->
                assertNull(vm.connectWirelessAdb(host, port))
                until("connected") { vm.connectionState.value == DeviceViewModel.ConnectionState.ADB &&
                    vm.runWorkspaceMaintenanceIfIdle {} }
                fun submit(id: Int, action: () -> Unit) {
                    vm.withTerminalCommand("ADB", action)
                    // Only the foreground-service start carrying this task ID may acknowledge execution.
                    val intent = generateSequence { shadowOf(app).nextStartedService }
                        .first { it.component?.className == FlashOperationService::class.java.name }
                    service.get().onStartCommand(intent, 0, id)
                    until("finished $id") { vm.terminalRun == null && vm.operationProgress.value?.finished == true &&
                        vm.operationActive.value == false && vm.runWorkspaceMaintenanceIfIdle {} }
                }
                submit(1) { vm.runAdbShell("qa-stderr") }
                val previous = vm.terminalSnapshot()
                assertEquals(previous.toString(), 2, previous.count { marker in it })
                assertTrue(vm.operationProgress.value!!.success)
                submit(2) { vm.runAdbPush(source, "/data/local/tmp/qa.bin") }
                until("reader disconnected") { vm.connectionState.value == DeviceViewModel.ConnectionState.NONE }
                runBlocking { vm.awaitDiagnosticWrites() }
                val after = vm.terminalSnapshot().drop(previous.size)
                val trace = root.walkTopDown().filter { it.isFile && it.extension in setOf("txt", "log") }
                    .joinToString("\n") { it.readText() }
                assertTrue("lost per-stream evidence: " + trace.takeLast(2500),
                    trace.contains("generation=") && trace.contains("WRTE") && trace.contains("local="))
                assertTrue("lost SYNC failure cause", trace.contains("SYNC DATA transfer failed"))
                assertTrue("lost raw stderr bytes", root.walkTopDown().filter { it.name.endsWith("-stderr.bin") }
                    .any { it.readBytes().contentEquals(body) })
                assertFalse("a failed push was recorded as success", vm.operationProgress.value!!.success)
                assertFalse("internal diagnostics in transcript: $after", after.any {
                    "no ACK" in it || "SYNC DATA" in it || "generation=" in it || "local=" in it
                })
                val failures = after.filter { "❌" in it || "⚠" in it || "Wi-Fi" in it }
                assertEquals(after.toString(), 1, failures.size)
                val message = failures.single().lowercase()
                assertTrue(message, "wi-fi" in message && "connect" in message &&
                    ("transfer" in message || "push" in message || "send" in message || "upload" in message))
                assertFalse(after.toString(), after.any { "completed" in it.lowercase() })
            }
        } finally {
            service.destroy()
            DeviceSessionStore.viewModelStore.clear()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
