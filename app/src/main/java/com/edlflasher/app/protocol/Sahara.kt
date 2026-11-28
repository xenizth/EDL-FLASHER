package com.edlflasher.app.protocol

// Sahara protocol client. Behaviour follows strongtz/edl-ng (MIT), QCEDL.NET Sahara layer
// (originally (c) 2018 Rene Lergner, MIT).

import com.edlflasher.app.usb.UsbTimeoutException
import com.edlflasher.app.usb.UsbTransport
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

class SaharaException(msg: String) : IOException(msg)

object SaharaCmd {
    const val HELLO = 0x01L
    const val HELLO_RESP = 0x02L
    const val READ_DATA = 0x03L
    const val END_IMAGE_TX = 0x04L
    const val DONE = 0x05L
    const val DONE_RESP = 0x06L
    const val RESET = 0x07L
    const val RESET_RESP = 0x08L
    const val MEMORY_DEBUG = 0x09L
    const val MEMORY_READ = 0x0AL
    const val COMMAND_READY = 0x0BL
    const val SWITCH_MODE = 0x0CL
    const val EXECUTE = 0x0DL
    const val EXECUTE_RESP = 0x0EL
    const val EXECUTE_DATA = 0x0FL
    const val MEMORY_DEBUG_64 = 0x10L
    const val MEMORY_READ_64 = 0x11L
    const val READ_DATA_64 = 0x12L
    const val RESET_STATE_MACHINE = 0x13L
}

object SaharaMode {
    const val IMAGE_TX_PENDING = 0L
    const val IMAGE_TX_COMPLETE = 1L
    const val MEMORY_DEBUG = 2L
    const val COMMAND = 3L
}

object SaharaExec {
    const val SERIAL_NUM_READ = 0x01L
    const val MSM_HWID_READ = 0x02L
    const val OEM_PK_HASH_READ = 0x03L
    const val READ_CHIP_ID_V3 = 0x0AL
}

data class SaharaHello(val version: Long, val minVersion: Long, val maxCmdLen: Long, val mode: Long)

data class DeviceInfo(
    val saharaVersion: Long,
    val serial: String,
    val hwId: String,
    val rootKeyHashes: List<String>,
    val chipIdV3: String?,
)

enum class ProbeResult { Sahara, Firehose, Failed }

private val IMAGE_ID_FIREHOSE_PROGRAMMER = 13L

fun isXml(p: ByteArray): Boolean =
    p.size >= 5 && p[0] == '<'.code.toByte() && p[1] == '?'.code.toByte() && p[2] == 'x'.code.toByte() &&
        p[3] == 'm'.code.toByte() && p[4] == 'l'.code.toByte()

class Sahara(private val t: UsbTransport, private val log: LogFn) {
    var deviceVersion = 2L
        private set
    var commandReady = false
        private set

    fun readPacket(max: Int = 4096): ByteArray {
        val b = ByteArray(max)
        val n = t.read(b, 0, max)
        return b.copyOf(n)
    }

    fun packet(cmd: Long, payload: ByteArray = ByteArray(0)): ByteArray {
        val p = ByteArray(8 + payload.size)
        Le.putU32(p, 0, cmd)
        Le.putU32(p, 4, p.size.toLong())
        System.arraycopy(payload, 0, p, 8, payload.size)
        return p
    }

    fun helloResponse(mode: Long, version: Long = 2): ByteArray {
        val h = ByteArray(0x28)
        Le.putU32(h, 0, version)
        Le.putU32(h, 4, 1)
        Le.putU32(h, 8, 0)
        Le.putU32(h, 0xC, mode)
        return packet(SaharaCmd.HELLO_RESP, h)
    }

    fun cmdOf(p: ByteArray): Long = if (p.size >= 4) Le.u32(p, 0) else -1L

    fun parseHello(p: ByteArray): SaharaHello? {
        if (p.size < 0x18 || cmdOf(p) != SaharaCmd.HELLO) return null
        return SaharaHello(Le.u32(p, 8), Le.u32(p, 0xC), Le.u32(p, 0x10), Le.u32(p, 0x14))
    }

    private fun describeStatus(s: Long) = when (s) {
        0L -> "Success"
        1L -> "Invalid command"
        2L -> "Protocol mismatch"
        3L -> "Invalid target protocol"
        4L -> "Invalid host protocol"
        5L -> "Invalid packet size"
        6L -> "Unexpected image ID"
        7L -> "Invalid header size"
        8L -> "Invalid data size"
        9L -> "Invalid image type"
        0xAL -> "Invalid transmit length"
        0xBL -> "Invalid receive length"
        0xCL -> "General transmit/receive error"
        0xDL -> "Read data error"
        0xEL -> "Unsupported number of program headers"
        0xFL -> "Invalid program header size"
        0x10L -> "Invalid program header"
        0x11L -> "Invalid image address"
        0x12L -> "Failed to authenticate (image hash/signature rejected)"
        else -> "Unknown"
    } + " (0x%X)".format(s)

    /** Enters Sahara command mode (needed for serial/HWID/RKH). */
    fun probeCommandMode(preHello: ByteArray?): ProbeResult {
        return try {
            if (commandReady) return ProbeResult.Sahara
            val p = preHello ?: readPacket()
            if (isXml(p)) return ProbeResult.Firehose
            val hello = parseHello(p) ?: throw SaharaException("Expected HELLO, got cmd 0x%X".format(cmdOf(p)))
            deviceVersion = hello.version
            t.write(helloResponse(SaharaMode.COMMAND, deviceVersion))
            val ready = readPacket()
            if (isXml(ready)) return ProbeResult.Firehose
            if (cmdOf(ready) != SaharaCmd.COMMAND_READY) {
                throw SaharaException("Expected COMMAND_READY, got cmd 0x%X".format(cmdOf(ready)))
            }
            commandReady = true
            ProbeResult.Sahara
        } catch (e: IOException) {
            log(LogLevel.Error, "Sahara handshake failed: ${e.message}")
            ProbeResult.Failed
        }
    }

    private fun execute(cmd: Long): ByteArray {
        val id = ByteArray(4).also { Le.putU32(it, 0, cmd) }
        t.write(packet(SaharaCmd.EXECUTE, id))
        val resp = readPacket(0x40)
        if (resp.size < 8) throw SaharaException("EXECUTE response too short")
        if (cmdOf(resp) != SaharaCmd.EXECUTE_RESP || resp.size != 0x10 || Le.u32(resp, 8) != cmd) {
            throw SaharaException("Unexpected EXECUTE response (cmd 0x%X, %d bytes)".format(cmdOf(resp), resp.size))
        }
        val dataLen = Le.u32(resp, 0xC)
        if (dataLen <= 0 || dataLen > 0x10000) throw SaharaException("Bad EXECUTE payload length $dataLen")
        t.write(packet(SaharaCmd.EXECUTE_DATA, id))
        val out = ByteArray(dataLen.toInt())
        t.readFully(out, 0, out.size)
        return out
    }

    fun readDeviceInfo(): DeviceInfo {
        val serialRaw = execute(SaharaExec.SERIAL_NUM_READ)
        val serial = if (serialRaw.size >= 4) {
            byteArrayOf(serialRaw[3], serialRaw[2], serialRaw[1], serialRaw[0]).toHex()
        } else serialRaw.toHex()

        var chip: String? = null
        val hwid = if (deviceVersion >= 3) {
            val raw = execute(SaharaExec.READ_CHIP_ID_V3)
            chip = raw.toHex()
            chip
        } else {
            execute(SaharaExec.MSM_HWID_READ).reversedArray().toHex()
        }

        val rkRaw = execute(SaharaExec.OEM_PK_HASH_READ)
        var size = 0x20
        if (rkRaw.size % 0x30 == 0) size = 0x30
        if (rkRaw.size % 0x20 == 0) size = 0x20
        val rkhs = (0 until rkRaw.size / size).map { rkRaw.copyOfRange(it * size, (it + 1) * size).toHex() }
        return DeviceInfo(deviceVersion, serial, hwid, rkhs, chip)
    }

    /** Leaves command mode; the device re-sends HELLO for image transfer. */
    fun switchToImageMode() {
        commandReady = false
        val m = ByteArray(4).also { Le.putU32(it, 0, SaharaMode.IMAGE_TX_PENDING) }
        t.write(packet(SaharaCmd.SWITCH_MODE, m))
    }

    fun resetStateMachine() {
        commandReady = false
        t.write(packet(SaharaCmd.RESET_STATE_MACHINE))
    }

    fun reset() {
        commandReady = false
        t.write(packet(SaharaCmd.RESET))
    }

    /** Uploads a Firehose programmer (image id 13). Returns true when the device accepted it. */
    fun sendLoader(file: File, preHello: ByteArray?, progress: (Long, Long) -> Unit): Boolean {
        if (!file.exists()) throw SaharaException("Loader file not found")
        var transferred = 0
        var awaitingDone: Long? = null
        RandomAccessFile(file, "r").use { raf ->
            val first: ByteArray = preHello ?: try {
                readPacket()
            } catch (e: UsbTimeoutException) {
                throw SaharaException("No Sahara HELLO from the device (timeout). Re-plug it in EDL mode.")
            }
            var pending: ByteArray? = null
            if (isXml(first)) {
                log(LogLevel.Info, "Device already runs Firehose; skipping Sahara upload.")
                return true
            }
            if (cmdOf(first) == SaharaCmd.HELLO) {
                deviceVersion = Le.u32(first, 8)
                t.write(helloResponse(SaharaMode.IMAGE_TX_PENDING))
            } else {
                // Not a HELLO: process this packet as the first request of the transfer.
                pending = first
            }

            while (true) {
                val req = try {
                    pending ?: readPacket()
                } catch (e: UsbTimeoutException) {
                    if (transferred > 0) {
                        log(LogLevel.Debug, "Timeout after successful transfer; device likely switched to Firehose.")
                        return true
                    }
                    throw e
                }
                pending = null
                if (req.size < 8) throw SaharaException("Short Sahara packet (${req.size} bytes)")

                when (val c = cmdOf(req)) {
                    SaharaCmd.HELLO -> {
                        log(LogLevel.Debug, "Device requested re-handshake.")
                        t.write(helloResponse(SaharaMode.IMAGE_TX_PENDING))
                    }

                    SaharaCmd.READ_DATA, SaharaCmd.READ_DATA_64 -> {
                        val imageId = Le.u32(req, 8)
                        val (offset, length) = if (c == SaharaCmd.READ_DATA) {
                            Le.u32(req, 0xC) to Le.u32(req, 0x10)
                        } else {
                            Le.u64(req, 0x10) to Le.u64(req, 0x18)
                        }
                        if (imageId != IMAGE_ID_FIREHOSE_PROGRAMMER) {
                            throw SaharaException("Device asked for image ID $imageId; only the Firehose programmer (13) is supported here.")
                        }
                        if (length < 0 || length > 64L * 1024 * 1024) throw SaharaException("Absurd read length $length")
                        val buf = ByteArray(length.toInt())
                        raf.seek(offset)
                        raf.readFully(buf)
                        t.write(buf)
                        progress(offset + length, file.length())
                    }

                    SaharaCmd.END_IMAGE_TX -> {
                        if (req.size != 0x10) throw SaharaException("Bad END_IMAGE_TX length ${req.size}")
                        val imageId = Le.u32(req, 8)
                        val status = Le.u32(req, 0xC)
                        if (status != 0L) {
                            throw SaharaException("Device rejected image $imageId: ${describeStatus(status)}")
                        }
                        if (awaitingDone != null) throw SaharaException("Duplicate END_IMAGE_TX; aborting")
                        t.write(packet(SaharaCmd.DONE))
                        awaitingDone = imageId
                        transferred++
                    }

                    SaharaCmd.DONE_RESP -> {
                        if (req.size != 0x0C) throw SaharaException("Bad DONE_RESP length ${req.size}")
                        if (awaitingDone == null) throw SaharaException("DONE_RESP without END_IMAGE_TX")
                        awaitingDone = null
                        when (Le.u32(req, 8)) {
                            1L -> return true
                            0L -> {
                                // qdl compatibility quirk (e.g. MSM8916): single image 13 "Pending" == complete
                                log(LogLevel.Warn, "DONE_RESP Pending for single image 13; treating as complete.")
                                return true
                            }
                            else -> throw SaharaException("Invalid DONE_RESP status")
                        }
                    }

                    else -> throw SaharaException("Unexpected Sahara command 0x%X".format(c))
                }
            }
        }
        throw IllegalStateException("unreachable")
    }
}
