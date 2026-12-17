package com.myflac.player

import android.content.Context
import android.net.Uri
import java.io.BufferedInputStream
import java.io.DataInputStream

class Flac(val tags: Map<String, String>, val picture: ByteArray?, val rate: Int, val channels: Int, val bits: Int, val total: Long)

fun readFlac(c: Context, u: Uri, withPicture: Boolean): Flac {
    val tags = HashMap<String, String>()
    var pic: ByteArray? = null
    var rate = 0; var ch = 0; var bits = 0; var total = 0L
    fun b(a: ByteArray, p: Int) = a[p].toInt() and 255
    fun le(a: ByteArray, p: Int) = b(a, p) or (b(a, p + 1) shl 8) or (b(a, p + 2) shl 16) or (b(a, p + 3) shl 24)
    fun be(a: ByteArray, p: Int) = (b(a, p) shl 24) or (b(a, p + 1) shl 16) or (b(a, p + 2) shl 8) or b(a, p + 3)
    try {
        DataInputStream(BufferedInputStream(c.contentResolver.openInputStream(u)!!)).use { s ->
            val h = ByteArray(4)
            s.readFully(h)
            if (String(h) != "fLaC") return@use
            var last = false
            while (!last) {
                s.readFully(h)
                last = b(h, 0) and 128 != 0
                val type = b(h, 0) and 127
                val len = (b(h, 1) shl 16) or (b(h, 2) shl 8) or b(h, 3)
                if (type == 0 || type == 4 || (type == 6 && withPicture)) {
                    val d = ByteArray(len)
                    s.readFully(d)
                    when (type) {
                        0 -> {
                            rate = (b(d, 10) shl 12) or (b(d, 11) shl 4) or (b(d, 12) shr 4)
                            ch = ((b(d, 12) shr 1) and 7) + 1
                            bits = (((b(d, 12) and 1) shl 4) or (b(d, 13) shr 4)) + 1
                            total = ((b(d, 13) and 15).toLong() shl 32) or (b(d, 14).toLong() shl 24) or (b(d, 15).toLong() shl 16) or (b(d, 16).toLong() shl 8) or b(d, 17).toLong()
                        }
                        4 -> {
                            var p = 4 + le(d, 0)
                            val n = le(d, p); p += 4
                            repeat(n) {
                                val l = le(d, p); p += 4
                                val t = String(d, p, l); p += l
                                val e = t.indexOf('=')
                                if (e > 0) tags[t.substring(0, e).uppercase()] = t.substring(e + 1)
                            }
                        }
                        6 -> if (pic == null) {
                            var p = 8 + be(d, 4)
                            p += 4 + be(d, p) + 16
                            pic = d.copyOfRange(p + 4, p + 4 + be(d, p))
                        }
                    }
                } else {
                    var left = len
                    while (left > 0) { val k = s.skipBytes(left); if (k <= 0) return@use; left -= k }
                }
            }
        }
    } catch (_: Exception) {}
    return Flac(tags, pic, rate, ch, bits, total)
}
