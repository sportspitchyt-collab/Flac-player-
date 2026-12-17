@file:OptIn(androidx.media3.common.util.UnstableApi::class)
package com.myflac.player

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.media.audiofx.DynamicsProcessing
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.compose.runtime.*
import androidx.media3.common.*
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.math.*

data class Track(val uri: Uri, val title: String, val artist: String, val album: String, val no: Int, val lrc: Uri?)

object Engine {
    private lateinit var app: Context
    lateinit var player: ExoPlayer
    private lateinit var am: AudioManager
    private val h = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    var tracks by mutableStateOf(listOf<Track>())
    var queue by mutableStateOf(listOf<Track>())
    var current by mutableStateOf<Track?>(null)
    var info by mutableStateOf<Flac?>(null)
    var lyrics by mutableStateOf<String?>(null)
    var playing by mutableStateOf(false)
    var shuffle by mutableStateOf(false)
    var repeatMode by mutableStateOf(Player.REPEAT_MODE_OFF)
    var scanning by mutableStateOf(false)
    var output by mutableStateOf("")
    var pickContext: Context? = null
    var eq by mutableStateOf(0)
    var timer by mutableStateOf(0)
    var directWanted by mutableStateOf(false)
    var directInfo by mutableStateOf<String?>(null)
    var directVolume by mutableStateOf(0.15f)
    var notice by mutableStateOf("")
    var favs by mutableStateOf(setOf<String>())
    val gains = mutableStateListOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)
    @Volatile var dspVersion = 0
    private var fx: DynamicsProcessing? = null
    private var bpDevice: AudioDeviceInfo? = null
    private var started = false
    private val media = android.media.AudioAttributes.Builder()
        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private fun prefs() = app.getSharedPreferences("p", 0)

    fun postDirectInfo(s: String?) { h.post { directInfo = s } }
    fun notify(s: String) { h.post { notice = s } }
    fun directBroken(s: String) { h.post { directWanted = false; directInfo = null; notice = s; prefs().edit().putBoolean("direct", false).apply() } }

    fun init(c: Context) {
        if (started) return
        started = true
        app = c.applicationContext
        am = app.getSystemService(AudioManager::class.java)
        val p = prefs()
        directWanted = p.getBoolean("direct", false)
        directVolume = p.getFloat("dvol", 0.15f)
        Usb.volume = directVolume
        eq = p.getInt("eq", 0)
        p.getString("eqc", null)?.split(",")?.forEachIndexed { i, s -> if (i < 10) gains[i] = s.toFloatOrNull() ?: 0f }
        favs = p.getStringSet("favs", emptySet())!!.toSet()
        val factory = object : DefaultRenderersFactory(app) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
                DirectSink(context, DefaultAudioSink.Builder(context).setEnableFloatOutput(true).setEnableAudioTrackPlaybackParams(false).build())
        }
        player = ExoPlayer.Builder(app, factory)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL).build()
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) { playing = isPlaying }
            override fun onMediaItemTransition(item: MediaItem?, reason: Int) { changed() }
            override fun onPlayerError(error: PlaybackException) { output = "Error: " + error.errorCodeName }
        })
        p.getString("folder", null)?.let { load(Uri.parse(it)) }
        applyAndroidEq()
    }

    fun load(tree: Uri) {
        prefs().edit().putString("folder", tree.toString()).apply()
        scanning = true
        thread {
            val files = ArrayList<Pair<String, String>>()
            fun walk(id: String) {
                app.contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id),
                    arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE), null, null, null)?.use {
                    while (it.moveToNext())
                        if (it.getString(2) == Document.MIME_TYPE_DIR) walk(it.getString(0)) else files.add(it.getString(0) to it.getString(1))
                }
            }
            val out = try {
                walk(DocumentsContract.getTreeDocumentId(tree))
                val lrc = files.filter { it.second.endsWith(".lrc", true) }.associate { it.first.substringBeforeLast('.') to it.first }
                files.filter { it.second.endsWith(".flac", true) }.map { (id, name) ->
                    val u = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                    val t = readFlac(app, u, false).tags
                    Track(u, t["TITLE"] ?: name.substringBeforeLast('.'), t["ARTIST"] ?: "Unknown artist", t["ALBUM"] ?: "Unknown album",
                        t["TRACKNUMBER"]?.substringBefore('/')?.toIntOrNull() ?: 0,
                        lrc[id.substringBeforeLast('.')]?.let { DocumentsContract.buildDocumentUriUsingTree(tree, it) })
                }.sortedBy { it.title.lowercase() }
            } catch (_: Exception) { emptyList() }
            h.post { tracks = out; scanning = false }
        }
    }

    fun play(list: List<Track>, i: Int, shuffled: Boolean = false) {
        if (list.isEmpty()) return
        queue = list
        shuffle = shuffled
        player.shuffleModeEnabled = shuffled
        player.setMediaItems(list.map {
            MediaItem.Builder().setUri(it.uri).setMediaId(it.uri.toString())
                .setMediaMetadata(MediaMetadata.Builder().setTitle(it.title).setArtist(it.artist).setAlbumTitle(it.album).build()).build()
        }, i, 0)
        player.prepare()
        player.play()
        changed()
    }

    private fun changed() {
        val id = player.currentMediaItem?.mediaId
        val t = queue.firstOrNull { it.uri.toString() == id }
        current = t
        info = null
        lyrics = null
        if (t == null) return
        thread {
            val f = readFlac(app, t.uri, false)
            var l = f.tags["LYRICS"] ?: f.tags["UNSYNCEDLYRICS"]
            if (t.lrc != null) try {
                l = app.contentResolver.openInputStream(t.lrc)!!.use { String(it.readBytes()) }
            } catch (_: Exception) {}
            h.post { if (current == t) { info = f; lyrics = l; route(f) } }
        }
    }

    fun toggleFav(t: Track) {
        val k = t.uri.toString()
        favs = if (k in favs) favs - k else favs + k
        prefs().edit().putStringSet("favs", favs).apply()
    }

    private fun clearBitPerfect() {
        bpDevice?.let { try { am.clearPreferredMixerAttributes(media, it) } catch (_: Exception) {} }
        bpDevice = null
    }

    val directReady get() = directWanted && Usb.ready(app)

    /** Android bit-perfect path. Not used while Direct USB is on. */
    fun route(f: Flac?) {
        clearBitPerfect()
        if (directReady) { output = "Direct USB"; return }
        val d = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_DEVICE }
        output = when {
            eq != 0 -> "Android output, EQ on"
            d == null -> "Android output, no USB DAC"
            f == null || f.bits != 16 -> "Android output"
            else -> {
                val m = am.getSupportedMixerAttributes(d).firstOrNull {
                    it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT &&
                        it.format.sampleRate == f.rate && it.format.channelCount == f.channels &&
                        it.format.encoding == AudioFormat.ENCODING_PCM_16BIT
                }
                val ok = m != null && try { am.setPreferredMixerAttributes(media, d, m) } catch (_: Exception) { false }
                if (ok) { bpDevice = d; "Bit-perfect requested" } else "Android output, no bit-perfect match"
            }
        }
    }

    fun setDirect(on: Boolean) {
        notice = ""
        if (on) {
            if (!Usb.present(app)) { notice = "Plug in the Audiocular Spark first."; return }
            if (!Usb.ready(app)) { Usb.ask(app); notice = "Allow USB access, then switch Direct USB on again."; return }
        }
        directWanted = on
        prefs().edit().putBoolean("direct", on).apply()
        applyAndroidEq()
        reapply()
    }

    private fun reapply() {
        if (player.mediaItemCount == 0) { route(info); return }
        val i = player.currentMediaItemIndex; val pos = player.currentPosition; val was = player.playWhenReady
        player.stop(); player.prepare(); player.seekTo(i, pos); player.playWhenReady = was
        route(info)
    }

    fun changeDirectVolume(f: Float) {
        directVolume = f
        Usb.volume = f
        prefs().edit().putFloat("dvol", f).apply()
        io.execute { if (Usb.isOpen) Usb.applyVolume(f) }
    }

    fun releaseAll() { player.stop(); clearBitPerfect() }

    private val sleep = Runnable { player.pause(); timer = 0 }
    fun sleepIn(minutes: Int) {
        h.removeCallbacks(sleep)
        timer = minutes
        if (minutes > 0) h.postDelayed(sleep, minutes * 60_000L)
    }

    // ---- Equalizer ----
    val eqNames = listOf("Off", "Harman (Super Review)", "Harman (Harpo)", "Harman (ToneDeafMonk)", "Custom")
    val bandNames = listOf("31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k")
    private val bandHz = doubleArrayOf(31.0, 62.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0)
    val shapes = listOf(
        "Flat" to listOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
        "Bass" to listOf(6f, 5f, 4f, 2f, 0f, 0f, 0f, 0f, 0f, 0f),
        "Vocal" to listOf(-2f, -2f, -1f, 0f, 2f, 3f, 3f, 1f, 0f, -1f),
        "Treble" to listOf(0f, 0f, 0f, 0f, 0f, 0f, 1f, 3f, 5f, 6f),
        "V-shape" to listOf(5f, 4f, 2f, 0f, -2f, -2f, 0f, 2f, 4f, 5f))
    private val preamp = floatArrayOf(0f, -3.3f, -3.1f, -2.8f)
    private fun f(vararg v: Double) = v
    private val filters = listOf(listOf(),
        listOf(f(0.0,105.0,.5,.7),f(1.0,528.0,5.3,.55),f(1.0,144.0,-8.0,.37),f(1.0,324.0,3.7,1.46),f(1.0,1974.0,.8,2.19),f(2.0,10000.0,-1.1,.7),f(1.0,5224.0,-1.7,4.99),f(1.0,38.0,-.3,1.94),f(1.0,70.0,.3,2.0),f(1.0,6268.0,.9,6.0)),
        listOf(f(0.0,105.0,-5.3,.7),f(1.0,146.0,-6.8,.51),f(1.0,556.0,4.1,.63),f(1.0,4493.0,2.6,1.83),f(1.0,297.0,2.5,1.41),f(2.0,10000.0,-2.5,.7),f(1.0,6799.0,2.1,5.25),f(1.0,2642.0,-1.5,3.74),f(1.0,38.0,-.3,2.02),f(1.0,2017.0,.5,4.27)),
        listOf(f(0.0,105.0,5.9,.7),f(1.0,63.0,-6.4,.34),f(1.0,344.0,5.1,.88),f(1.0,165.0,-3.0,.47),f(1.0,742.0,2.0,.87),f(2.0,10000.0,-2.8,.7),f(1.0,6580.0,2.3,6.0),f(1.0,5359.0,-1.6,5.4),f(1.0,3967.0,.9,4.08),f(1.0,2938.0,-.7,4.52)))

    fun activeFilters(): List<DoubleArray> =
        if (eq == 4) bandHz.indices.filter { gains[it] != 0f }.map { doubleArrayOf(1.0, bandHz[it], gains[it].toDouble(), 1.41) }
        else filters[eq.coerceIn(0, 3)]

    fun activePreamp(): Double =
        if (eq == 4) { val m = gains.maxOrNull() ?: 0f; if (m > 0f) -(m + 1.0) else 0.0 } else preamp[eq.coerceIn(0, 3)].toDouble()

    private fun gainAt(fs: List<DoubleArray>, hz: Double): Double {
        var total = 0.0
        val w = 2 * PI * hz / 48000
        fun power(x: Double, y: Double, z: Double): Double {
            val re = x + y * cos(w) + z * cos(2 * w); val im = y * sin(w) + z * sin(2 * w)
            return re * re + im * im
        }
        for (p in fs) {
            val a = 10.0.pow(p[2] / 40); val w0 = 2 * PI * p[1] / 48000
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

    private val reapplyFx = Runnable { applyAndroidEq() }

    /** Equalizer for the normal Android output. Direct USB applies the same filters inside our own path. */
    private fun applyAndroidEq() {
        fx?.release(); fx = null
        if (eq == 0 || directWanted) return
        try {
            val n = 64
            val fs = activeFilters()
            val cfg = DynamicsProcessing.Config.Builder(DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 2, true, n, false, 0, false, 0, false).build()
            val e = DynamicsProcessing.Eq(true, true, n)
            for (j in 0 until n)
                e.setBand(j, DynamicsProcessing.EqBand(true, (20 * 1000.0.pow((j + 1.0) / n)).toFloat(), gainAt(fs, 20 * 1000.0.pow((j + .5) / n)).toFloat()))
            cfg.setPreEqAllChannelsTo(e)
            cfg.setInputGainAllChannelsTo(activePreamp().toFloat())
            fx = DynamicsProcessing(0, player.audioSessionId, cfg).apply { enabled = true }
        } catch (_: Exception) { eq = 0 }
    }

    fun selectEq(i: Int) {
        eq = i
        prefs().edit().putInt("eq", i).apply()
        dspVersion++
        applyAndroidEq()
        route(info)
    }

    fun setBand(i: Int, g: Float) {
        gains[i] = g
        if (eq != 4) { eq = 4; prefs().edit().putInt("eq", 4).apply() }
        prefs().edit().putString("eqc", gains.joinToString(",")).apply()
        dspVersion++
        h.removeCallbacks(reapplyFx)
        h.postDelayed(reapplyFx, 400)
    }

    fun setShape(v: List<Float>) { v.forEachIndexed { i, g -> gains[i] = g }; setBand(0, v[0]) }
}

class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    override fun onCreate() {
        super.onCreate()
        Engine.init(this)
        session = MediaSession.Builder(this, Engine.player).build()
    }
    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!Engine.player.playWhenReady) { Engine.releaseAll(); stopSelf() }
    }
    override fun onDestroy() {
        session?.release()
        session = null
        super.onDestroy()
    }
}
