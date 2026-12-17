package com.myflac.player

import kotlin.math.*

/** Cascade of RBJ biquads, stereo, plus an optional headphone crossfeed. Filters: [type 0 low shelf / 1 peak / 2 high shelf, Hz, dB, Q]. */
class Dsp {
    var active = false; private set
    var outL = 0.0; private set
    var outR = 0.0; private set
    private var n = 0
    private var lastRate = 0
    private var b0 = DoubleArray(0); private var b1 = DoubleArray(0); private var b2 = DoubleArray(0)
    private var a1 = DoubleArray(0); private var a2 = DoubleArray(0)
    private var z1 = DoubleArray(0); private var z2 = DoubleArray(0)
    private var pre = 1.0
    private var gl = 1.0; private var gr = 1.0
    // crossfeed
    private val ring = 64
    private val dl = DoubleArray(ring); private val dr = DoubleArray(ring)
    private var di = 0; private var delay = 12; private var kx = 0.0; private var norm = 1.0
    private var alpha = 0.0; private var lpL = 0.0; private var lpR = 0.0

    fun off() { active = false; n = 0; lastRate = 0; kx = 0.0 }
    fun clear() { z1.fill(0.0); z2.fill(0.0); dl.fill(0.0); dr.fill(0.0); lpL = 0.0; lpR = 0.0 }

    /** Keeps filter memory when only the coefficients change, so moving a slider does not click. */
    fun setup(rate: Int, fs: List<DoubleArray>, preDb: Double, left: Double, right: Double, cross: Int) {
        val use = fs.filter { it[1] < rate / 2.0 * .95 }
        val same = use.size == n && rate == lastRate
        n = use.size; lastRate = rate
        b0 = DoubleArray(n); b1 = DoubleArray(n); b2 = DoubleArray(n); a1 = DoubleArray(n); a2 = DoubleArray(n)
        if (!same) { z1 = DoubleArray(2 * n); z2 = DoubleArray(2 * n) }
        for ((i, p) in use.withIndex()) {
            val a = 10.0.pow(p[2] / 40); val w0 = 2 * PI * p[1] / rate
            val cs = cos(w0); val al = sin(w0) / (2 * p[3]); val k = 2 * sqrt(a) * al
            val x0: Double; val x1: Double; val x2: Double; val d0: Double; val d1: Double; val d2: Double
            if (p[0] == 1.0) {
                x0 = 1 + al * a; x1 = -2 * cs; x2 = 1 - al * a; d0 = 1 + al / a; d1 = -2 * cs; d2 = 1 - al / a
            } else {
                val g = if (p[0] == 0.0) 1.0 else -1.0
                x0 = a * ((a + 1) - g * (a - 1) * cs + k); x1 = 2 * g * a * ((a - 1) - g * (a + 1) * cs); x2 = a * ((a + 1) - g * (a - 1) * cs - k)
                d0 = (a + 1) + g * (a - 1) * cs + k; d1 = -2 * g * ((a - 1) + g * (a + 1) * cs); d2 = (a + 1) + g * (a - 1) * cs - k
            }
            b0[i] = x0 / d0; b1[i] = x1 / d0; b2[i] = x2 / d0; a1[i] = d1 / d0; a2[i] = d2 / d0
        }
        pre = 10.0.pow(preDb / 20); gl = left; gr = right
        kx = when (cross) { 1 -> 0.25; 2 -> 0.40; 3 -> 0.60; else -> 0.0 }
        norm = 1.0 / (1.0 + kx)
        alpha = 1.0 - exp(-2 * PI * 700.0 / rate)
        delay = (0.00025 * rate).roundToInt().coerceIn(1, ring - 1)
        active = true
    }

    fun run(x0: Double, ch: Int): Double {
        var x = x0 * pre * (if (ch == 0) gl else gr)
        for (i in 0 until n) {
            val k = 2 * i + ch
            val y = b0[i] * x + z1[k]
            z1[k] = b1[i] * x - a1[i] * y + z2[k]
            z2[k] = b2[i] * x - a2[i] * y
            x = y
        }
        return x
    }

    /** Mixes a low-passed, slightly delayed copy of the opposite channel into each ear (like speakers in a room). Result in outL/outR. */
    fun crossfeed(l: Double, r: Double) {
        if (kx == 0.0) { outL = l; outR = r; return }
        dl[di] = l; dr[di] = r
        val j = (di - delay + ring) % ring
        lpR += alpha * (dr[j] - lpR)
        lpL += alpha * (dl[j] - lpL)
        outL = (l + kx * lpR) * norm
        outR = (r + kx * lpL) * norm
        di = (di + 1) % ring
    }
}
