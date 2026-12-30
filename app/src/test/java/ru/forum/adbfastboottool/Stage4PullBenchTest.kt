package ru.forum.adbfastboottool

import java.io.DataInputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/** End-to-end fake adbd comparison: exact same TLS wire, 64 KiB frames and 3 ms/helper setup
 * on both revisions. Only the helper OPEN delay is artificially imposed. No timing threshold. */
abstract class Stage4PullWireFixture : WirelessDaemonFixture() {
    protected val source = ByteArray(16 * 1024 * 1024) { (it * 31 + it / 257).toByte() }
    protected val remote = "/sdcard/pull-bench.bin"
    protected val sha = MessageDigest.getInstance("SHA-256").digest(source).joinToString("") { "%02x".format(it) }
    protected val release = CountDownLatch(1)
    override var daemonTcpNoDelay: Boolean = false
    protected var helpers = 0
    protected var interruptRange = false
    protected var rejectedTail = false
    protected val rangeReady = CountDownLatch(1)
    protected var resumedAt = -1

    private fun frame(id: Int, bytes: ByteArray) = ByteBuffer.allocate(5 + bytes.size).order(ByteOrder.LITTLE_ENDIAN)
        .put(id.toByte()).putInt(bytes.size).put(bytes).array()

    protected fun serve(input: DataInputStream, raw: OutputStream) {
        // Coalesce the test server's header and body, as the normal ADB/TLS writer does.
        val out = raw.buffered(128 * 1024)
        var stats = 0
        var counter = 0
        while (stats < (if (interruptRange) 5 else 3)) {
            val p = input.readPacket()
            assertEquals("OPEN", p.command)
            val rid = ++counter
            val lid = p.arg0
            val service = p.payload.trimEnd('\u0000')
            val payloadRange = service.startsWith("shell,v2,raw:toybox dd if=") && "if=/dev/null" !in service
            if (payloadRange) Thread.sleep(3)
            out.sendPacket("OKAY", rid, lid)
            val request = input.readPacket()
            assertEquals("WRTE", request.command)
            out.sendPacket("OKAY", rid, lid)
            fun send(body: ByteArray) {
                out.sendPacket("WRTE", rid, lid, body)
                val ack = input.readPacket()
                assertEquals("OKAY", ack.command)
                assertEquals(lid, ack.arg0)
            }
            if (service == "sync:") {
                assertEquals("LST2", String(request.rawPayload, 0, 4))
                val reply = ByteBuffer.allocate(72).order(ByteOrder.LITTLE_ENDIAN)
                    .put("LST2".toByteArray()).putInt(0).putLong(3).putLong(4)
                    .putInt(0x8124).putInt(1).putInt(2000).putInt(2000).putLong(source.size.toLong())
                    .putLong(10).putLong(42).putLong(42).array()
                send(reply)
                assertEquals("CLSE", input.readPacket().command)
                stats++
            } else {
                assertArrayEquals(byteArrayOf(4,0,0,0,0), request.rawPayload)
                when {
                    payloadRange -> {
                        helpers++
                        val off = Regex(" skip=(\\d+)").find(service)!!.groupValues[1].toInt()
                        val size = Regex(" count=(\\d+)").find(service)!!.groupValues[1].toInt()
                        require(size > 0 && off >= 0 && off + size <= source.size)
                        if (interruptRange && helpers == 2) {
                            send(frame(1, source.copyOfRange(off, off + 65536)))
                            rangeReady.countDown()
                            assertEquals("CLSE", input.readPacket().command)
                            // Late CLSE belongs to cancelled localId; following LST2 must survive.
                            out.sendPacket("CLSE", rid, lid)
                            continue
                        }
                        if (interruptRange && helpers == 3) resumedAt = off
                        var at = off
                        while (at < off + size) {
                            val end = minOf(at + 64 * 1024, off + size)
                            send(frame(1, source.copyOfRange(at, end)))
                            at = end
                        }
                    }
                    service.startsWith("shell,v2,raw:sha256sum ") -> send(frame(1, "$sha  $remote\n".toByteArray()))
                    else -> assertTrue(service, service.startsWith("shell,v2,raw:toybox dd if=/dev/null"))
                }
                send(frame(3, byteArrayOf(0)))
                if (rejectedTail && payloadRange) {
                    // EXIT=0 followed by two bytes of a truncated shell header is not a valid range.
                    send(byteArrayOf(1, 0))
                    out.sendPacket("CLSE", rid, lid)
                    assertEquals("CLSE", input.readPacket().command)
                    check(release.await(10, TimeUnit.SECONDS))
                    return
                }
                out.sendPacket("CLSE", rid, lid)
                assertEquals("CLSE", input.readPacket().command)
            }
        }
        check(release.await(10, TimeUnit.SECONDS))
    }

}

class Stage4PullBenchTest : Stage4PullWireFixture() {
    @Test fun transferUsesExactDataAndProducesComparableSoftwareMeasurement() = measureComplete()

    @Test fun transferWithPeerTcpNoDelay() {
        daemonTcpNoDelay = true
        measureComplete()
    }

    private fun measureComplete() {
        val dst = temporary.newFile()
        val diag = mutableListOf<String>()
        withWirelessServer(banner = "device::features=stat_v2,shell_v2", maxdata = 1024 * 1024, serve = ::serve) { host, port ->
            val p = AdbProtocol(AdbKeyStore(temporary.newFolder()) {}, host, port, {}, rawShellLogsDir = temporary.newFolder())
            p.onDiagnostic = diag::add
            try {
                assertTrue(p.connect())
                val started = System.nanoTime()
                assertTrue(diag.toString(), p.pullFiles(listOf(remote), dst))
                val elapsed = System.nanoTime() - started
                assertArrayEquals(source, dst.readBytes())
                assertFalse(dst.parentFile!!.list()!!.any { it.endsWith(".part") || it.endsWith(".cursor") || it.endsWith(".cursor-new") })
                println("PULL_BENCH bytes=${source.size} elapsedNs=$elapsed helpers=$helpers setupMs=3 peerTcpNoDelay=$daemonTcpNoDelay " +
                    "frameBytes=65536 " + diag.filter { it.startsWith("ADB Pull profile:") })
            } finally { release.countDown(); p.disconnect() }
        }
    }

    @Test fun ctrlCRollsBackIncompleteWindowAndResumesFromPreviousDurableCheckpoint() {
        interruptRange = true
        val dst = temporary.newFile().also { it.writeText("previous") }
        val exec = java.util.concurrent.Executors.newSingleThreadExecutor()
        val diag = mutableListOf<String>()
        withWirelessServer(banner = "device::features=stat_v2,shell_v2", maxdata = 1024 * 1024, serve = ::serve) { host, port ->
            val p = AdbProtocol(AdbKeyStore(temporary.newFolder()) {}, host, port, {}, rawShellLogsDir = temporary.newFolder())
            p.onDiagnostic = diag::add
            try {
                assertTrue(p.connect())
                val first = exec.submit<Boolean> {
                    try { p.pullFiles(listOf(remote), dst) } catch (_: java.util.concurrent.CancellationException) { false }
                }
                assertTrue(rangeReady.await(10, TimeUnit.SECONDS))
                p.cancel()
                assertFalse(first.get(2, TimeUnit.SECONDS))
                assertEquals("previous", dst.readText())
                assertEquals(256L * 1024, dst.parentFile!!.listFiles()!!.single { it.name.endsWith(".part") }.length())
                assertTrue(p.isConnected)
                assertTrue(p.pullFiles(listOf(remote), dst))
                assertEquals(256 * 1024, resumedAt)
                assertArrayEquals(source, dst.readBytes())
                assertEquals(2, diag.count { it.startsWith("ADB Pull profile:") })
                assertTrue(diag.any { "result=success" in it && "helpers=63 " in it && "dataFsyncs=63 " in it && "cursorFsyncs=63 " in it })
                assertFalse(diag.any { "read timeout" in it })
            } finally { release.countDown(); p.disconnect(); exec.shutdownNow() }
        }
    }

    @Test fun trailingPartialShellFrameAfterSuccessfulExitCannotBecomeDurable() {
        rejectedTail = true
        val dst = temporary.newFile().also { it.writeText("previous") }
        withWirelessServer(banner = "device::features=stat_v2,shell_v2", maxdata = 1024 * 1024, serve = ::serve) { host, port ->
            val p = AdbProtocol(AdbKeyStore(temporary.newFolder()) {}, host, port, {}, rawShellLogsDir = temporary.newFolder())
            try {
                assertTrue(p.connect())
                assertFalse(p.pullFiles(listOf(remote), dst))
                assertEquals("previous", dst.readText())
                assertEquals(0L, dst.parentFile!!.listFiles()!!.single { it.name.endsWith(".part") }.length())
            } finally { release.countDown(); p.disconnect() }
        }
    }
}
