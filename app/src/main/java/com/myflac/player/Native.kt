package com.myflac.player

object Native {
    @JvmStatic external fun tone(fd: Int): String
    @JvmStatic external fun reattach(fd: Int)
}
