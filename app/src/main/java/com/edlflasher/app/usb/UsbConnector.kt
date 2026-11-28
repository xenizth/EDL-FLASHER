package com.edlflasher.app.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import kotlin.coroutines.resume

enum class UsbBackend(val label: String) {
    ANDROID("Android USB API"),
    LIBUSB("libusb"),
}

class UsbConnector(private val app: Context) {
    private val manager = app.getSystemService(Context.USB_SERVICE) as UsbManager

    companion object {
        const val ACTION_PERMISSION = "com.edlflasher.app.USB_PERMISSION"
        const val QUALCOMM_VID = 0x05C6
        val DEFAULT_PIDS = setOf(0x9008, 0x900E)
    }

    fun findDevices(vid: Int, pids: Set<Int>): List<UsbDevice> =
        manager.deviceList.values.filter { it.vendorId == vid && (pids.isEmpty() || it.productId in pids) }

    fun hasPermission(d: UsbDevice) = manager.hasPermission(d)

    suspend fun requestPermission(d: UsbDevice): Boolean {
        if (manager.hasPermission(d)) return true
        return suspendCancellableCoroutine { cont ->
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    if (i.action != ACTION_PERMISSION) return
                    runCatching { app.unregisterReceiver(this) }
                    if (cont.isActive) cont.resume(i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
                }
            }
            ContextCompat.registerReceiver(
                app, receiver, IntentFilter(ACTION_PERMISSION), ContextCompat.RECEIVER_NOT_EXPORTED
            )
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(
                app, 0, Intent(ACTION_PERMISSION).setPackage(app.packageName), flags
            )
            manager.requestPermission(d, pi)
            cont.invokeOnCancellation { runCatching { app.unregisterReceiver(receiver) } }
        }
    }

    /** Opens the device and returns a transport bound to its bulk IN/OUT interface. */
    fun open(d: UsbDevice, backend: UsbBackend, chunkSize: Int): UsbTransport {
        var itf: UsbInterface? = null
        var epIn: UsbEndpoint? = null
        var epOut: UsbEndpoint? = null
        for (i in 0 until d.interfaceCount) {
            val cand = d.getInterface(i)
            var ein: UsbEndpoint? = null
            var eout: UsbEndpoint? = null
            for (e in 0 until cand.endpointCount) {
                val ep = cand.getEndpoint(e)
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (ep.direction == UsbConstants.USB_DIR_IN) ein = ein ?: ep else eout = eout ?: ep
            }
            if (ein != null && eout != null) {
                itf = cand; epIn = ein; epOut = eout
                break
            }
        }
        if (itf == null || epIn == null || epOut == null) {
            throw IOException("No interface with bulk IN + OUT endpoints on ${d.deviceName}")
        }
        val conn = manager.openDevice(d) ?: throw IOException("UsbManager.openDevice failed (permission?)")
        return if (backend == UsbBackend.LIBUSB && LibusbNative.available) {
            LibusbTransport(conn, itf.id, epIn.address, epOut.address, chunkSize)
        } else {
            AndroidUsbTransport(conn, itf, epIn, epOut, chunkSize)
        }
    }
}
