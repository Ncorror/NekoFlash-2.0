package ru.forum.adbfastboottool

import android.app.Application
import android.os.Build
import android.os.Looper
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import ru.forum.adbfastboottool.DeviceViewModel.ConnectionState

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 34])
class AdbWirelessSessionTest : WirelessDaemonFixture() {
    private fun awaitState(vm: DeviceViewModel, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        } while (System.nanoTime() < deadline)
        fail("Unexpected connection state " + vm.connectionState.value + "\n" + vm.logSnapshot().takeLast(10))
    }

    @After fun clearSession() {
        DeviceSessionStore.viewModelStore.clear()
        OnboardingGate.endSession()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun onlyTheOwningTerminalCanReachTheLiveWirelessShell() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        val app: Application = RuntimeEnvironment.getApplication()
        if (Build.VERSION.SDK_INT < 33) {
            shadowOf(app).grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        }
        val vm = DeviceSessionStore.get(app)
        val first = vm.terminalId
        val switched = CountDownLatch(1)
        val delivered = CountDownLatch(1)
        val done = CountDownLatch(1)
        withWirelessServer(serve = { input, output ->
            val probe = input.readPacket()
            assertEquals("shell:getprop ro.build.version.release\u0000", probe.payload)
            output.sendPacket("OKAY", 1, probe.arg0)
            output.sendPacket("WRTE", 1, probe.arg0, "14\n")
            assertEquals("OKAY", input.readPacket().command)
            output.sendPacket("CLSE", 1, probe.arg0)
            assertEquals("CLSE", input.readPacket().command)
            val shell = input.readPacket()
            assertEquals("shell:\u0000", shell.payload)
            output.sendPacket("OKAY", 2, shell.arg0)
            assertTrue(switched.await(10, TimeUnit.SECONDS))
            output.sendPacket("WRTE", 2, shell.arg0, "remote-only\ndevice:/ $ ")
            assertEquals("OKAY", input.readPacket().command)
            delivered.countDown()
            val received = input.readPacket()
            assertEquals("WRTE", received.command)
            assertEquals("exit\n", received.payload)
            output.sendPacket("OKAY", 2, shell.arg0)
            output.sendPacket("CLSE", 2, shell.arg0)
            assertEquals("CLSE", input.readPacket().command)
            assertTrue(done.await(10, TimeUnit.SECONDS))
        }) { host, port ->
            try {
                var ready: Boolean? = null
                assertNull(vm.connectWirelessAdb(host, port) { ready = it })
                awaitState(vm) { ready != null }
                assertEquals(true, ready)
                vm.withTerminalCommand("ADB") { vm.runAdbShell("") }
                val task = DeviceViewModel::class.java.getDeclaredField("activeServiceOperation")
                    .apply { isAccessible = true }.get(vm) as ServiceOwnedOperation
                assertTrue(task.acknowledgeForeground())
                awaitState(vm) { vm.interactiveIdentity() != null }
                val identity = vm.interactiveIdentity()
                assertTrue(vm.selectTerminal(null))
                assertNull(vm.interactiveIdentity())
                assertFalse(vm.isInteractiveAdbShellActive())
                assertFalse(vm.sendInteractiveAdbShellBytes("wrong".toByteArray()))
                vm.sendInteractiveAdbShellInput("wrong")
                vm.interruptInteractiveAdbShell()
                vm.sendInteractiveAdbShellEof()
                vm.stopInteractiveAdbShell()
                switched.countDown()
                assertTrue(delivered.await(10, TimeUnit.SECONDS))
                vm.appendLocalTerminalOutput("local-only")
                assertFalse(vm.terminalSnapshot().any { "remote-only" in it })
                assertTrue(vm.selectTerminal(first))
                awaitState(vm) { vm.terminalSnapshot().contains("remote-only") }
                assertFalse(vm.terminalSnapshot().contains("local-only"))
                assertSame(identity, vm.interactiveIdentity())
                assertTrue(vm.sendTerminalKeys("exit\n".toByteArray()))
                awaitState(vm) { task.finished.isCompleted }
                assertNull(vm.interactiveIdentity())
                assertNull(vm.terminalRun)
            } finally {
                switched.countDown()
                done.countDown()
            }
        }
    }

    @Test fun peerCloseThenReconnectAndManualDisconnectRestoreHome() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        // Older Robolectric SDKs do not automatically grant the app's merged signature permission.
        if (Build.VERSION.SDK_INT < 33) {
            val app: Application = RuntimeEnvironment.getApplication()
            shadowOf(app).grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        }
        OnboardingGate.complete()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val vm = DeviceSessionStore.get(activity.application)
        fun label(id: Int) = activity.findViewById<TextView>(id).text.toString()
        val states = mutableListOf<ConnectionState>()
        vm.connectionState.observe(activity) { states.add(it) }
        var staleFailure: ((AdbPacketDispatcher.FailureCode, String) -> Unit)? = null
        try {
            for (remoteClose in listOf(true, false)) {
                val closePeer = CountDownLatch(1)
                withWirelessServer(serve = { input, output ->
                    val open = input.readPacket()
                    assertEquals("shell:getprop ro.build.version.release\u0000", open.payload)
                    output.sendPacket("OKAY", 1, open.arg0)
                    output.sendPacket("WRTE", 1, open.arg0, "14\n")
                    assertEquals("OKAY", input.readPacket().command)
                    output.sendPacket("CLSE", 1, open.arg0)
                    assertEquals("CLSE", input.readPacket().command)
                    assertTrue(closePeer.await(20, TimeUnit.SECONDS))
                }) { host, port ->
                    try {
                        var result: Boolean? = null
                        assertNull(vm.connectWirelessAdb(host, port) { result = it })
                        awaitState(vm) { result != null }
                        assertTrue(vm.logSnapshot().takeLast(8).toString(), result == true)
                        val protocol = requireNotNull(vm.adbProtocol)
                        assertEquals(ConnectionState.ADB, vm.connectionState.value)
                        assertEquals("14", vm.adbAndroidRelease.value)
                        assertEquals(activity.getString(R.string.home_link_wifi), label(R.id.tvOtgStatus))
                        if (remoteClose) {
                            staleFailure = requireNotNull(protocol.onTransportFailure)
                            closePeer.countDown()
                        } else {
                            // A callback queued by the previous socket must not clear the new one.
                            requireNotNull(staleFailure)(AdbPacketDispatcher.FailureCode.DEVICE_DISCONNECTED, "late EOF")
                            shadowOf(Looper.getMainLooper()).idle()
                            assertSame(protocol, vm.adbProtocol)
                            assertEquals(ConnectionState.ADB, vm.connectionState.value)
                            assertNull(vm.disconnectWirelessAdb(protocol))
                        }
                        awaitState(vm) { vm.connectionState.value == ConnectionState.NONE }
                        assertNull(vm.adbProtocol)
                        assertNull(vm.currentTransportSessionId())
                        assertNull(vm.transportSessionId.value)
                        assertNull(vm.connectionInfo.value)
                        assertNull(vm.adbPeerMode.value)
                        assertNull(vm.adbAndroidRelease.value)
                        assertEquals(activity.getString(R.string.status_no_device), label(R.id.tvStatus))
                        assertEquals(activity.getString(R.string.status_no_device), label(R.id.terminalTarget))
                        assertEquals(activity.getString(R.string.home_connect_hint), label(R.id.tvDeviceModeValue))
                        assertNotEquals(activity.getString(R.string.adb_wifi_lost_short), label(R.id.tvOtgStatus))
                        val reason = if (remoteClose) "ADB_READER_DEVICE_DISCONNECTED" else "disconnect"
                        assertEquals(reason, vm.currentDiagnosticSessionSummary().terminationReason)
                    } finally {
                        closePeer.countDown()
                    }
                }
            }
            assertFalse(ConnectionState.ERROR in states)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
