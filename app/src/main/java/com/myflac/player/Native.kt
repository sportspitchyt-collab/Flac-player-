package com.myflac.player

object Native {
    init { System.loadLibrary("usbtone") }
    @JvmStatic external fun reattach(fd: Int)
    @JvmStatic external fun start(fd: Int, rate: Int): Int
    @JvmStatic external fun stop()
    @JvmStatic external fun write(a: IntArray, offset: Int, frames: Int): Int
    @JvmStatic external fun pause(p: Boolean)
    @JvmStatic external fun flush()
    @JvmStatic external fun played(): Long
    @JvmStatic external fun pending(): Int
    @JvmStatic external fun free(): Int
    @JvmStatic external fun error(): Int
    @JvmStatic external fun under(): Int
}
