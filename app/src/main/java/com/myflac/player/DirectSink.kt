@file:OptIn(androidx.media3.common.util.UnstableApi::class)
package com.myflac.player

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackParameters
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.pow

/** Sends decoded PCM straight to the USB DAC (our own driver) when Direct USB is on, otherwise behaves like the normal Android sink. */
class DirectSink(private val ctx: Context, base: AudioSink) : ForwardingAudioSink(base) {
    companion object {
        @Volatile var clips = 0L
        /** True while the tempo changer sits in the Direct USB path, so output is not bit-perfect. */
        @Volatile var stretching = false
    }
    private var direct = false
    private var enc = C.ENCODING_PCM_16BIT
    private var ch = 2
    private var hz = 0
    private var fmt: Format? = null
    private var playing = false
    private var havePts = false
    private var anchorUs = 0L
    private var anchorOut = 0L
    private var spd = 1.0
    private var reqSpeed = 1f
    private var written = 0L
    private var ended = false
    private var ramp = 0
    private var dspVer = -1
    private var rgCur = 1.0
    private val dsp = Dsp()
    private val bass = BassDsp()
    private var bassVer = -1
    private val tmp = IntArray(2 * 2048)

    private fun wantDirect() = Engine.directWanted && Usb.ready(ctx)

    override fun getFormatSupport(format: Format): Int =
        if (format.pcmEncoding == C.ENCODING_PCM_FLOAT && !wantDirect()) AudioSink.SINK_FORMAT_SUPPORTED_WITH_TRANSCODING
        else super.getFormatSupport(format)

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) { reqSpeed = playbackParameters.speed; applySpeed() }
    override fun getPlaybackParameters(): PlaybackParameters = PlaybackParameters(reqSpeed)

    /** Direct USB does its own pitch-keeping tempo change; the normal Android path uses ExoPlayer's. */
    private fun applySpeed() { super.setPlaybackParameters(if (direct) PlaybackParameters.DEFAULT else PlaybackParameters(reqSpeed, 1f)) }

    private fun needBits(e: Int) = when (e) { C.ENCODING_PCM_16BIT -> 16; C.ENCODING_PCM_24BIT -> 24; C.ENCODING_PCM_32BIT -> 32; else -> 24 }

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        val e = inputFormat.pcmEncoding
        val ok = wantDirect() && inputFormat.channelCount in 1..2 && inputFormat.sampleRate in 8000..768000 &&
            (e == C.ENCODING_PCM_16BIT || e == C.ENCODING_PCM_24BIT || e == C.ENCODING_PCM_32BIT || e == C.ENCODING_PCM_FLOAT)
        if (direct && !ok) { Usb.close(); direct = false; Engine.postDirectInfo(null) }
        stretching = false
        if (ok) {
            // Processed audio goes out in a 24 or 32-bit slot so it is not cut back to 16 bits
            val processed = Sound.chain.active || Bass.on || Engine.rgMode != 0 || Engine.speed != 1f || Engine.appGainDb != 0f
            val err = Usb.open(ctx, inputFormat.sampleRate, if (processed) maxOf(needBits(e), 24) else needBits(e))
            if (err == null) {
                direct = true; fmt = inputFormat; enc = e; ch = inputFormat.channelCount; hz = inputFormat.sampleRate
                havePts = false; written = 0; ended = false; ramp = 2048; dspVer = -1; dsp.off(); bassVer = -1; bass.off(); bass.prepare(hz); clips = 0
                rgCur = 10.0.pow(Engine.rgNow / 20) * Usb.softGain() * Engine.appGain
                spd = 1.0; Native.stretchStart(hz)
                Native.pause(!playing)
                val bits = when (e) { C.ENCODING_PCM_16BIT -> "16-bit"; C.ENCODING_PCM_24BIT -> "24-bit"; C.ENCODING_PCM_32BIT -> "32-bit"; else -> "24-bit+" }
                val note = if (Usb.reduced) "  ·  reduced to ${Usb.bitsUsed}-bit" else ""
                Engine.postDirectInfo("DIRECT USB  ·  $bits / ${hz / 1000.0} kHz  ·  ${Usb.name}$note")
                applySpeed()
                return
            }
            direct = false
            Engine.postDirectInfo(null)
            Engine.notify("Direct USB: $err. Using Android output for this song.")
        }
        applySpeed()
        super.configure(inputFormat, specifiedBufferSize, outputChannels)
    }

    override fun play() { playing = true; if (direct) Native.pause(false); super.play() }
    override fun pause() { playing = false; if (direct) Native.pause(true); super.pause() }

    override fun flush() {
        if (direct) {
            Native.flush(); Native.stretchClear(); havePts = false; written = 0; ended = false; ramp = 2048; dspVer = -1; bassVer = -1; dsp.clear(); bass.clear()
            if (reqSpeed == 1f) stretching = false
        }
        super.flush()
    }

    override fun reset() {
        if (direct) { Usb.close(); direct = false; stretching = false; Engine.postDirectInfo(null) }
        super.reset()
    }

    override fun release() {
        if (direct) { Usb.close(); direct = false; stretching = false; Engine.postDirectInfo(null) }
        super.release()
    }

    override fun playToEndOfStream() { if (direct) { if (stretching) Native.stretchFlush(); ended = true } else super.playToEndOfStream() }
    override fun isEnded(): Boolean {
        if (!direct) return super.isEnded()
        if (ended) drain()
        return ended && Native.pending() == 0 && Native.stretchAvail() == 0
    }
    override fun hasPendingData() = if (direct) Native.pending() > 0 || Native.stretchAvail() > 0 else super.hasPendingData()

    private fun outPlayed() = (written - Native.pending()).coerceAtLeast(0)

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        if (!direct) return super.getCurrentPositionUs(sourceEnded)
        if (!havePts) return AudioSink.CURRENT_POSITION_NOT_SET
        return anchorUs + ((outPlayed() - anchorOut) * spd * 1_000_000.0 / hz).toLong()
    }

    private fun fail(msg: String): Nothing {
        val f = fmt!!
        Usb.close(); direct = false; stretching = false
        Engine.directBroken(msg)
        throw AudioSink.WriteException(0, f, false)
    }

    private fun setupDsp() {
        val c = Sound.chain
        if (!c.active) dsp.off() else dsp.setup(hz, c.filters, c.preDb, c.l, c.r, c.cross)
    }

    private fun q(d: Double): Int {
        val x = Math.rint(d * 2147483648.0)
        if (x > 2147483647.0) { clips++; return Int.MAX_VALUE }
        if (x < -2147483648.0) { clips++; return Int.MIN_VALUE }
        return x.toInt()
    }

    private fun readSample(b: ByteBuffer): Int = when (enc) {
        C.ENCODING_PCM_16BIT -> b.getShort().toInt() shl 16
        C.ENCODING_PCM_24BIT -> {
            val lo = b.get().toInt() and 255; val mid = b.get().toInt() and 255; val hi = b.get().toInt()
            (lo or (mid shl 8) or (hi shl 16)) shl 8
        }
        C.ENCODING_PCM_32BIT -> b.getInt()
        else -> Math.rint(b.getFloat().toDouble() * 2147483648.0).coerceIn(-2147483648.0, 2147483647.0).toInt()
    }

    /** Reads n frames, applies the optional processing chain and leaves left-justified 32-bit stereo in [tmp]. */
    private fun convert(buffer: ByteBuffer, n: Int, rgTarget: Double) {
        for (i in 0 until n) {
            val v0 = readSample(buffer)
            val v1 = if (ch == 2) readSample(buffer) else v0
            if (dsp.active || bass.active || ramp > 0 || rgCur != 1.0 || rgTarget != 1.0) {
                var d0 = v0 / 2147483648.0; var d1 = v1 / 2147483648.0
                if (dsp.active) { d0 = dsp.run(d0, 0); d1 = dsp.run(d1, 1) }
                if (bass.active) { bass.process(d0, d1); d0 = bass.outL; d1 = bass.outR }
                if (dsp.active) { dsp.crossfeed(d0, d1); d0 = dsp.outL; d1 = dsp.outR }
                rgCur += (rgTarget - rgCur) * 0.0005
                if (Math.abs(rgTarget - rgCur) < 1e-6) rgCur = rgTarget
                var g = rgCur
                if (ramp > 0) { g *= (2048 - ramp) / 2048.0; ramp-- }
                d0 *= g; d1 *= g
                if (dsp.active || bass.active || rgTarget > 1.0 || rgCur > 1.0) { bass.limit(d0, d1); d0 = bass.outL; d1 = bass.outR }
                tmp[2 * i] = q(d0); tmp[2 * i + 1] = q(d1)
            } else { tmp[2 * i] = v0; tmp[2 * i + 1] = v1 }
        }
    }

    /** Moves tempo-changed audio into the USB ring. False when the ring is full. */
    private fun drain(): Boolean {
        while (true) {
            val a = Native.stretchAvail()
            if (a <= 0) return true
            val free = Native.free()
            if (free <= 0) return false
            val got = Native.stretchPull(tmp, min(min(a, free), 2048))
            val w = Native.write(tmp, 0, got)
            written += w
            if (w < got) return false
        }
    }

    private fun changeSpeed(s: Double) {
        if (havePts) { val p = anchorUs + ((outPlayed() - anchorOut) * spd * 1_000_000.0 / hz).toLong(); anchorOut = outPlayed(); anchorUs = p }
        spd = s
        Native.stretchSpeed(s)
        if (s != 1.0) stretching = true
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (!direct) return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        if (Native.error() != 0) fail("USB error " + Native.error() + ". Direct USB turned off.")
        if (!havePts) { anchorUs = presentationTimeUs; anchorOut = 0; written = 0; havePts = true; spd = 1.0; Native.stretchSpeed(1.0) }
        if (dspVer != Sound.version) { dspVer = Sound.version; setupDsp() }
        if (bassVer != Bass.version) { bassVer = Bass.version; bass.setup(hz, Bass.chain) }
        if (reqSpeed.toDouble() != spd) changeSpeed(reqSpeed.toDouble())
        val rgTarget = 10.0.pow(Engine.rgNow / 20) * Usb.softGain() * Engine.appGain
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        val bps = when (enc) { C.ENCODING_PCM_16BIT -> 2; C.ENCODING_PCM_24BIT -> 3; else -> 4 }
        val frameBytes = bps * ch
        if (stretching) {
            while (true) {
                if (!drain()) return false
                if (buffer.remaining() < frameBytes) { buffer.position(buffer.limit()); return true }
                val n = min(buffer.remaining() / frameBytes, 2048)
                convert(buffer, n, rgTarget)
                Native.stretchPush(tmp, n)
            }
        }
        while (buffer.remaining() >= frameBytes) {
            val free = Native.free()
            if (free <= 0) return false
            val n = min(min(free, buffer.remaining() / frameBytes), 2048)
            convert(buffer, n, rgTarget)
            val w = Native.write(tmp, 0, n)
            written += w
            if (w < n) { buffer.position(buffer.position() - (n - w) * frameBytes); return false }
        }
        buffer.position(buffer.limit())
        return true
    }
}
