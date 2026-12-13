package ru.forum.adbfastboottool

import android.content.Intent
import androidx.lifecycle.MutableLiveData
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 34])
class DeviceConnectionServiceTest {
    @Test fun connectionStaysForegroundWithoutAnActivityUntilTheTransportEnds() {
        val session = DeviceSessionStore.get(RuntimeEnvironment.getApplication())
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
            DeviceSessionStore.viewModelStore.clear()
        }
    }
}
