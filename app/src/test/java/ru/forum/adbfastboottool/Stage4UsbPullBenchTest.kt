package ru.forum.adbfastboottool

import android.hardware.usb.*
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** Production USB bulkTransfer/read → dispatcher → shell receipts → real file, not USB PHY performance. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [Stage4UsbPullBenchTest.VirtualConnection::class])
class Stage4UsbPullBenchTest : Stage4PullWireFixture() {
    @Implements(UsbDeviceConnection::class)
    class VirtualConnection {
        data class Chunk(val bytes: ByteArray, val payload: Boolean)
        private val incoming = LinkedBlockingQueue<Chunk>(16)
        private var current: Chunk? = null
        private var offset = 0
        var inPayloadCalls = 0
        // Explicit queue wakeups: java.io.PipedInputStream may poll for 1s on small writes.
        val daemonIn = PipedInputStream(128 * 1024)
        private val toDaemon = PipedOutputStream(daemonIn)
        val daemonOut = object : ByteArrayOutputStream() {
            override fun flush() {
                if (size() == 0) return
                val packet = toByteArray()
                reset()
                val h = packet.copyOfRange(0, 24)
                val data = packet.copyOfRange(24, packet.size)
                val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
                check(b.getInt(12) == data.size)
                b.putInt(16, data.sumOf { it.toInt() and 255 })
                incoming.put(Chunk(h, false))
                if (data.isNotEmpty()) incoming.put(Chunk(data, true))
            }
        }

        @Implementation protected fun bulkTransfer(ep: UsbEndpoint, buf: ByteArray, off: Int, len: Int, timeout: Int): Int {
            if (ep.direction == UsbConstants.USB_DIR_OUT) {
                toDaemon.write(buf, off, len)
                toDaemon.flush()
                return len
            }
            val chunk = current ?: (incoming.poll(timeout.toLong(), TimeUnit.MILLISECONDS) ?: return -1).also {
                current = it; offset = 0
            }
            if (chunk.payload) inPayloadCalls++
            val n = minOf(len, chunk.bytes.size - offset)
            chunk.bytes.copyInto(buf, off, offset, offset+n)
            offset += n
            if (offset == chunk.bytes.size) current = null
            return n
        }
    }

    private fun endpoint(address: Int) = ReflectionHelpers.callConstructor(
        UsbEndpoint::class.java,
        ClassParameter.from(Int::class.javaPrimitiveType, address),
        ClassParameter.from(Int::class.javaPrimitiveType, UsbConstants.USB_ENDPOINT_XFER_BULK),
        ClassParameter.from(Int::class.javaPrimitiveType, 512),
        ClassParameter.from(Int::class.javaPrimitiveType, 0)
    )

    @Test fun exactByteUsbPullProfile() {
        val connection = Shadow.newInstanceOf(UsbDeviceConnection::class.java)
        val wire = Shadow.extract<VirtualConnection>(connection)
        val pool = Executors.newSingleThreadExecutor()
        val p = AdbProtocol(RuntimeEnvironment.getApplication().getSystemService(UsbManager::class.java),
            Shadow.newInstanceOf(UsbDevice::class.java), temporary.newFolder(), {})
        val diag = mutableListOf<String>()
        p.onDiagnostic = diag::add
        ReflectionHelpers.setField(p, "connection", connection)
        ReflectionHelpers.setField(p, "endpointIn", endpoint(0x81))
        ReflectionHelpers.setField(p, "endpointOut", endpoint(0x01))
        ReflectionHelpers.setField(p, "adbInterface", Shadow.newInstanceOf(UsbInterface::class.java))
        ReflectionHelpers.setField(p, "remoteBanner", "device::features=stat_v2,shell_v2")
        ReflectionHelpers.setField(p, "peerMaxPayloadSize", 1024*1024)
        ReflectionHelpers.callInstanceMethod<Unit>(p, "parseRemoteFeatures",
            ClassParameter.from(String::class.java, "device::features=stat_v2,shell_v2"))
        val task = pool.submit { serve(DataInputStream(wire.daemonIn), wire.daemonOut) }
        try {
            ReflectionHelpers.callInstanceMethod<Unit>(p, "startPacketDispatcher")
            val dst = temporary.newFile()
            val started = System.nanoTime()
            assertTrue(diag.toString(), p.pullFiles(listOf(remote), dst))
            val elapsed = System.nanoTime() - started
            assertArrayEquals(source, dst.readBytes())
            assertFalse(dst.parentFile!!.list()!!.any { it.endsWith(".part") || it.endsWith(".cursor") })
            println("USB_PULL_BENCH bytes=${source.size} elapsedNs=$elapsed helpers=$helpers usbInPayloadCalls=${wire.inPayloadCalls} " +
                "frameBytes=65536 setupMs=3 " + diag.filter { it.startsWith("ADB Pull profile:") })
        } finally {
            release.countDown()
            try { task.get(10, TimeUnit.SECONDS) } finally { p.disconnect(); pool.shutdownNow() }
        }
    }
}
