package ru.forum.adbfastboottool

/** ADB wire layout. Session-specific checksum and length decisions belong to the transport. */
internal data class AdbHeader(
    val command: Long,
    val arg0: Int,
    val arg1: Int,
    val dataLength: Int,
    val checksum: Int,
    val magic: Int
) {
    companion object {
        fun encode(header: ByteArray, command: Long, arg0: Int, arg1: Int, length: Int, checksum: Int) {
            putIntLe(header, 0, command.toInt())
            putIntLe(header, 4, arg0)
            putIntLe(header, 8, arg1)
            putIntLe(header, 12, length)
            putIntLe(header, 16, checksum)
            putIntLe(header, 20, command.inv().toInt())
        }

        fun decode(buffer: ByteArray): AdbHeader {
            val cmd   = readIntLe(buffer, 0).toLong() and 0xFFFFFFFFL
            val a0    = readIntLe(buffer, 4)
            val a1    = readIntLe(buffer, 8)
            val len   = readIntLe(buffer, 12)
            val chk   = readIntLe(buffer, 16)
            val magic = readIntLe(buffer, 20)
            return AdbHeader(cmd, a0, a1, len, chk, magic)
        }

        private fun putIntLe(target: ByteArray, offset: Int, value: Int) {
            target[offset] = value.toByte()
            target[offset + 1] = (value ushr 8).toByte()
            target[offset + 2] = (value ushr 16).toByte()
            target[offset + 3] = (value ushr 24).toByte()
        }

        private fun readIntLe(source: ByteArray, offset: Int): Int =
            (source[offset].toInt() and 0xFF) or
                ((source[offset + 1].toInt() and 0xFF) shl 8) or
                ((source[offset + 2].toInt() and 0xFF) shl 16) or
                ((source[offset + 3].toInt() and 0xFF) shl 24)
    }
}
