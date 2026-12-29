package ru.forum.adbfastboottool

import java.io.ByteArrayOutputStream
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

    // A daemon ACK alone does not mean the caller has parked yet. Await the actual
    // consumer wait, otherwise the old pre-wait Boolean check can occasionally pass.
    private fun awaitParkedReader(worker: java.util.concurrent.atomic.AtomicReference<Thread>) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        do {
            val stack = worker.get()?.stackTrace.orEmpty()
            if (stack.any { it.className.endsWith(".AdbPacketDispatcher") && it.methodName == "take" }) return
            Thread.sleep(2)
        } while (System.nanoTime() < deadline)
        fail("consumer never entered the ADB packet wait")
    }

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
                    val reader = java.util.concurrent.atomic.AtomicReference<Thread>()
                    val work = executor.submit<Boolean> {
                        reader.set(Thread.currentThread())
                        try { client.pullFiles(listOf("/qa/object"), destination) }
                        catch (_: java.util.concurrent.CancellationException) { false }
                    }
                    assertTrue("fixture never reached DATA body", waiting.await(6, TimeUnit.SECONDS))
                    awaitParkedReader(reader)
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

    @Test fun legacyPmFailureWithNormallyClosedShellIsNotAnInstalledApk() {
        val attempted = java.util.concurrent.atomic.AtomicBoolean()
        val done = CountDownLatch(1)
        val acknowledgement = CountDownLatch(1)
        val apk = temporary.newFile("qa.apk").apply { writeBytes(byteArrayOf(1,2,3,4)) }
        val logs = CopyOnWriteArrayList<String>()
        withWirelessServer(serve = { input, out ->
            var stage = 0
            while (true) {
                val p = input.readPacket()
                if (p.command != "OPEN") continue
                val id = ++stage
                out.sendPacket("OKAY", id, p.arg0)
                val cmd = p.payload.removePrefix("shell:").trimEnd('\u0000')
                if (cmd == "sync:") {
                    while (true) {
                        val req = input.readPacket()
                        if (req.command == "CLSE") break
                        if (req.command != "WRTE") continue
                        out.sendPacket("OKAY", id, p.arg0)
                        when (String(req.rawPayload,0,4)) {
                            "DONE" -> out.sendPacket("WRTE",id,p.arg0,"OKAY".toByteArray()+word(0))
                            "SEND","DATA" -> Unit
                            else -> error("unexpected staging request")
                        }
                    }
                } else {
                    val pm = "pm install" in cmd
                    val text = if (pm) {
                        attempted.set(true)
                        "Failure [INSTALL_FAILED_INVALID_APK]\nAFT_PM_INSTALL_RC:1\n"
                    } else {
                        val receipt = cmd.substringAfterLast(" && echo ", "").trim()
                        require(receipt.matches(Regex("NEKO_[A-Z_]+_[0-9a-f-]{36}"))) { cmd }
                        receipt + "\n"
                    }
                    out.sendPacket("WRTE",id,p.arg0,text)
                    assertEquals("OKAY",input.readPacket().command)
                    out.sendPacket("CLSE",id,p.arg0)
                    assertEquals("CLSE",input.readPacket().command)
                    if (pm) { acknowledgement.countDown(); assertTrue(done.await(6,TimeUnit.SECONDS)); break }
                }
            }
        }) { host,port ->
            val client = protocol(host,port,logs)
            try {
                assertTrue(logs.toString(), client.connect())
                val installed = client.installPackage(apk, emptyList())
                assertTrue("fixture must reach remote PM", attempted.get())
                assertTrue(acknowledgement.await(5, TimeUnit.SECONDS))
                assertFalse("remote package manager explicitly rejected the APK", installed)
            } finally { done.countDown(); client.disconnect() }
        }
    }

    @Test fun cancelledLargePullDuringRemoteHashDoesNotOpenAnyFallbackSync() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelled = java.util.concurrent.atomic.AtomicBoolean()
        val wrappedSize = 17 * 1024 * 1024
        val fullSize = (1L shl 32) + wrappedSize
        val opensAfterCancel = CopyOnWriteArrayList<String>()
        val requested64 = java.util.concurrent.atomic.AtomicBoolean()
        val dest = temporary.newFile().also { it.writeText("previous") }
        val logs = CopyOnWriteArrayList<String>()
        val executor = Executors.newSingleThreadExecutor()
        try {
            withWirelessServer(banner = "device::features=shell_v2,stat_v2", serve = { input,out ->
                var id = 0
                var service = ""
                var local = 0
                try {
                    while (release.count != 0L) {
                        val p = input.readPacket()
                        when (p.command) {
                            "OPEN" -> {
                                service = p.payload.trimEnd('\u0000')
                                local = p.arg0
                                if (cancelled.get()) opensAfterCancel.add(service)
                                out.sendPacket("OKAY",++id,local)
                            }
                            "WRTE" -> {
                                out.sendPacket("OKAY",id,local)
                                if (service == "sync:") {
                                    val req = String(p.rawPayload,0,4)
                                    val bytes = when(req) {
                                        "STAT" -> "STAT".toByteArray()+word(0x8124)+word(wrappedSize)+word(42)
                                        "LST2","STA2" -> {
                                            requested64.set(true)
                                            ByteBuffer.allocate(72).order(ByteOrder.LITTLE_ENDIAN)
                                                .put(req.toByteArray()).putInt(0).putLong(1).putLong(25).putInt(0x8124)
                                                .putInt(1).putInt(0).putInt(0).putLong(fullSize)
                                                .putLong(42).putLong(42).putLong(42).array()
                                        }
                                        else -> error("unexpected SYNC request " + req)
                                    }
                                    out.sendPacket("WRTE",id,local,bytes)
                                } else {
                                    require(service.startsWith("shell,v2,raw:")) { service }
                                    when {
                                        "sha256sum" in service -> entered.countDown() // intentionally withhold EXIT
                                        "toybox dd" in service -> out.sendPacket("WRTE",id,local,frame(3,byteArrayOf(0)))
                                        "stat " in service -> {
                                            requested64.set(true)
                                            out.sendPacket("WRTE",id,local,frame(1,(fullSize.toString()+"\n").toByteArray())+frame(3,byteArrayOf(0)))
                                        }
                                        else -> error("unexpected shell probe " + service)
                                    }
                                }
                            }
                            "OKAY" -> if (service.startsWith("shell,") && "sha256sum" !in service) out.sendPacket("CLSE",id,local)
                            "CLSE" -> Unit
                        }
                    }
                } catch(e: java.io.IOException) { if (release.count != 0L) throw e }
            }) { host,port ->
                val client = protocol(host,port,logs)
                try {
                    assertTrue(logs.toString(),client.connect())
                    val reader = java.util.concurrent.atomic.AtomicReference<Thread>()
                    val task = executor.submit<Boolean> {
                        reader.set(Thread.currentThread())
                        try { client.pullFiles(listOf("/qa/large"),dest) } catch (_:java.util.concurrent.CancellationException) { false }
                    }
                    assertTrue("never reached remote SHA: "+logs,entered.await(8,TimeUnit.SECONDS))
                    awaitParkedReader(reader)
                    cancelled.set(true); client.cancel()
                    assertFalse(task.get(2,TimeUnit.SECONDS))
                    assertTrue("checkpoint must not rely on wrapped old STAT", requested64.get())
                    assertTrue("fallback after Ctrl+C: "+opensAfterCancel, opensAfterCancel.isEmpty())
                    assertFalse(logs.toString(),logs.any { it.contains("using standard SYNC",true) || it.contains("data read timeout",true) })
                    assertTrue(client.isConnected)
                    assertEquals("previous",dest.readText())
                } finally { release.countDown(); client.disconnect() }
            }
        } finally { release.countDown(); executor.shutdownNow() }
    }
}
