package com.myflac.player

object Native {
    init { System.loadLibrary("usbtone") }
    @JvmStatic external fun reattach(fd: Int)
    @JvmStatic external fun start(fd: Int, rate: Int, ep: Int, pps: Int, sub: Int, fbep: Int): Int
    @JvmStatic external fun speed(fd: Int): Int
    @JvmStatic external fun stretchStart(rate: Int)
    @JvmStatic external fun stretchSpeed(s: Double)
    @JvmStatic external fun stretchClear()
    @JvmStatic external fun stretchFlush()
    @JvmStatic external fun stretchPush(a: IntArray, frames: Int)
    @JvmStatic external fun stretchAvail(): Int
    @JvmStatic external fun stretchPull(a: IntArray, max: Int): Int
    @JvmStatic external fun stop()
    @JvmStatic external fun write(a: IntArray, offset: Int, frames: Int): Int
    @JvmStatic external fun pause(p: Boolean)
    @JvmStatic external fun flush()
    @JvmStatic external fun played(): Long
    @JvmStatic external fun pending(): Int
    @JvmStatic external fun free(): Int
    @JvmStatic external fun error(): Int
    @JvmStatic external fun under(): Int
    @JvmStatic external fun isoErr(): Int
    @JvmStatic external fun run()
    @JvmStatic external fun lastErr(): Int
    @JvmStatic external fun errPk(): Int
    @JvmStatic external fun prio(): Int
    @JvmStatic external fun maxGap(): Int
    @JvmStatic external fun underEv(): Int
    @JvmStatic external fun isoEv(): Int
    @JvmStatic external fun lastEv(): Long
}
