package com.myflac.player

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** One playable stream format (an alternate setting of the USB audio streaming interface). */
class Alt(
    val iface: Int, val alt: Int, val ch: Int, val subslot: Int, val bits: Int, val pcm: Boolean,
    val rates: IntArray, val continuous: Boolean, val ep: Int, val maxPkt: Int, val interval: Int, val sync: Int, val fbEp: Int
)

/** What a USB audio class (UAC 1 or 2) DAC offers, read from its own descriptors. */
class Caps(val uac2: Boolean, val ac: Int, val clock: Int, val fu: Int, val volMaster: Boolean, val volPerCh: Boolean, val alts: List<Alt>) {
    var clockRanges: List<IntArray> = emptyList()
    fun rateOk(a: Alt, hz: Int): Boolean =
        if (uac2) clockRanges.isEmpty() || clockRanges.any { hz >= it[0] && hz <= it[1] && (it[2] == 0 || (hz - it[0]) % it[2] == 0) }
        else if (a.continuous) a.rates.size >= 2 && hz >= a.rates[0] && hz <= a.rates[1] else hz in a.rates
    fun allRates(): List<Int> {
        val std = listOf(8000, 11025, 16000, 22050, 32000, 44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000, 705600, 768000)
        return std.filter { r -> alts.any { it.pcm && it.ch == 2 && rateOk(it, r) } }
    }
}

object Usb {
    private var con: UsbDeviceConnection? = null
    private var ctl: UsbInterface? = null
    private var idle: UsbInterface? = null
    private var play: UsbInterface? = null
    private var curDev: UsbDevice? = null
    private var caps: Caps? = null
    private var vMin = -100 * 256
    private var vMax = 0
    private var volChs = intArrayOf()
    var hwVolume = false; private set
    var rate = 0; private set
    var bitsUsed = 0; private set
    @Volatile var reduced = false; private set
    var syncText = ""; private set
    /** Short trace of the last attempts to open the DAC, shown in DAC Management. */
    var log by mutableStateOf("")
    private fun note(s: String) { log = (log + "\n" + s).trim().takeLast(1200) }
    var name = "USB DAC"; private set
    @Volatile var volume = 0.15f
    val isOpen get() = con != null
    private val seen = HashMap<String, Caps>()
    private var app: Context? = null

    fun key(d: UsbDevice) = "%04x:%04x".format(d.vendorId, d.productId)

    /** A device with an audio streaming interface that has an output endpoint. */
    fun isAudio(d: UsbDevice): Boolean {
        for (i in 0 until d.interfaceCount) {
            val f = d.getInterface(i)
            if (f.interfaceClass == UsbConstants.USB_CLASS_AUDIO && f.interfaceSubclass == 2) {
                for (e in 0 until f.endpointCount) if (f.getEndpoint(e).direction == UsbConstants.USB_DIR_OUT) return true
            }
        }
        return false
    }

    fun list(c: Context): List<UsbDevice> = c.getSystemService(UsbManager::class.java).deviceList.values.filter { isAudio(it) }

    fun selected(c: Context): String? = c.getSharedPreferences("p", 0).getString("usbSel", null)
    fun choose(c: Context, d: UsbDevice) { c.getSharedPreferences("p", 0).edit().putString("usbSel", key(d)).apply() }

    fun find(c: Context): UsbDevice? {
        val all = list(c)
        val sel = selected(c)
        return all.firstOrNull { key(it) == sel } ?: all.firstOrNull()
    }

    fun present(c: Context) = find(c) != null

    fun isCurrent(d: UsbDevice) = curDev?.let { key(it) == key(d) } == true

    fun ready(c: Context): Boolean {
        val d = find(c) ?: return false
        return c.getSystemService(UsbManager::class.java).hasPermission(d)
    }

    fun ask(c: Context, d: UsbDevice? = null) {
        val um = c.getSystemService(UsbManager::class.java)
        val dev = d ?: find(c) ?: return
        if (!um.hasPermission(dev)) um.requestPermission(dev, PendingIntent.getBroadcast(c, 0,
            Intent("com.myflac.player.USB").setPackage(c.packageName), PendingIntent.FLAG_IMMUTABLE))
    }

    private fun u8(b: ByteArray, p: Int) = if (p < b.size) b[p].toInt() and 255 else 0
    private fun u16(b: ByteArray, p: Int) = u8(b, p) or (u8(b, p + 1) shl 8)
    private fun u24(b: ByteArray, p: Int) = u16(b, p) or (u8(b, p + 2) shl 16)
    private fun u32(b: ByteArray, p: Int) = u16(b, p) or (u16(b, p + 2) shl 16)
    private fun s16(b: ByteArray, p: Int) = u16(b, p).toShort().toInt()

    /** Reads the configuration descriptor the way a USB audio driver does. Returns null when it has no usable playback format. */
    fun parse(raw: ByteArray): Caps? {
        var uac2 = false; var ac = 0; var clock = 0; var fu = 0; var volMaster = false; var volPerCh = false
        val usbIn = HashSet<Int>()
        val fus = ArrayList<IntArray>() // unit, source, master, perCh
        val alts = ArrayList<Alt>()
        var curIf = -1; var curAlt = 0; var inAS = false; var inAC = false; var nEp = 0
        var ch = 0; var sub = 0; var bits = 0; var pcm = true; var rates = IntArray(0); var cont = false
        var ep = 0; var maxPkt = 0; var interval = 1; var sync = 0; var fb = 0
        fun flush() {
            if (inAS && curAlt > 0 && ep != 0 && sub in 2..4) alts.add(Alt(curIf, curAlt, ch, sub, bits, pcm, rates, cont, ep, maxPkt, interval, sync, fb))
            ch = 0; sub = 0; bits = 0; pcm = true; rates = IntArray(0); cont = false; ep = 0; maxPkt = 0; interval = 1; sync = 0; fb = 0
        }
        var i = 0
        while (i + 2 <= raw.size) {
            val l = u8(raw, i); val t = u8(raw, i + 1)
            if (l < 2) break
            when (t) {
                4 -> {
                    flush()
                    curIf = u8(raw, i + 2); curAlt = u8(raw, i + 3); nEp = u8(raw, i + 4)
                    val cls = u8(raw, i + 5); val sc = u8(raw, i + 6)
                    inAS = cls == 1 && sc == 2; inAC = cls == 1 && sc == 1
                    if (inAC) ac = curIf
                }
                0x24 -> {
                    val st = u8(raw, i + 2)
                    if (inAC) when (st) {
                        1 -> uac2 = u8(raw, i + 4) >= 2
                        2 -> if (u16(raw, i + 4) == 0x0101) usbIn.add(u8(raw, i + 3))
                        0x0A -> if (clock == 0) clock = u8(raw, i + 3)
                        6 -> {
                            val unit = u8(raw, i + 3); val src = u8(raw, i + 4)
                            var m = false; var p = false
                            if (uac2) {
                                val n = (l - 6) / 4
                                fun vol(k: Int) = ((u32(raw, i + 5 + 4 * k) shr 2) and 3) == 3
                                if (n > 0) m = vol(0)
                                if (n > 2) p = vol(1) && vol(2)
                            } else {
                                val sz = u8(raw, i + 5).coerceAtLeast(1); val n = (l - 7) / sz
                                fun vol(k: Int) = (u8(raw, i + 6 + sz * k) and 2) != 0
                                if (n > 0) m = vol(0)
                                if (n > 2) p = vol(1) && vol(2)
                            }
                            fus.add(intArrayOf(unit, src, if (m) 1 else 0, if (p) 1 else 0))
                        }
                    } else if (inAS) when (st) {
                        1 -> if (uac2) { pcm = (u32(raw, i + 6) and 1) != 0; ch = u8(raw, i + 10) } else pcm = u16(raw, i + 5) == 1
                        2 -> if (uac2) { sub = u8(raw, i + 4); bits = u8(raw, i + 5) } else {
                            ch = u8(raw, i + 4); sub = u8(raw, i + 5); bits = u8(raw, i + 6)
                            val n = u8(raw, i + 7)
                            if (n == 0) { cont = true; rates = intArrayOf(u24(raw, i + 8), u24(raw, i + 11)) }
                            else rates = IntArray(n) { u24(raw, i + 8 + 3 * it) }
                        }
                    }
                }
                5 -> if (inAS) {
                    val a = u8(raw, i + 2); val at = u8(raw, i + 3)
                    if ((at and 3) == 1) {
                        if ((a and 0x80) == 0) { ep = a; maxPkt = u16(raw, i + 4); interval = u8(raw, i + 6).coerceAtLeast(1); sync = (at shr 2) and 3; if (l >= 9 && u8(raw, i + 8) != 0) fb = u8(raw, i + 8) }
                        else if (((at shr 4) and 3) == 1) fb = a
                    }
                }
            }
            i += l
        }
        flush()
        if (alts.none { it.pcm && it.ch == 2 }) return null
        val pick = fus.firstOrNull { it[1] in usbIn } ?: fus.firstOrNull()
        if (pick != null) { fu = pick[0]; volMaster = pick[2] == 1; volPerCh = pick[3] == 1 }
        return Caps(uac2, ac, clock, fu, volMaster, volPerCh, alts)
    }

    private fun ctrlIn(cn: UsbDeviceConnection, req: Int, v: Int, idx: Int, len: Int): ByteArray? {
        val b = ByteArray(len)
        return if (cn.controlTransfer(0xA1, req, v, idx, b, len, 500) == len) b else null
    }

    private fun readClockRanges(cn: UsbDeviceConnection, c: Caps) {
        if (!c.uac2 || c.clock == 0) return
        val idx = (c.clock shl 8) or c.ac
        // Ask for a generous length first; the DAC answers with what it has. Fall back to the two-step way.
        val big = ByteArray(2 + 12 * 20)
        var got = cn.controlTransfer(0xA1, 2, 0x0100, idx, big, big.size, 500)
        var b: ByteArray? = if (got >= 2) big else null
        if (b == null) {
            val h = ctrlIn(cn, 2, 0x0100, idx, 2)
            val n0 = if (h != null) u16(h, 0) else 0
            if (n0 in 1..64) { b = ctrlIn(cn, 2, 0x0100, idx, 2 + 12 * n0); got = 2 + 12 * n0 }
        }
        if (b == null) { note("Could not read the DAC's sample-rate list, so any rate will be tried."); return }
        val n = u16(b, 0)
        if (n <= 0 || n > 20 || got < 2 + 12 * n) { note("Odd sample-rate list from the DAC, so any rate will be tried."); return }
        c.clockRanges = (0 until n).map { intArrayOf(u32(b, 2 + 12 * it), u32(b, 6 + 12 * it), u32(b, 10 + 12 * it)) }
    }

    /** Reads a DAC's abilities without streaming. Needs USB permission. */
    @Synchronized
    fun inspect(c: Context, d: UsbDevice): Caps? {
        if (d === curDev && caps != null) return caps
        seen[key(d)]?.let { return it }
        val um = c.getSystemService(UsbManager::class.java)
        if (!um.hasPermission(d)) return null
        val cn = um.openDevice(d) ?: return null
        return try {
            val k = parse(cn.rawDescriptors)
            if (k != null) { readClockRanges(cn, k); seen[key(d)] = k }
            k
        } finally { cn.close() }
    }

    fun describe(c: Context, d: UsbDevice): List<String> {
        val k = inspect(c, d) ?: return listOf(if (c.getSystemService(UsbManager::class.java).hasPermission(d)) "No usable 2-channel PCM format found" else "Allow USB access to read this DAC's abilities")
        val bits = k.alts.filter { it.pcm && it.ch == 2 }.map { it.bits }.distinct().sorted().joinToString(", ") { "$it" }
        val r = k.allRates()
        val sy = when (k.alts.firstOrNull { it.pcm && it.ch == 2 }?.sync) { 1 -> "asynchronous"; 2 -> "adaptive"; 3 -> "synchronous"; else -> "?" }
        return listOf(
            "USB Audio Class ${if (k.uac2) 2 else 1}, $sy",
            "Bit depths: $bits",
            "Sample rates: " + (if (r.isEmpty()) "unknown" else r.joinToString(", ") { if (it % 1000 == 0) "${it / 1000}" else "%.1f".format(it / 1000.0) } + " kHz"),
            "Hardware volume: " + if (k.fu != 0 && (k.volMaster || k.volPerCh)) "yes" else "no (the app uses digital volume)"
        )
    }

    /** Returns null on success, otherwise a message. Safe to call again with a new rate. */
    fun open(c: Context, hz: Int, needBits: Int): String? {
        val r = openCore(c, hz, needBits)
        if (r != null) note("Failed: $r")
        return r
    }

    @Synchronized
    private fun openCore(c: Context, hz: Int, needBits: Int): String? {
        app = c.applicationContext
        val um = c.getSystemService(UsbManager::class.java)
        val dev = find(c) ?: return "No USB DAC found"
        if (!um.hasPermission(dev)) return "No USB permission"
        if (con != null && rate == hz && Native.error() == 0) return null
        if (con != null && curDev != null && key(curDev!!) != key(dev)) close()
        if (con == null) {
            val cn = um.openDevice(dev) ?: return "Could not open ${dev.productName ?: "the DAC"}"
            val k = parse(cn.rawDescriptors)
            if (k == null) { cn.close(); return "This USB device has no 2-channel PCM playback format" }
            readClockRanges(cn, k)
            var acI: UsbInterface? = null
            for (n in 0 until dev.interfaceCount) { val f = dev.getInterface(n); if (f.id == k.ac && f.alternateSetting == 0) acI = f }
            val stream = k.alts.first { it.pcm && it.ch == 2 }.iface
            var i0: UsbInterface? = null; var i1: UsbInterface? = null
            for (n in 0 until dev.interfaceCount) {
                val f = dev.getInterface(n)
                if (f.id == stream && f.alternateSetting == 0) i0 = f
                if (f.id == stream && f.alternateSetting > 0 && i1 == null) i1 = f
            }
            if (i0 == null || i1 == null) { cn.close(); return "Unexpected USB layout" }
            if ((acI != null && !cn.claimInterface(acI, true)) || !cn.claimInterface(i1, true)) { cn.close(); return "Could not take the DAC from Android" }
            con = cn; ctl = acI; idle = i0; play = i1; curDev = dev; caps = k
            seen[key(dev)] = k
            name = dev.productName ?: "USB DAC"
            hwVolume = false
            val e = initVolume(cn, k)
            if (e != null) { close(); return e }
        } else {
            Native.stop()
            con!!.setInterface(idle)
        }
        val cn = con!!; val k = caps!!
        var speed = Native.speed(cn.fileDescriptor)
        if (speed <= 0) speed = if (k.uac2) 3 else 2
        note("USB speed code $speed, ${if (k.uac2) "UAC2" else "UAC1"}, clock ${k.clock}, volume unit ${k.fu}, ${k.alts.size} formats")
        fun pps(a: Alt) = if (speed >= 3) 8000 shr (a.interval - 1).coerceIn(0, 7) else 1000 shr (a.interval - 1).coerceIn(0, 7)
        val ok = k.alts.filter { a ->
            val p = max(1, pps(a))
            val maxFrames = ((hz.toLong() * 1002 / 1000 + p - 1) / p + 1).toInt()
            val eff = (a.maxPkt and 0x7FF) * (1 + ((a.maxPkt shr 11) and 3))
            a.pcm && a.ch == 2 && k.rateOk(a, hz) && maxFrames * 2 * a.subslot <= eff
        }
        if (ok.isEmpty()) { note("No format of this DAC fits $hz Hz"); close(); return "${if (hz % 1000 == 0) "${hz / 1000}" else "%.1f".format(hz / 1000.0)} kHz is not supported by this DAC" }
        // Always the DAC's widest format: 16-bit music is padded with zeros, which is still bit-for-bit the same sound
        val a = ok.maxWithOrNull(compareBy({ it.bits }, { it.subslot }))!!
        note("Using ${a.bits}-bit format (alt ${a.alt}), endpoint 0x%02x, ${pps(a)} packets per second, $hz Hz".format(a.ep))
        reduced = a.bits < needBits
        bitsUsed = a.bits; bitsNeed = needBits
        syncText = when (a.sync) { 1 -> if (a.fbEp != 0) "async, feedback" else "async"; 2 -> "adaptive"; 3 -> "synchronous"; else -> "" }
        if (k.uac2) {
            val idx = (k.clock shl 8) or k.ac
            val b = byteArrayOf(hz.toByte(), (hz shr 8).toByte(), (hz shr 16).toByte(), (hz shr 24).toByte())
            if (cn.controlTransfer(0x21, 1, 0x0100, idx, b, 4, 500) != 4) { close(); return "DAC refused $hz Hz" }
            val got = ctrlIn(cn, 1, 0x0100, idx, 4)
            if (got != null && u32(got, 0) != hz) { close(); return "DAC is at ${u32(got, 0)} Hz, not $hz Hz" }
        } else {
            val b = byteArrayOf(hz.toByte(), (hz shr 8).toByte(), (hz shr 16).toByte())
            cn.controlTransfer(0x22, 1, 0x0100, a.ep, b, 3, 500)
            val got = ByteArray(3)
            if (cn.controlTransfer(0xA2, 1, 0x0100, a.ep, got, 3, 500) == 3 && u24(got, 0) != hz && !(a.rates.size == 1 && !a.continuous)) { close(); return "DAC is at ${u24(got, 0)} Hz, not $hz Hz" }
        }
        var target: UsbInterface? = null
        for (n in 0 until curDev!!.interfaceCount) { val f = curDev!!.getInterface(n); if (f.id == a.iface && f.alternateSetting == a.alt) target = f }
        if (target == null || !cn.setInterface(target)) { close(); return "Could not start the USB stream" }
        val fbep = if (a.sync == 1) a.fbEp else 0
        if (Native.start(cn.fileDescriptor, hz, a.ep, max(1, pps(a)), a.subslot, fbep) != 0) { close(); return "Could not start the USB driver" }
        // The USB pump runs on a Java thread so Android gives it real audio priority and keeps it on a fast core
        kotlin.concurrent.thread(name = "usb-audio", isDaemon = true) {
            try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) } catch (_: Throwable) {}
            Native.run()
        }
        rate = hz
        note("Direct USB is running. Hardware volume: ${if (hwVolume) "yes" else "no (digital)"}")
        return null
    }

    private var bitsNeed = 0

    /** Sets a quiet, verified level before any sound. Without a hardware control the app lowers the level digitally instead. */
    private fun initVolume(cn: UsbDeviceConnection, k: Caps): String? {
        volChs = if (k.fu != 0 && k.volPerCh) intArrayOf(1, 2) else if (k.fu != 0 && k.volMaster) intArrayOf(0) else intArrayOf()
        if (volChs.isEmpty()) { hwVolume = false; return null }
        val ch = volChs[0]; val idx = (k.fu shl 8) or k.ac; val v = (2 shl 8) or ch
        if (k.uac2) {
            val r = ctrlIn(cn, 2, v, idx, 8) ?: return "Can't read DAC volume, refusing for safety"
            vMin = s16(r, 2); vMax = min(s16(r, 4), 0)
        } else {
            val mn = ctrlIn(cn, 0x82, v, idx, 2); val mx = ctrlIn(cn, 0x83, v, idx, 2)
            if (mn == null || mx == null) return "Can't read DAC volume, refusing for safety"
            vMin = s16(mn, 0); vMax = min(s16(mx, 0), 0)
        }
        hwVolume = true
        if (!applyVolume(volume)) return "Can't set DAC volume, refusing for safety"
        return null
    }

    private fun target(f: Float): Int {
        val lo = max(vMin, vMax - 60 * 256)
        return (lo + (vMax - lo) * f.coerceIn(0f, 1f)).roundToInt()
    }

    @Synchronized
    fun applyVolume(f: Float): Boolean {
        val cn = con ?: return false
        val k = caps ?: return false
        if (!hwVolume) return true
        val v = target(f)
        val b = byteArrayOf(v.toByte(), (v shr 8).toByte())
        val idx = (k.fu shl 8) or k.ac
        for (ch in volChs) if (cn.controlTransfer(0x21, 1, (2 shl 8) or ch, idx, b, 2, 500) != 2) return false
        val back = ctrlIn(cn, 1, (2 shl 8) or volChs[0], idx, 2) ?: return false
        return s16(back, 0) <= v + 256
    }

    /** Digital level for DACs with no hardware volume. 1.0 means untouched. */
    fun softGain(): Double = if (con != null && !hwVolume) 10.0.pow(((volume - 1f) * 60.0) / 20.0) else 1.0

    fun dbText(f: Float): String =
        if (con != null && !hwVolume) "%.0f dB (digital)".format((f - 1f) * 60.0) else "%.0f dB".format(target(f) / 256.0)

    @Synchronized
    fun close() {
        Native.stop()
        val cn = con ?: return
        try { cn.setInterface(idle) } catch (_: Throwable) {}
        try { cn.releaseInterface(play); ctl?.let { cn.releaseInterface(it) } } catch (_: Throwable) {}
        try { Native.reattach(cn.fileDescriptor) } catch (_: Throwable) {}
        cn.close()
        con = null; rate = 0; curDev = null; caps = null; bitsNeed = 0; reduced = false
    }
}
