package ru.forum.adbfastboottool

import android.app.Application
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.MutableLiveData
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RebootDialogSessionTest {
    @Test fun replacementTransportOrNewBusyOperationInvalidatesAnOpenPicker() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        val app: Application = RuntimeEnvironment.getApplication()
        val vm = DeviceSessionStore.get(app)
        OnboardingGate.complete()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val mode = ReflectionHelpers.getField<MutableLiveData<DeviceViewModel.ConnectionState>>(vm, "_connectionState")
        val busy = ReflectionHelpers.getField<MutableLiveData<Boolean>>(vm, "_operationActive")
        fun protocol(): FastbootProtocol = FastbootProtocol(app.getSystemService(UsbManager::class.java),
            Shadow.newInstanceOf(UsbDevice::class.java), {}).apply {
            ReflectionHelpers.setField(this, "connection", Shadow.newInstanceOf(UsbDeviceConnection::class.java))
            ReflectionHelpers.setField(this, "endpointIn", Shadow.newInstanceOf(UsbEndpoint::class.java))
            ReflectionHelpers.setField(this, "endpointOut", Shadow.newInstanceOf(UsbEndpoint::class.java))
            ReflectionHelpers.setField(this, "fastbootInterface", Shadow.newInstanceOf(UsbInterface::class.java))
            ReflectionHelpers.setField(this, "sessionState", FastbootProtocol.SessionState.IDLE)
        }
        fun openPicker(): Pair<android.app.Dialog, LinearLayout> {
            ReflectionHelpers.callInstanceMethod<Unit>(activity, "showRebootMenu")
            val dialog = requireNotNull(ShadowDialog.getLatestDialog())
            assertTrue(dialog.isShowing)
            val label = activity.getString(R.string.layout_reboot_recovery)
            val matches = arrayListOf<View>()
            dialog.window!!.decorView.findViewsWithText(matches, label, View.FIND_VIEWS_WITH_TEXT)
            val row = matches.filterIsInstance<TextView>().single { it.text.toString() == label }.parent.parent as LinearLayout
            return dialog to row
        }
        fun tapAfter(invalidate: () -> Unit) {
            val (dialog, row) = openPicker()
            invalidate()
            assertTrue(row.performClick())
            assertFalse(dialog.isShowing)
            assertNull("stale reboot was admitted", ReflectionHelpers.getField<Any?>(vm, "activeServiceOperation"))
        }
        var destroyed = false
        try {
            mode.value = DeviceViewModel.ConnectionState.FASTBOOT
            ReflectionHelpers.setField(vm, "fastbootProtocol", protocol())
            tapAfter { ReflectionHelpers.setField(vm, "fastbootProtocol", protocol()) }
            tapAfter { busy.value = true }
            busy.value = false
            val (dialog, staleRow) = openPicker()
            assertSame("rapid taps opened two reboot dialogs", dialog, openPicker().first)
            controller.pause().stop().destroy()
            destroyed = true
            assertFalse("destroyed Activity retained reboot window", dialog.isShowing)
            staleRow.performClick()
            assertNull("destroyed picker started an operation", ReflectionHelpers.getField<Any?>(vm, "activeServiceOperation"))
        } finally {
            if (!destroyed) controller.pause().stop().destroy()
            ReflectionHelpers.setField(vm, "fastbootProtocol", null)
            DeviceSessionStore.viewModelStore.clear()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
