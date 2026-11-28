package com.edlflasher.app.protocol

import java.io.IOException
import java.util.Locale

data class GptPartition(
    val lun: Int,
    val name: String,
    val typeGuid: String,
    val uniqueGuid: String,
    val firstLba: Long,
    val lastLba: Long,
    val sectorSize: Int,
) {
    val sectors: Long get() = lastLba - firstLba + 1
    val bytes: Long get() = sectors * sectorSize
}

data class GptResult(val partitions: List<GptPartition>, val headerSectors: Int)

object Gpt {
    private const val SIGNATURE = 0x5452415020494645L // "EFI PART"

    /** Sectors to read from LBA 0 so that header + entry array are included (for the usual layout). */
    fun sectorsToRead(sectorSize: Int): Int = 2 + (128 * 128 + sectorSize - 1) / sectorSize

    fun guid(b: ByteArray, o: Int): String {
        fun h(i: Int) = "%02x".format(b[o + i])
        return (listOf(3, 2, 1, 0).joinToString("") { h(it) } + "-" + h(5) + h(4) + "-" + h(7) + h(6) + "-" +
            h(8) + h(9) + "-" + (10..15).joinToString("") { h(it) }).lowercase(Locale.ROOT)
    }

    fun parse(data: ByteArray, sectorSize: Int, lun: Int): GptResult {
        // Header normally lives in LBA1; some devices dump it at LBA0, so accept either.
        var hdr = sectorSize
        if (data.size < hdr + 92 || Le.u64(data, hdr) != SIGNATURE) {
            hdr = 0
            if (data.size < 92 || Le.u64(data, 0) != SIGNATURE) throw IOException("No GPT found on LUN $lun")
        }
        val entriesLba = Le.u64(data, hdr + 72)
        val count = Le.u32(data, hdr + 80).toInt()
        val entrySize = Le.u32(data, hdr + 84).toInt()
        if (entrySize < 128 || count <= 0 || count > 1024) throw IOException("Bad GPT header (entries=$count size=$entrySize)")
        var base = (entriesLba * sectorSize).toInt()
        if (base + entrySize > data.size) base = (hdr + sectorSize)
        val list = mutableListOf<GptPartition>()
        for (i in 0 until count) {
            val o = base + i * entrySize
            if (o + 128 > data.size) break
            if (data.copyOfRange(o, o + 16).all { it == 0.toByte() }) break
            val nameBytes = data.copyOfRange(o + 56, o + 128)
            var len = 0
            while (len + 1 < nameBytes.size && (nameBytes[len].toInt() != 0 || nameBytes[len + 1].toInt() != 0)) len += 2
            list += GptPartition(
                lun = lun,
                name = String(nameBytes, 0, len, Charsets.UTF_16LE),
                typeGuid = guid(data, o),
                uniqueGuid = guid(data, o + 16),
                firstLba = Le.u64(data, o + 32),
                lastLba = Le.u64(data, o + 40),
                sectorSize = sectorSize,
            )
        }
        return GptResult(list, (base / sectorSize) + (count * entrySize + sectorSize - 1) / sectorSize)
    }
}
