package com.edlflasher.app.protocol

// Sahara 64-bit memory-debug (crashdump) collection, ported from edl-ng's QualcommSaharaRamDump.

import com.edlflasher.app.usb.UsbTimeoutException
import com.edlflasher.app.usb.UsbTransport
import java.io.IOException
import java.io.OutputStream

data class RamdumpRegion(
    val type: Long,
    val address: Long,
    val length: Long,
    val fileName: String,
    val description: String,
)

interface RamdumpSink {
    fun create(fileName: String): OutputStream
    fun commit(fileName: String)
}

class SaharaRamDump(private val t: UsbTransport, private val log: LogFn) {
    private val controlTimeout = 1000
    private val dataTimeout = 30_000
    private val debugBlock = 1024 * 1024
    private val recordLen = 64

    private fun control(): ByteArray {
        val buf = ByteArray(4096)
        val n = t.read(buf, 0, buf.size)
        val p = buf.copyOf(n)
        if (isXml(p)) throw IOException("Received Firehose XML while collecting a ramdump")
        if (p.size < 8) throw IOException("Sahara response shorter than its header")
        if (Le.u32(p, 4) != p.size.toLong()) throw IOException("Sahara length mismatch")
        return p
    }

    private fun simple(cmd: Long) = ByteArray(8).also { Le.putU32(it, 0, cmd); Le.putU32(it, 4, 8) }

    private fun memRead(addr: Long, len: Long) = ByteArray(0x18).also {
        Le.putU32(it, 0, SaharaCmd.MEMORY_READ_64)
        Le.putU32(it, 4, 0x18)
        Le.putU64(it, 8, addr)
        Le.putU64(it, 0x10, len)
    }

    private fun helloResp(): ByteArray = ByteArray(0x30).also {
        Le.putU32(it, 0, SaharaCmd.HELLO_RESP)
        Le.putU32(it, 4, 0x30)
        Le.putU32(it, 8, 2)
        Le.putU32(it, 0xC, 1)
        Le.putU32(it, 0x10, 0)
        Le.putU32(it, 0x14, SaharaMode.MEMORY_DEBUG)
    }

    private fun fixedAscii(b: ByteArray, off: Int, len: Int): String {
        var end = off
        while (end < off + len && b[end] != 0.toByte()) end++
        return String(b, off, end - off, Charsets.US_ASCII)
    }

    fun wildcard(pattern: String, value: String): Boolean {
        var p = 0; var v = 0; var star = -1; var retry = -1
        while (v < value.length) {
            if (p < pattern.length && (pattern[p] == '?' || pattern[p] == value[v])) { p++; v++ }
            else if (p < pattern.length && pattern[p] == '*') { star = p++; retry = v }
            else if (star >= 0) { p = star + 1; v = ++retry }
            else return false
        }
        while (p < pattern.length && pattern[p] == '*') p++
        return p == pattern.length
    }

    private fun matches(name: String, filter: String?): Boolean {
        if (filter.isNullOrBlank()) return true
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else null
        return filter.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            .any { wildcard(it, name) || (stem != null && wildcard(it, stem)) }
    }

    private fun safeName(n: String): Boolean =
        n.isNotEmpty() && n != "." && n != ".." && !n.contains('/') && !n.contains('\\') &&
            n.all { it in ' '..'~' } && !n.endsWith(' ') && !n.endsWith('.')

    /** @param preHello HELLO packet already consumed during mode detection, if any. */
    fun collect(
        sink: RamdumpSink,
        filter: String?,
        preHello: ByteArray?,
        progress: (RamdumpRegion, Long) -> Unit,
    ): List<RamdumpRegion> {
        val originalTimeout = t.timeoutMs
        var started = false
        var resetSent = false
        try {
            t.timeoutMs = controlTimeout
            var p = preHello ?: control()
            started = true
            if (Le.u32(p, 0) == SaharaCmd.HELLO) {
                if (p.size != 0x30) throw IOException("Unexpected HELLO length ${p.size}")
                if (Le.u32(p, 0x14) != SaharaMode.MEMORY_DEBUG) throw IOException("HELLO is not MemoryDebug mode")
                t.write(helloResp())
                p = control()
            }
            val cmd = Le.u32(p, 0)
            if (cmd == SaharaCmd.MEMORY_DEBUG) throw IOException("32-bit memory debug is not supported (need MEM_DEBUG64)")
            if (cmd != SaharaCmd.MEMORY_DEBUG_64) throw IOException("Expected MEM_DEBUG64, got 0x%X".format(cmd))
            if (p.size != 0x18) throw IOException("Unexpected MEM_DEBUG64 length ${p.size}")

            val tableAddr = Le.u64(p, 8)
            val tableLen = Le.u64(p, 0x10)
            if (tableLen > 64 * 1024 || tableLen % recordLen != 0L) throw IOException("Bad debug table length $tableLen")
            val table = ByteArray(tableLen.toInt())
            t.write(memRead(tableAddr, tableLen))
            if (table.isNotEmpty()) t.readFully(table, 0, table.size)

            val regions = (0 until table.size / recordLen).map { i ->
                val o = i * recordLen
                RamdumpRegion(
                    Le.u64(table, o), Le.u64(table, o + 8), Le.u64(table, o + 0x10),
                    fixedAscii(table, o + 0x18, 20), fixedAscii(table, o + 0x2C, 20),
                )
            }
            val selected = regions.filter { matches(it.fileName, filter) }
            log(LogLevel.Info, "Ramdump: ${regions.size} regions, ${selected.size} selected")
            selected.forEach { if (!safeName(it.fileName)) throw IOException("Unsafe region file name '${it.fileName}'") }

            val buf = ByteArray(64 * 1024)
            for (r in selected) {
                log(LogLevel.Info, "Downloading ${r.fileName} @0x%X (%s)".format(r.address, formatBytes(r.length)))
                sink.create(r.fileName).use { out ->
                    var done = 0L
                    if (r.length == 0L) progress(r, 0)
                    while (done < r.length) {
                        val req = minOf(debugBlock.toLong(), r.length - done)
                        t.timeoutMs = controlTimeout
                        t.write(memRead(r.address + done, req))
                        t.timeoutMs = dataTimeout
                        var got = 0L
                        while (got < req) {
                            val n = t.read(buf, 0, minOf(buf.size.toLong(), req - got).toInt())
                            if (n <= 0) throw IOException("Device returned no data for ${r.fileName}")
                            out.write(buf, 0, n)
                            got += n
                            progress(r, done + got)
                        }
                        done += req
                    }
                }
                sink.commit(r.fileName)
            }

            t.timeoutMs = controlTimeout
            resetSent = true
            t.write(simple(SaharaCmd.RESET))
            try { control() } catch (_: UsbTimeoutException) { }
            return selected
        } catch (e: Exception) {
            if (started && !resetSent) {
                runCatching { t.timeoutMs = controlTimeout; t.write(simple(SaharaCmd.RESET)) }
            }
            throw e
        } finally {
            t.timeoutMs = originalTimeout
        }
    }
}
