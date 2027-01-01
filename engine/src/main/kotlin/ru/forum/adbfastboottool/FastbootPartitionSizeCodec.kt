package ru.forum.adbfastboottool

/** Partition metadata is hexadecimal even without 0x. Not a transfer-limit codec. */
object FastbootPartitionSizeCodec {
    fun partitionBytes(raw: String?): Long? {
        val token = raw?.trim() ?: return null
        val value = if (token.startsWith("0x", ignoreCase = true)) token.substring(2) else token
        if (value.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) return null
        return value.toLongOrNull(16)
    }
}
