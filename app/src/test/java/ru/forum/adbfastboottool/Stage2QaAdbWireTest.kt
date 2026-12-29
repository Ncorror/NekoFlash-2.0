package ru.forum.adbfastboottool

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Acceptance at the same ADB client entry points as a transfer/terminal command, not a mock policy. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Stage2QaAdbWireTest : WirelessDaemonFixture() {
    private fun word(value: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
    private fun frame(id: Int, bytes: ByteArray) = byteArrayOf(id.toByte()) + word(bytes.size) + bytes
    private fun protocol(host: String, port: Int, logs: MutableList<String>) =
        AdbProtocol(AdbKeyStore(temporary.newFolder()) {}, host, port, { logs.add(it) }, rawShellLogsDir = temporary.newFolder())

    @Test fun cancelWhileSyncDataIsSilentPreservesOldFileAndCanPullAgainOnSameConnection() {
        val body = byteArrayOf(0, 3, 5, 0x7f)
        val waiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val ids = CopyOnWriteArrayList<Int>()
        val destination = temporary.newFile().also { it.writeText("before") }
        val logs = CopyOnWriteArrayList<String>()
        val executor = Executors.newSingleThreadExecutor()
        try {
            withWirelessServer(serve = { input, out ->
                var latest = 0
                var openCount = 0
                var firstRecv = -1
                while (true) {
                    val p = input.readPacket()
                    when (p.command) {
                        "OPEN" -> {
                            assertEquals("sync:\u0000", p.payload)
                            latest = p.arg0
                            out.sendPacket("OKAY", ++openCount, latest)
                        }
                        "WRTE" -> {
                            val tag = String(p.rawPayload, 0, 4)
                            assertEquals(latest, p.arg0)
                            out.sendPacket("OKAY", openCount, latest)
                            when (tag) {
                                "STAT" -> out.sendPacket("WRTE", openCount, latest,
                                    "STAT".toByteArray() + word(0x8124) + word(body.size) + word(42))
                                "RECV" -> {
                                    ids += latest
                                    if (firstRecv == -1) {
                                        firstRecv = latest
                                        // Header arrived; readExact now waits for this DATA body (not for an OPEN).
                                        out.sendPacket("WRTE", openCount, latest, "DATA".toByteArray() + word(body.size))
                                    } else {
                                        // Late bytes from the cancelled remote stream must not become the new SYNC header.
                                        out.sendPacket("WRTE", 2, firstRecv, "LATE".toByteArray())
                                        out.sendPacket("WRTE", openCount, latest,
                                            "DATA".toByteArray() + word(body.size) + body + "DONE".toByteArray() + word(0))
                                    }
                                }
                                else -> error("unexpected SYNC opcode: " + tag)
                            }
                        }
                        "OKAY" -> if (p.arg0 == firstRecv) waiting.countDown()
                        "CLSE" -> if (ids.size == 2 && p.arg0 == ids.last()) {
                            assertTrue(release.await(6, TimeUnit.SECONDS)); break
                        }
                        else -> error("unexpected packet: " + p.command)
                    }
                }
            }) { host, port ->
                val client = protocol(host, port, logs)
                try {
                    assertTrue(logs.toString(), client.connect())
                    val work = executor.submit<Boolean> {
                        try { client.pullFiles(listOf("/qa/object"), destination) }
                        catch (_: java.util.concurrent.CancellationException) { false }
                    }
                    assertTrue("fixture never reached DATA body", waiting.await(6, TimeUnit.SECONDS))
                    client.cancel()
                    assertFalse("cancelled stream succeeded", work.get(2, TimeUnit.SECONDS))
                    assertEquals("before", destination.readText())
                    assertFalse("ordinary cancellation produced a timeout: " + logs,
                        logs.any { it.contains("data read timeout", true) })
                    assertTrue(client.isConnected)
                    assertTrue(logs.toString(), client.pullFiles(listOf("/qa/object"), destination))
                    assertArrayEquals(body, destination.readBytes())
                    assertEquals(2, ids.distinct().size)
                } finally { release.countDown(); client.disconnect() }
            }
        } finally { release.countDown(); executor.shutdownNow() }
    }

    @Test fun sideloadReassemblesTwoLogicalBlocksUnder4KiBNegotiatedMaxdata() {
        recoveryTransfer(pauseBeforeNextRequest = false)
    }

    @Test fun recoveryPauseAfterLastBlockIsNotDisconnectOrSuccessfulInstall() {
        recoveryTransfer(pauseBeforeNextRequest = true)
    }

    private fun recoveryTransfer(pauseBeforeNextRequest: Boolean) {
        val body = ByteArray(if (pauseBeforeNextRequest) 189 else 65_536 + 189) { (it * 127 + it / 37).toByte() }
        val file = temporary.newFile().also { it.writeBytes(body) }
        val logs = CopyOnWriteArrayList<String>()
        val release = CountDownLatch(1)
        withWirelessServer(banner = "sideload::", serve = { input, out ->
            val start = input.readPacket()
            assertEquals("OPEN", start.command)
            val fields = start.payload.trimEnd('\u0000').split(':')
            assertEquals("sideload-host", fields[0]); assertEquals(body.size, fields[1].toInt())
            val block = fields[2].toInt()
            require(block > 0)
            out.sendPacket("OKAY", 41, start.arg0)
            val received = ByteArrayOutputStream()
            for (index in 0..(body.lastIndex / block)) {
                out.sendPacket("WRTE", 41, start.arg0, index.toString().padStart(8, '0'))
                assertEquals("OKAY", input.readPacket().command)
                val end = minOf(body.size, (index + 1) * block)
                while (received.size() < end) {
                    val p = input.readPacket()
                    assertEquals("WRTE", p.command)
                    assertTrue("A_WRTE payload violates CNXN maxdata: " + p.rawPayload.size,
                        p.rawPayload.size in 1..minOf(4096, end - received.size()))
                    received.write(p.rawPayload)
                    out.sendPacket("OKAY", 41, start.arg0)
                }
            }
            assertArrayEquals(body, received.toByteArray())
            if (pauseBeforeNextRequest) Thread.sleep(11_000) // deliberately crosses the old real 10s deadline
            out.sendPacket("WRTE", 41, start.arg0, "DONEDONE")
            assertEquals("OKAY", input.readPacket().command)
            assertTrue(release.await(5, TimeUnit.SECONDS))
        }) { host, port ->
            val client = protocol(host, port, logs)
            try {
                assertTrue(logs.toString(), client.connect())
                assertEquals(logs.toString(), AdbProtocol.SideloadResult.TransferComplete, client.sideloadZip(file))
            } finally { release.countDown(); client.disconnect() }
        }
    }

    @Test fun silentUserShellReturnsItsExplicitExitAfterOldThirtySecondLimit() {
        val logs = CopyOnWriteArrayList<String>()
        val release = CountDownLatch(1)
        withWirelessServer(banner = "device::features=shell_v2", serve = { input, out ->
            val start = input.readPacket()
            assertTrue(start.payload, start.payload.startsWith("shell,v2,raw:"))
            out.sendPacket("OKAY", 7, start.arg0)
            assertEquals("WRTE", input.readPacket().command) // CLOSE_STDIN
            out.sendPacket("OKAY", 7, start.arg0)
            Thread.sleep(31_500) // differentiate user shell from bounded transport handshakes
            out.sendPacket("WRTE", 7, start.arg0,
                frame(1, "late output\n".toByteArray()) + frame(3, byteArrayOf(0)))
            assertEquals("OKAY", input.readPacket().command)
            out.sendPacket("CLSE", 7, start.arg0)
            assertTrue(release.await(5, TimeUnit.SECONDS))
        }) { host, port ->
            val client = protocol(host, port, logs)
            try {
                assertTrue(logs.toString(), client.connect())
                assertTrue(logs.toString(), client.runShellCommand("sleep 31; echo late output"))
                assertTrue(logs.toString(), logs.any { it.trim() == "late output" || it.endsWith("late output") })
            } finally { release.countDown(); client.disconnect() }
        }
    }
}
