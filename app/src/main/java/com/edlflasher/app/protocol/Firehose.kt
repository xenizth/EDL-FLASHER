package com.edlflasher.app.protocol

// Firehose client. Command set and flow follow strongtz/edl-ng (MIT), QCEDL.NET Firehose layer.

import com.edlflasher.app.usb.UsbTimeoutException
import com.edlflasher.app.usb.UsbTransport
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class FirehoseException(msg: String) : IOException(msg)

sealed class FhItem {
    data class Log(val text: String) : FhItem()
    data class Resp(val value: String, val rawMode: Boolean, val attrs: Map<String, String>) : FhItem()
}

data class StorageInfo(
    val totalBlocks: Long,
    val blockSize: Int,
    val numPhysical: Int,
    val memType: String,
    val product: String,
    val raw: String,
)

object FhXml {
    private val tag = Regex("<(log|response)((?:\\s+[\\w:.-]+\\s*=\\s*\"[^\"]*\")*)\\s*/?>", RegexOption.IGNORE_CASE)
    private val attr = Regex("([\\w:.-]+)\\s*=\\s*\"([^\"]*)\"")

    fun unescape(s: String) = s.replace("&quot;", "\"").replace("&apos;", "'")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")

    fun esc(s: String) = s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")

    fun parse(text: String): List<FhItem> = tag.findAll(text).map { m ->
        val attrs = attr.findAll(m.groupValues[2]).associate { it.groupValues[1].lowercase() to unescape(it.groupValues[2]) }
        if (m.groupValues[1].equals("log", true)) FhItem.Log(attrs["value"] ?: "")
        else FhItem.Resp(attrs["value"] ?: "", attrs["rawmode"].equals("true", true), attrs)
    }.toList()

    fun wrap(vararg elements: String) =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" ?><data>${elements.joinToString("")}</data>"
}

class Firehose(private val t: UsbTransport, private val log: LogFn) {
    var memory = "ufs"
    var maxPayload = 1_048_576L
    private val rx = ByteArray(16384)
    private val recentLogs = ArrayDeque<String>()

    fun send(xml: String) = t.write(xml.toByteArray(Charsets.UTF_8))

    private fun readItems(): List<FhItem> {
        val n = t.read(rx, 0, rx.size)
        if (n <= 0) return emptyList()
        return FhXml.parse(String(rx, 0, n, Charsets.UTF_8))
    }

    private fun noteLog(text: String) {
        log(LogLevel.Debug, "DEVPRG: $text")
        recentLogs.addLast(text)
        while (recentLogs.size > 6) recentLogs.removeFirst()
    }

    /** Reads until a <response> arrives (logs are forwarded). */
    fun waitResponse(attempts: Int = 400): FhItem.Resp {
        recentLogs.clear()
        repeat(attempts) {
            for (item in readItems()) {
                when (item) {
                    is FhItem.Log -> noteLog(item.text)
                    is FhItem.Resp -> return item
                }
            }
        }
        throw FirehoseException("No response from the device")
    }

    private fun ackOrThrow(what: String, r: FhItem.Resp = waitResponse()): FhItem.Resp {
        if (r.value != "ACK") {
            throw FirehoseException("$what NAK" + if (recentLogs.isNotEmpty()) ": ${recentLogs.last()}" else "")
        }
        return r
    }

    fun configure(skipStorageInit: Boolean = false): Boolean {
        fun attempt(payload: Long): FhItem.Resp {
            send(FhXml.wrap(
                "<configure MemoryName=\"$memory\" Verbose=\"1\" AlwaysValidate=\"0\" " +
                    "MaxDigestTableSizeInBytes=\"8192\" MaxPayloadSizeToTargetInBytes=\"$payload\" " +
                    "ZlpAwareHost=\"1\" SkipWrite=\"0\" SkipStorageInit=\"${if (skipStorageInit) 1 else 0}\" />"
            ))
            return waitResponse()
        }
        var r = attempt(maxPayload)
        if (r.value != "ACK") {
            // devprg reports the payload size it supports in the NAK; retry once with that.
            val supported = (r.attrs["maxpayloadsizetotargetinbytes"] ?: r.attrs["maxpayloadsizetotargetinbytessupported"])
                ?.toLongOrNull()
            if (supported != null && supported > 0 && supported != maxPayload) {
                log(LogLevel.Warn, "Configure NAK; retrying with device-supported payload size $supported")
                maxPayload = supported
                r = attempt(maxPayload)
            }
        } else {
            r.attrs["maxpayloadsizetotargetinbytes"]?.toLongOrNull()?.let { if (it > 0) maxPayload = it }
        }
        if (r.value != "ACK") {
            log(LogLevel.Error, "Configure NAKed")
            return false
        }
        log(LogLevel.Info, "Firehose configured (memory=$memory, payload=$maxPayload)")
        return true
    }

    fun nop(): Boolean {
        send(FhXml.wrap("<nop value=\"ping\" />"))
        return try {
            readItems().isNotEmpty()
        } catch (_: UsbTimeoutException) {
            false
        }
    }

    fun getStorageInfo(lun: Int, slot: Int = 0): StorageInfo? {
        send(FhXml.wrap("<getstorageinfo physical_partition_number=\"$lun\" slot=\"$slot\" />"))
        var json: String? = null
        var done = false
        while (!done) {
            for (item in readItems()) {
                when (item) {
                    is FhItem.Log -> {
                        noteLog(item.text)
                        val i = item.text.indexOf("{\"storage_info\"")
                        if (i >= 0) json = item.text.substring(i)
                    }
                    is FhItem.Resp -> done = true
                }
            }
        }
        val j = json ?: return null
        return try {
            val o = JSONObject(j).getJSONObject("storage_info")
            StorageInfo(
                totalBlocks = o.optLong("total_blocks", 0),
                blockSize = o.optInt("block_size", 0),
                numPhysical = o.optInt("num_physical", 0),
                memType = o.optString("mem_type", ""),
                product = o.optString("prod_name", ""),
                raw = j,
            )
        } catch (e: Exception) {
            log(LogLevel.Warn, "Could not parse storage info: ${e.message}")
            null
        }
    }

    fun readToStream(
        lun: Int, startSector: Long, numSectors: Long, sectorSize: Int, slot: Int,
        out: OutputStream, progress: (Long, Long) -> Unit,
    ) {
        if (numSectors <= 0) return
        send(FhXml.wrap(
            "<read SECTOR_SIZE_IN_BYTES=\"$sectorSize\" num_partition_sectors=\"$numSectors\" " +
                "physical_partition_number=\"$lun\" slot=\"$slot\" start_sector=\"$startSector\" />"
        ))
        val ack = ackOrThrow("Read")
        if (!ack.rawMode) throw FirehoseException("Device did not enter raw mode for Read")
        val total = numSectors * sectorSize
        val buf = ByteArray(64 * 1024)
        var left = total
        while (left > 0) {
            val n = minOf(left, buf.size.toLong()).toInt()
            t.readFully(buf, 0, n)
            out.write(buf, 0, n)
            left -= n
            progress(total - left, total)
        }
        ackOrThrow("Read (final)")
    }

    /** Writes [totalBytes] from [input] (zero-padded to whole sectors) starting at [startSector]. */
    fun programFromStream(
        lun: Int, startSector: Long, sectorSize: Int, slot: Int,
        input: InputStream, totalBytes: Long, filename: String,
        progress: (Long, Long) -> Unit,
    ) {
        if (totalBytes <= 0) return
        val numSectors = (totalBytes + sectorSize - 1) / sectorSize
        val paddedTotal = numSectors * sectorSize
        send(FhXml.wrap(
            "<program SECTOR_SIZE_IN_BYTES=\"$sectorSize\" num_partition_sectors=\"$numSectors\" " +
                "physical_partition_number=\"$lun\" slot=\"$slot\" start_sector=\"$startSector\" " +
                "filename=\"${FhXml.esc(filename)}\" />"
        ))
        val ack = ackOrThrow("Program")
        if (!ack.rawMode) throw FirehoseException("Device did not enter raw mode for Program")

        val oldTimeout = t.timeoutMs
        t.timeoutMs = if (memory == "spinor") 300_000 else 30_000
        try {
            val buf = ByteArray(maxOf(sectorSize, 1024 * 1024 / sectorSize * sectorSize))
            var sent = 0L
            while (sent < paddedTotal) {
                val want = minOf(buf.size.toLong(), paddedTotal - sent).toInt()
                var filled = 0
                while (filled < want) {
                    val r = input.read(buf, filled, want - filled)
                    if (r < 0) break
                    filled += r
                }
                if (filled < want) java.util.Arrays.fill(buf, filled, want, 0)
                if (filled == 0 && sent + want <= totalBytes) throw IOException("Unexpected end of input at $sent")
                t.write(buf, 0, want)
                sent += want
                progress(minOf(sent, totalBytes), totalBytes)
            }
            t.sendZlp()
            t.timeoutMs = 60_000
            ackOrThrow("Program (final)")
        } finally {
            t.timeoutMs = oldTimeout
        }
    }

    fun erase(lun: Int, startSector: Long, numSectors: Long, sectorSize: Int, slot: Int = 0) {
        if (numSectors <= 0) return
        send(FhXml.wrap(
            "<erase SECTOR_SIZE_IN_BYTES=\"$sectorSize\" num_partition_sectors=\"$numSectors\" " +
                "physical_partition_number=\"$lun\" slot=\"$slot\" start_sector=\"$startSector\" />"
        ))
        val old = t.timeoutMs
        t.timeoutMs = 120_000
        try { ackOrThrow("Erase") } finally { t.timeoutMs = old }
    }

    fun erasePhysical(lun: Int, sectorSize: Int, slot: Int = 0) {
        send(FhXml.wrap(
            "<erase SECTOR_SIZE_IN_BYTES=\"$sectorSize\" physical_partition_number=\"$lun\" slot=\"$slot\" />"
        ))
        val old = t.timeoutMs
        t.timeoutMs = 600_000
        try { ackOrThrow("Erase LUN $lun") } finally { t.timeoutMs = old }
    }

    fun patch(attrs: Map<String, String>) {
        val a = attrs.entries.joinToString(" ") { "${it.key}=\"${FhXml.esc(it.value)}\"" }
        send(FhXml.wrap("<patch $a />"))
        ackOrThrow("Patch")
    }

    fun sendRaw(xml: String): List<String> {
        send(xml)
        val lines = mutableListOf<String>()
        var done = false
        var tries = 0
        while (!done && tries++ < 200) {
            for (item in readItems()) when (item) {
                is FhItem.Log -> lines += "LOG: ${item.text}"
                is FhItem.Resp -> { lines += "RESPONSE: ${item.value} ${item.attrs}"; done = true }
            }
        }
        return lines
    }

    /** mode: reset | off | edl */
    fun power(mode: String, delaySeconds: Int) {
        send(FhXml.wrap("<power value=\"$mode\" DelayInSeconds=\"$delaySeconds\" />"))
        try { waitResponse(20) } catch (_: IOException) { /* device may disappear immediately */ }
    }
}
