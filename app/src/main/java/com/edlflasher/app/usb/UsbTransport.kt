package com.edlflasher.app.usb

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import java.io.Closeable
import java.io.IOException

class UsbTimeoutException(msg: String) : IOException(msg)

/** Minimal bulk-pipe abstraction shared by the Android USB Host API and libusb backends. */
interface UsbTransport : Closeable {
    val backendName: String
    var timeoutMs: Int

    /** Writes the whole range (chunked internally). */
    fun write(data: ByteArray, off: Int = 0, len: Int = data.size)

    /** Sends a zero-length packet on the OUT endpoint. */
    fun sendZlp()

    /** Reads at least one byte (one USB transfer worth, or leftover from the previous one). */
    fun read(buf: ByteArray, off: Int = 0, len: Int = buf.size): Int

    fun readFully(buf: ByteArray, off: Int, len: Int)
}

abstract class BaseTransport(val chunkSize: Int) : UsbTransport {
    override var timeoutMs: Int = 10_000

    // Receive staging buffer. Bulk-IN buffers must never be smaller than the endpoint's
    // max packet size (otherwise the host controller reports overflow), so short reads are
    // served from here and any surplus bytes are kept for the next call.
    private val rx = ByteArray(chunkSize)
    private var rxPos = 0
    private var rxLen = 0

    protected abstract fun bulkOut(buf: ByteArray, off: Int, len: Int, timeout: Int): Int
    protected abstract fun bulkIn(buf: ByteArray, off: Int, len: Int, timeout: Int): Int

    override fun write(data: ByteArray, off: Int, len: Int) {
        var pos = 0
        while (pos < len) {
            val n = minOf(chunkSize, len - pos)
            val r = bulkOut(data, off + pos, n, timeoutMs)
            if (r <= 0) throw IOException("USB bulk write failed ($r) after $pos/$len bytes")
            pos += r
        }
    }

    override fun sendZlp() {
        val r = bulkOut(ByteArray(0), 0, 0, timeoutMs)
        if (r < 0) throw IOException("USB zero-length packet failed ($r)")
    }

    override fun read(buf: ByteArray, off: Int, len: Int): Int {
        if (len <= 0) return 0
        if (rxPos < rxLen) {
            val n = minOf(len, rxLen - rxPos)
            System.arraycopy(rx, rxPos, buf, off, n)
            rxPos += n
            return n
        }
        if (len >= chunkSize) {
            val r = bulkIn(buf, off, chunkSize, timeoutMs)
            if (r < 0) throw UsbTimeoutException("USB bulk read timed out or failed ($r)")
            return r
        }
        val r = bulkIn(rx, 0, chunkSize, timeoutMs)
        if (r < 0) throw UsbTimeoutException("USB bulk read timed out or failed ($r)")
        val n = minOf(len, r)
        System.arraycopy(rx, 0, buf, off, n)
        rxPos = n
        rxLen = r
        return n
    }

    override fun readFully(buf: ByteArray, off: Int, len: Int) {
        var pos = 0
        var zeros = 0
        while (pos < len) {
            val r = read(buf, off + pos, len - pos)
            if (r == 0) {
                if (++zeros > 16) throw IOException("Device sent only empty packets ($pos/$len bytes)")
                continue
            }
            zeros = 0
            pos += r
        }
    }
}

/** Backend 1: plain Android USB Host API (UsbDeviceConnection.bulkTransfer). */
class AndroidUsbTransport(
    private val conn: UsbDeviceConnection,
    private val itf: UsbInterface,
    private val epIn: UsbEndpoint,
    private val epOut: UsbEndpoint,
    chunkSize: Int,
) : BaseTransport(chunkSize) {
    override val backendName = "Android USB API"

    init {
        if (!conn.claimInterface(itf, true)) {
            conn.close()
            throw IOException("claimInterface failed")
        }
    }

    override fun bulkOut(buf: ByteArray, off: Int, len: Int, timeout: Int) =
        conn.bulkTransfer(epOut, buf, off, len, timeout)

    override fun bulkIn(buf: ByteArray, off: Int, len: Int, timeout: Int) =
        conn.bulkTransfer(epIn, buf, off, len, timeout)

    override fun close() {
        runCatching { conn.releaseInterface(itf) }
        runCatching { conn.close() }
    }
}

object LibusbNative {
    val available: Boolean = try {
        System.loadLibrary("edlusb")
        true
    } catch (_: Throwable) {
        false
    }

    @JvmStatic external fun nativeVersion(): String
    @JvmStatic external fun nativeOpen(fd: Int): Long
    @JvmStatic external fun nativeClaim(handle: Long, iface: Int): Int
    @JvmStatic external fun nativeBulk(handle: Long, ep: Int, buf: ByteArray, off: Int, len: Int, timeout: Int): Int
    @JvmStatic external fun nativeClose(handle: Long, iface: Int)
}

/**
 * Backend 2: libusb. The fd comes from Android's UsbDeviceConnection (so permission handling stays
 * with the Android USB API) and is wrapped with libusb_wrap_sys_device.
 */
class LibusbTransport(
    private val conn: UsbDeviceConnection,
    private val ifaceNumber: Int,
    private val epIn: Int,
    private val epOut: Int,
    chunkSize: Int,
) : BaseTransport(chunkSize) {
    override val backendName: String
    private val handle: Long

    init {
        val h = LibusbNative.nativeOpen(conn.fileDescriptor)
        if (h <= 0) {
            conn.close()
            throw IOException("libusb_wrap_sys_device failed (code $h)")
        }
        val c = LibusbNative.nativeClaim(h, ifaceNumber)
        if (c != 0) {
            LibusbNative.nativeClose(h, ifaceNumber)
            conn.close()
            throw IOException("libusb_claim_interface failed (code $c)")
        }
        handle = h
        backendName = "libusb (${LibusbNative.nativeVersion()})"
    }

    override fun bulkOut(buf: ByteArray, off: Int, len: Int, timeout: Int) =
        LibusbNative.nativeBulk(handle, epOut, buf, off, len, timeout)

    override fun bulkIn(buf: ByteArray, off: Int, len: Int, timeout: Int) =
        LibusbNative.nativeBulk(handle, epIn, buf, off, len, timeout)

    override fun close() {
        runCatching { LibusbNative.nativeClose(handle, ifaceNumber) }
        runCatching { conn.close() }
    }
}
