package ru.forum.adbfastboottool

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class Stage4QaLegacyCheckpointTest : WirelessDaemonFixture() {
    @Test fun old256KiBCheckpointAbove4GiBResumesFromExactOffsetAndCancelKeepsIt() {
        // Old b1039 file identity and durable boundary are independently reconstructed.
        // setLength creates a sparse file: no 4 GiB test allocation or full-file hash.
        val remote = "/sdcard/qa-stage4.bin"
        val offset = (1L shl 32) + 256L * 1024
        val total = 5L shl 30
        val remoteHash = "ab".repeat(32)
        val mtime = 42L
        val destination = temporary.newFile("previous.img").apply { writeText("existing backup") }
        val fields = listOf(destination.absolutePath, remote, total.toString(), mtime.toString(), remoteHash)
        val digest = MessageDigest.getInstance("SHA-256").digest(fields.joinToString("\u0000").toByteArray())
        val prefix = digest.take(12).joinToString("") { "%02x".format(it) }
        val checkpoint = File(destination.parentFile, ".nekoflash-pull-${prefix}.part")
        RandomAccessFile(checkpoint, "rw").use { it.setLength(offset); it.seek(offset - 1); it.write(0x5a) }
        val requested = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stages = CopyOnWriteArrayList<AdbTransferProgress>()
        val pool = Executors.newSingleThreadExecutor()
        try {
            withWirelessServer(banner = "device::features=stat_v2,shell_v2", serve = { input, out ->
                var id = 0
                var range = false
                while (true) {
                    val open = input.readPacket()
                    assertEquals("OPEN", open.command)
                    val service = open.payload.trimEnd('\u0000')
                    out.sendPacket("OKAY", ++id, open.arg0)
                    val req = input.readPacket()
                    assertEquals("WRTE", req.command)
                    out.sendPacket("OKAY", id, open.arg0)
                    if (service == "sync:") {
                        assertEquals("LST2", String(req.rawPayload, 0, 4))
                        val body = ByteBuffer.allocate(72).order(ByteOrder.LITTLE_ENDIAN)
                            .put("LST2".toByteArray()).putInt(0).putLong(3).putLong(5)
                            .putInt(0x8124).putInt(1).putInt(2000).putInt(2000).putLong(total)
                            .putLong(10).putLong(mtime).putLong(mtime).array()
                        out.sendPacket("WRTE", id, open.arg0, body)
                        assertEquals("OKAY", input.readPacket().command)
                        assertEquals("CLSE", input.readPacket().command)
                        continue
                    }
                    assertTrue(service, service.startsWith("shell,v2,raw:"))
                    assertArrayEquals(byteArrayOf(4,0,0,0,0), req.rawPayload)
                    val output = when {
                        service.contains("sha256sum") -> "$remoteHash  $remote\n"
                        service.contains("/dev/null") -> ""
                        else -> {
                            // Observe the actual device-side byte cursor, not the percentage display.
                            val skip = Regex("""(?:^|\s)skip=(\d+)""").find(service)?.groupValues?.get(1)?.toLong()
                            val bs = Regex("""(?:^|\s)bs=(\d+)""").find(service)?.groupValues?.get(1)?.toLong() ?: 512L
                            assertNotNull(service, skip)
                            val byteOffset = requireNotNull(skip) * if ("skip_bytes" in service) 1L else bs
                            assertEquals("reopened wrong position: $service", offset, byteOffset)
                            range = true
                            requested.countDown()
                            ""
                        }
                    }
                    if (range) {
                        val close = input.readPacket()
                        assertEquals("CLSE", close.command)
                        assertEquals(open.arg0, close.arg0)
                        assertTrue(release.await(8, TimeUnit.SECONDS))
                        break
                    }
                    val bytes = output.toByteArray()
                    val frames = ByteBuffer.allocate(11 + bytes.size).order(ByteOrder.LITTLE_ENDIAN)
                        .put(1).putInt(bytes.size).put(bytes).put(3).putInt(1).put(0).array()
                    out.sendPacket("WRTE", id, open.arg0, frames)
                    assertEquals("OKAY", input.readPacket().command)
                    out.sendPacket("CLSE", id, open.arg0)
                    assertEquals("CLSE", input.readPacket().command)
                }
            }) { host, port ->
                val client = AdbProtocol(AdbKeyStore(temporary.newFolder()) {}, host, port, {}, rawShellLogsDir = temporary.newFolder())
                client.onTransferProgress = { stages += it }
                try {
                    assertTrue(client.connect())
                    val work = pool.submit<Boolean> {
                        try { client.pullFiles(listOf(remote), destination) } catch (_: CancellationException) { false }
                    }
                    assertTrue("did not resume b1039 checkpoint", requested.await(8, TimeUnit.SECONDS))
                    client.cancel()
                    assertFalse(work.get(2, TimeUnit.SECONDS))
                    assertTrue(client.isConnected)
                    assertEquals("existing backup", destination.readText())
                    assertEquals(offset, checkpoint.length())
                    assertEquals(0x5a, RandomAccessFile(checkpoint, "r").use { it.seek(offset - 1); it.read() })
                    assertTrue(stages.toString(), stages.any { it.phase == "transfer" && it.bytes == offset && it.total == total })
                } finally { release.countDown(); client.disconnect() }
            }
        } finally { release.countDown(); pool.shutdownNow() }
    }
}
