package ru.forum.adbfastboottool

import java.io.DataInputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class Stage2AdbWireTest : WirelessDaemonFixture() {
    private val wide = 0x1_0100_0000L
    private val hold = CountDownLatch(1)
    private fun protocol(host: String, port: Int, log: (String) -> Unit): AdbProtocol =
        AdbProtocol(AdbKeyStore(temporary.newFolder()) {}, host, port, log, rawShellLogsDir = temporary.newFolder())

    private fun syncStat(input: DataInputStream, out: OutputStream, id: Int, size: Long, v2: Boolean) {
        val open = input.readPacket()
        assertEquals("sync:\u0000", open.payload)
        out.sendPacket("OKAY", id, open.arg0)
        val req = input.readPacket()
        val kind = if (v2) "LST2" else "STAT"
        assertEquals(kind, String(req.rawPayload, 0, 4))
        out.sendPacket("OKAY", id, open.arg0)
        val reply = if (v2) ByteBuffer.allocate(72).order(ByteOrder.LITTLE_ENDIAN)
            .put(kind.toByteArray()).putInt(0).putLong(3).putLong(5)
            .putInt(0x8124).putInt(1).putInt(2000).putInt(2000).putLong(size)
            .putLong(10).putLong(42).putLong(42).array()
        else ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .put(kind.toByteArray()).putInt(0x8124).putInt(size.toInt()).putInt(42).array()
        out.sendPacket("WRTE", id, open.arg0, reply)
        assertEquals("OKAY", input.readPacket().command)
        assertEquals("CLSE", input.readPacket().command)
    }

    private fun v2Start(input: DataInputStream, out: OutputStream, id: Int, prefix: String): Packet {
        val open = input.readPacket()
        assertTrue(open.payload, open.payload.startsWith("shell,v2,raw:$prefix"))
        out.sendPacket("OKAY", id, open.arg0)
        val closeStdin = input.readPacket()
        assertArrayEquals(byteArrayOf(4,0,0,0,0), closeStdin.rawPayload)
        out.sendPacket("OKAY", id, open.arg0)
        return open
    }
    private fun v2Finish(input: DataInputStream, out: OutputStream, id: Int, local: Int, text: String = "") {
        val data = text.toByteArray()
        val frames = ByteBuffer.allocate(5 + data.size + 6).order(ByteOrder.LITTLE_ENDIAN)
            .put(1).putInt(data.size).put(data).put(3).putInt(1).put(0).array()
        out.sendPacket("WRTE", id, local, frames)
        assertEquals("OKAY", input.readPacket().command)
        out.sendPacket("CLSE", id, local)
        assertEquals("CLSE", input.readPacket().command)
    }

    @Test fun ctrlCDuringRemoteHashRetainsSessionIgnoresLatePacketAndNeverStartsSyncFallback() {
        val atHash = CountDownLatch(1)
        val logs = CopyOnWriteArrayList<String>()
        val stages = CopyOnWriteArrayList<AdbTransferProgress>()
        val dst = temporary.newFile().also { it.writeText("previous") }
        withWirelessServer(banner = "device::features=stat_v2,shell_v2", serve = { input, out ->
            syncStat(input, out, 11, wide, true)
            syncStat(input, out, 12, wide, true)
            val probe = v2Start(input, out, 13, "toybox dd if=/dev/null")
            v2Finish(input, out, 13, probe.arg0)
            val hash = v2Start(input, out, 14, "sha256sum ")
            atHash.countDown()
            val close = input.readPacket()
            assertEquals("CLSE", close.command)
            assertEquals(hash.arg0, close.arg0)
            // Real remote may already have queued output before receiving our CLSE.
            out.sendPacket("WRTE", 14, hash.arg0, "stale sha")
            out.sendPacket("CLSE", 14, hash.arg0)
            val nextOpen = input.readPacket()
            assertEquals("shell,v2,raw:echo still-alive\u0000", nextOpen.payload)
            out.sendPacket("OKAY", 15, nextOpen.arg0)
            assertEquals("WRTE", input.readPacket().command)
            out.sendPacket("OKAY", 15, nextOpen.arg0)
            v2Finish(input, out, 15, nextOpen.arg0, "still-alive\n")
            assertTrue(hold.await(5, TimeUnit.SECONDS))
        }) { host, port ->
            val p = protocol(host, port, logs::add)
            p.onTransferProgress = { stages.add(it) }
            val exec = Executors.newSingleThreadExecutor()
            try {
                assertTrue(p.connect())
                val pull = exec.submit<Boolean> {
                    try { p.pullFiles(listOf("/data/local/tmp/big"),dst) } catch (_: CancellationException) { false }
                }
                assertTrue(atHash.await(5, TimeUnit.SECONDS))
                p.cancel()
                assertFalse("Ctrl+C must not wait for a 30-second timeout", pull.get(2, TimeUnit.SECONDS))
                assertEquals("previous", dst.readText())
                assertTrue(p.isConnected)
                assertFalse(logs.any { "using standard SYNC" in it || "read timeout" in it })
                assertTrue(stages.any { it.phase == "remote_sha256" && it.total == wide })
                assertEquals("still-alive\n", p.captureShellCommand("echo still-alive").stdout)
            } finally { hold.countDown(); p.disconnect(); exec.shutdownNow() }
        }
    }

    @Test fun ctrlCDuringSyncDataPreservesOldFileAndCanPullAgainWithoutReconnect() {
        val dataWait = CountDownLatch(1)
        val dst = temporary.newFile().also { it.writeText("previous") }
        val logs = CopyOnWriteArrayList<String>()
        withWirelessServer(banner = "device::features=shell_v2", serve = { input, out ->
            // v1's low bits are exactly 16 MiB. Do not select dd/ranges on this metadata.
            syncStat(input, out, 51, wide, false)
            val open = input.readPacket()
            assertEquals("sync:\u0000", open.payload)
            out.sendPacket("OKAY", 52, open.arg0)
            assertEquals("RECV", String(input.readPacket().rawPayload,0,4))
            out.sendPacket("OKAY", 52, open.arg0)
            val partial = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
                .put("DATA".toByteArray()).putInt(8).put(9).array()
            out.sendPacket("WRTE",52,open.arg0,partial)
            assertEquals("OKAY",input.readPacket().command)
            dataWait.countDown()
            assertEquals("CLSE",input.readPacket().command)
            syncStat(input, out, 53, 3, false)
            val again = input.readPacket()
            assertEquals("sync:\u0000", again.payload)
            out.sendPacket("OKAY", 54, again.arg0)
            assertEquals("RECV", String(input.readPacket().rawPayload,0,4))
            out.sendPacket("OKAY",54,again.arg0)
            val complete = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
                .put("DATA".toByteArray()).putInt(3).put("new".toByteArray())
                .put("DONE".toByteArray()).putInt(0).array()
            out.sendPacket("WRTE",54,again.arg0,complete)
            assertEquals("OKAY", input.readPacket().command)
            assertEquals("CLSE", input.readPacket().command)
            assertTrue(hold.await(5, TimeUnit.SECONDS))
        }) { host, port ->
            val p = protocol(host, port, logs::add)
            val exec = Executors.newSingleThreadExecutor()
            try {
                assertTrue(p.connect())
                val pull = exec.submit<Boolean> {
                    try { p.pullFiles(listOf("/big"),dst) } catch (_: CancellationException) { false }
                }
                assertTrue(dataWait.await(5, TimeUnit.SECONDS))
                p.cancel()
                assertFalse(pull.get(2, TimeUnit.SECONDS))
                assertEquals("previous", dst.readText())
                assertTrue(p.isConnected)
                assertTrue(p.pullFiles(listOf("/small"),dst))
                assertEquals("new",dst.readText())
                assertFalse(logs.any { "read timeout" in it })
            } finally { hold.countDown(); p.disconnect(); exec.shutdownNow() }
        }
    }

    @Test fun userShellMayBeSilentBeyondThirtySecondsWhileBoundedProbeStillTimesOut() {
        val logs = CopyOnWriteArrayList<String>()
        withWirelessServer(banner = "device::features=shell_v2", serve = { input, out ->
            val probe = v2Start(input, out, 61, "test-probe")
            val close = input.readPacket()
            assertEquals("CLSE",close.command)
            assertEquals(probe.arg0, close.arg0)
            val user = v2Start(input, out, 62, "sleep 31")
            Thread.sleep(31_200) // Deliberately exceeds the original 30 s regression.
            v2Finish(input,out,62,user.arg0)
            assertTrue(hold.await(5, TimeUnit.SECONDS))
        }) { host, port ->
            val p = protocol(host, port, logs::add)
            try {
                assertTrue(p.connect())
                assertFalse(p.captureShellCommand("test-probe",readBudgetMs=600).success)
                assertTrue(logs.joinToString("\n"), p.runShellCommand("sleep 31"))
            } finally { hold.countDown(); p.disconnect() }
        }
    }
    private fun legacyReply(input: DataInputStream, out: OutputStream, id: Int,
                            open: Packet, response: String) {
        out.sendPacket("OKAY", id, open.arg0)
        out.sendPacket("WRTE", id, open.arg0, response)
        assertEquals("OKAY", input.readPacket().command)
        out.sendPacket("CLSE", id, open.arg0)
        assertEquals("CLSE", input.readPacket().command)
    }

    @Test fun legacyInstallApkCannotReportSuccessOnFailureOrMissingExitReceipt() {
        val file = temporary.newFile("example.apk")
        withWirelessServer(serve = { input, out ->
            listOf(1, 2, 0).forEachIndexed { index, scenario ->
                val base = 100 + index * 10
                val probe = input.readPacket()
                assertTrue(probe.payload.startsWith("shell:command -v mv"))
                val probeReceipt = probe.payload.trimEnd('\u0000').substringAfterLast("echo ")
                legacyReply(input, out, base, probe, "$probeReceipt\n")
                val sync = input.readPacket()
                assertEquals("sync:\u0000", sync.payload)
                out.sendPacket("OKAY",base+1,sync.arg0)
                assertEquals("SEND", String(input.readPacket().rawPayload,0,4))
                out.sendPacket("OKAY",base+1,sync.arg0)
                assertEquals("DONE", String(input.readPacket().rawPayload,0,4))
                out.sendPacket("OKAY",base+1,sync.arg0)
                out.sendPacket("WRTE",base+1,sync.arg0, "OKAY".toByteArray() + ByteArray(4))
                assertEquals("OKAY",input.readPacket().command)
                assertEquals("CLSE",input.readPacket().command)
                val mv = input.readPacket()
                assertTrue(mv.payload.startsWith("shell:mv -fT "))
                legacyReply(input,out,base+2,mv,mv.payload.trimEnd('\u0000').substringAfterLast("echo ") + "\n")
                val pm = input.readPacket()
                assertTrue(pm.payload, pm.payload.startsWith("shell:pm install "))
                assertTrue(pm.payload.contains("rm -f -- "))
                val marker = Regex("AFT_PM_INSTALL_RC_[a-f0-9-]{36}").find(pm.payload)!!.value
                val result = when (scenario) {
                    1 -> "Failure [INSTALL_FAILED_INVALID_APK]\n$marker:1\n"
                    2 -> "Success\n"
                    else -> "Success\n$marker:0\n"
                }
                legacyReply(input,out,base+3,pm,result)
            }
            assertTrue(hold.await(5, TimeUnit.SECONDS))
        }) { host, port ->
            val p = protocol(host,port) {}
            try {
                assertTrue(p.connect())
                assertFalse(p.installApk(file, emptyList()))
                assertFalse(p.installApk(file, emptyList()))
                assertTrue(p.installApk(file, emptyList()))
            } finally { hold.countDown(); p.disconnect() }
        }
    }

    @Test fun resumesAt4GiBVerifiesFullDigestAndPublishesOnlyAfterLocalHashCancellationClears() {
        // Sparse host file: 4 GiB of holes, just 17 real payload bytes. Expected
        // hash independently computed by sha256sum of those zeros + ASCII tail.
        val offset = 1L shl 32
        val tail = "fixedlast17bytes!"
        val size = offset + 17
        val digest = "fad39df96f1fa9d029a6dca2041bb7440fd39a6d1a8e5faa374029b9a0a87bc2"
        val remote = "/sdcard/huge.bin"
        val dst = temporary.newFile()
        dst.writeText("previous")
        val part = java.io.File(dst.parentFile,
            AdbCheckpointedPullPolicy.checkpointFileName(dst.absolutePath, remote, size, 42, digest))
        java.io.RandomAccessFile(part, "rw").use { it.setLength(offset) }
        val events = CopyOnWriteArrayList<AdbTransferProgress>()
        withWirelessServer(banner = "device::features=stat_v2,shell_v2", serve = { input, out ->
            repeat(2) { pass ->
                val base = 201 + pass * 10
                syncStat(input, out, base, size, true)
                syncStat(input, out, base+1, size, true)
                val dd = v2Start(input, out, base+2, "toybox dd if=/dev/null")
                v2Finish(input,out,base+2,dd.arg0)
                val hash = v2Start(input,out,base+3,"sha256sum ")
                v2Finish(input,out,base+3,hash.arg0,"$digest  $remote\n")
                if (pass == 0) {
                    val range = v2Start(input,out,base+4,"toybox dd if=")
                    assertTrue(range.payload, "skip=$offset count=17" in range.payload)
                    v2Finish(input,out,base+4,range.arg0,tail)
                }
                syncStat(input, out, base+5, size, true)
            }
            assertTrue(hold.await(90, TimeUnit.SECONDS))
        }) { host,port ->
            val p = protocol(host,port) {}
            var interrupt = true
            p.onTransferProgress = { event ->
                events.add(event)
                if (interrupt && event.phase == "local_sha256") {
                    interrupt = false
                    p.cancel()
                }
            }
            try {
                assertTrue(p.connect())
                val aborted = try { p.pullFiles(listOf(remote), dst) } catch (_: CancellationException) { false }
                assertFalse(aborted)
                assertEquals("previous", dst.readText())
                assertEquals(size, part.length())
                assertTrue(p.pullFiles(listOf(remote), dst))
                assertEquals(size,dst.length())
                assertFalse(part.exists())
                assertTrue(events.any { it.phase == "transfer" && it.bytes == offset && it.total == size })
                java.io.RandomAccessFile(dst, "r").use { f ->
                    f.seek(offset)
                    assertArrayEquals(tail.toByteArray(),ByteArray(17).also { f.readFully(it) })
                }
            } finally { hold.countDown(); p.disconnect() }
        }
    }

    @Test fun cancelBetweenDispatchedHeaderAndPayloadDoesNotPoisonNextStream() {
        withWirelessServer(banner = "device::features=shell_v2", serve = { input,out ->
            val old = input.readPacket()
            out.sendPacket("OKAY",302,old.arg0)
            out.sendPacket("WRTE",302,old.arg0,"retired payload")
            assertEquals("CLSE",input.readPacket().command)
            val fresh = v2Start(input,out,303,"echo fresh")
            v2Finish(input,out,303,fresh.arg0,"fresh\n")
            assertTrue(hold.await(5,TimeUnit.SECONDS))
        }) { host,port ->
            val logs = CopyOnWriteArrayList<String>()
            val p = protocol(host,port,logs::add)
            try {
                assertTrue(p.connect())
                // Intentional parser fault injection: receive a header and leave
                // its buffered payload unconsumed before retiring the operation.
                val methods = AdbProtocol::class.java.declaredMethods
                val stream = methods.single { it.name == "openAdbStream" }.apply { isAccessible = true }
                    .invoke(p,"sync:",false)
                val header = methods.single { it.name == "readHeader" }.apply { isAccessible = true }.invoke(p,1000)
                assertNotNull(header)
                p.cancel()
                methods.single { it.name == "closeAdbStream" }.apply { isAccessible = true }.invoke(p, stream)
                assertEquals("fresh\n",p.captureShellCommand("echo fresh").stdout)
                assertFalse(logs.any { "previous payload was not consumed" in it })
            } finally { hold.countDown(); p.disconnect() }
        }
    }

    @Test fun cancelledPendingOpenClosesOnlyTheAbandonedRemoteIdOnItsLateAck() {
        val opening = CountDownLatch(1)
        val logs = CopyOnWriteArrayList<String>()
        withWirelessServer(banner="device::features=shell_v2",serve={ input,out ->
            val abandoned = input.readPacket()
            opening.countDown()
            val fresh = input.readPacket()
            assertTrue(fresh.payload.startsWith("shell,v2,raw:echo fresh"))
            out.sendPacket("OKAY",400,abandoned.arg0)
            out.sendPacket("OKAY",401,fresh.arg0)
            val close = input.readPacket()
            assertEquals("CLSE",close.command)
            assertEquals(400,close.arg1)
            assertEquals(abandoned.arg0,close.arg0)
            assertEquals("WRTE",input.readPacket().command)
            out.sendPacket("OKAY",401,fresh.arg0)
            v2Finish(input,out,401,fresh.arg0,"fresh\n")
            assertTrue(hold.await(5,TimeUnit.SECONDS))
        }) {host,port ->
            val p=protocol(host,port,logs::add)
            val exec=Executors.newSingleThreadExecutor()
            try {
                assertTrue(p.connect())
                val old=exec.submit<Boolean> { p.runShellCommand("abandoned") }
                assertTrue(opening.await(5,TimeUnit.SECONDS)); p.cancel()
                assertFalse(old.get(2,TimeUnit.SECONDS))
                assertEquals("fresh\n",p.captureShellCommand("echo fresh").stdout)
                assertFalse(logs.any { "did not respond" in it })
            } finally { hold.countDown(); p.disconnect(); exec.shutdownNow() }
        }
    }

}
