package ru.forum.adbfastboottool

import io.github.rhythmcache.adb.crypto.X509Generator
import io.github.rhythmcache.adb.pairing.ConnectionRole
import io.github.rhythmcache.adb.pairing.PairingConnection
import io.github.rhythmcache.adb.pairing.PairingIdentity
import io.github.rhythmcache.adb.pairing.PairingTlsSocket
import io.github.rhythmcache.adb.pairing.PeerInfo
import io.github.rhythmcache.adb.pairing.PeerInfoType
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AdbWirelessClientTest : WirelessDaemonFixture() {
    @Test fun pairsOpensAdbShellAndPushesDocumentsOverTls() {
        val hostKeys = AdbKeyStore(temporary.newFolder("host")) {}
        val daemonKeys = AdbKeyStore(temporary.newFolder("daemon")) {}.getOrCreateKeyPair()
        val daemonIdentity = PairingIdentity(
            daemonKeys,
            X509Generator.toPem(X509Generator.generate(daemonKeys)),
            X509Generator.privateKeyToPem(daemonKeys.private)
        )
        val host = "127.0.0.1"
        val address = InetAddress.getByName(host)
        val data = byteArrayOf(0x00, 0x34, 0x77, 0xff.toByte())
        val directory = "/sdcard/my folder"
        val worker = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 1, address).use { server ->
                val device = worker.submit<PeerInfo> {
                    server.acceptWithTimeout().use { socket ->
                        PairingConnection.run(
                            socket, ConnectionRole.SERVER, "012345".toByteArray(),
                            PeerInfo(PeerInfoType.ADB_DEVICE_GUID, "adb-test-device".toByteArray()), daemonIdentity
                        ).getOrThrow().peerInfo
                    }
                }
                assertEquals("adb-test-device", AdbWirelessClient(hostKeys).pair(host, server.localPort, "012345"))
                val peer = device.get(10, TimeUnit.SECONDS)
                assertEquals(PeerInfoType.ADB_RSA_PUB_KEY, peer.type)
                val expectedKey = hostKeys.publicKeyPayload()
                assertArrayEquals(expectedKey, peer.data.copyOf(expectedKey.size))
            }
            ServerSocket(0, 1, address).use { server ->
                val device = worker.submit {
                    server.acceptWithTimeout().use { socket ->
                        val plain = DataInputStream(socket.getInputStream())
                        assertEquals("CNXN", plain.readPacket().command)
                        socket.getOutputStream().sendPacket("STLS", arg0 = 0x01000000)
                        assertEquals("STLS", plain.readPacket().command)
                        val tls = PairingTlsSocket.connectAsServer(socket, daemonIdentity.certPem, daemonIdentity.privateKeyPem)
                        try {
                            val input = DataInputStream(tls.inputStream())
                            val output = tls.outputStream()
                            output.sendPacket("CNXN", 0x01000001, 4096, "device::\u0000")
                            val open = input.readPacket()
                            assertEquals("OPEN", open.command)
                            assertEquals("shell:echo wifi\u0000", open.payload)
                            output.sendPacket("OKAY", 1, open.arg0)
                            output.sendPacket("WRTE", 1, open.arg0, "wifi\n")
                            assertEquals("OKAY", input.readPacket().command)
                            output.sendPacket("CLSE", 1, open.arg0)
                            assertEquals("CLSE", input.readPacket().command)
                            val photo = "$directory/фото с пробелом.bin"
                            val empty = "$directory/empty.txt"
                            val old = byteArrayOf(91, 23)
                            val remote = mutableMapOf(photo to old)
                            assertLegacyPublishProbe(input, output, 2)
                            val stage = assertSyncPush(input, output, 3, photo, data)
                            remote[stage.destination] = stage.data
                            assertArrayEquals(old, remote[photo])
                            assertStagedRename(input, output, 4, stage.destination, photo, remote, acknowledge = true)
                            assertArrayEquals(data, remote[photo])
                            assertLegacyPublishProbe(input, output, 5)
                            // Even an initially absent path is never targeted by SEND directly.
                            val sent = assertSyncPush(input, output, 6, empty, byteArrayOf())
                            remote[sent.destination] = sent.data
                            assertStagedRename(input, output, 7, sent.destination, empty, remote, acknowledge = true)
                            assertEquals(setOf(photo, empty), remote.keys)
                            assertArrayEquals(byteArrayOf(), remote[empty])
                        } finally {
                            tls.close()
                        }
                    }
                }
                val logs = CopyOnWriteArrayList<String>()
                val protocol = AdbProtocol(hostKeys, host, server.localPort, { logs.add(it) }, rawShellLogsDir = temporary.newFolder("logs"))
                try {
                    assertTrue(logs.joinToString("\n"), protocol.connect())
                    assertEquals(AdbProtocol.PeerMode.DEVICE, protocol.peerMode)
                    assertEquals("wifi\n", protocol.captureShellCommand("echo wifi").stdout)
                    val documents = listOf(
                        AdbProtocol.PushSource("фото с пробелом.bin", null, 10) { ByteArrayInputStream(data) },
                        AdbProtocol.PushSource("empty.txt", 0, 10) { ByteArrayInputStream(byteArrayOf()) }
                    )
                    assertTrue(logs.joinToString("\n"), protocol.pushDocuments(documents, directory) {})
                    device.get(10, TimeUnit.SECONDS)
                } finally {
                    protocol.disconnect()
                }
            }
        } finally {
            worker.shutdownNow()
        }
    }

    private fun openSync(input: DataInputStream, output: OutputStream, streamId: Int): Packet {
        val open = input.readPacket()
        assertEquals("OPEN", open.command)
        assertEquals("sync:\u0000", open.payload)
        assertEquals(0, open.arg1)
        output.sendPacket("OKAY", streamId, open.arg0)
        return open
    }

    private fun assertOwned(packet: Packet, command: String, local: Int, remote: Int) {
        assertEquals(command, packet.command)
        assertEquals(local, packet.arg0)
        assertEquals(remote, packet.arg1)
    }

    private fun assertLegacyPublishProbe(
        input: DataInputStream, output: OutputStream, streamId: Int, acknowledge: Boolean = true
    ) {
        val open = input.readPacket()
        assertEquals("OPEN", open.command)
        val prefix = "shell:command -v mv >/dev/null 2>&1 && command -v rm >/dev/null 2>&1 && echo "
        val receipt = assertReceiptCommand(open, prefix, "NEKO_PUSH_MV")
        finishLegacyShell(input, output, streamId, open, if (acknowledge) "$receipt\n" else null)
    }

    private fun assertReceiptCommand(open: Packet, prefix: String, kind: String): String {
        assertTrue(open.payload, open.payload.startsWith(prefix))
        val receipt = open.payload.removePrefix(prefix).removeSuffix("\u0000")
        assertTrue(receipt.matches(Regex("${kind}_[0-9a-f-]{36}")))
        assertEquals("$prefix$receipt\u0000", open.payload)
        return receipt
    }

    private data class ReceivedPush(val destination: String, val data: ByteArray)

    private fun assertSyncPush(
        input: DataInputStream, output: OutputStream, streamId: Int, name: String, data: ByteArray,
        expectDone: Boolean = true
    ): ReceivedPush {
        val open = openSync(input, output, streamId)
        val send = input.readPacket()
        assertOwned(send, "WRTE", open.arg0, streamId)
        val destination = send.rawPayload.copyOfRange(8, send.rawPayload.size).toString(Charsets.UTF_8)
            .removeSuffix(",420")
        assertEquals(name.substringBeforeLast('/'), destination.substringBeforeLast('/'))
        assertTrue(destination.substringAfterLast('/').matches(Regex("""\.nekoflash-push-[0-9a-f-]{36}\.part""")))
        assertFalse(name == destination)
        val path = "$destination,420".toByteArray()
        assertArrayEquals(syncMessage("SEND", path.size, path), send.rawPayload)
        output.sendPacket("OKAY", streamId, open.arg0)
        var received = byteArrayOf()
        if (data.isNotEmpty()) {
            val chunk = input.readPacket()
            assertOwned(chunk, "WRTE", open.arg0, streamId)
            assertArrayEquals(syncMessage("DATA", data.size, data), chunk.rawPayload)
            received = chunk.rawPayload.copyOfRange(8, chunk.rawPayload.size)
            output.sendPacket("OKAY", streamId, open.arg0)
        }
        if (expectDone) {
            val done = input.readPacket()
            assertOwned(done, "WRTE", open.arg0, streamId)
            assertArrayEquals(syncMessage("DONE", 10), done.rawPayload)
            output.sendPacket("OKAY", streamId, open.arg0)
            output.sendPacket("WRTE", streamId, open.arg0, "OKAY\u0000\u0000\u0000\u0000")
            assertOwned(input.readPacket(), "OKAY", open.arg0, streamId)
        }
        // In the mismatch case the next wire frame must be CLSE, never DONE or excess DATA.
        assertOwned(input.readPacket(), "CLSE", open.arg0, streamId)
        return ReceivedPush(destination, received)
    }

    private fun finishLegacyShell(
        input: DataInputStream, output: OutputStream, streamId: Int, open: Packet, stdout: String?
    ) {
        output.sendPacket("OKAY", streamId, open.arg0)
        if (stdout != null) {
            output.sendPacket("WRTE", streamId, open.arg0, stdout)
            assertOwned(input.readPacket(), "OKAY", open.arg0, streamId)
        }
        output.sendPacket("CLSE", streamId, open.arg0)
        assertOwned(input.readPacket(), "CLSE", open.arg0, streamId)
    }

    private fun assertStagedRename(
        input: DataInputStream, output: OutputStream, streamId: Int, stage: String, target: String,
        remote: MutableMap<String, ByteArray>, acknowledge: Boolean, move: Boolean = true
    ) {
        val open = input.readPacket()
        assertEquals("OPEN", open.command)
        val prefix = "shell:mv -fT -- '$stage' '$target' && echo "
        assertTrue(open.payload, open.payload.startsWith(prefix))
        val receipt = open.payload.removePrefix(prefix).removeSuffix("\u0000")
        assertTrue(receipt.matches(Regex("NEKO_MOVED_[0-9a-f-]{36}")))
        assertEquals("$prefix$receipt\u0000", open.payload)
        if (move) remote[target] = requireNotNull(remote.remove(stage))
        finishLegacyShell(input, output, streamId, open, if (acknowledge) "$receipt\n" else null)
    }

    private fun assertStagedCleanup(
        input: DataInputStream, output: OutputStream, streamId: Int, stage: String, remote: MutableMap<String, ByteArray>
    ) {
        val open = input.readPacket()
        assertEquals("OPEN", open.command)
        val receipt = assertReceiptCommand(open, "shell:rm -f -- '$stage' && echo ", "NEKO_REMOVED")
        remote.remove(stage)
        finishLegacyShell(input, output, streamId, open, "$receipt\n")
    }

    @Test fun incompleteAndExcessPushStreamsNeverReachDoneOrReplaceAnExistingFile() {
        val directory = "/sdcard"
        val target = "$directory/replace.bin"
        val old = byteArrayOf(91, 23)
        val data = byteArrayOf(34, 56, 78, 90)
        val remote = mutableMapOf(target to old)
        withWirelessDaemon(serve = { input, output ->
            assertLegacyPublishProbe(input, output, 1)
            val shortStage = assertSyncPush(input, output, 2, target, data, expectDone = false)
            remote[shortStage.destination] = shortStage.data
            assertStagedCleanup(input, output, 3, shortStage.destination, remote)
            assertArrayEquals(old, remote[target])

            remote.remove(target)
            assertLegacyPublishProbe(input, output, 4)
            val longStage = assertSyncPush(input, output, 5, target, byteArrayOf(), expectDone = false)
            remote[longStage.destination] = longStage.data
            // A different writer creates the path while the upload is in flight.
            remote[target] = old
            assertStagedCleanup(input, output, 6, longStage.destination, remote)
            assertEquals(setOf(target), remote.keys)
            assertArrayEquals(old, remote[target])
        }, exercise = { protocol ->
            fun push(size: Long) = protocol.pushDocuments(listOf(
                AdbProtocol.PushSource("replace.bin", size, 10) { ByteArrayInputStream(data) }
            ), directory) {}
            assertFalse(push(data.size + 1L))
            assertFalse(push(data.size - 1L))
        })
    }

    @Test fun failedOrUnacknowledgedRenameNeverRetriesOrDeletesTarget() {
        val directory = "/sdcard"
        val target = "$directory/replace.bin"
        val old = byteArrayOf(91, 23)
        val data = byteArrayOf(11, 33, 55)
        val remote = mutableMapOf(target to old)
        withWirelessDaemon(serve = { input, output ->
            assertLegacyPublishProbe(input, output, 1)
            val failed = assertSyncPush(input, output, 2, target, data)
            remote[failed.destination] = failed.data
            assertStagedRename(input, output, 3, failed.destination, target, remote, acknowledge = false, move = false)
            assertStagedCleanup(input, output, 4, failed.destination, remote)
            assertArrayEquals(old, remote[target])

            assertLegacyPublishProbe(input, output, 5)
            val unacknowledged = assertSyncPush(input, output, 6, target, data)
            remote[unacknowledged.destination] = unacknowledged.data
            // The target may have committed; the lost receipt must not trigger another SEND, mv or deletion.
            assertStagedRename(input, output, 7, unacknowledged.destination, target, remote, acknowledge = false)
            assertStagedCleanup(input, output, 8, unacknowledged.destination, remote)
            assertEquals(setOf(target), remote.keys)
            assertArrayEquals(data, remote[target])
        }, exercise = { protocol ->
            val file = AdbProtocol.PushSource("replace.bin", data.size.toLong(), 10) { ByteArrayInputStream(data) }
            assertFalse(protocol.pushDocuments(listOf(file), directory) {})
            assertFalse(protocol.pushDocuments(listOf(file), directory) {})
        })
    }

    @Test fun legacyWithoutConfirmedShellPublicationDoesNotSendEvenForAbsentDestination() {
        var opened = false
        withWirelessDaemon(serve = { input, output ->
            // Some recovery builds close shell immediately, some just return no receipt.
            // Neither is a safe exclusive-create/rename capability.
            assertLegacyPublishProbe(input, output, 1, acknowledge = false)
        }, exercise = { protocol ->
            val file = AdbProtocol.PushSource("absent.bin", 1, 10) {
                opened = true
                ByteArrayInputStream(byteArrayOf(1))
            }
            assertFalse(protocol.pushDocuments(listOf(file), "/sdcard") {})
            assertFalse("A SYNC-only peer must fail before reading/sending the source", opened)
        })
    }

    @Test fun shellV2PushPublishesKnownSizeOnlyAfterExitAndReceipt() {
        val directory = "/sdcard"
        val file = "test's file.bin"
        val target = "$directory/$file"
        val data = byteArrayOf(0, 0x7f, 0x80.toByte(), 0xff.toByte())
        val old = byteArrayOf(3, 5)
        val remote = mutableMapOf(target to old)
        val keys = AdbKeyStore(temporary.newFolder()) {}
        withWirelessServer(banner = "device::features=shell_v2,cmd", serve = { input, output ->
            // No STAT and no direct SEND on modern devices.
            val uploaded = assertSyncPush(input, output, 1, target, data)
            remote[uploaded.destination] = uploaded.data
            assertArrayEquals(old, remote[target])
            val open = input.readPacket()
            assertEquals("OPEN", open.command)
            val prefix = "shell,v2,raw:mv -fT -- '${uploaded.destination}' '/sdcard/test'\\''s file.bin' && echo "
            assertTrue(open.payload, open.payload.startsWith(prefix))
            val receipt = open.payload.removePrefix(prefix).removeSuffix("\u0000")
            assertTrue(receipt.matches(Regex("NEKO_MOVED_[0-9a-f-]{36}")))
            assertEquals("$prefix$receipt\u0000", open.payload)
            output.sendPacket("OKAY", 2, open.arg0)
            val closeStdin = input.readPacket()
            assertOwned(closeStdin, "WRTE", open.arg0, 2)
            assertArrayEquals(byteArrayOf(4, 0, 0, 0, 0), closeStdin.rawPayload)
            output.sendPacket("OKAY", 2, open.arg0)
            remote[target] = requireNotNull(remote.remove(uploaded.destination))
            fun frame(id: Int, bytes: ByteArray) = ByteBuffer.allocate(5 + bytes.size)
                .order(ByteOrder.LITTLE_ENDIAN).put(id.toByte()).putInt(bytes.size).put(bytes).array()
            output.sendPacket("WRTE", 2, open.arg0, frame(1, "$receipt\n".toByteArray()) + frame(3, byteArrayOf(0)))
            assertOwned(input.readPacket(), "OKAY", open.arg0, 2)
            output.sendPacket("CLSE", 2, open.arg0)
            assertOwned(input.readPacket(), "CLSE", open.arg0, 2)
            assertEquals(setOf(target), remote.keys)
            assertArrayEquals(data, remote[target])
        }) { host, port ->
            val protocol = AdbProtocol(keys, host, port, {}, rawShellLogsDir = temporary.newFolder())
            try {
                assertTrue(protocol.connect())
                assertTrue(protocol.supportsShellV2)
                assertTrue(protocol.pushDocuments(listOf(
                    AdbProtocol.PushSource(file, data.size.toLong(), 10) { ByteArrayInputStream(data) }
                ), directory) {})
            } finally { protocol.disconnect() }
        }
    }

    private fun syncMessage(command: String, value: Int, data: ByteArray = byteArrayOf()): ByteArray =
        ByteBuffer.allocate(8 + data.size).order(ByteOrder.LITTLE_ENDIAN)
            .put(command.toByteArray()).putInt(value).put(data).array()

    @Test fun rebootClosesWirelessTransportAfterServiceAcknowledgement() {
        checkRebootDisconnect(acknowledgeService = true)
    }

    @Test fun rebootClosesWirelessTransportBeforeServiceAcknowledgement() {
        checkRebootDisconnect(acknowledgeService = false)
    }

    private fun checkRebootDisconnect(acknowledgeService: Boolean) {
        val serviceReturned = CountDownLatch(1)
        withWirelessDaemon(
            serve = { input, output ->
                val reboot = input.readPacket()
                assertEquals("OPEN", reboot.command)
                assertEquals("reboot:\u0000", reboot.payload)
                if (acknowledgeService) {
                    output.sendPacket("OKAY", 1, reboot.arg0)
                    output.sendPacket("CLSE", 1, reboot.arg0)
                    assertEquals("CLSE", input.readPacket().command)
                    assertTrue(serviceReturned.await(8, TimeUnit.SECONDS))
                }
            },
            exercise = { protocol ->
                val expectedDisconnect = CountDownLatch(1)
                val failures = CopyOnWriteArrayList<String>()
                protocol.onExpectedRebootDisconnect = { expectedDisconnect.countDown() }
                protocol.onTransportFailure = { code, detail -> failures.add("$code: $detail") }
                try {
                    assertTrue(protocol.runService("reboot:"))
                } finally {
                    serviceReturned.countDown()
                }
                assertTrue("Reboot EOF was not reported as expected: $failures", expectedDisconnect.await(8, TimeUnit.SECONDS))
                assertFalse(protocol.isConnected)
                assertTrue(failures.isEmpty())
            }
        )
    }

    @Test fun silentMetadataProbeReturnsBeforeTheFollowingCommand() {
        withWirelessDaemon(
            serve = { input, output ->
                val metadata = input.readPacket()
                assertEquals("OPEN", metadata.command)
                assertEquals("shell:getprop ro.build.version.release\u0000", metadata.payload)
                val next = input.readPacket()
                assertEquals("OPEN", next.command)
                assertEquals("shell:echo ready\u0000", next.payload)
                output.sendPacket("OKAY", 2, next.arg0)
                output.sendPacket("WRTE", 2, next.arg0, "ready\n")
                assertEquals("OKAY", input.readPacket().command)
                output.sendPacket("CLSE", 2, next.arg0)
                assertEquals("CLSE", input.readPacket().command)
            },
            exercise = { protocol ->
                assertFalse(protocol.captureShellCommand("getprop ro.build.version.release", readBudgetMs = 100).success)
                val next = protocol.captureShellCommand("echo ready")
                assertTrue(next.success)
                assertEquals("ready\n", next.stdout)
            }
        )
    }

    @Test fun interactiveWindowUsesItsOwnFrameBeforeRawInputAndExit() {
        val keys = AdbKeyStore(temporary.newFolder()) {}
        val events = mutableListOf<Boolean>()
        withWirelessServer(banner = "device::features=shell_v2,cmd", serve = { input, output ->
            val open = input.readPacket()
            assertEquals("shell,v2,pty:\u0000", open.payload)
            output.sendPacket("OKAY", 1, open.arg0)
            fun expectFrame(id: Int, body: String) {
                val packet = input.readPacket()
                assertEquals("WRTE", packet.command)
                val bytes = body.toByteArray()
                val expected = ByteBuffer.allocate(5 + bytes.size).order(ByteOrder.LITTLE_ENDIAN)
                    .put(id.toByte()).putInt(bytes.size).put(bytes).array()
                assertArrayEquals(expected, packet.rawPayload)
                output.sendPacket("OKAY", 1, open.arg0)
            }
            expectFrame(5, "24x80,640x480\u0000")
            expectFrame(0, "echo Привет\n")
            expectFrame(0, "\u0003")
            expectFrame(0, "\u0004")
            output.sendPacket("WRTE", 1, open.arg0, "\u0003\u0001\u0000\u0000\u0000\u0000")
            assertEquals("OKAY", input.readPacket().command)
            assertEquals("CLSE", input.readPacket().command)
        }) { host, port ->
            val protocol = AdbProtocol(keys, host, port, {}, rawShellLogsDir = temporary.newFolder())
            try {
                assertTrue(protocol.connect())
                protocol.onInteractiveChanged = { active ->
                    events.add(active)
                    if (active) {
                        val owner = requireNotNull(protocol.interactiveIdentity)
                        protocol.resizeInteractiveShell(owner, 12, 40, 320, 240)
                        protocol.resizeInteractiveShell(owner, 24, 80, 640, 480)
                        protocol.resizeInteractiveShell(Any(), 40, 90, 720, 800)
                        assertTrue(protocol.sendInteractiveShellInput("echo Привет"))
                        assertTrue(protocol.sendInteractiveShellInterrupt())
                        assertTrue(protocol.sendInteractiveShellEof())
                    }
                }
                assertTrue(protocol.runShellCommand(""))
                assertEquals(listOf(true, false), events)
                assertFalse(protocol.hasInteractiveShell)
            } finally {
                protocol.disconnect()
            }
        }
    }

    @Test fun legacyInteractiveShellReceivesOnlyUnframedKeys() {
        withWirelessDaemon(serve = { input, output ->
            val open = input.readPacket()
            assertEquals("shell:\u0000", open.payload)
            output.sendPacket("OKAY", 1, open.arg0)
            val keys = input.readPacket()
            assertEquals("WRTE", keys.command)
            assertEquals("exit\n", keys.payload)
            output.sendPacket("OKAY", 1, open.arg0)
            output.sendPacket("CLSE", 1, open.arg0)
            assertEquals("CLSE", input.readPacket().command)
        }) { protocol ->
            protocol.onInteractiveChanged = { active ->
                if (active) {
                    protocol.resizeInteractiveShell(requireNotNull(protocol.interactiveIdentity), 24, 80, 640, 480)
                    assertTrue(protocol.sendInteractiveShellInput("exit"))
                }
            }
            assertTrue(protocol.runShellCommand(""))
            assertFalse(protocol.hasInteractiveShell)
        }
    }

    private fun withWirelessDaemon(
        serve: (DataInputStream, OutputStream) -> Unit,
        exercise: (AdbProtocol) -> Unit
    ) {
        val hostKeys = AdbKeyStore(temporary.newFolder()) {}
        withWirelessServer(serve) { host, port ->
            val logs = CopyOnWriteArrayList<String>()
            val protocol = AdbProtocol(
                hostKeys, host, port, logs::add, rawShellLogsDir = temporary.newFolder()
            )
            try {
                assertTrue(logs.joinToString("\n"), protocol.connect())
                exercise(protocol)
            } finally {
                protocol.disconnect()
            }
        }
    }
}

/** Loopback ADB peer shared by the wire-level tests and the Home screen lifecycle test. */
abstract class WirelessDaemonFixture {
    @get:Rule val temporary = TemporaryFolder()

    protected open val daemonTcpNoDelay: Boolean get() = false
    protected fun ServerSocket.acceptWithTimeout(): Socket = accept().apply {
        soTimeout = 10_000
        tcpNoDelay = daemonTcpNoDelay
    }

    protected data class Packet(val command: String, val arg0: Int, val arg1: Int, val rawPayload: ByteArray) {
        val payload: String get() = rawPayload.toString(Charsets.UTF_8)
    }

    protected fun DataInputStream.readPacket(): Packet {
        val bytes = ByteArray(24).also(::readFully)
        val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val arg0 = header.getInt(4)
        val arg1 = header.getInt(8)
        val payload = ByteArray(header.getInt(12)).also(::readFully)
        return Packet(String(bytes, 0, 4, Charsets.US_ASCII), arg0, arg1, payload)
    }

    protected fun OutputStream.sendPacket(command: String, arg0: Int, arg1: Int = 0, body: String = "") {
        sendPacket(command, arg0, arg1, body.toByteArray())
    }

    protected fun OutputStream.sendPacket(command: String, arg0: Int, arg1: Int, payload: ByteArray) {
        val code = ByteBuffer.wrap(command.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).int
        write(ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(code).putInt(arg0).putInt(arg1).putInt(payload.size).putInt(0).putInt(code.inv()).array())
        write(payload)
        flush()
    }

    protected fun withWirelessServer(
        serve: (DataInputStream, OutputStream) -> Unit,
        banner: String = "device::",
        maxdata: Int = 4096,
        exercise: (String, Int) -> Unit
    ) {
        val daemonKey = AdbKeyStore(temporary.newFolder()) {}.getOrCreateKeyPair()
        val certificate = X509Generator.toPem(X509Generator.generate(daemonKey))
        val privateKey = X509Generator.privateKeyToPem(daemonKey.private)
        val address = InetAddress.getByName("127.0.0.1")
        val worker = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 1, address).use { server ->
                val device = worker.submit {
                    server.acceptWithTimeout().use { socket ->
                        val plain = DataInputStream(socket.getInputStream())
                        assertEquals("CNXN", plain.readPacket().command)
                        socket.getOutputStream().sendPacket("STLS", 0x01000000)
                        assertEquals("STLS", plain.readPacket().command)
                        val tls = PairingTlsSocket.connectAsServer(socket, certificate, privateKey)
                        try {
                            val output = tls.outputStream()
                            output.sendPacket("CNXN", 0x01000001, maxdata, banner + "\u0000")
                            serve(DataInputStream(tls.inputStream()), output)
                        } finally {
                            tls.close()
                        }
                    }
                }
                exercise(address.hostAddress!!, server.localPort)
                device.get(10, TimeUnit.SECONDS)
            }
        } finally {
            worker.shutdownNow()
        }
    }
}
