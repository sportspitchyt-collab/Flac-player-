package com.myflac.player

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Direct control of the Audiocular Spark (3302:33a7): USB Audio 2.0, clock source 9, feature unit 2, stream interface 1 alt 3 = 32-bit. */
object Usb {
    private var con: UsbDeviceConnection? = null
    private var ctl: UsbInterface? = null
    private var idle: UsbInterface? = null
    private var play: UsbInterface? = null
    private var vMin = -100 * 256
    private var vMax = 0
    var rate = 0; private set
    var name = "USB DAC"; private set
    @Volatile var volume = 0.15f
    val isOpen get() = con != null

    fun find(c: Context): UsbDevice? =
        c.getSystemService(UsbManager::class.java).deviceList.values.firstOrNull { it.vendorId == 0x3302 && it.productId == 0x33a7 }

    fun present(c: Context) = find(c) != null

    fun ready(c: Context): Boolean {
        val d = find(c) ?: return false
        return c.getSystemService(UsbManager::class.java).hasPermission(d)
    }

    fun ask(c: Context) {
        val um = c.getSystemService(UsbManager::class.java)
        val d = find(c) ?: return
        if (!um.hasPermission(d)) um.requestPermission(d, PendingIntent.getBroadcast(c, 0,
            Intent("com.myflac.player.USB").setPackage(c.packageName), PendingIntent.FLAG_IMMUTABLE))
    }

    private fun s16(b: ByteArray, p: Int) = ((b[p].toInt() and 255) or (b[p + 1].toInt() shl 8)).toShort().toInt()

    /** Returns null on success, otherwise a message. Safe to call again with a new rate. */
    @Synchronized
    fun open(c: Context, hz: Int): String? {
        val um = c.getSystemService(UsbManager::class.java)
        val dev = find(c) ?: return "Spark not found"
        if (!um.hasPermission(dev)) return "No USB permission"
        if (con != null && rate == hz && Native.error() == 0) return null
        if (con == null) {
            var k0: UsbInterface? = null; var k1: UsbInterface? = null; var k3: UsbInterface? = null
            for (k in 0 until dev.interfaceCount) {
                val f = dev.getInterface(k)
                if (f.id == 0) k0 = f
                if (f.id == 1 && f.alternateSetting == 0) k1 = f
                if (f.id == 1 && f.alternateSetting == 3) k3 = f
            }
            if (k0 == null || k1 == null || k3 == null) return "Unexpected USB layout"
            val cn = um.openDevice(dev) ?: return "Could not open the Spark"
            if (!cn.claimInterface(k0, true) || !cn.claimInterface(k3, true)) { cn.close(); return "Could not take the Spark from Android" }
            con = cn; ctl = k0; idle = k1; play = k3
            name = dev.productName ?: "USB DAC"
            val range = ByteArray(8)
            if (cn.controlTransfer(0xA1, 2, 0x0201, 0x0200, range, 8, 500) < 8) { close(); return "Can't read DAC volume, refusing for safety" }
            vMin = s16(range, 2); vMax = min(s16(range, 4), 0)
            if (!applyVolume(volume)) { close(); return "Can't set DAC volume, refusing for safety" }
        } else {
            Native.stop()
            con!!.setInterface(idle)
        }
        val cn = con!!
        val b = byteArrayOf(hz.toByte(), (hz shr 8).toByte(), (hz shr 16).toByte(), (hz shr 24).toByte())
        if (cn.controlTransfer(0x21, 1, 0x0100, 0x0900, b, 4, 500) != 4) { close(); return "DAC refused $hz Hz" }
        val got = ByteArray(4)
        if (cn.controlTransfer(0xA1, 1, 0x0100, 0x0900, got, 4, 500) == 4) {
            val r = (got[0].toInt() and 255) or ((got[1].toInt() and 255) shl 8) or ((got[2].toInt() and 255) shl 16) or ((got[3].toInt() and 255) shl 24)
            if (r != hz) { close(); return "DAC is at $r Hz, not $hz Hz" }
        }
        if (!cn.setInterface(play)) { close(); return "Could not start the USB stream" }
        if (Native.start(cn.fileDescriptor, hz) != 0) { close(); return "Could not start the USB driver" }
        rate = hz
        return null
    }

    private fun target(f: Float): Int {
        val lo = max(vMin, vMax - 60 * 256)
        return (lo + (vMax - lo) * f.coerceIn(0f, 1f)).roundToInt()
    }

    @Synchronized
    fun applyVolume(f: Float): Boolean {
        val cn = con ?: return false
        val v = target(f)
        val b = byteArrayOf(v.toByte(), (v shr 8).toByte())
        for (ch in 1..2) if (cn.controlTransfer(0x21, 1, 0x0200 or ch, 0x0200, b, 2, 500) != 2) return false
        val back = ByteArray(2)
        if (cn.controlTransfer(0xA1, 1, 0x0201, 0x0200, back, 2, 500) != 2) return false
        return s16(back, 0) <= v + 256
    }

    fun dbText(f: Float): String = "%.0f dB".format(target(f) / 256.0)

    @Synchronized
    fun close() {
        Native.stop()
        val cn = con ?: return
        try { cn.setInterface(idle) } catch (_: Throwable) {}
        try { cn.releaseInterface(play); cn.releaseInterface(ctl) } catch (_: Throwable) {}
        try { Native.reattach(cn.fileDescriptor) } catch (_: Throwable) {}
        cn.close()
        con = null; rate = 0
    }
}
