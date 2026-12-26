@file:OptIn(androidx.media3.common.util.UnstableApi::class)
package com.myflac.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.os.Build
import androidx.core.content.ContextCompat
import android.media.audiofx.DynamicsProcessing
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.*
import androidx.media3.common.*
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.math.pow

object Engine {
    private lateinit var app: Context
    lateinit var player: ExoPlayer
    private lateinit var am: AudioManager
    private val h = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    var queue by mutableStateOf(listOf<Track>())
    var current by mutableStateOf<Track?>(null)
    var lyrics by mutableStateOf<String?>(null)
    var lyricsFrom by mutableStateOf("")
    var lyricsOffset by mutableStateOf(0)
    var lyricsSize by mutableStateOf(1f)
    var playing by mutableStateOf(false)
    var shuffle by mutableStateOf(false)
    var repeatMode by mutableStateOf(Player.REPEAT_MODE_OFF)
    var output by mutableStateOf("")
    var timer by mutableStateOf(0)
    var directWanted by mutableStateOf(false)
    var directInfo by mutableStateOf<String?>(null)
    var directVolume by mutableStateOf(0.15f)
    var notice by mutableStateOf("")
    var themeId by mutableStateOf("midnight")
    var accentArgb by mutableStateOf(0L)
    var rgMode by mutableStateOf(0)
    var rgNowState by mutableStateOf(0.0)
    @Volatile var rgNow = 0.0
    var usbPresent by mutableStateOf(false)
    var autoDac by mutableStateOf(true)
    var outNow by mutableStateOf("")
    private var fx: DynamicsProcessing? = null
    private var bpDevice: AudioDeviceInfo? = null
    private var started = false
    private val media = android.media.AudioAttributes.Builder()
        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private fun prefs() = app.getSharedPreferences("p", 0)

    fun postDirectInfo(s: String?) { h.post { val was = directInfo != null; directInfo = s; if (was != (s != null)) volPlayer?.infoChanged() } }
    fun notify(s: String) { h.post { notice = s } }
    fun directBroken(s: String) { h.post { directWanted = false; directInfo = null; volPlayer?.infoChanged(); notice = s; prefs().edit().putBoolean("direct", false).apply() } }

    fun init(c: Context) {
        if (started) return
        started = true
        app = c.applicationContext
        am = app.getSystemService(AudioManager::class.java)
        val p = prefs()
        directWanted = p.getBoolean("direct", false)
        directVolume = p.getFloat("dvol", 0.15f)
        themeId = p.getString("themeId", null) ?: when (p.getInt("theme", 0)) { 1 -> "daylight"; 2 -> "auto"; else -> "midnight" }
        accentArgb = p.getLong("accent", 0L)
        Fx.init(app)
        rgMode = p.getInt("rg", 0)
        lyricsSize = p.getFloat("lrcSize", 1f)
        appGainDb = p.getFloat("again", 0f); appGain = 10.0.pow(appGainDb / 20.0)
        autoDac = p.getBoolean("autoDac", true)
        Usb.volume = directVolume
        Sound.init(app)
        Bass.init(app)
        Bass.onChanged = { }
        Sound.onChanged = { h.removeCallbacks(reapplyFx); h.postDelayed(reapplyFx, 400) }
        Library.init(app)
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
            override fun onPlayerError(error: PlaybackException) {
                output = "Error: " + error.errorCodeName; notice = "Playback error: " + error.errorCodeName
                // A broken Direct USB stream falls back to Android output and carries on from the same spot
                if (error.cause is AudioSink.WriteException || error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED)
                    h.postDelayed({ if (player.mediaItemCount > 0) reapply(true) }, 500)
            }
        })
        val usbFilter = IntentFilter().apply { addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED); addAction(UsbManager.ACTION_USB_DEVICE_DETACHED) }
        val rx = object : BroadcastReceiver() {
            override fun onReceive(context: Context, i: Intent) {
                when (i.action) {
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                        h.post { refreshOutputs() }
                        val d = usbDev(i)
                        if (d != null && (Usb.isCurrent(d) || (directInfo != null && Usb.isAudio(d)))) {
                            if (player.isPlaying) player.pause()
                            Usb.close(); directInfo = null
                            notice = "${d.productName ?: "DAC"} disconnected. Playback paused."
                            if (player.mediaItemCount > 0) reapply(false)
                        }
                    }
                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                        val d = usbDev(i)
                        usbPresent = Usb.present(app)
                        if (d != null && Usb.isAudio(d)) onDacAttached(d)
                    }
                    "com.myflac.player.USB" -> if ((directWanted || autoDac) && Usb.ready(app)) { notice = "USB access granted."; useDac() }
                }
            }
        }
        ContextCompat.registerReceiver(app, rx, usbFilter, ContextCompat.RECEIVER_EXPORTED)
        ContextCompat.registerReceiver(app, rx, IntentFilter("com.myflac.player.USB"), ContextCompat.RECEIVER_NOT_EXPORTED)
        am.registerAudioDeviceCallback(object : android.media.AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) { refreshOutputs(); route(current) }
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) { refreshOutputs(); route(current) }
        }, h)
        refreshOutputs()
        applyAndroidEq()
    }

    fun refreshOutputs() { usbPresent = Usb.present(app); outNow = outputDevice() }

    /** Plugging in the Spark: ask for access if needed, then switch to Direct USB when automatic mode is on. */
    fun onDacAttached(d: android.hardware.usb.UsbDevice) {
        val n = d.productName ?: "USB DAC"
        if (autoDac) Usb.choose(app, d)
        refreshOutputs()
        if (!autoDac && !directWanted) { notice = "$n connected."; return }
        if (!Usb.ready(app)) { Usb.ask(app, d); notice = "$n connected. Allow USB access to use it directly."; return }
        notice = "$n connected."
        useDac()
    }

    private fun useDac() {
        directWanted = true
        prefs().edit().putBoolean("direct", true).apply()
        applyAndroidEq()
        reapply(null)
        refreshOutputs()
    }

    /** "Open with My FLAC" from a file manager or another app. */
    fun playExternal(u: android.net.Uri) {
        val key = u.toString()
        val inLib = tracks().indexOfFirst { it.uri.toString() == key }
        if (inLib >= 0) { play(tracks(), inLib); return }
        thread {
            var name = u.lastPathSegment?.substringAfterLast('/') ?: "Audio"
            try { app.contentResolver.query(u, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) name = it.getString(0) ?: name } } catch (_: Exception) {}
            var title = name.substringBeforeLast('.'); var artist = "Unknown artist"; var album = ""; var dur = 0L
            try {
                val r = android.media.MediaMetadataRetriever()
                r.setDataSource(app, u)
                r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }?.let { title = it }
                r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }?.let { artist = it }
                r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ALBUM)?.takeIf { it.isNotBlank() }?.let { album = it }
                dur = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                r.release()
            } catch (_: Exception) {}
            val t = Track("ext:$key", u, title, artist, album, "", 0, 0, 0, "", null, "", "", name.substringAfterLast('.', "").lowercase(), 0, 0, System.currentTimeMillis(), dur, 0, 0, 0, 2)
            h.post { play(listOf(t), 0) }
        }
    }
    private fun tracks() = Library.tracks

    fun onIntent(i: Intent?) {
        if (i?.action == Intent.ACTION_VIEW && i.data != null) { val u = i.data!!; i.data = null; i.action = Intent.ACTION_MAIN; playExternal(u); return }
        if (i?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        val d = usbDev(i)
        if (d != null && Usb.isAudio(d)) onDacAttached(d)
    }

    fun changeAutoDac(v: Boolean) { autoDac = v; prefs().edit().putBoolean("autoDac", v).apply() }

    /** Called when the app comes back to the front. Brings the screen back in line with the player. */
    private var askedPermission = false

    fun resync() {
        playing = player.isPlaying
        refreshOutputs()
        if ((directWanted || autoDac) && Usb.present(app) && !Usb.ready(app) && !askedPermission) { askedPermission = true; Usb.ask(app) }
        if (player.mediaItemCount > 0 && current == null) changed()
    }

    /** Play, also recovering a player that stopped after an error or reached the end. */
    fun resume() {
        if (player.mediaItemCount == 0) return
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        else if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
        player.play()
    }

    private fun item(t: Track) = MediaItem.Builder().setUri(t.uri).setMediaId(t.id)
        .setMediaMetadata(MediaMetadata.Builder().setTitle(t.title).setArtist(t.artist).setAlbumTitle(t.album).build()).build()

    // ---- playback and queue ----
    fun play(list: List<Track>, i: Int, shuffled: Boolean = false) {
        if (list.isEmpty()) return
        queue = list
        shuffle = shuffled
        player.shuffleModeEnabled = shuffled
        player.setMediaItems(list.map { item(it) }, i, 0)
        player.prepare()
        player.play()
        changed()
    }

    fun addToQueue(t: Track) {
        if (queue.isEmpty()) { play(listOf(t), 0); return }
        queue = queue + t
        player.addMediaItem(item(t))
    }

    fun playNext(t: Track) {
        if (queue.isEmpty()) { play(listOf(t), 0); return }
        val at = (player.currentMediaItemIndex + 1).coerceIn(0, queue.size)
        queue = queue.toMutableList().also { it.add(at, t) }
        player.addMediaItem(at, item(t))
    }

    fun removeFromQueue(i: Int) {
        if (i !in queue.indices) return
        queue = queue.toMutableList().also { it.removeAt(i) }
        player.removeMediaItem(i)
        if (queue.isEmpty()) current = null
    }

    fun moveInQueue(from: Int, to: Int) {
        if (from !in queue.indices || to !in queue.indices || from == to) return
        queue = queue.toMutableList().also { it.add(to, it.removeAt(from)) }
        player.moveMediaItem(from, to)
    }

    fun clearQueue() { player.stop(); player.clearMediaItems(); queue = emptyList(); current = null; lyrics = null }

    private fun changed() {
        val t = queue.getOrNull(player.currentMediaItemIndex)
        current = t
        lyrics = null
        updateRg()
        if (t == null) return
        Library.played(t)
        lyricsOffset = try { JSONObject(prefs().getString("lrcoff", "{}")!!).optInt(t.id, 0) } catch (_: Exception) { 0 }
        loadLyrics(t, true)
    }

    /** Finds lyrics for a song: the one you chose, a .lrc next to it, or the tag inside the file. */
    private fun loadLyrics(t: Track, route: Boolean) {
        thread {
            var l: String? = if (t.ext == "flac") readFlac(app, t.uri, false).tags.let { it["LYRICS"] ?: it["UNSYNCEDLYRICS"] } else null
            var from = if (l != null) "Inside the file" else ""
            val manual = try { JSONObject(prefs().getString("lrcmap", "{}")!!).optString(t.id, "") } catch (_: Exception) { "" }
            val src = manual.ifEmpty { t.lrc ?: "" }
            if (src.isNotEmpty()) try { l = app.contentResolver.openInputStream(Uri.parse(src))!!.use { String(it.readBytes()) }; from = if (manual.isNotEmpty()) "Chosen by you" else "File next to the song" } catch (_: Exception) {}
            h.post { if (current == t) { lyrics = l; lyricsFrom = if (l == null) "" else from; if (route) route(t) } }
        }
    }

    fun setLyricsOffset(t: Track, ms: Int) {
        lyricsOffset = ms.coerceIn(-30000, 30000)
        val m = try { JSONObject(prefs().getString("lrcoff", "{}")!!) } catch (_: Exception) { JSONObject() }
        if (lyricsOffset == 0) m.remove(t.id) else m.put(t.id, lyricsOffset)
        prefs().edit().putString("lrcoff", m.toString()).apply()
    }

    fun changeLyricsSize(v: Float) { lyricsSize = v.coerceIn(0.8f, 1.6f); prefs().edit().putFloat("lrcSize", lyricsSize).apply() }

    /** Forget the lyrics you chose for this song and go back to the automatic ones. */
    fun resetLyrics(t: Track) {
        val m = try { JSONObject(prefs().getString("lrcmap", "{}")!!) } catch (_: Exception) { JSONObject() }
        m.remove(t.id); prefs().edit().putString("lrcmap", m.toString()).apply()
        setLyricsOffset(t, 0)
        loadLyrics(t, false)
    }

    fun setPastedLyrics(t: Track, text: String) {
        thread {
            try {
                val dir = java.io.File(app.filesDir, "lyrics"); dir.mkdirs()
                val f = java.io.File(dir, "l" + t.id.hashCode().toUInt().toString(16) + ".txt")
                f.writeText(text)
                val m = try { JSONObject(prefs().getString("lrcmap", "{}")!!) } catch (_: Exception) { JSONObject() }
                prefs().edit().putString("lrcmap", m.put(t.id, Uri.fromFile(f).toString()).toString()).apply()
                h.post { if (current == t) { lyrics = text; lyricsFrom = "Pasted by you" } }
            } catch (_: Exception) { notify("Could not save the lyrics.") }
        }
    }

    fun setManualLyrics(t: Track, u: Uri) {
        try { app.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        val m = try { JSONObject(prefs().getString("lrcmap", "{}")!!) } catch (_: Exception) { JSONObject() }
        prefs().edit().putString("lrcmap", m.put(t.id, u.toString()).toString()).apply()
        thread { try { val s = app.contentResolver.openInputStream(u)!!.use { String(it.readBytes()) }; h.post { if (current == t) { lyrics = s; lyricsFrom = "Chosen by you" } } } catch (_: Exception) {} }
    }

    @Suppress("DEPRECATION")
    private fun usbDev(i: Intent): android.hardware.usb.UsbDevice? =
        if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(UsbManager.EXTRA_DEVICE, android.hardware.usb.UsbDevice::class.java)
        else i.getParcelableExtra(UsbManager.EXTRA_DEVICE) as? android.hardware.usb.UsbDevice

    @androidx.annotation.RequiresApi(34)
    private fun bitPerfectOutput(d: AudioDeviceInfo, t: Track): String {
        val m = am.getSupportedMixerAttributes(d).firstOrNull {
            it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT &&
                it.format.sampleRate == t.rate && it.format.channelCount == t.channels &&
                it.format.encoding == AudioFormat.ENCODING_PCM_16BIT
        }
        val ok = m != null && try { am.setPreferredMixerAttributes(media, d, m) } catch (_: Exception) { false }
        return if (ok) { bpDevice = d; "Bit-perfect requested" } else "Android output, no bit-perfect match"
    }

    private fun clearBitPerfect() {
        if (Build.VERSION.SDK_INT >= 34) bpDevice?.let { try { am.clearPreferredMixerAttributes(media, it) } catch (_: Exception) {} }
        bpDevice = null
    }

    val directReady get() = directWanted && Usb.ready(app)

    /** Android's own bit-perfect path. Only used when Direct USB is off. */
    fun route(t: Track?) {
        clearBitPerfect()
        if (directReady) { output = "Direct USB"; return }
        if (isBt()) { output = "Bluetooth"; return }
        val d = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_DEVICE }
        output = when {
            processing() -> "Android output, DSP on"
            d == null -> "Android output, no USB DAC"
            t == null || t.bits != 16 || t.rate <= 0 -> "Android output"
            else -> if (Build.VERSION.SDK_INT >= 34) bitPerfectOutput(d, t) else "Android output"
        }
    }

    /** Text and colour (0 green, 1 amber, 2 grey) for the path badge. Only claims what the code verified. */
    fun badge(): Pair<String, Int> {
        val t = current
        return when {
            directInfo != null && processing() -> "DSP ACTIVE  ·  not bit-perfect" to 1
            directInfo != null -> (if (t == null || t.lossless) "BIT-PERFECT  ·  direct USB" else "DIRECT USB  ·  decoded PCM unmodified") to 0
            processing() -> "DSP ACTIVE  ·  Android output" to 1
            output == "Bluetooth" -> "BLUETOOTH  ·  compressed by Bluetooth" to 2
            output.startsWith("Bit-perfect") -> "Android bit-perfect (requested)" to 2
            else -> "Android output" to 2
        }
    }

    private fun routed(): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT >= 33) return try { am.getAudioDevicesForAttributes(media).firstOrNull() } catch (_: Exception) { null }
        // Older Android cannot say which output is in use, so guess by the usual priority
        val all = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val order = listOf(
            setOf(AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE),
            setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP),
            setOf(AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET),
            setOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        return order.firstNotNullOfOrNull { ty -> all.firstOrNull { it.type in ty } } ?: all.firstOrNull()
    }

    fun isBt(): Boolean = routed()?.type.let {
        it == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it == AudioDeviceInfo.TYPE_BLE_HEADSET || it == AudioDeviceInfo.TYPE_BLE_SPEAKER || it == AudioDeviceInfo.TYPE_BLE_BROADCAST
    }

    fun outputDevice(): String {
        if (directInfo != null) return Usb.name
        val d = routed() ?: return "Android default output"
        val n = d.productName?.toString()?.takeIf { it.isNotBlank() }
        return when (d.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST -> "Bluetooth" + (n?.let { ": $it" } ?: "")
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> (n ?: "USB audio") + " (via Android)"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Phone speaker"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired headphones"
            else -> n ?: "Android default output"
        }
    }

    fun setDirect(on: Boolean) {
        notice = ""
        if (on) {
            if (!Usb.present(app)) { notice = "Plug in a USB DAC first."; return }
            if (!Usb.ready(app)) { Usb.ask(app); notice = "Allow USB access, then switch Direct USB on again."; return }
        }
        directWanted = on
        prefs().edit().putBoolean("direct", on).apply()
        applyAndroidEq()
        reapply(null)
    }

    /** Restarts the audio path for the current song so a changed output takes effect. */
    fun reapply(keepPlaying: Boolean?) {
        if (player.mediaItemCount == 0) { route(current); return }
        val i = player.currentMediaItemIndex; val pos = player.currentPosition
        val was = keepPlaying ?: player.playWhenReady
        player.stop(); player.prepare(); player.seekTo(i, pos); player.playWhenReady = was
        route(current)
    }

    var volPlayer: VolPlayer? = null
    /** One step is 1 dB of the DAC's 60 dB window. Used by the phone's volume buttons. */
    fun stepDac(dir: Int) { h.post { changeDirectVolume((directVolume + dir / 60f).coerceIn(0f, 1f)) } }
    fun setDacLevel(level: Int) { h.post { changeDirectVolume((level / 60f).coerceIn(0f, 1f)) } }

    fun changeDirectVolume(f: Float) {
        directVolume = f
        h.post { volPlayer?.volChanged() }
        Usb.volume = f
        prefs().edit().putFloat("dvol", f).apply()
        io.execute { if (Usb.isOpen) Usb.applyVolume(f) }
    }

    /** ReplayGain for the current song. Never boosts past the stored peak, and only uses tags that exist. */
    fun updateRg() {
        val t = current
        var g = Double.NaN
        if (t != null && rgMode != 0) {
            val gain = if (rgMode == 2 && !t.rgAlbum.isNaN()) t.rgAlbum else t.rgTrack
            val peak = if (rgMode == 2 && !t.rgAlbum.isNaN()) t.peakAlbum else t.peakTrack
            if (!gain.isNaN()) { g = gain.toDouble(); if (peak > 0f) g = minOf(g, -20 * Math.log10(peak.toDouble())); g = g.coerceIn(-20.0, 6.0) }
        }
        val v = if (g.isNaN()) 0.0 else g
        rgNow = v; rgNowState = v
        // On Android output a boost is not possible, only a cut
        if (::player.isInitialized) player.volume = if (!directReady && v < 0) 10.0.pow(v / 20).toFloat() else 1f
    }

    fun setRg(m: Int) { rgMode = m; prefs().edit().putInt("rg", m).apply(); updateRg() }

    var speed by mutableStateOf(1f)
    /** Digital gain on top of the DAC's own volume, -40 to +12 dB. Above 0 dB the limiter protects against clipping. */
    var appGainDb by mutableStateOf(0f)
    @Volatile var appGain = 1.0
    fun changeAppGain(db: Float) {
        appGainDb = db.coerceIn(-40f, 12f); appGain = 10.0.pow(appGainDb / 20.0)
        prefs().edit().putFloat("again", appGainDb).apply()
    }

    /** Tempo change with pitch kept. Direct USB does it in our own path, Android output through ExoPlayer. */
    fun changeSpeed(s: Float) {
        speed = s.coerceIn(0.5f, 2f)
        if (::player.isInitialized) player.playbackParameters = PlaybackParameters(speed, 1f)
    }

    fun processing() = Sound.dspActive || Bass.running() || rgNowState != 0.0 || (directInfo != null && (DirectSink.stretching || Usb.softGain() != 1.0 || Usb.reduced || appGainDb != 0f))

    fun useTheme(id: String) { themeId = id; prefs().edit().putString("themeId", id).apply() }
    fun useAccent(v: Long) { accentArgb = v; prefs().edit().putLong("accent", v).apply() }
    fun releaseAll() { player.stop(); clearBitPerfect() }

    private val sleep = Runnable { player.pause(); timer = 0 }
    fun sleepIn(minutes: Int) {
        h.removeCallbacks(sleep)
        timer = minutes
        if (minutes > 0) h.postDelayed(sleep, minutes * 60_000L)
    }

    private val reapplyFx = Runnable { applyAndroidEq(); route(current) }

    /** Equalizer for the normal Android output. Direct USB applies the same chain inside our own path. */
    private fun applyAndroidEq() {
        fx?.release(); fx = null
        val c = Sound.chain
        if (!c.active || directWanted) return
        try {
            val n = 64
            val cfg = DynamicsProcessing.Config.Builder(DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 2, true, n, false, 0, false, 0, false).build()
            val e = DynamicsProcessing.Eq(true, true, n)
            for (j in 0 until n)
                e.setBand(j, DynamicsProcessing.EqBand(true, (20 * 1000.0.pow((j + 1.0) / n)).toFloat(), Sound.gainAt(c.filters, 20 * 1000.0.pow((j + .5) / n)).toFloat()))
            cfg.setPreEqAllChannelsTo(e)
            cfg.setInputGainAllChannelsTo(c.preDb.toFloat())
            fx = DynamicsProcessing(0, player.audioSessionId, cfg).apply { enabled = true }
        } catch (_: Exception) { notice = "This phone refused the Android-path EQ. Use Direct USB for DSP." }
    }
}

class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    override fun onCreate() {
        super.onCreate()
        Engine.init(this)
        val vp = VolPlayer(Engine.player); Engine.volPlayer = vp
        session = MediaSession.Builder(this, vp).build()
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

/** Lets the phone's volume buttons, also with the screen off, move the DAC volume while Direct USB is on. */
class VolPlayer(p: Player) : androidx.media3.common.ForwardingPlayer(p) {
    private val subs = java.util.concurrent.CopyOnWriteArrayList<Player.Listener>()
    private fun on() = Engine.directInfo != null
    override fun addListener(listener: Player.Listener) { subs.add(listener); super.addListener(listener) }
    override fun removeListener(listener: Player.Listener) { subs.remove(listener); super.removeListener(listener) }
    override fun getAvailableCommands(): Player.Commands {
        val c = super.getAvailableCommands()
        return if (on()) c.buildUpon().addAll(Player.COMMAND_GET_DEVICE_VOLUME, Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS, Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS, Player.COMMAND_SET_DEVICE_VOLUME, Player.COMMAND_ADJUST_DEVICE_VOLUME).build() else c
    }
    override fun isCommandAvailable(command: Int) = availableCommands.contains(command)
    override fun getDeviceInfo(): androidx.media3.common.DeviceInfo =
        if (on()) androidx.media3.common.DeviceInfo.Builder(androidx.media3.common.DeviceInfo.PLAYBACK_TYPE_REMOTE).setMinVolume(0).setMaxVolume(60).build() else super.getDeviceInfo()
    override fun getDeviceVolume(): Int = if (on()) Math.round(Engine.directVolume * 60f) else super.getDeviceVolume()
    override fun isDeviceMuted(): Boolean = if (on()) false else super.isDeviceMuted()
    override fun setDeviceVolume(volume: Int, flags: Int) { if (on()) Engine.setDacLevel(volume) else super.setDeviceVolume(volume, flags) }
    override fun increaseDeviceVolume(flags: Int) { if (on()) Engine.stepDac(1) else super.increaseDeviceVolume(flags) }
    override fun decreaseDeviceVolume(flags: Int) { if (on()) Engine.stepDac(-1) else super.decreaseDeviceVolume(flags) }
    override fun setDeviceMuted(muted: Boolean, flags: Int) { if (!on()) super.setDeviceMuted(muted, flags) }
    @Suppress("OVERRIDE_DEPRECATION") override fun setDeviceVolume(volume: Int) { if (on()) Engine.setDacLevel(volume) else super.setDeviceVolume(volume) }
    @Suppress("OVERRIDE_DEPRECATION") override fun increaseDeviceVolume() { if (on()) Engine.stepDac(1) else super.increaseDeviceVolume() }
    @Suppress("OVERRIDE_DEPRECATION") override fun decreaseDeviceVolume() { if (on()) Engine.stepDac(-1) else super.decreaseDeviceVolume() }
    fun volChanged() { subs.forEach { it.onDeviceVolumeChanged(deviceVolume, false) } }
    fun infoChanged() { subs.forEach { it.onDeviceInfoChanged(deviceInfo); it.onAvailableCommandsChanged(availableCommands); it.onDeviceVolumeChanged(deviceVolume, false) } }
}
