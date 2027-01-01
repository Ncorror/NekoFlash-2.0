package ru.forum.adbfastboottool

import android.hardware.usb.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UsbFastbootDiscoveryTest {
    private fun iface(subclass: Int, protocol: Int, input: Int = 0x81): UsbInterface {
        fun endpoint(address: Int): UsbEndpoint = ReflectionHelpers.callConstructor(UsbEndpoint::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType, address),
            ClassParameter.from(Int::class.javaPrimitiveType, UsbConstants.USB_ENDPOINT_XFER_BULK),
            ClassParameter.from(Int::class.javaPrimitiveType, 512),
            ClassParameter.from(Int::class.javaPrimitiveType, 0))
        return Shadow.newInstanceOf(UsbInterface::class.java).apply {
            ReflectionHelpers.setField(this, "mClass", 255)
            ReflectionHelpers.setField(this, "mSubclass", subclass)
            ReflectionHelpers.setField(this, "mProtocol", protocol)
            ReflectionHelpers.setField(this, "mEndpoints", arrayOf(endpoint(input), endpoint(1)))
        }
    }

    private fun device(vararg ifaces: UsbInterface, pid: Int = 0xff40) =
        Shadow.newInstanceOf(UsbDevice::class.java).apply {
            ReflectionHelpers.setField(this, "mName", "/dev/bus/usb/001/001")
            ReflectionHelpers.setField(this, "mVendorId", 0x0a9d)
            ReflectionHelpers.setField(this, "mProductId", pid)
            ReflectionHelpers.setField(this, "mProductName", "POCO")
            ReflectionHelpers.setField(this, "mInterfaces", ifaces)
        }

    @Test fun unknownVendorInterfaceIsManualOnlyEvenOnAttachOrModeChange() {
        val unknown = device(iface(255, 0))
        assertNull(UsbDeviceInspector.selectPrimaryCandidate(unknown))
        assertTrue(UsbDeviceInspector.findAutoConnectCandidates(listOf(unknown)).isEmpty())
        assertNull(UsbDeviceInspector.selectModeSwitchCandidate(listOf(unknown), "some earlier signature", 0x0a9d))
        val manual = UsbDeviceInspector.findAllCandidates(listOf(unknown), includeGenericFastboot = true).single()
        assertTrue(manual.needsManualProbe)
        assertFalse("Not established before handshake", "Fastboot" in manual.displayTitle("Unverified USB interface"))
        assertEquals("UNVERIFIED_USB", UsbSessionSnapshot.capture("qa", manual).mode)
        assertNotNull(UsbDeviceInspector.rebindCandidate(device(iface(255, 0)), manual))
        assertNull(UsbDeviceInspector.rebindCandidate(device(iface(255, 0, input = 0x82)), manual))
        assertNull(UsbDeviceInspector.rebindCandidate(device(iface(255, 0), pid = 0xff41), manual))
    }

    @Test fun canonicalAndNonstandardAndroidSubclassAreStillDiscoveredAndAdbWinsOnComposite() {
        assertEquals(UsbDeviceInspector.MatchKind.CANONICAL,
            UsbDeviceInspector.findAutoConnectCandidates(listOf(device(iface(0x42, 3)))).single().matchKind)
        assertEquals(UsbDeviceInspector.MatchKind.COMPAT_FASTBOOT,
            UsbDeviceInspector.findAutoConnectCandidates(listOf(device(iface(0x42, 0)))).single().matchKind)
        val mixed = device(iface(255, 0), iface(0x42, 1))
        assertEquals(UsbDeviceInspector.Mode.ADB,
            UsbDeviceInspector.findAllCandidates(listOf(mixed), includeGenericFastboot = true).single().mode)
    }
}
