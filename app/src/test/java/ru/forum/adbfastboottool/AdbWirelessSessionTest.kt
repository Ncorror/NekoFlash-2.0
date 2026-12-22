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
