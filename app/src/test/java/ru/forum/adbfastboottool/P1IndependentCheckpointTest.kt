package ru.forum.adbfastboottool

import java.io.DataInputStream
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class P1IndependentCheckpointTest : WirelessDaemonFixture() {
    // Match the timestamp returned by the fake STAT; no device filesystem involved.
    private val whenWritten = 42
    private val data = ByteArray(32 * 1024) { (it * 31 + (it ushr 8)).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    private fun sendStat(input: DataInputStream, out: OutputStream) {
        val open = input.readPacket()
        assertEquals("sync:\u0000", open.payload)
        out.sendPacket("OKAY", 1, open.arg0)
        val stat = input.readPacket()
        assertEquals("STAT", String(stat.rawPayload,0,4))
        out.sendPacket("OKAY", 1, open.arg0)
        val body = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .put("STAT".toByteArray()).putInt(0x8124).putInt(data.size).putInt(whenWritten).array()
        val tag = ByteBuffer.wrap("WRTE".toByteArray()).order(ByteOrder.LITTLE_ENDIAN).int
        out.write(ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).putInt(tag).putInt(1)
            .putInt(open.arg0).putInt(body.size).putInt(0).putInt(tag.inv()).array())
        out.write(body); out.flush()
        assertEquals("OKAY", input.readPacket().command)
        assertEquals("CLSE", input.readPacket().command)
    }

    @Test fun cancelBetweenFinalHashAndPublicationKeepsDestinationAndCheckpoint() {
        for (cancel in listOf(false, true)) {
            val remote = "/sdcard/qa.bin"
            val old = temporary.newFile().also { it.writeText("previous backup") }
            val checkpoint = File(old.parentFile, AdbCheckpointedPullPolicy.checkpointFileName(
                old.absolutePath, remote, data.size.toLong(), whenWritten.toLong(), sha))
            checkpoint.writeBytes(data)
            val gate = CountDownLatch(1)
            val atHash = AtomicBoolean(false)
            withWirelessServer(serve = { input, out ->
                sendStat(input, out)
                assertTrue(gate.await(8, TimeUnit.SECONDS))
            }) { host, port ->
                val p = AtomicReference<AdbProtocol>()
                val proto = AdbProtocol(AdbKeyStore(temporary.newFolder()) {}, host, port,
                    { line ->
                        // Existing post-hash, pre-publication boundary. No sleeps or large files.
                        if (line.contains("SHA-256 verified")) {
                            atHash.set(true)
                            if (cancel) p.get().cancel()
                        }
                    }, rawShellLogsDir = temporary.newFolder())
                p.set(proto)
                try {
                    assertTrue(proto.connect())
                    val statType = AdbProtocol::class.java.declaredClasses.single { it.simpleName == "SyncStat" }
                    val stat = statType.declaredConstructors.single().apply { isAccessible = true }
                        .newInstance(0x8124,data.size.toLong(),whenWritten,false,true)
                    val pull = AdbProtocol::class.java.declaredMethods.single { it.name == "pullFileCheckpointed" }
                        .apply { isAccessible = true }
                    val outcome = try {
                        pull.invoke(proto, remote, old, stat, sha, { Unit }, AdbPullProbe())
                    } catch (e: java.lang.reflect.InvocationTargetException) {
                        if (cancel && e.cause is java.util.concurrent.CancellationException) false else throw e
                    }
                    assertEquals(!cancel, outcome)
                    assertTrue("final hash boundary not reached", atHash.get())
                    if (cancel) {
                        assertEquals("previous backup", old.readText())
                        assertArrayEquals(data, checkpoint.readBytes())
                    } else assertArrayEquals(data, old.readBytes())
                } finally { gate.countDown(); proto.disconnect() }
            }
        }
    }
}
