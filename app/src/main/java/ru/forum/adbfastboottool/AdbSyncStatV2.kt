package ru.forum.adbfastboottool

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** AOSP file_sync_protocol.h: packed sync_stat_v2 after its 4-byte ID (LST2). */
internal object AdbSyncStatV2 {
    const val BODY_BYTES = 68
    data class Stat(val mode: Int, val size: Long, val mtime: Long)
    fun decode(body: ByteArray): Stat? {
        if (body.size != BODY_BYTES) return null
        val b = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
        if (b.getInt(0) != 0) return null
        val size = b.getLong(36)
        if (size < 0) return null // unsigned value cannot be addressed by a Java File
        return Stat(b.getInt(20), size, b.getLong(52))
    }
}
