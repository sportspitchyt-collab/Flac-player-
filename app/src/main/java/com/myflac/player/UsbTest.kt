package com.myflac.player

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager

object UsbTest {
    fun run(c: Context): String {
        val um = c.getSystemService(UsbManager::class.java)
        val dev = um.deviceList.values.firstOrNull { it.vendorId == 0x3302 && it.productId == 0x33a7 }
            ?: return "Spark not found. Plug it in and try again."
        if (!um.hasPermission(dev)) {
            um.requestPermission(dev, PendingIntent.getBroadcast(c, 0,
                Intent("com.myflac.player.USB").setPackage(c.packageName), PendingIntent.FLAG_IMMUTABLE))
            return "Allow USB access, then run the test again."
        }
        var ctl: UsbInterface? = null; var idle: UsbInterface? = null; var play: UsbInterface? = null
        for (k in 0 until dev.interfaceCount) {
            val f = dev.getInterface(k)
            if (f.id == 0) ctl = f
            if (f.id == 1 && f.alternateSetting == 0) idle = f
            if (f.id == 1 && f.alternateSetting == 1) play = f
        }
        if (ctl == null || idle == null || play == null) return "Expected interfaces not found."
        val con = um.openDevice(dev) ?: return "Could not open the Spark."
        val old = arrayOfNulls<ByteArray>(2)
        fun s16(b: ByteArray, p: Int) = ((b[p].toInt() and 255) or (b[p + 1].toInt() shl 8)).toShort().toInt()
        try {
            if (!con.claimInterface(ctl, true) || !con.claimInterface(play, true)) return "Could not take the Spark from Android."
            for (ch in 1..2) {
                val v = 0x0200 or ch
                val cur = ByteArray(2); val range = ByteArray(8)
                if (con.controlTransfer(0xA1, 1, v, 0x0200, cur, 2, 500) != 2) return "Could not read volume. Nothing played."
                if (con.controlTransfer(0xA1, 2, v, 0x0200, range, 8, 500) < 8) return "Could not read volume range. Nothing played."
                val want = (-30 * 256).coerceAtMost(s16(range, 4)).coerceAtLeast(s16(range, 2))
                if (want > -20 * 256) return "Can't set a safe volume. Nothing played."
                val set = byteArrayOf(want.toByte(), (want shr 8).toByte()); val back = ByteArray(2)
                if (con.controlTransfer(0x21, 1, v, 0x0200, set, 2, 500) != 2) return "Could not set volume. Nothing played."
                old[ch - 1] = cur
                if (con.controlTransfer(0xA1, 1, v, 0x0200, back, 2, 500) != 2 || s16(back, 0) > -20 * 256) return "Volume did not go down. Nothing played."
            }
            val rate = byteArrayOf(0x80.toByte(), 0xBB.toByte(), 0, 0)
            if (con.controlTransfer(0x21, 1, 0x0100, 0x0900, rate, 4, 500) != 4) return "Could not set 48 kHz."
            if (!con.setInterface(play)) return "Could not start the stream."
            System.loadLibrary("usbtone")
            return "Test finished\n" + Native.tone(con.fileDescriptor) + "\n\nDid you hear a beep?"
        } finally {
            con.setInterface(idle)
            for (ch in 1..2) old[ch - 1]?.let { con.controlTransfer(0x21, 1, 0x0200 or ch, 0x0200, it, 2, 500) }
            con.releaseInterface(play); con.releaseInterface(ctl)
            try { System.loadLibrary("usbtone"); Native.reattach(con.fileDescriptor) } catch (_: Throwable) {}
            con.close()
        }
    }
}
