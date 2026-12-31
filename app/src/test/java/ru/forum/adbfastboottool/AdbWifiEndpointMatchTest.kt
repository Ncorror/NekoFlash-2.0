package ru.forum.adbfastboottool

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import ru.forum.adbfastboottool.AdbWifiDiscovery.Endpoint
import ru.forum.adbfastboottool.AdbWifiDiscovery.Kind
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbWifiEndpointMatchTest {
    @Test fun connectionServiceMustBelongToPairedGuid() {
        assertTrue(AdbWifiEndpointMatch.isPairMate("adb-A2B45C-Xp7d", "A2B45C"))
        assertTrue(AdbWifiEndpointMatch.isPairMate("adb-A2B45C-Xp7d", "adb-A2B45C"))
        assertTrue(AdbWifiEndpointMatch.isPairMate("adb-A2B45C-Xp7d", "a2b45c"))
        assertFalse(AdbWifiEndpointMatch.isPairMate("adb-A2B45C-Xp7d", "A2B45"))
        assertFalse(AdbWifiEndpointMatch.isPairMate("adb-DIFFERENT-Ab9c", "A2B45C"))
        assertFalse(AdbWifiEndpointMatch.isPairMate("adb-A2B45C-Xp7d", ""))
    }

    @Test fun advertisedPairingAndConnectionEndpointsKeepTheirKind() {
        val pairing = AdbWifiDiscovery.Endpoint(
            "adb-A2B45C-Kd2x", "192.168.1.30", 37415, AdbWifiDiscovery.Kind.PAIR
        )
        val connection = AdbWifiDiscovery.Endpoint(
            "adb-A2B45C-Qm4p", "192.168.1.30", 40211, AdbWifiDiscovery.Kind.CONNECT
        )
        assertFalse(pairing.key == connection.key)
        assertTrue(AdbWifiEndpointMatch.isPairMate(connection.name, "A2B45C"))
        assertTrue(AdbWifiDiscovery.Kind.PAIR.serviceType == "_adb-tls-pairing._tcp.")
        assertTrue(AdbWifiDiscovery.Kind.CONNECT.serviceType == "_adb-tls-connect._tcp.")
    }

    @Test fun exactAndroidGuidIsAlreadyTheWholeServiceName() {
        val full = "adb-14141FDF600081-TnSdi9"
        assertTrue(AdbWifiEndpointMatch.isPairMate(full, full))
        assertTrue(AdbWifiEndpointMatch.isPairMate(full, "14141FDF600081-TnSdi9"))
        assertTrue(AdbWifiEndpointMatch.isPairMate(full, "  ADB-14141FDF600081-tnsdi9  "))
        assertFalse(AdbWifiEndpointMatch.isPairMate("$full-extra", full))
        assertFalse(AdbWifiEndpointMatch.isPairMate(full, "adb-14141FDF600081-TnSdi"))
        assertFalse(AdbWifiEndpointMatch.isPairMate(full, "adb-"))
        assertFalse(AdbWifiEndpointMatch.isPairMate("adb-PHONE-", "PHONE"))
    }

    private val guid = "adb-POCO-X3-Qx03aB"
    private val pair = Endpoint(guid, "192.0.2.21", 34210, Kind.PAIR)
    private val connect = pair.copy(port = 40200, kind = Kind.CONNECT)
    private val paired = AdbWifiEndpointMatch.Paired(guid, pair.host, pair.port)

    @Test fun onlyMatchingLiveConnectEndpointIsEligibleInEitherOrder() {
        assertNull(paired.connection(listOf(pair)))
        assertEquals(connect, paired.connection(listOf(connect, pair)))
        assertEquals(connect, paired.connection(listOf(pair, connect)))
        assertEquals(connect, paired.connection(listOf(connect)))
        assertNull(paired.connection(emptyList()))
    }

    @Test fun wrongHostGuidOrPairingPortCannotReceiveTheConnection() {
        val wrongHost = connect.copy(host = "192.0.2.22")
        val wrongGuid = connect.copy(name = "adb-POCO-X3-Rx03aB")
        val wrongPort = connect.copy(port = pair.port)
        val unrelated = listOf(wrongHost, wrongGuid, wrongPort)
        assertNull(paired.connection(unrelated))
        assertEquals(connect, paired.connection(unrelated + connect))
        assertNull(paired.connection(listOf(connect, connect.copy(port = 40500))))
    }

    @Test fun ignoreQrDuplicatesAndConsumedPortButAcceptNewPairingWindow() {
        val fresh = pair.copy(port = 34211)
        val qr = pair.copy(name = "studio-random", port = 34300)
        val all = listOf(pair, pair, fresh, qr, connect)
        assertEquals(listOf(pair, fresh), AdbWifiEndpointMatch.codeTargets(all, null))
        assertEquals(listOf(fresh), AdbWifiEndpointMatch.codeTargets(all, paired))
    }

    @Test fun codeIsExactlySixAsciiDigitsIncludingLeadingZeros() {
        assertTrue(AdbWifiEndpointMatch.validCode("012345"))
        for (invalid in listOf("", "12345", "1234567", "12 345", "1234a6", "１２３４５６")) {
            assertFalse(AdbWifiEndpointMatch.validCode(invalid))
        }
    }

    @Test fun preferRemoteIpv4ThenGlobalIpv6ThenScopedLinkLocal() {
        val local = InetAddress.getByName("127.0.0.1")
        val link = InetAddress.getByName("fe80::1%4")
        val global = InetAddress.getByName("2001:db8::7")
        val ipv4 = InetAddress.getByName("192.0.2.23")
        assertNull(AdbWifiEndpointMatch.bestHost(listOf(local, InetAddress.getByName("0.0.0.0"))))
        assertEquals(ipv4.hostAddress, AdbWifiEndpointMatch.bestHost(listOf(link, global, local, ipv4)))
        assertEquals(global.hostAddress, AdbWifiEndpointMatch.bestHost(listOf(link, global)))
        assertEquals(link.hostAddress, AdbWifiEndpointMatch.bestHost(listOf(link)))
    }
}
