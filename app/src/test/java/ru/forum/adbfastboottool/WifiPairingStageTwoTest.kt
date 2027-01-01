package ru.forum.adbfastboottool

import java.io.EOFException
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import io.github.rhythmcache.adb.crypto.X509Generator
import io.github.rhythmcache.adb.pairing.ConnectionRole
import io.github.rhythmcache.adb.pairing.PairingConnection
import io.github.rhythmcache.adb.pairing.PairingIdentity
import io.github.rhythmcache.adb.pairing.PeerInfo
import io.github.rhythmcache.adb.pairing.PeerInfoType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.forum.adbfastboottool.AdbWifiDiscovery.Endpoint
import ru.forum.adbfastboottool.AdbWifiDiscovery.Kind

class WifiPairingStageTwoTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun twoColdKeyStoresUseOnePublishedIdentity() {
        val dir = temporary.newFolder()
        val gate = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(4)
        val messages = java.util.concurrent.CopyOnWriteArrayList<String>()
        try {
            val futures = (1..4).map {
                workers.submit<ByteArray> {
                    gate.await()
                    AdbKeyStore(dir) { messages.add(it) }.publicKeyPayload()
                }
            }
            gate.countDown()
            val keys = futures.map { it.get(15, TimeUnit.SECONDS) }
            keys.forEach { assertArrayEquals(keys.first(), it) }
            assertEquals(1, messages.count { "Created a new" in it })
        } finally { workers.shutdownNow() }
    }

    @Test fun retryOccursOnceOnlyBeforePairingExchangeAndForSameWindow() = runBlocking {
        var calls = 0
        var waits = 0
        val paired = pairWithBoundedRetry({ true }, { waits++ }) { retryHost ->
            if (++calls == 1) {
                assertNull(retryHost)
                throw WifiPairFailure.beforeExchange(ConnectException(), "192.0.2.7")
            }
            assertEquals("192.0.2.7", retryHost)
            "paired"
        }
        assertEquals("paired", paired)
        assertEquals(2, calls)
        assertEquals(1, waits)
        calls = 0
        var live = true
        val gone = runCatching { pairWithBoundedRetry({ live }, { live = false }) {
            calls++
            throw WifiPairFailure.beforeExchange(SocketTimeoutException())
        } }.exceptionOrNull() as WifiPairFailure
        assertEquals(WifiPairFailure.Kind.TARGET_CHANGED, gone.kind)
        assertEquals(1, calls)
        for (error in listOf(
            WifiPairFailure(WifiPairFailure.Kind.AUTH), WifiPairFailure(WifiPairFailure.Kind.KEY),
            WifiPairFailure.duringExchange(SSLHandshakeException("fixture")),
            WifiPairFailure.duringExchange(EOFException()), WifiPairFailure.duringExchange(SocketTimeoutException())
        )) {
            calls = 0
            assertSame(error, runCatching {
                pairWithBoundedRetry({ true }, { fail("Unexpected retry") }) { calls++; throw error }
            }.exceptionOrNull())
            assertEquals(1, calls)
        }
        calls = 0
        runCatching { pairWithBoundedRetry({ true }, {}) {
            calls++
            throw WifiPairFailure.beforeExchange(ConnectException())
        } }
        assertEquals(2, calls)
    }

    @Test fun replacementUsesUniqueExactServiceAndSamePeerButFreshPort() {
        val link = Endpoint("adb-device-full-guid", "fe80::a%3", 32100, Kind.CONNECT)
        val moved = link.copy(host = "fe80:0:0:0:0:0:0:a%3", port = 32101)
        assertEquals(moved, AdbWifiEndpointMatch.replacement(link, listOf(moved)))
        assertNull(AdbWifiEndpointMatch.replacement(link, listOf(moved, link)))
        for (wrong in listOf(moved.copy(host = "fe80::a%4"), moved.copy(name = "adb-device-other"),
            moved.copy(port = link.port), moved.copy(kind = Kind.PAIR), moved.copy(host = "other.local"))) {
            assertNull(AdbWifiEndpointMatch.replacement(link, listOf(wrong)))
        }
        val paired = AdbWifiEndpointMatch.Paired(link.name, link.host, 20000)
        assertEquals(moved, paired.connection(listOf(moved)))
        assertNull(paired.connection(listOf(moved.copy(host = "fe80::a%4"))))
        assertNull(paired.connection(listOf(moved.copy(name = "adb-device-other"))))
    }

    private fun loopbackPair(peerCode: String, hostCode: String): AdbWifiEndpointMatch.Paired {
        val client = AdbWirelessClient(AdbKeyStore(temporary.newFolder()) {})
        val keys = AdbKeyStore(temporary.newFolder()) {}.getOrCreateKeyPair()
        val identity = PairingIdentity(keys, X509Generator.toPem(X509Generator.generate(keys)),
            X509Generator.privateKeyToPem(keys.private))
        val worker = Executors.newSingleThreadExecutor()
        return try {
            val localhost = InetAddress.getByName("localhost")
            ServerSocket(0, 1, localhost).use { server ->
                server.soTimeout = 10_000
                val device = worker.submit {
                    server.accept().use { socket ->
                        socket.soTimeout = 10_000
                        PairingConnection.run(socket, ConnectionRole.SERVER, peerCode.toByteArray(),
                            PeerInfo(PeerInfoType.ADB_DEVICE_GUID, "adb-stage2-approved".toByteArray()), identity)
                    }
                }
                try {
                    // Deliberately pass a *hostname* and match the actual numeric CONNECT announcement.
                    client.pairEndpoint("localhost", server.localPort, hostCode)
                } finally { device.get(15, TimeUnit.SECONDS) }
            }
        } finally { worker.shutdownNow() }
    }

    @Test fun firstPairOnColdHostUsesDialledNumericPeerAndDifferentConnectPort() {
        val paired = loopbackPair("012345", "012345")
        assertEquals(InetAddress.getByName("localhost").hostAddress, paired.host)
        val link = Endpoint(paired.guid, paired.host, if (paired.pairingPort == 42000) 42001 else 42000, Kind.CONNECT)
        assertEquals(link, paired.connection(listOf(link)))
        assertNull(paired.connection(listOf(link.copy(name = "adb-another-device"))))
    }

    @Test fun incorrectCodeNeverQualifiesForAnAutomaticRetry() = runBlocking {
        var calls = 0
        val result = runCatching {
            pairWithBoundedRetry({ true }, { fail("must not retry a rejected code") }) {
                calls++
                loopbackPair("012345", "654321")
            }
        }.exceptionOrNull()
        assertTrue("Unexpected failure: ${result?.javaClass}", result is WifiPairFailure)
        result as WifiPairFailure
        // Some real peers close the stream without a more specific auth reason.
        assertTrue(result.kind in setOf(WifiPairFailure.Kind.AUTH, WifiPairFailure.Kind.NETWORK, WifiPairFailure.Kind.TLS))
        assertFalse(result.message.orEmpty().contains("654321"))
        assertEquals(1, calls)
    }
}
