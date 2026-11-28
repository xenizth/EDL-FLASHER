package com.edlflasher.app.protocol

enum class LogLevel { Debug, Info, Warn, Error }

typealias LogFn = (LogLevel, String) -> Unit

/** Thrown from progress callbacks when the user cancels a running operation. */
class OperationCancelled : RuntimeException("Cancelled")

/** Little-endian helpers. 32-bit values are returned as Long so they stay unsigned. */
object Le {
    fun u16(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

    fun u32(b: ByteArray, o: Int): Long =
        (b[o].toLong() and 0xFF) or
            ((b[o + 1].toLong() and 0xFF) shl 8) or
            ((b[o + 2].toLong() and 0xFF) shl 16) or
            ((b[o + 3].toLong() and 0xFF) shl 24)

    fun u64(b: ByteArray, o: Int): Long = u32(b, o) or (u32(b, o + 4) shl 32)

    fun putU32(b: ByteArray, o: Int, v: Long) {
        b[o] = v.toByte()
        b[o + 1] = (v shr 8).toByte()
        b[o + 2] = (v shr 16).toByte()
        b[o + 3] = (v shr 24).toByte()
    }

    fun putU64(b: ByteArray, o: Int, v: Long) {
        putU32(b, o, v and 0xFFFFFFFFL)
        putU32(b, o + 4, (v shr 32) and 0xFFFFFFFFL)
    }
}

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

fun formatBytes(n: Long): String {
    if (n < 1024) return "$n B"
    val units = arrayOf("KiB", "MiB", "GiB", "TiB")
    var v = n.toDouble()
    var i = -1
    while (v >= 1024 && i < units.lastIndex) { v /= 1024; i++ }
    return "%.1f %s".format(v, units[i])
}
