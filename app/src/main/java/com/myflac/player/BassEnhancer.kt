package com.myflac.player

import android.content.Context
import androidx.compose.runtime.*
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.*

/** Independent low-frequency enhancer. Settings, presets and persistence live here; the per-stream processor is [BassDsp]. */
object Bass {
    class Chain(
        val on: Boolean, val mode: Int, val intensity: Double, val freq: Double,
        val filters: List<DoubleArray>, val compDb: Double, val mix: Double, val lpHz: Double
    )
    class Preset(val name: String, val mode: Int, val intensity: Int, val freq: Int, val q: Float, val g: List<Float>, val sub: Float, val mid: Float)

    val modeNames = listOf("Natural Bass", "Harmonic Bass", "Punch Bass")
    val rangeNames = listOf("20-35 Hz", "35-45 Hz", "45-60 Hz", "60-80 Hz", "80-100 Hz", "100-150 Hz")
    private val centers = doubleArrayOf(26.0, 40.0, 52.0, 69.0, 89.0, 122.0)

    val builtIn = listOf(
        Preset("Deep Sub-Bass", 0, 65, 40, 0.7f, listOf(3f, 3f, 1f, 0f, 0f, 0f), 0f, 0f),
        Preset("Natural Warm Bass", 0, 40, 80, 0.8f, listOf(0f, 0f, 1f, 2f, 1f, 0f), 0f, 0f),
        Preset("Punchy Bass", 2, 60, 80, 1.2f, listOf(0f, 0f, 0f, 1f, 2f, 0f), 0f, 0f),
        Preset("Balanced Bass", 0, 30, 60, 0.8f, listOf(0f, 0f, 0f, 0f, 0f, 0f), 0f, 0f)
    )

    var on by mutableStateOf(false)
    var mode by mutableStateOf(0)
    var intensity by mutableStateOf(0)
    var freq by mutableStateOf(60)
    var q by mutableStateOf(0.8f)
    var gains by mutableStateOf(List(6) { 0f })
    var sub by mutableStateOf(0f)
    var mid by mutableStateOf(0f)
    var presetName by mutableStateOf("Custom")
    var userPresets by mutableStateOf(listOf<Preset>())
    var headroomDb by mutableStateOf(0.0)

    @Volatile var chain = Chain(false, 0, 0.0, 60.0, emptyList(), 0.0, 0.0, 60.0)
    @Volatile var version = 0
    @Volatile var limited = 0L
    var onChanged: () -> Unit = {}
    private lateinit var ctx: Context

    /** True only while the processor really runs on the audio (Direct USB path). */
    fun running() = on && Engine.directReady

    private fun response(fs: List<DoubleArray>, hz: Double): Double {
        val rate = 48000.0
        var re = 1.0; var im = 0.0
        val w = 2 * PI * hz / rate
        val c1 = cos(w); val s1 = sin(w); val c2 = cos(2 * w); val s2 = sin(2 * w)
        var mag = 0.0
        for (p in fs) {
            val a = 10.0.pow(p[2] / 40); val w0 = 2 * PI * p[1] / rate; val al = sin(w0) / (2 * p[3]); val cs = cos(w0)
            val b0 = 1 + al * a; val b1 = -2 * cs; val b2 = 1 - al * a; val a0 = 1 + al / a; val a1 = -2 * cs; val a2 = 1 - al / a
            val nr = b0 + b1 * c1 + b2 * c2; val ni = -(b1 * s1 + b2 * s2)
            val dr = a0 + a1 * c1 + a2 * c2; val di = -(a1 * s1 + a2 * s2)
            mag += 10 * log10((nr * nr + ni * ni) / (dr * dr + di * di))
        }
        return mag
    }

    private fun recompute() {
        val i = intensity / 100.0
        val f = ArrayList<DoubleArray>()
        when (mode) {
            0 -> if (intensity > 0) f.add(doubleArrayOf(1.0, freq.toDouble(), i * 8.0, q.toDouble()))
            2 -> if (intensity > 0) f.add(doubleArrayOf(1.0, freq.toDouble().coerceIn(50.0, 120.0), i * 6.0, q.toDouble()))
        }
        for (k in 0 until 6) {
            val g = gains[k] + (if (k < 3) sub else mid)
            if (abs(g) >= 0.05f) f.add(doubleArrayOf(1.0, centers[k], g.toDouble(), 1.4))
        }
        var peak = 0.0
        if (f.isNotEmpty()) { var h = 10.0; while (h < 20000) { peak = max(peak, response(f, h)); h *= 1.04 } }
        var comp = -max(0.0, peak)
        val mix = if (mode == 1) i * 0.35 else 0.0
        if (mode == 1) comp -= 20 * log10(1 + mix * 0.6)
        if (mode == 2) comp -= 20 * log10(1 + 0.25 * i)
        headroomDb = -comp
        chain = Chain(on, mode, i, freq.toDouble(), f, comp, mix, 500.0)
        version++
    }

    private fun changed() { presetName = "Custom"; recompute(); save(); onChanged() }
    fun useOn(v: Boolean) { on = v; recompute(); save(); onChanged() }
    fun putMode(v: Int) { mode = v; changed() }
    fun putIntensity(v: Int) { intensity = v.coerceIn(0, 100); changed() }
    fun putFreq(v: Int) { freq = v.coerceIn(20, 100); changed() }
    fun putQ(v: Float) { q = v.coerceIn(0.3f, 2.5f); changed() }
    fun putGain(i: Int, v: Float) { gains = gains.toMutableList().also { it[i] = v }; changed() }
    fun putSub(v: Float) { sub = v; changed() }
    fun putMid(v: Float) { mid = v; changed() }

    fun apply(p: Preset) {
        mode = p.mode; intensity = p.intensity; freq = p.freq; q = p.q; gains = p.g; sub = p.sub; mid = p.mid
        on = true; presetName = p.name; recompute(); save(); onChanged()
    }
    fun reset() {
        mode = 0; intensity = 0; freq = 60; q = 0.8f; gains = List(6) { 0f }; sub = 0f; mid = 0f
        presetName = "Custom"; recompute(); save(); onChanged()
    }
    fun savePreset(n: String) {
        if (n.isBlank()) return
        val p = Preset(n.trim(), mode, intensity, freq, q, gains, sub, mid)
        userPresets = userPresets.filter { it.name != p.name } + p; presetName = p.name; save()
    }
    fun deletePreset(n: String) { userPresets = userPresets.filter { it.name != n }; save() }

    private fun pj(p: Preset) = JSONObject().put("n", p.name).put("m", p.mode).put("i", p.intensity).put("f", p.freq).put("q", p.q.toDouble())
        .put("g", JSONArray(p.g.map { it.toDouble() })).put("s", p.sub.toDouble()).put("d", p.mid.toDouble())
    private fun pf(o: JSONObject) = Preset(o.getString("n"), o.getInt("m"), o.getInt("i"), o.getInt("f"), o.getDouble("q").toFloat(),
        o.getJSONArray("g").let { a -> (0 until a.length()).map { a.getDouble(it).toFloat() } }, o.getDouble("s").toFloat(), o.getDouble("d").toFloat())

    private fun save() {
        try {
            val o = JSONObject().put("on", on).put("mode", mode).put("i", intensity).put("f", freq).put("q", q.toDouble())
                .put("g", JSONArray(gains.map { it.toDouble() })).put("s", sub.toDouble()).put("d", mid.toDouble()).put("name", presetName)
            val up = JSONArray(); userPresets.forEach { up.put(pj(it)) }; o.put("user", up)
            ctx.getSharedPreferences("bass2", 0).edit().putString("state", o.toString()).apply()
        } catch (_: Exception) {}
    }

    fun init(c: Context) {
        ctx = c.applicationContext
        try {
            val s = ctx.getSharedPreferences("bass2", 0).getString("state", null)
            if (s != null) {
                val o = JSONObject(s)
                on = o.optBoolean("on", false); mode = o.optInt("mode", 0).coerceIn(0, 2); intensity = o.optInt("i", 0).coerceIn(0, 100)
                freq = o.optInt("f", 60).coerceIn(20, 100); q = o.optDouble("q", 0.8).toFloat().coerceIn(0.3f, 2.5f)
                o.optJSONArray("g")?.let { a -> if (a.length() == 6) gains = (0 until 6).map { a.getDouble(it).toFloat() } }
                sub = o.optDouble("s", 0.0).toFloat(); mid = o.optDouble("d", 0.0).toFloat(); presetName = o.optString("name", "Custom")
                o.optJSONArray("user")?.let { a -> userPresets = (0 until a.length()).map { pf(a.getJSONObject(it)) } }
            }
        } catch (_: Exception) {}
        recompute()
    }
}

/** Second-order Butterworth-style low/high-pass section (RBJ), one channel of state. */
private class Bq(val high: Boolean) {
    var b0 = 1.0; var b1 = 0.0; var b2 = 0.0; var a1 = 0.0; var a2 = 0.0; var z1 = 0.0; var z2 = 0.0
    fun set(rate: Int, hz: Double) {
        val w = 2 * PI * min(hz, rate * 0.45) / rate; val cs = cos(w); val al = sin(w) / (2 * 0.7071)
        val a0 = 1 + al
        if (high) { b0 = (1 + cs) / 2 / a0; b1 = -(1 + cs) / a0; b2 = b0 } else { b0 = (1 - cs) / 2 / a0; b1 = (1 - cs) / a0; b2 = b0 }
        a1 = -2 * cs / a0; a2 = (1 - al) / a0
    }
    fun run(x: Double): Double { val y = b0 * x + z1; z1 = b1 * x - a1 * y + z2; z2 = b2 * x - a2 * y; return y }
    fun clear() { z1 = 0.0; z2 = 0.0 }
}

/**
 * Per-stream processor: parametric low-frequency EQ (reuses [Dsp] biquads), optional harmonic or punch path, then a peak limiter.
 * Harmonics are made from a mono sum of content below ~150 Hz only, so the saturator cannot alias at 44.1 kHz or above and no oversampling is needed.
 * The same enhancement is added to both channels, so the stereo image and the side signal (L-R) are left untouched.
 */
class BassDsp {
    var active = false; private set
    var outL = 0.0; private set
    var outR = 0.0; private set
    private val eq = Dsp()
    private var mode = 0; private var mix = 0.0; private var inten = 0.0
    private val lp1 = Bq(false); private val lp2 = Bq(false); private val hp = Bq(true); private val hpo = Bq(false)
    private val pl = Bq(false); private val pl2 = Bq(false)
    private var fast = 0.0; private var slow = 0.0; private var af = 0.0; private var asl = 0.0
    private var g = 1.0; private var rel = 0.0
    private val ceil = 0.97

    fun prepare(rate: Int) { rel = 1 - exp(-1 / (0.06 * rate)); g = 1.0 }
    fun off() { active = false; eq.off() }
    fun clear() { eq.clear(); listOf(lp1, lp2, hp, hpo, pl, pl2).forEach { it.clear() }; fast = 0.0; slow = 0.0; g = 1.0 }

    fun setup(rate: Int, c: Bass.Chain) {
        if (!c.on) { off(); return }
        eq.setup(rate, c.filters, c.compDb, 1.0, 1.0, 0)
        mode = c.mode; mix = c.mix; inten = c.intensity
        lp1.set(rate, c.freq * 1.5 + 30); lp2.set(rate, c.freq * 1.5 + 30)
        hp.set(rate, c.freq * 1.6); hpo.set(rate, c.lpHz)
        pl.set(rate, 120.0); pl2.set(rate, 120.0)
        af = 1 - exp(-1 / (0.005 * rate)); asl = 1 - exp(-1 / (0.08 * rate)); rel = 1 - exp(-1 / (0.06 * rate))
        active = true
    }

    fun process(l0: Double, r0: Double) {
        var l = eq.run(l0, 0); var r = eq.run(r0, 1)
        val m = (l0 + r0) * 0.5
        when (mode) {
            1 -> if (mix > 0) {
                val lo = lp2.run(lp1.run(m))
                val s = tanh(3.0 * lo + 0.2) - tanh(0.2)
                val h = hpo.run(hp.run(s)) * mix
                l += h; r += h
            }
            2 -> if (inten > 0) {
                val lo = pl2.run(pl.run(m))
                val a = abs(lo)
                fast += (a - fast) * af; slow += (a - slow) * asl
                val t = (fast / (slow + 1e-6) - 1).coerceIn(0.0, 1.0)
                val add = lo * t * inten * 0.5
                l += add; r += add
            }
        }
        outL = l; outR = r
    }

    /** Peak protection with instant attack and 60 ms release. No lookahead, so it adds no delay. */
    fun limit(l: Double, r: Double) {
        val p = max(abs(l), abs(r))
        if (p * g > ceil) { g = ceil / p; Bass.limited++ } else g += (1 - g) * rel
        outL = l * g; outR = r * g
    }
}
