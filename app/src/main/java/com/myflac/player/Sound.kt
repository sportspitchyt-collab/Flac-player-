package com.myflac.player

import android.content.Context
import androidx.compose.runtime.*
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.*

/** type 0 = low shelf, 1 = peaking, 2 = high shelf */
data class Band(val type: Int, val hz: Float, val gain: Float, val q: Float)

class Chain(val filters: List<DoubleArray>, val preDb: Double, val l: Double, val r: Double, val active: Boolean, val cross: Int = 0)

object Sound {
    private lateinit var ctx: Context
    private var started = false
    val fixedHz = floatArrayOf(31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)
    val bandNames = listOf("31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k")
    val profileNames = listOf("Harman Reference", "Deep Bass", "Powerful Bass", "Custom")

    var dspOn by mutableStateOf(false)
    var profile by mutableStateOf(0)
    var bass by mutableStateOf(0)
    var sub by mutableStateOf(0f)
    var mid by mutableStateOf(0f)
    var impact by mutableStateOf(0)
    var bassTrim by mutableStateOf(0f)
    var trebleTrim by mutableStateOf(0f)
    var preamp by mutableStateOf(0f)
    var balance by mutableStateOf(0f)
    var cross by mutableStateOf(0)
    var presetName by mutableStateOf("Harman Reference")
    var bands by mutableStateOf(flat())
    var userPresets by mutableStateOf(listOf<Pair<String, List<Band>>>())
    var dspActive by mutableStateOf(false)
    var headroomDb by mutableStateOf(0.0)
    @Volatile var chain = Chain(emptyList(), 0.0, 1.0, 1.0, false)
    @Volatile var version = 0
    var onChanged: () -> Unit = {}

    private fun flat() = fromGains(listOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f))
    private fun fromGains(g: List<Float>) = g.mapIndexed { i, x -> Band(1, fixedHz[i], x, 1.41f) }
    private fun m(t: Int, hz: Double, g: Double, q: Double) = Band(t, hz.toFloat(), g.toFloat(), q.toFloat())

    /** Generic starting points, not measurements. Kept moderate on purpose. */
    val presets: List<Pair<String, List<Band>>> = listOf(
        "Harman Reference" to flat(),
        "Bollywood" to fromGains(listOf(3f, 3f, 2f, 0f, 0f, 1f, 2f, 2f, 2f, 1f)),
        "Hindi Vocals" to fromGains(listOf(-1f, -1f, 0f, 1f, 2f, 3f, 3f, 2f, 1f, 0f)),
        "Urdu Ghazal" to fromGains(listOf(0f, 0f, 1f, 2f, 3f, 3f, 2f, 1f, 0f, -1f)),
        "Classical" to fromGains(listOf(1f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 2f, 2f)),
        "English Pop" to fromGains(listOf(2f, 2f, 1f, 0f, 0f, 1f, 2f, 2f, 2f, 1f)),
        "EDM" to fromGains(listOf(5f, 4f, 2f, 0f, -1f, 0f, 1f, 2f, 3f, 3f)),
        "Hip-Hop" to fromGains(listOf(5f, 5f, 3f, 1f, 0f, 0f, 1f, 1f, 2f, 1f)),
        "Acoustic" to fromGains(listOf(2f, 2f, 1f, 0f, 1f, 2f, 1f, 1f, 2f, 2f)),
        "Instrumental" to fromGains(listOf(1f, 0f, 0f, 0f, 0f, 1f, 1f, 2f, 2f, 2f)),
        "Castor AutoEq (Super Review)" to listOf(m(0,105.0,.5,.7), m(1,528.0,5.3,.55), m(1,144.0,-8.0,.37), m(1,324.0,3.7,1.46), m(1,1974.0,.8,2.19), m(2,10000.0,-1.1,.7), m(1,5224.0,-1.7,4.99), m(1,38.0,-.3,1.94), m(1,70.0,.3,2.0), m(1,6268.0,.9,6.0)),
        "Castor AutoEq (Harpo)" to listOf(m(0,105.0,-5.3,.7), m(1,146.0,-6.8,.51), m(1,556.0,4.1,.63), m(1,4493.0,2.6,1.83), m(1,297.0,2.5,1.41), m(2,10000.0,-2.5,.7), m(1,6799.0,2.1,5.25), m(1,2642.0,-1.5,3.74), m(1,38.0,-.3,2.02), m(1,2017.0,.5,4.27)),
        "Castor AutoEq (ToneDeafMonk)" to listOf(m(0,105.0,5.9,.7), m(1,63.0,-6.4,.34), m(1,344.0,5.1,.88), m(1,165.0,-3.0,.47), m(1,742.0,2.0,.87), m(2,10000.0,-2.8,.7), m(1,6580.0,2.3,6.0), m(1,5359.0,-1.6,5.4), m(1,3967.0,.9,4.08), m(1,2938.0,-.7,4.52)))

    /** 0% = 0 dB ... 100% = +6 dB. Every point on the requested table (20% = 1.2, 50% = 3.0, 75% = 4.5) lies on this line. */
    fun bassDb(percent: Int) = percent * 0.06

    fun gainAt(fs: List<DoubleArray>, hz: Double, fs0: Double = 48000.0): Double {
        var total = 0.0
        val w = 2 * PI * hz / fs0
        fun power(x: Double, y: Double, z: Double): Double {
            val re = x + y * cos(w) + z * cos(2 * w); val im = y * sin(w) + z * sin(2 * w)
            return re * re + im * im
        }
        for (p in fs) {
            val a = 10.0.pow(p[2] / 40); val w0 = 2 * PI * p[1] / fs0
            val cs = cos(w0); val al = sin(w0) / (2 * p[3]); val k = 2 * sqrt(a) * al
            total += if (p[0] == 1.0) 10 * log10(power(1 + al * a, -2 * cs, 1 - al * a) / power(1 + al / a, -2 * cs, 1 - al / a))
            else {
                val g = if (p[0] == 0.0) 1.0 else -1.0
                10 * log10(power(a * ((a + 1) - g * (a - 1) * cs + k), 2 * g * a * ((a - 1) - g * (a + 1) * cs), a * ((a + 1) - g * (a - 1) * cs - k)) /
                    power((a + 1) + g * (a - 1) * cs + k, -2 * g * ((a - 1) + g * (a + 1) * cs), (a + 1) + g * (a - 1) * cs - k))
            }
        }
        return total
    }

    private fun build(): List<DoubleArray> {
        val o = ArrayList<DoubleArray>()
        for (b in bands) if (b.gain != 0f) o.add(doubleArrayOf(b.type.toDouble(), b.hz.toDouble(), b.gain.toDouble(), b.q.toDouble()))
        val bd = bassDb(bass)
        if (bd > 0) o.add(doubleArrayOf(0.0, 80.0, bd, 0.7))
        if (sub != 0f) o.add(doubleArrayOf(1.0, 40.0, sub.toDouble(), 0.8))
        if (mid != 0f) o.add(doubleArrayOf(1.0, 100.0, mid.toDouble(), 0.9))
        if (impact > 0) o.add(doubleArrayOf(1.0, 60.0, impact * 0.04, 1.4))
        if (bassTrim != 0f) o.add(doubleArrayOf(0.0, 120.0, bassTrim.toDouble(), 0.7))
        if (trebleTrim != 0f) o.add(doubleArrayOf(2.0, 6000.0, trebleTrim.toDouble(), 0.7))
        return o
    }

    private fun recompute() {
        val f = build()
        var peak = 0.0
        if (f.isNotEmpty()) for (i in 0..160) peak = max(peak, gainAt(f, 20.0 * 1000.0.pow(i / 160.0)))
        headroomDb = peak
        val pre = preamp.toDouble() - peak
        val l = if (balance > 0) 1.0 - balance else 1.0
        val r = if (balance < 0) 1.0 + balance else 1.0
        val active = dspOn && (f.isNotEmpty() || preamp != 0f || balance != 0f || cross != 0)
        chain = if (!dspOn) Chain(emptyList(), 0.0, 1.0, 1.0, false) else Chain(f, pre, l, r, active, cross)
        dspActive = active
        version++
    }

    private fun changed(custom: Boolean = true) {
        if (custom) profile = 3
        recompute(); save(); onChanged()
    }

    fun useDsp(on: Boolean) { dspOn = on; recompute(); save(); onChanged() }
    fun putBass(p: Int) { bass = p.coerceIn(0, 100); dspOn = true; changed() }
    fun putSub(v: Float) { sub = v; dspOn = true; changed() }
    fun putMid(v: Float) { mid = v; dspOn = true; changed() }
    fun putImpact(v: Int) { impact = v; dspOn = true; changed() }
    fun putBassTrim(v: Float) { bassTrim = v; dspOn = true; changed() }
    fun putTrebleTrim(v: Float) { trebleTrim = v; dspOn = true; changed() }
    fun putPreamp(v: Float) { preamp = v; dspOn = true; changed(false) }
    fun putCross(v: Int) { cross = v; dspOn = true; changed(false) }
    fun putBalance(v: Float) { balance = v; dspOn = true; changed(false) }
    fun setBand(i: Int, b: Band) { bands = bands.toMutableList().also { it[i] = b }; presetName = "Custom EQ"; dspOn = true; changed(false) }
    fun applyBands(name: String, list: List<Band>) { bands = list; presetName = name; dspOn = true; changed(false) }

    fun applyProfile(i: Int) {
        when (i) {
            0 -> { bass = 0; sub = 0f; mid = 0f; impact = 0; bassTrim = 0f; bands = flat(); presetName = "Harman Reference" }
            1 -> { bass = 50; sub = 1.5f; mid = 0f; impact = 0; dspOn = true }
            2 -> { bass = 100; sub = 1f; mid = 1.5f; impact = 40; dspOn = true }
        }
        profile = i
        changed(false)
    }

    fun savePreset(name: String): Boolean {
        val n = name.trim()
        if (n.isEmpty() || presets.any { it.first == n }) return false
        userPresets = userPresets.filter { it.first != n } + (n to bands)
        presetName = n; save(); return true
    }
    fun deletePreset(name: String) { userPresets = userPresets.filter { it.first != name }; save() }
    fun resetAll() { dspOn = false; applyProfile(0); preamp = 0f; balance = 0f; trebleTrim = 0f; changed(false) }

    private fun bandsJson(l: List<Band>) = JSONArray().also { a -> l.forEach { a.put(JSONArray(listOf(it.type, it.hz.toDouble(), it.gain.toDouble(), it.q.toDouble()))) } }
    private fun bandsFrom(a: JSONArray) = (0 until a.length()).map { val x = a.getJSONArray(it); Band(x.getInt(0), x.getDouble(1).toFloat(), x.getDouble(2).toFloat(), x.getDouble(3).toFloat()) }

    private fun save() {
        try {
            val o = JSONObject().put("dspOn", dspOn).put("profile", profile).put("bass", bass).put("sub", sub.toDouble()).put("mid", mid.toDouble())
                .put("impact", impact).put("bassTrim", bassTrim.toDouble()).put("trebleTrim", trebleTrim.toDouble()).put("preamp", preamp.toDouble())
                .put("balance", balance.toDouble()).put("cross", cross).put("preset", presetName).put("bands", bandsJson(bands))
            val up = JSONArray(); userPresets.forEach { up.put(JSONObject().put("n", it.first).put("b", bandsJson(it.second))) }
            o.put("user", up)
            ctx.getSharedPreferences("sound", 0).edit().putString("state", o.toString()).apply()
        } catch (_: Exception) {}
    }

    fun exportJson(): String = ctx.getSharedPreferences("sound", 0).getString("state", "{}") ?: "{}"

    fun importJson(s: String): Boolean = try {
        val o = JSONObject(s)
        dspOn = o.optBoolean("dspOn", false); profile = o.optInt("profile", 3); bass = o.optInt("bass", 0).coerceIn(0, 100)
        sub = o.optDouble("sub", 0.0).toFloat(); mid = o.optDouble("mid", 0.0).toFloat(); impact = o.optInt("impact", 0)
        bassTrim = o.optDouble("bassTrim", 0.0).toFloat(); trebleTrim = o.optDouble("trebleTrim", 0.0).toFloat()
        preamp = o.optDouble("preamp", 0.0).toFloat(); balance = o.optDouble("balance", 0.0).toFloat(); cross = o.optInt("cross", 0)
        presetName = o.optString("preset", "Custom EQ")
        o.optJSONArray("bands")?.let { val b = bandsFrom(it); if (b.size == 10) bands = b }
        o.optJSONArray("user")?.let { a -> userPresets = (0 until a.length()).map { a.getJSONObject(it).let { j -> j.getString("n") to bandsFrom(j.getJSONArray("b")) } } }
        recompute(); save(); onChanged(); true
    } catch (_: Exception) { false }

    fun init(c: Context) {
        if (started) return
        started = true
        ctx = c.applicationContext
        try {
            val o = JSONObject(ctx.getSharedPreferences("sound", 0).getString("state", null) ?: "{}")
            dspOn = o.optBoolean("dspOn", false); profile = o.optInt("profile", 0); bass = o.optInt("bass", 0)
            sub = o.optDouble("sub", 0.0).toFloat(); mid = o.optDouble("mid", 0.0).toFloat(); impact = o.optInt("impact", 0)
            bassTrim = o.optDouble("bassTrim", 0.0).toFloat(); trebleTrim = o.optDouble("trebleTrim", 0.0).toFloat()
            preamp = o.optDouble("preamp", 0.0).toFloat(); balance = o.optDouble("balance", 0.0).toFloat(); cross = o.optInt("cross", 0)
            presetName = o.optString("preset", "Harman Reference")
            o.optJSONArray("bands")?.let { val b = bandsFrom(it); if (b.size == 10) bands = b }
            o.optJSONArray("user")?.let { a -> userPresets = (0 until a.length()).map { a.getJSONObject(it).let { j -> j.getString("n") to bandsFrom(j.getJSONArray("b")) } } }
        } catch (_: Exception) {}
        recompute()
    }
}
