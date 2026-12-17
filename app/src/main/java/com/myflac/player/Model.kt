package com.myflac.player

import android.net.Uri

data class Track(
    val id: String, val uri: Uri, val title: String, val artist: String, val album: String, val genre: String,
    val no: Int, val disc: Int, val year: Int, val composer: String, val lrc: String?,
    val dir: String, val folder: String, val ext: String, val size: Long, val modified: Long, val added: Long,
    val durationMs: Long, val bitrate: Int, val rate: Int, val bits: Int, val channels: Int,
    val rgTrack: Float = Float.NaN, val rgAlbum: Float = Float.NaN, val peakTrack: Float = 0f, val peakAlbum: Float = 0f
) {
    val lossless get() = ext in setOf("flac", "wav", "aif", "aiff")
}

data class MusicFolder(val uri: String, val name: String, val count: Int, val error: String?)

fun time(ms: Long): String {
    val s = ms.coerceAtLeast(0) / 1000
    return "%d:%02d".format(s / 60, s % 60)
}
