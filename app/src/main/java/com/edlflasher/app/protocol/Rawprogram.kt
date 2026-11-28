package com.edlflasher.app.protocol

import java.io.IOException
import java.io.InputStream
import javax.xml.parsers.DocumentBuilderFactory

data class RpProgram(
    val label: String,
    val filename: String,
    val lun: Int,
    val startSector: String,
    val numSectors: Long,
    val sectorSize: Int,
    val sparse: Boolean,
    val fileSectorOffset: Long = 0,
)

data class RpPatch(val attrs: Map<String, String>) {
    fun get(key: String): String? = attrs.entries.firstOrNull { it.key.equals(key, true) }?.value
}

object RawProgram {
    private fun elements(stream: InputStream, tag: String): List<Map<String, String>> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(stream)
        val nodes = doc.getElementsByTagName(tag)
        return (0 until nodes.length).map { i ->
            val a = nodes.item(i).attributes
            (0 until a.length).associate { a.item(it).nodeName to a.item(it).nodeValue }
        }
    }

    private fun Map<String, String>.ci(key: String): String? =
        entries.firstOrNull { it.key.equals(key, true) }?.value

    fun parsePrograms(stream: InputStream): List<RpProgram> = elements(stream, "program").map {
        RpProgram(
            label = it.ci("label") ?: "",
            filename = it.ci("filename") ?: "",
            lun = it.ci("physical_partition_number")?.toIntOrNull() ?: 0,
            startSector = it.ci("start_sector") ?: "0",
            numSectors = it.ci("num_partition_sectors")?.toLongOrNull() ?: 0,
            sectorSize = it.ci("SECTOR_SIZE_IN_BYTES")?.toIntOrNull() ?: 512,
            sparse = it.ci("sparse").equals("true", true),
            fileSectorOffset = it.ci("file_sector_offset")?.toLongOrNull() ?: 0,
        )
    }

    fun parsePatches(stream: InputStream): List<RpPatch> = elements(stream, "patch").map { RpPatch(it) }

    private val diskExpr = Regex("NUM_DISK_SECTORS\\s*-\\s*(\\d+)\\.?")

    /** Resolves "123", "0x1F" and "NUM_DISK_SECTORS-5." (needs the LUN size). Returns null if unresolved. */
    fun resolveSector(expr: String, totalSectors: Long?): Long? {
        val s = expr.trim()
        s.toLongOrNull()?.let { return it }
        if (s.startsWith("0x", true)) return s.substring(2).toLongOrNull(16)
        diskExpr.matchEntire(s)?.let { m ->
            return totalSectors?.let { it - m.groupValues[1].toLong() }
        }
        return null
    }

    /** Replaces NUM_DISK_SECTORS-N. inside any attribute value when the LUN size is known. */
    fun resolveAttr(v: String, totalSectors: Long?): String {
        if (totalSectors == null) return v
        return diskExpr.replace(v) { (totalSectors - it.groupValues[1].toLong()).toString() }
    }
}

/** Android sparse image reader: yields RAW / FILL regions of the expanded image. */
class SparseImage(private val input: InputStream) {
    sealed class Chunk {
        data class Raw(val blockOffset: Long, val bytes: Long, val data: InputStream) : Chunk()
        data class Fill(val blockOffset: Long, val bytes: Long, val pattern: ByteArray) : Chunk()
    }

    var blockSize = 0
        private set

    private fun readExact(n: Int): ByteArray {
        val b = ByteArray(n)
        var p = 0
        while (p < n) {
            val r = input.read(b, p, n - p)
            if (r < 0) throw IOException("Truncated sparse image")
            p += r
        }
        return b
    }

    private fun skip(n: Long) {
        var left = n
        while (left > 0) {
            val s = input.skip(left)
            if (s <= 0) { if (input.read() < 0) throw IOException("Truncated sparse image"); left-- } else left -= s
        }
    }

    fun forEachChunk(action: (Chunk) -> Unit) {
        val h = readExact(28)
        if (Le.u32(h, 0) != 0xED26FF3AL) throw IOException("Not an Android sparse image")
        val fileHdr = Le.u16(h, 8)
        val chunkHdr = Le.u16(h, 10)
        blockSize = Le.u32(h, 12).toInt()
        val chunks = Le.u32(h, 20)
        if (fileHdr > 28) skip((fileHdr - 28).toLong())
        var block = 0L
        for (i in 0 until chunks) {
            val ch = readExact(chunkHdr)
            val type = Le.u16(ch, 0)
            val blocks = Le.u32(ch, 4)
            val total = Le.u32(ch, 8)
            val bytes = blocks * blockSize
            val payload = total - chunkHdr
            when (type) {
                0xCAC1 -> {
                    val lim = LimitedStream(input, bytes)
                    action(Chunk.Raw(block, bytes, lim))
                    lim.drain()
                }
                0xCAC2 -> action(Chunk.Fill(block, bytes, readExact(4)))
                0xCAC3 -> if (payload > 0) skip(payload)
                0xCAC4 -> skip(payload)
                else -> throw IOException("Unknown sparse chunk type 0x%X".format(type))
            }
            block += blocks
        }
    }
}

class LimitedStream(private val src: InputStream, private var left: Long) : InputStream() {
    override fun read(): Int {
        if (left <= 0) return -1
        val r = src.read()
        if (r >= 0) left--
        return r
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (left <= 0) return -1
        val r = src.read(b, off, minOf(len.toLong(), left).toInt())
        if (r > 0) left -= r
        return r
    }

    fun drain() {
        val tmp = ByteArray(8192)
        while (left > 0) if (read(tmp, 0, tmp.size) < 0) break
    }
}

class FillStream(private val pattern: ByteArray, private var left: Long) : InputStream() {
    private var pos = 0
    override fun read(): Int {
        if (left <= 0) return -1
        left--
        return pattern[pos++ % pattern.size].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (left <= 0) return -1
        val n = minOf(len.toLong(), left).toInt()
        for (i in 0 until n) b[off + i] = pattern[pos++ % pattern.size]
        left -= n
        return n
    }
}
