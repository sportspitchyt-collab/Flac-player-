@file:OptIn(androidx.media3.common.util.UnstableApi::class)
package com.myflac.player

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.rint

/** Sends decoded PCM straight to the USB DAC (our own driver) when Direct USB is on, otherwise behaves like the normal Android sink. */
class DirectSink(private val ctx: Context, base: AudioSink) : ForwardingAudioSink(base) {
    private var direct = false
    private var enc = C.ENCODING_PCM_16BIT
    private var ch = 2
    private var hz = 0
    private var fmt: Format? = null
    private var playing = false
    private var havePts = false
    private var basePts = 0L
    private var written = 0L
    private var ended = false
    private var ramp = 0
    private var dspVer = -1
    private val dsp = Dsp()
    private val tmp = IntArray(2 * 2048)

    private fun wantDirect() = Engine.directWanted && Usb.ready(ctx)

    override fun getFormatSupport(format: Format): Int =
        if (format.pcmEncoding == C.ENCODING_PCM_FLOAT && !wantDirect()) AudioSink.SINK_FORMAT_SUPPORTED_WITH_TRANSCODING
        else super.getFormatSupport(format)

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        val e = inputFormat.pcmEncoding
        val ok = wantDirect() && inputFormat.channelCount in 1..2 && inputFormat.sampleRate in 8000..384000 &&
            (e == C.ENCODING_PCM_16BIT || e == C.ENCODING_PCM_24BIT || e == C.ENCODING_PCM_32BIT || e == C.ENCODING_PCM_FLOAT)
        if (direct && !ok) { Usb.close(); direct = false; Engine.setDirectInfo(null) }
        if (ok) {
            val err = Usb.open(ctx, inputFormat.sampleRate)
            if (err == null) {
                direct = true; fmt = inputFormat; enc = e; ch = inputFormat.channelCount; hz = inputFormat.sampleRate
                havePts = false; written = 0; ended = false; ramp = 2048; dspVer = -1
                Native.pause(!playing)
                val bits = when (e) { C.ENCODING_PCM_16BIT -> "16-bit"; C.ENCODING_PCM_24BIT -> "24-bit"; C.ENCODING_PCM_32BIT -> "32-bit"; else -> "24-bit+" }
                Engine.setDirectInfo("DIRECT USB  ·  $bits / ${hz / 1000.0} kHz  ·  ${Usb.name}")
                return
            }
            direct = false
            Engine.setDirectInfo(null)
            Engine.notify("Direct USB failed: $err. Using Android output.")
        }
        super.configure(inputFormat, specifiedBufferSize, outputChannels)
    }

    override fun play() { playing = true; if (direct) Native.pause(false); super.play() }
    override fun pause() { playing = false; if (direct) Native.pause(true); super.pause() }

    override fun flush() {
        if (direct) { Native.flush(); havePts = false; written = 0; ended = false; ramp = 2048; dspVer = -1 }
        super.flush()
    }

    override fun reset() {
        if (direct) { Usb.close(); direct = false; Engine.setDirectInfo(null) }
        super.reset()
    }

    override fun release() {
        if (direct) { Usb.close(); direct = false; Engine.setDirectInfo(null) }
        super.release()
    }

    override fun playToEndOfStream() { if (direct) ended = true else super.playToEndOfStream() }
    override fun isEnded() = if (direct) ended && Native.pending() == 0 else super.isEnded()
    override fun hasPendingData() = if (direct) Native.pending() > 0 else super.hasPendingData()

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        if (!direct) return super.getCurrentPositionUs(sourceEnded)
        if (!havePts) return AudioSink.CURRENT_POSITION_NOT_SET
        return basePts + (written - Native.pending()).coerceAtLeast(0) * 1_000_000L / hz
    }

    private fun fail(msg: String): Nothing {
        val f = fmt!!
        Usb.close(); direct = false
        Engine.directBroken(msg)
        throw AudioSink.WriteException(0, f, false)
    }

    private fun setupDsp() {
        val fs = Engine.activeFilters(); val pre = Engine.activePreamp()
        if (Engine.eq == 0 || (fs.isEmpty() && pre == 0.0)) dsp.off() else dsp.setup(hz, fs, pre)
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (!direct) return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        if (Native.error() != 0) fail("USB error " + Native.error() + ". Direct USB turned off.")
        if (!havePts) { basePts = presentationTimeUs; written = 0; havePts = true }
        if (dspVer != Engine.dspVersion) { dspVer = Engine.dspVersion; setupDsp() }
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        val bps = when (enc) { C.ENCODING_PCM_16BIT -> 2; C.ENCODING_PCM_24BIT -> 3; else -> 4 }
        val frameBytes = bps * ch
        while (buffer.remaining() >= frameBytes) {
            val free = Native.free()
            if (free <= 0) return false
            val n = min(min(free, buffer.remaining() / frameBytes), 2048)
            for (i in 0 until n) {
                for (c in 0 until ch) {
                    var v = when (enc) {
                        C.ENCODING_PCM_16BIT -> buffer.getShort().toInt() shl 16
                        C.ENCODING_PCM_24BIT -> {
                            val lo = buffer.get().toInt() and 255; val mid = buffer.get().toInt() and 255; val hi = buffer.get().toInt()
                            (lo or (mid shl 8) or (hi shl 16)) shl 8
                        }
                        C.ENCODING_PCM_32BIT -> buffer.getInt()
                        else -> rint(buffer.getFloat().toDouble() * 2147483648.0).coerceIn(-2147483648.0, 2147483647.0).toInt()
                    }
                    if (dsp.active || ramp > 0) {
                        var d = v / 2147483648.0
                        if (dsp.active) d = dsp.run(d, c)
                        if (ramp > 0) d *= (2048 - ramp) / 2048.0
                        v = rint(d * 2147483648.0).coerceIn(-2147483648.0, 2147483647.0).toInt()
                    }
                    tmp[2 * i + c] = v
                }
                if (ch == 1) tmp[2 * i + 1] = tmp[2 * i]
                if (ramp > 0) ramp--
            }
            val w = Native.write(tmp, 0, n)
            written += w
            if (w < n) { buffer.position(buffer.position() - (n - w) * frameBytes); return false }
        }
        buffer.position(buffer.limit())
        return true
    }
}
