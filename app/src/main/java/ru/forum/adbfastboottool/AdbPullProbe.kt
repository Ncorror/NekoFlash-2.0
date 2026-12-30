package ru.forum.adbfastboottool

import java.util.concurrent.atomic.AtomicLong

/** One diagnostic sample per file, never one log per packet. Times overlap: in particular the
 * USB/TLS reader can receive the next WRTE while the admitted worker writes the preceding one. */
internal class AdbPullProbe {
    val started = System.nanoTime()
    var path = "preflight"
    @Volatile var localId = -1
    var readStartOffset = 0L
    var written = 0L
    var durable = 0L
    var ranges = 0
    var outputCalls = 0L
    var syncs = 0L
    var cursorFsyncs = 0L
    var cursorNs = 0L
    var openNs = 0L
    var syncNs = 0L
    var writeNs = 0L
    var ackNs = 0L
    var acks = 0L
    var consumerWaitNs = 0L
    var queueAgeNs = 0L
    var handedPackets = 0L
    var remoteHashNs = 0L
    var localHashNs = 0L
    // Only the physical reader fills these; the op worker may finish on cancellation mid-read.
    val wireReads = AtomicLong()
    val wireBytes = AtomicLong()
    val readNs = AtomicLong()
    val usbInCalls = AtomicLong()

    private var lastMeterNs: Long? = null
    fun meterDue(bytes: Long, total: Long?, now: Long = System.nanoTime()): Boolean {
        val old = lastMeterNs
        if (old != null && bytes != total && now - old < 250_000_000L) return false
        lastMeterNs = now
        return true
    }

    fun summary(transport: String, peerMaxOut: Int, hostMaxIn: Int, status: String): String =
        "ADB Pull profile: path=$path transport=$transport result=$status " +
            "resume=$readStartOffset written=$written durable=$durable helpers=$ranges " +
            "inboundLimit=$hostMaxIn peerMaxOut=$peerMaxOut wrte=${wireReads.get()} " +
            "wireBytes=${wireBytes.get()} usbPayloadCalls=${usbInCalls.get()} ack=$acks " +
            "outputCalls=$outputCalls dataFsyncs=$syncs cursorFsyncs=$cursorFsyncs cursorMs=${cursorNs / 1_000_000L} dataPackets=$handedPackets " +
            "wallMs=${(System.nanoTime() - started) / 1_000_000L} remoteHashMs=${remoteHashNs / 1_000_000L} " +
            "openMs=${openNs / 1_000_000L} payloadReadMs=${readNs.get() / 1_000_000L} " +
            "consumerWaitMs=${consumerWaitNs / 1_000_000L} queueAgeSumMs=${queueAgeNs / 1_000_000L} " +
            "ackMs=${ackNs / 1_000_000L} writeMs=${writeNs / 1_000_000L} " +
            "fsyncMs=${syncNs / 1_000_000L} localHashMs=${localHashNs / 1_000_000L}"
}

/** One 64 KiB buffer per file, not per DATA/STDOUT frame. Flush before syncing; do not flush
 * an unaccepted range on cancellation/error. The owner discards that tail on its existing path. */
internal class AdbPullWriter(
    private val file: java.io.RandomAccessFile,
    private val probe: AdbPullProbe
) {
    private val buffered = java.io.BufferedOutputStream(object : java.io.OutputStream() {
        override fun write(b: Int) = error("Pull writes byte arrays only")
        override fun write(b: ByteArray, off: Int, len: Int) {
            val t = System.nanoTime()
            try { file.write(b, off, len) } finally { probe.writeNs += System.nanoTime() - t }
            probe.outputCalls++
            probe.written += len
        }
    }, 64 * 1024)

    fun write(data: ByteArray, offset: Int, length: Int) = buffered.write(data, offset, length)
    fun flush() = buffered.flush()
}
