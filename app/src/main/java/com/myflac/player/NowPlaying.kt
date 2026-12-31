@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
package com.myflac.player

import android.content.Context
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.LruCache
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.*

fun toggle() {
    val p = Engine.player
    if (p.isPlaying) p.pause() else { Engine.route(Engine.current); Engine.resume() }
}

@Composable
fun BadgeChip(onClick: () -> Unit) {
    val (text, kind) = Engine.badge()
    val col = when (kind) { 0 -> Color(0xFF34D399); 1 -> Color(0xFFFBBF24); else -> Color.White.copy(alpha = .7f) }
    Text(text, Modifier.clip(RoundedCornerShape(50)).background(col.copy(alpha = .16f)).clickable(onClick = onClick).padding(12.dp, 5.dp), color = col, fontSize = 11.sp, fontWeight = FontWeight.Bold)
}

@Composable
fun AudioInfo(close: () -> Unit) {
    val t = Engine.current
    val direct = Engine.directInfo != null
    val rows = listOf(
        "Source format" to (t?.ext?.uppercase() ?: "-"),
        "Source sample rate" to (if (t != null && t.rate > 0) "${t.rate / 1000.0} kHz" else "unknown"),
        "Source bit depth" to (if (t != null && t.bits > 0) "${t.bits}-bit" else "n/a or unknown"),
        "Bitrate" to (if (t != null && t.bitrate > 0) "${t.bitrate} kbps" else "unknown"),
        "Channels" to (t?.channels?.toString() ?: "-"),
        "Output device" to Engine.outputDevice(),
        "Output sample rate" to (if (direct) "${Usb.rate / 1000.0} kHz (read back from the DAC)" else "not available (Android mixer decides)"),
        "Output bit depth" to (if (direct) "32-bit USB slot, source ${t?.bits?.takeIf { it > 0 } ?: "?"}-bit left-aligned" else "not available"),
        "Playback mode" to Engine.badge().first,
        "Processing" to (if (Sound.dspActive) "EQ / bass / balance / crossfeed active" else "none"),
        "Bass enhancer" to (if (Bass.running()) Bass.modeNames[Bass.mode] + ", level lowered %.1f dB, limiter hits %d".format(Bass.headroomDb, Bass.limited) else if (Bass.on) "on, but only works in Direct USB" else "off"),
        "ReplayGain applied" to (if (Engine.rgNowState != 0.0) "%+.1f dB (%s)".format(Engine.rgNowState, if (Engine.rgMode == 2) "album" else "track") else if (Engine.rgMode == 0) "off" else "none (no tag in this file)"),
        "Crossfeed" to listOf("off", "light", "medium", "strong")[Sound.cross],
        "USB underruns" to (if (direct) "${Native.under() * 2} ms of silence in ${Native.underEv()} events (app did not feed in time)" else "n/a"),
        "USB bus errors" to (if (direct) "${Native.isoErr() * 2} ms lost in ${Native.isoEv()} events (DAC link dropped packets)" else "n/a"),
        "USB error type" to (if (direct) errName(Native.lastErr()) + ", " + Native.errPk() + " bad packets" else "n/a"),
        "USB thread priority" to (if (direct) Native.prio().let { if (it == 99) "not started" else if (it <= -10) "$it (high)" else "$it (normal, the phone refused the audio priority)" } else "n/a"),
        "USB thread worst delay" to (if (direct) "${Native.maxGap()} ms (gaps start above about 90 ms)" else "n/a"),
        "Last USB gap" to (if (direct) Native.lastEv().let { if (it < 0) "none" else "%.1f s after a song start or seek".format(it / 1000.0) } else "n/a"),
        "Library scan" to (if (Library.scanning) "running now (can steal CPU from playback)" else "idle"),
        "Clipped samples" to (if (direct) DirectSink.clips.toString() else "n/a"),
        "Start of song" to (if (direct) "short fade-in (about 40 ms) after start or seek" else "n/a"))
    val cm = androidx.compose.ui.platform.LocalClipboardManager.current
    AlertDialog(close, confirmButton = { TextButton(close) { Text("Close") } },
        dismissButton = { TextButton({ cm.setText(androidx.compose.ui.text.AnnotatedString(rows.joinToString("\n") { it.first + ": " + it.second })) }) { Text("Copy report") } },
        title = { Text("Audio information") }, text = {
        Column { rows.forEach { (a, b) -> Column(Modifier.padding(vertical = 3.dp)) { Text(a, fontSize = 11.sp, color = Pal.dim); Text(b, fontSize = 14.sp) } } }
    })
}

@Composable
fun NowPlaying(close: () -> Unit, openSound: () -> Unit) {
    val t = Engine.current ?: return
    var view by remember { mutableStateOf(0) }
    var pos by remember { mutableStateOf(0L) }
    var dur by remember { mutableStateOf(0L) }
    var drag by remember { mutableStateOf<Float?>(null) }
    var timerMenu by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf(false) }
    var speedDlg by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        while (true) {
            pos = Engine.player.currentPosition
            dur = Engine.player.duration.coerceAtLeast(0)
            delay(250)
        }
    }
    val scale by animateFloatAsState(if (Engine.playing) 1f else .78f, spring(dampingRatio = .6f, stiffness = 260f), label = "art")
    val breathe by rememberInfiniteTransition(label = "br").animateFloat(1f, 1.03f, infiniteRepeatable(tween(Fx.ms(2800), easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "br")
    val drift by rememberInfiniteTransition(label = "dr").animateFloat(0f, 1f, infiniteRepeatable(tween(Fx.ms(30000), easing = LinearEasing), RepeatMode.Reverse), label = "dr")
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Crossfade(t.uri, animationSpec = tween(Fx.ms(700)), label = "bg") {
            Cover(it, Modifier.fillMaxSize().graphicsLayer { if (Fx.use(Fx.flow)) { val z = 1.25f + .1f * drift; scaleX = z; scaleY = z; translationX = (drift - .5f) * size.width * .12f; translationY = (.5f - drift) * size.height * .06f } }.blur(90.dp), 96, 0.dp)
        }
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .58f)))
        Column(Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(close) { Icon(Icons.Rounded.KeyboardArrowDown, "Close", Modifier.size(38.dp), tint = Color.White.copy(alpha = .7f)) }
                Spacer(Modifier.weight(1f))
                BadgeChip { info = true }
                Spacer(Modifier.weight(1f))
                IconButton({ info = true }) { Icon(Icons.Rounded.Info, "Audio information", tint = Color.White.copy(alpha = .7f)) }
            }
            Box(Modifier.weight(1f).fillMaxWidth().pointerInput(Unit) {
                var dx = 0f
                detectHorizontalDragGestures({ dx = 0f }, { if (dx < -140) Engine.player.seekToNext() else if (dx > 140) Engine.player.seekToPrevious() }, { }, { _, d -> dx += d })
            }, Alignment.Center) {
                AnimatedContent(view, transitionSpec = { (fadeIn(tween(300)) + scaleIn(initialScale = .94f)) togetherWith fadeOut(tween(180)) }, label = "view") { v ->
                    when (v) {
                        1 -> LyricsView(t, pos)
                        2 -> QueueView()
                        else -> Box(Modifier.fillMaxSize(), Alignment.Center) {
                            Cover(t.uri, Modifier.fillMaxWidth().aspectRatio(1f, matchHeightConstraintsFirst = true).scale(scale * (if (Engine.playing && Fx.use(Fx.art)) breathe else 1f)).shadow(30.dp, RoundedCornerShape(18.dp)), 900, 18.dp)
                        }
                    }
                }
            }
            Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
                Text(t.title, maxLines = 1, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.basicMarquee())
                Text(t.artist + "  ·  " + t.album, maxLines = 1, overflow = TextOverflow.Ellipsis, color = Color.White.copy(alpha = .65f), fontSize = 15.sp)
                Text((if (t.rate > 0) t.ext.uppercase() + "  " + (if (t.bits > 0) "${t.bits}-bit / " else "") + "${t.rate / 1000.0} kHz" else t.ext.uppercase()) + (Engine.directInfo?.let { "  ·  " + Usb.name } ?: ""),
                    color = Accent, fontSize = 12.sp, modifier = Modifier.padding(top = 3.dp))
            }
            Slider(drag ?: if (dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else 0f, { drag = it },
                onValueChangeFinished = { drag?.let { Engine.player.seekTo((it * dur).toLong()) }; drag = null },
                colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f), Alignment.CenterStart) { Text(time(pos), color = Color.White.copy(alpha = .6f), fontSize = 12.sp) }
                Box(Modifier.weight(1f), Alignment.Center) {
                    Text(speedText(Engine.speed),
                        Modifier.clip(RoundedCornerShape(50)).background(if (Engine.speed == 1f) Color.White.copy(alpha = .1f) else Accent.copy(alpha = .3f)).clickable { speedDlg = true }.padding(12.dp, 4.dp),
                        color = if (Engine.speed == 1f) Color.White.copy(alpha = .8f) else Accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
                Box(Modifier.weight(1f), Alignment.CenterEnd) { Text("-" + time(((dur - pos) / Engine.speed).toLong()), color = Color.White.copy(alpha = .6f), fontSize = 12.sp) }
            }
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
                IconButton({ Engine.shuffle = !Engine.shuffle; Engine.player.shuffleModeEnabled = Engine.shuffle }) { Icon(Icons.Rounded.Shuffle, "Shuffle", tint = if (Engine.shuffle) Accent else Color.White.copy(alpha = .6f)) }
                IconButton({ Engine.player.seekToPrevious() }, Modifier.size(56.dp)) { Icon(Icons.Rounded.SkipPrevious, "Previous", Modifier.size(44.dp), tint = Color.White) }
                IconButton({ toggle() }, Modifier.size(72.dp)) { AnimatedContent(Engine.playing, transitionSpec = { (fadeIn(tween(Fx.ms(180))) + scaleIn(initialScale = .6f)) togetherWith (fadeOut(tween(Fx.ms(120))) + scaleOut(targetScale = .6f)) }, label = "pp") { p -> Icon(if (p) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, "Play or pause", Modifier.size(62.dp), tint = Color.White) } }
                IconButton({ Engine.player.seekToNext() }, Modifier.size(56.dp)) { Icon(Icons.Rounded.SkipNext, "Next", Modifier.size(44.dp), tint = Color.White) }
                IconButton({ Engine.repeatMode = (Engine.repeatMode + 2) % 3; Engine.player.repeatMode = Engine.repeatMode }) {
                    Icon(if (Engine.repeatMode == Player_REPEAT_ONE) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat, "Repeat", tint = if (Engine.repeatMode != 0) Accent else Color.White.copy(alpha = .6f)) }
            }
            Column(Modifier.fillMaxWidth().padding(top = 6.dp).clip(RoundedCornerShape(16.dp)).background(Color.White.copy(alpha = .09f)).glassEdge(RoundedCornerShape(16.dp)).padding(14.dp, 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("DEEP BASS ENHANCEMENT", Modifier.weight(1f), color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    Text("%d%%  (+%.1f dB)".format(Sound.bass, Sound.bassDb(Sound.bass)), color = Accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
                Slider(Sound.bass / 100f, { Sound.putBass((it * 100).roundToInt()) }, colors = SliderDefaults.colors(thumbColor = Accent, activeTrackColor = Accent))
                if (Sound.bass > 0 && Sound.dspActive) Text("Digital processing is on. Output is no longer bit-perfect. Level is lowered ${"%.1f".format(Sound.headroomDb)} dB to avoid clipping.", color = Color(0xFFFBBF24), fontSize = 10.sp, lineHeight = 13.sp)
            }
            Volume()
            Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), Arrangement.SpaceEvenly) {
                IconButton({ view = if (view == 1) 0 else 1 }) { Icon(Icons.Rounded.Lyrics, "Lyrics", tint = if (view == 1) Accent else Color.White.copy(alpha = .6f)) }
                IconButton({ Library.toggleFav(t) }) { Icon(if (t.id in Library.favs) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder, "Favorite", tint = if (t.id in Library.favs) Accent else Color.White.copy(alpha = .6f)) }
                IconButton(openSound) { Icon(Icons.Rounded.Tune, "Equalizer", tint = if (Sound.dspActive) Accent else Color.White.copy(alpha = .6f)) }
                Box {
                    IconButton({ timerMenu = true }) { Icon(Icons.Rounded.Bedtime, "Sleep timer", tint = if (Engine.timer > 0) Accent else Color.White.copy(alpha = .6f)) }
                    DropdownMenu(timerMenu, { timerMenu = false }) { listOf(0, 15, 30, 45, 60).forEach { m -> DropdownMenuItem({ Text(if (m == 0) "Timer off" else "$m minutes") }, { Engine.sleepIn(m); timerMenu = false }) } }
                }
                IconButton({ view = if (view == 2) 0 else 2 }) { Icon(Icons.Rounded.QueueMusic, "Queue", tint = if (view == 2) Accent else Color.White.copy(alpha = .6f)) }
            }
        }
        if (info) AudioInfo { info = false }
        if (speedDlg) SpeedDialog { speedDlg = false }
    }
}

const val Player_REPEAT_ONE = 1

@Composable
fun Volume() {
    val c = LocalContext.current
    val am = remember { c.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val max = remember { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1) }
    var v by remember { mutableStateOf(am.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max) }
    LaunchedEffect(Unit) { while (true) { delay(700); v = am.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max } }
    val direct = Engine.directInfo != null
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Rounded.VolumeDown, null, tint = Color.White.copy(alpha = .6f))
        Slider(if (direct) Engine.directVolume else v,
            { if (direct) Engine.changeDirectVolume(it) else { v = it; am.setStreamVolume(AudioManager.STREAM_MUSIC, (it * max).toInt(), 0) } },
            Modifier.weight(1f).padding(horizontal = 8.dp), colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White.copy(alpha = .8f)))
        if (direct) Text(Usb.dbText(Engine.directVolume), color = Color.White.copy(alpha = .6f), fontSize = 12.sp) else Icon(Icons.Rounded.VolumeUp, null, tint = Color.White.copy(alpha = .6f))
    }
    if (direct) Row(verticalAlignment = Alignment.CenterVertically) {
        Text("App", color = Color.White.copy(alpha = .6f), fontSize = 12.sp, modifier = Modifier.width(34.dp))
        Slider(Engine.appGainDb, { Engine.changeAppGain((it * 2).roundToInt() / 2f) }, Modifier.weight(1f).height(28.dp).padding(horizontal = 8.dp), valueRange = -40f..12f,
            colors = SliderDefaults.colors(thumbColor = Accent, activeTrackColor = Accent))
        Text("%+.1f dB".format(Engine.appGainDb), color = if (Engine.appGainDb > 0f) Color(0xFFFBBF24) else Color.White.copy(alpha = .6f), fontSize = 12.sp)
    }
}

private val stamp = Regex("""\[(\d+):(\d+(?:[.:]\d+)?)]""")

@Composable
fun LyricsView(t: Track, rawPos: Long) {
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) Engine.setManualLyrics(t, u) }
    var paste by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    val pos = rawPos + Engine.lyricsOffset
    val raw = Engine.lyrics
    val synced = !raw.isNullOrBlank() && stamp.containsMatchIn(raw)
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            TextButton({ pick.launch(arrayOf("*/*")) }) { Text("Change file", fontSize = 12.sp) }
            TextButton({ text = raw ?: ""; paste = true }) { Text("Type / paste", fontSize = 12.sp) }
            TextButton({ Engine.changeLyricsSize(Engine.lyricsSize - 0.1f) }) { Text("A-", fontSize = 13.sp, fontWeight = FontWeight.Bold) }
            TextButton({ Engine.changeLyricsSize(Engine.lyricsSize + 0.1f) }) { Text("A+", fontSize = 13.sp, fontWeight = FontWeight.Bold) }
        }
        if (synced) Row(Modifier.fillMaxWidth(), Arrangement.Center, Alignment.CenterVertically) {
            OutlinedButton({ Engine.setLyricsOffset(t, Engine.lyricsOffset - 500) }) { Text("-0.5 s", fontSize = 13.sp, color = Color.White) }
            Text("%+.1f s".format(Engine.lyricsOffset / 1000.0), Modifier.padding(horizontal = 14.dp), color = Accent, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            OutlinedButton({ Engine.setLyricsOffset(t, Engine.lyricsOffset + 500) }) { Text("+0.5 s", fontSize = 13.sp, color = Color.White) }
            if (Engine.lyricsOffset != 0) TextButton({ Engine.setLyricsOffset(t, 0) }) { Text("Reset", fontSize = 12.sp) }
        }
        if (Engine.lyricsFrom.isNotEmpty()) Text("Lyrics: " + Engine.lyricsFrom + if (synced) "  ·  + shows lines sooner" else "", color = Color.White.copy(alpha = .4f), fontSize = 11.sp)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (raw.isNullOrBlank()) {
                Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
                    Text("No lyrics for this song", color = Color.White.copy(alpha = .6f))
                    Text("Put a .lrc file next to it, or choose a file, or paste the words.", color = Color.White.copy(alpha = .4f), fontSize = 12.sp)
                }
            } else {
                val lines = remember(raw) {
                    raw.lines().flatMap { line ->
                        val tx = line.replace(stamp, "").trim()
                        stamp.findAll(line).map { m -> ((m.groupValues[1].toLong() * 60 + m.groupValues[2].replace(':', '.').toDouble()) * 1000).toLong() to tx }.toList()
                    }.filter { it.second.isNotEmpty() }.sortedBy { it.first }
                }
                if (lines.isEmpty()) {
                    LazyColumn(Modifier.fillMaxSize()) { item { Text(raw, color = Color.White, fontSize = (22 * Engine.lyricsSize).sp, lineHeight = (34 * Engine.lyricsSize).sp) } }
                } else {
                    val now = lines.indexOfLast { it.first <= pos }
                    val state = rememberLazyListState()
                    LaunchedEffect(now) { if (now >= 0) state.animateScrollToItem(now, -250) }
                    LazyColumn(Modifier.fillMaxSize(), state) {
                        items(lines.size) { i ->
                            val a by animateFloatAsState(if (i == now) 1f else .35f, tween(350), label = "line")
                            val sc by animateFloatAsState(if (i == now) 1f else .94f, spring(dampingRatio = .8f, stiffness = 300f), label = "lines")
                            Text(lines[i].second, Modifier.fillMaxWidth().clickable { Engine.player.seekTo((lines[i].first - Engine.lyricsOffset).coerceAtLeast(0)) }.padding(vertical = 12.dp).alpha(a).scale(sc),
                                color = Color.White, fontSize = (27 * Engine.lyricsSize).sp, lineHeight = (34 * Engine.lyricsSize).sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
    if (paste) AlertDialog({ paste = false }, title = { Text("Lyrics for this song") },
        text = { OutlinedTextField(text, { text = it }, Modifier.heightIn(min = 200.dp), placeholder = { Text("Paste plain words, or lines like [01:23.45] words") }) },
        confirmButton = { TextButton({ Engine.setPastedLyrics(t, text); paste = false }) { Text("Save") } },
        dismissButton = { TextButton({ paste = false }) { Text("Cancel") } })
}

@Composable
fun QueueView() {
    val list = Engine.queue
    var save by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Queue (${list.size})", Modifier.weight(1f), color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            TextButton({ save = true }, enabled = list.isNotEmpty()) { Text("Save") }
            TextButton({ Engine.clearQueue() }, enabled = list.isNotEmpty()) { Text("Clear") }
        }
        LazyColumn(Modifier.fillMaxSize()) {
            items(list.size) { i ->
                val t = list[i]
                val on = i == Engine.player.currentMediaItemIndex
                Row(Modifier.fillMaxWidth().clickable { Engine.player.seekTo(i, 0); Engine.player.play() }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Cover(t.uri, Modifier.size(42.dp), 96, 8.dp)
                    Text(t.title, Modifier.weight(1f).padding(horizontal = 10.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (on) Accent else Color.White, fontSize = 14.sp)
                    IconButton({ Engine.moveInQueue(i, i - 1) }, Modifier.size(34.dp), enabled = i > 0) { Icon(Icons.Rounded.KeyboardArrowUp, "Move up", tint = Color.White.copy(alpha = .7f)) }
                    IconButton({ Engine.moveInQueue(i, i + 1) }, Modifier.size(34.dp), enabled = i < list.size - 1) { Icon(Icons.Rounded.KeyboardArrowDown, "Move down", tint = Color.White.copy(alpha = .7f)) }
                    IconButton({ Engine.removeFromQueue(i) }, Modifier.size(34.dp)) { Icon(Icons.Rounded.Close, "Remove", tint = Color.White.copy(alpha = .7f)) }
                }
            }
        }
    }
    if (save) AlertDialog({ save = false }, title = { Text("Save queue as playlist") },
        text = { OutlinedTextField(name, { name = it }, singleLine = true, placeholder = { Text("Playlist name") }) },
        confirmButton = { TextButton({ if (Library.createPlaylist(name, list.map { it.id })) { name = ""; save = false } }) { Text("Save") } },
        dismissButton = { TextButton({ save = false }) { Text("Cancel") } })
}

@Composable
fun MiniPlayer(open: () -> Unit) {
    val t = Engine.current ?: return
    Row(Modifier.padding(10.dp, 6.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Pal.card).glassEdge(RoundedCornerShape(16.dp)).clickable(onClick = open).padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Cover(t.uri, Modifier.size(46.dp), 128, 10.dp)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(t.title, maxLines = 1, overflow = TextOverflow.Ellipsis, color = Pal.fg)
            Text(Engine.badge().first, maxLines = 1, color = Pal.dim, fontSize = 10.sp)
        }
        IconButton({ toggle() }) { AnimatedContent(Engine.playing, transitionSpec = { (fadeIn(tween(160)) + scaleIn(initialScale = .6f)) togetherWith (fadeOut(tween(100)) + scaleOut(targetScale = .6f)) }, label = "mpp") { p -> Icon(if (p) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, "Play or pause", tint = Pal.fg) } }
        IconButton({ Engine.player.seekToNext() }) { Icon(Icons.Rounded.SkipNext, "Next", tint = Pal.fg) }
    }
}

@Composable
fun SpeedDialog(close: () -> Unit) {
    AlertDialog(close, title = { Text("Playback speed") },
        text = {
            Column {
                Text(speedText(Engine.speed), color = Accent, fontSize = 28.sp, fontWeight = FontWeight.Bold)
                Slider(Engine.speed, { Engine.changeSpeed((it * 20).roundToInt() / 20f) }, valueRange = 0.5f..2f, steps = 29)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f).forEach { s -> FilterChip(Engine.speed == s, { Engine.changeSpeed(s) }, { Text(if (s == 1f) "1×" else "$s×".replace(".0×", "×")) }) }
                }
                Text("Pitch stays the same. In Direct USB this is processing, so output is not bit-perfect. On Android output only 16-bit files change speed.", color = Color.Gray, fontSize = 11.sp, lineHeight = 14.sp, modifier = Modifier.padding(top = 10.dp))
            }
        },
        confirmButton = { TextButton(close) { Text("Done") } },
        dismissButton = { TextButton({ Engine.changeSpeed(1f) }) { Text("Reset to 1×") } })
}

fun speedText(s: Float): String = if (s == s.toInt().toFloat()) "${s.toInt()}×" else "%.2f".format(s).trimEnd('0') + "×"

fun errName(c: Int) = when (c) {
    0 -> "none"
    -18 -> "-18 EXDEV, packets missed their time slot"
    -71 -> "-71 EPROTO, bus protocol error"
    -84 -> "-84 EILSEQ, bit error on the cable"
    -75 -> "-75 EOVERFLOW, DAC sent or took too much"
    -2 -> "-2 ENOENT, stream stopped"
    -108 -> "-108 ESHUTDOWN, link shut down"
    -19 -> "-19 ENODEV, DAC went away"
    else -> c.toString()
}
