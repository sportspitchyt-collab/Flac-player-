@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package com.myflac.player

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.util.LruCache
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import kotlin.math.roundToInt
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

val Accent = Color(0xFF8B5CF6)
val Dim = Color.White.copy(alpha = .6f)

class MainActivity : ComponentActivity() {
    private var controller: ListenableFuture<MediaController>? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Engine.init(this)
        enableEdgeToEdge()
        volumeControlStream = AudioManager.STREAM_MUSIC
        requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        controller = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java))).buildAsync()
        setContent { MaterialTheme(darkColorScheme(primary = Accent, background = Color.Black, surface = Color.Black)) { App() } }
    }
    override fun onDestroy() {
        controller?.let { MediaController.releaseFuture(it) }
        super.onDestroy()
    }
}

private val covers = object : LruCache<String, ImageBitmap>(48 * 1024) {
    override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4 / 1024
}

@Composable
fun Cover(uri: Uri?, modifier: Modifier, px: Int = 256, corner: Dp = 10.dp) {
    val c = LocalContext.current
    val key = "$uri@$px"
    val img by produceState(covers.get(key), key) {
        value = covers.get(key) ?: if (uri == null) null else withContext(Dispatchers.IO) {
            try {
                readFlac(c, uri, true).picture?.let { b ->
                    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(b, 0, b.size, o)
                    o.inSampleSize = maxOf(1, maxOf(o.outWidth, o.outHeight) / px)
                    o.inJustDecodeBounds = false
                    BitmapFactory.decodeByteArray(b, 0, b.size, o)?.asImageBitmap()
                }
            } catch (_: Exception) { null }
        }?.also { covers.put(key, it) }
    }
    Box(modifier.clip(RoundedCornerShape(corner)).background(Brush.linearGradient(listOf(Color(0xFF22D3EE), Color(0xFF6366F1), Color(0xFFEC4899)))), Alignment.Center) {
        val i = img
        if (i != null) Image(i, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(Icons.Rounded.MusicNote, null, Modifier.fillMaxSize(.45f), tint = Color.White)
    }
}

@Composable
fun App() {
    var tab by remember { mutableStateOf(0) }
    var album by remember { mutableStateOf<String?>(null) }
    var open by remember { mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { u ->
        if (u != null) {
            Engine.pickContext?.contentResolver?.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            Engine.load(u)
        }
    }
    Engine.pickContext = LocalContext.current
    val tabs = listOf("Home" to Icons.Rounded.Home, "Albums" to Icons.Rounded.Album, "Songs" to Icons.Rounded.MusicNote, "Search" to Icons.Rounded.Search, "Settings" to Icons.Rounded.Settings)
    BackHandler(open || album != null) { if (open) open = false else album = null }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).statusBarsPadding()) {
                AnimatedContent(tab to album, transitionSpec = {
                    (fadeIn(tween(280)) + slideInVertically(tween(280)) { it / 14 }) togetherWith fadeOut(tween(160))
                }, label = "page") { (t, a) ->
                    when {
                        a != null -> AlbumPage(a) { album = null }
                        t == 0 -> Home { album = it }
                        t == 1 -> Albums { album = it }
                        t == 2 -> Songs()
                        t == 3 -> Search()
                        else -> Settings { pick.launch(null) }
                    }
                }
            }
            AnimatedVisibility(Engine.current != null, enter = slideInVertically { it } + fadeIn(), exit = slideOutVertically { it } + fadeOut()) {
                MiniPlayer { open = true }
            }
            NavigationBar(containerColor = Color(0xFF0E0E10)) {
                tabs.forEachIndexed { i, (name, icon) ->
                    NavigationBarItem(tab == i, { tab = i; album = null }, { Icon(icon, name) }, label = { Text(name, maxLines = 1) },
                        colors = NavigationBarItemDefaults.colors(selectedIconColor = Accent, selectedTextColor = Accent, indicatorColor = Accent.copy(alpha = .15f)))
                }
            }
        }
        AnimatedVisibility(open && Engine.current != null,
            enter = slideInVertically(spring(dampingRatio = .85f, stiffness = 320f)) { it },
            exit = slideOutVertically(tween(300)) { it }) { NowPlaying { open = false } }
    }
}

@Composable
fun Title(text: String) = Text(text, Modifier.padding(20.dp, 24.dp, 20.dp, 12.dp), fontSize = 34.sp, fontWeight = FontWeight.Bold, color = Color.White)

@Composable
fun TrackRow(t: Track, onClick: () -> Unit) {
    val on = Engine.current == t
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(20.dp, 7.dp), verticalAlignment = Alignment.CenterVertically) {
        Cover(t.uri, Modifier.size(52.dp), 128, 8.dp)
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Text(t.title, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (on) Accent else Color.White, fontSize = 16.sp)
            Text(t.artist, maxLines = 1, overflow = TextOverflow.Ellipsis, color = Dim, fontSize = 13.sp)
        }
        if (on) Icon(Icons.Rounded.GraphicEq, null, tint = Accent)
    }
}

@Composable
fun AlbumCard(name: String, t: Track, modifier: Modifier, onClick: () -> Unit) {
    Column(modifier.clickable(onClick = onClick)) {
        Cover(t.uri, Modifier.fillMaxWidth().aspectRatio(1f), 384, 12.dp)
        Text(name, Modifier.padding(top = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, color = Color.White, fontSize = 14.sp)
        Text(t.artist, maxLines = 1, overflow = TextOverflow.Ellipsis, color = Dim, fontSize = 12.sp)
    }
}

@Composable
fun Home(onAlbum: (String) -> Unit) {
    val albums = remember(Engine.tracks) { Engine.tracks.groupBy { it.album }.toList() }
    LazyColumn(Modifier.fillMaxSize()) {
        item { Title("Listen now") }
        if (Engine.tracks.isEmpty()) item {
            Text(if (Engine.scanning) "Reading your music..." else "Go to Settings and pick your music folder.", Modifier.padding(20.dp), color = Dim)
        } else {
            item {
                LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    items(albums) { (name, list) -> AlbumCard(name, list.first(), Modifier.width(200.dp)) { onAlbum(name) } }
                }
            }
            val favList = Engine.tracks.filter { it.uri.toString() in Engine.favs }
            if (favList.isNotEmpty()) {
                item { Text("Favorites", Modifier.padding(20.dp, 28.dp, 20.dp, 8.dp), color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold) }
                items(favList) { t -> TrackRow(t) { Engine.play(favList, favList.indexOf(t)) } }
            }
            item { Text("Songs", Modifier.padding(20.dp, 28.dp, 20.dp, 8.dp), color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold) }
            items(Engine.tracks.take(15)) { t -> TrackRow(t) { Engine.play(Engine.tracks, Engine.tracks.indexOf(t)) } }
        }
    }
}

@Composable
fun Albums(onAlbum: (String) -> Unit) {
    val albums = remember(Engine.tracks) { Engine.tracks.groupBy { it.album }.toList().sortedBy { it.first.lowercase() } }
    LazyVerticalGrid(GridCells.Fixed(2), Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp, 0.dp, 20.dp, 20.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        item(span = { GridItemSpan(2) }) { Text("Albums", Modifier.padding(top = 24.dp), fontSize = 34.sp, fontWeight = FontWeight.Bold, color = Color.White) }
        items(albums) { (name, list) -> AlbumCard(name, list.first(), Modifier) { onAlbum(name) } }
    }
}

@Composable
fun AlbumPage(name: String, back: () -> Unit) {
    val list = remember(Engine.tracks, name) { Engine.tracks.filter { it.album == name }.sortedBy { it.no } }
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                IconButton(back, Modifier.align(Alignment.Start).padding(8.dp)) { Icon(Icons.Rounded.ArrowBack, "Back", tint = Accent) }
                Cover(list.firstOrNull()?.uri, Modifier.size(250.dp), 720, 16.dp)
                Text(name, Modifier.padding(20.dp, 18.dp, 20.dp, 4.dp), color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Text(list.firstOrNull()?.artist ?: "", color = Accent)
                Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Button({ Engine.play(list, 0) }) { Icon(Icons.Rounded.PlayArrow, null); Text("  Play") }
                    FilledTonalButton({ if (list.isNotEmpty()) Engine.play(list, list.indices.random(), true) }) { Icon(Icons.Rounded.Shuffle, null); Text("  Shuffle") }
                }
            }
        }
        items(list) { t -> TrackRow(t) { Engine.play(list, list.indexOf(t)) } }
    }
}

@Composable
fun Songs() {
    LazyColumn(Modifier.fillMaxSize()) {
        item { Title("Songs") }
        items(Engine.tracks) { t -> TrackRow(t) { Engine.play(Engine.tracks, Engine.tracks.indexOf(t)) } }
    }
}

@Composable
fun Search() {
    var q by remember { mutableStateOf("") }
    val found = remember(q, Engine.tracks) {
        Engine.tracks.filter { q.isBlank() || listOf(it.title, it.artist, it.album).any { s -> s.contains(q.trim(), true) } }
    }
    Column(Modifier.fillMaxSize()) {
        Title("Search")
        OutlinedTextField(q, { q = it }, Modifier.fillMaxWidth().padding(20.dp, 0.dp, 20.dp, 8.dp), singleLine = true,
            placeholder = { Text("Songs, artists, albums") }, leadingIcon = { Icon(Icons.Rounded.Search, null) }, shape = RoundedCornerShape(14.dp))
        LazyColumn { items(found) { t -> TrackRow(t) { Engine.play(found, found.indexOf(t)) } } }
    }
}

@Composable
fun Settings(pick: () -> Unit) {
    val c = LocalContext.current
    @Composable fun Item(icon: ImageVector, title: String, sub: String, onClick: () -> Unit) =
        ListItem({ Text(title) }, Modifier.clickable(onClick = onClick), supportingContent = { Text(sub) }, leadingContent = { Icon(icon, null, tint = Accent) })
    LazyColumn(Modifier.fillMaxSize()) {
        item { Title("Settings") }
        item { Item(Icons.Rounded.Folder, "Music folder", if (Engine.scanning) "Reading..." else "${Engine.tracks.size} songs. Tap to choose a folder", pick) }
        item { Text("Output", Modifier.padding(20.dp, 20.dp, 20.dp, 4.dp), color = Dim) }
        item {
            ListItem({ Text("Direct USB (Audiocular Spark)") },
                supportingContent = { Text(
                    when {
                        Engine.directInfo != null -> Engine.directInfo!!
                        Engine.directWanted && !Usb.present(c) -> "On, waiting for the Spark to be plugged in"
                        Engine.directWanted -> "On. Starts with the next song"
                        else -> "Off. Using Android audio" }) },
                leadingContent = { Icon(Icons.Rounded.Usb, null, tint = Accent) },
                trailingContent = { Switch(Engine.directWanted, { Engine.setDirect(it) }) })
        }
        if (Engine.notice.isNotEmpty()) item { Text(Engine.notice, Modifier.padding(20.dp, 0.dp), color = Accent, fontSize = 13.sp) }
        item {
            Text("Direct mode sends your music to the Spark with our own driver, skipping Android's mixer. The volume then controls the Spark itself and starts quiet. Turn it up slowly with the IEMs in.",
                Modifier.padding(20.dp, 6.dp), color = Dim, fontSize = 12.sp)
        }
        item { Text("Equalizer", Modifier.padding(20.dp, 20.dp, 20.dp, 4.dp), color = Dim) }
        items(Engine.eqNames.indices.toList()) { i ->
            Row(Modifier.fillMaxWidth().clickable { Engine.selectEq(i) }.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                RadioButton(Engine.eq == i, { Engine.selectEq(i) })
                Text(Engine.eqNames[i] + if (i in 1..3) "  (KZ Castor)" else "", color = Color.White)
            }
        }
        item {
            Text("Custom EQ bands (Hz). Moving a slider switches to Custom.", Modifier.padding(20.dp, 16.dp, 20.dp, 4.dp), color = Dim, fontSize = 13.sp)
            LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(Engine.shapes) { (name, v) -> AssistChip({ Engine.setShape(v) }, { Text(name) }) }
            }
        }
        items(Engine.bandNames.indices.toList()) { i ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(Engine.bandNames[i], Modifier.width(40.dp), color = Color.White, fontSize = 13.sp)
                Slider(Engine.gains[i], { Engine.setBand(i, (it * 2).roundToInt() / 2f) }, Modifier.weight(1f), valueRange = -12f..12f)
                Text("%+.1f".format(Engine.gains[i]), Modifier.width(48.dp), color = Dim, fontSize = 13.sp)
            }
        }
        item { Text("Offline", Modifier.padding(20.dp, 24.dp, 20.dp, 4.dp), color = Dim) }
        item { Text("This app has no internet permission. Everything stays on your phone.", Modifier.padding(20.dp, 0.dp, 20.dp, 32.dp), color = Color.White, fontSize = 14.sp) }
    }
}

@Composable
fun MiniPlayer(open: () -> Unit) {
    val t = Engine.current ?: return
    Row(Modifier.padding(10.dp, 6.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color(0xFF1C1C20)).clickable(onClick = open).padding(8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Cover(t.uri, Modifier.size(46.dp), 128, 10.dp)
        Text(t.title, Modifier.weight(1f).padding(horizontal = 12.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, color = Color.White)
        IconButton({ toggle() }) { Icon(if (Engine.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, "Play or pause", tint = Color.White) }
        IconButton({ Engine.player.seekToNext() }) { Icon(Icons.Rounded.SkipNext, "Next", tint = Color.White) }
    }
}

fun toggle() {
    val p = Engine.player
    if (p.isPlaying) p.pause() else { Engine.route(Engine.info); p.play() }
}

fun time(ms: Long): String {
    val s = ms.coerceAtLeast(0) / 1000
    return "%d:%02d".format(s / 60, s % 60)
}

@Composable
fun NowPlaying(close: () -> Unit) {
    val t = Engine.current ?: return
    var view by remember { mutableStateOf(0) }
    var pos by remember { mutableStateOf(0L) }
    var dur by remember { mutableStateOf(0L) }
    var drag by remember { mutableStateOf<Float?>(null) }
    var timerMenu by remember { mutableStateOf(false) }
    var path by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        while (true) {
            pos = Engine.player.currentPosition
            dur = Engine.player.duration.coerceAtLeast(0)
            delay(250)
        }
    }
    val scale by animateFloatAsState(if (Engine.playing) 1f else .78f, spring(dampingRatio = .6f, stiffness = 260f), label = "art")
    Box(Modifier.fillMaxSize().background(Color.Black).clickable(enabled = false) {}) {
        Crossfade(t.uri, animationSpec = tween(700), label = "bg") { Cover(it, Modifier.fillMaxSize().blur(90.dp), 96, 0.dp) }
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .55f)))
        Column(Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 26.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            IconButton(close) { Icon(Icons.Rounded.KeyboardArrowDown, "Close", Modifier.size(40.dp), tint = Dim) }
            Box(Modifier.weight(1f).fillMaxWidth(), Alignment.Center) {
                AnimatedContent(view, transitionSpec = { (fadeIn(tween(300)) + scaleIn(initialScale = .94f)) togetherWith fadeOut(tween(180)) }, label = "view") { v ->
                    when (v) {
                        1 -> Lyrics(pos)
                        2 -> Queue()
                        else -> Box(Modifier.fillMaxSize(), Alignment.Center) {
                            Cover(t.uri, Modifier.fillMaxWidth().aspectRatio(1f, matchHeightConstraintsFirst = true).scale(scale).shadow(30.dp, RoundedCornerShape(18.dp)), 900, 18.dp)
                        }
                    }
                }
            }
            Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                Text(t.title, maxLines = 1, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.basicMarquee())
                Text(t.artist, maxLines = 1, overflow = TextOverflow.Ellipsis, color = Dim, fontSize = 17.sp)
                val f = Engine.info
                Text((if (f != null && f.rate > 0) "FLAC  ${f.bits}-bit / ${f.rate / 1000.0} kHz  ·  " else "") + (Engine.directInfo ?: Engine.output), color = Accent, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
            }
            Slider(drag ?: if (dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else 0f, { drag = it },
                onValueChangeFinished = { drag?.let { Engine.player.seekTo((it * dur).toLong()) }; drag = null },
                colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White))
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                Text(time(pos), color = Dim, fontSize = 12.sp)
                Text("-" + time(dur - pos), color = Dim, fontSize = 12.sp)
            }
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
                IconButton({ Engine.shuffle = !Engine.shuffle; Engine.player.shuffleModeEnabled = Engine.shuffle }) {
                    Icon(Icons.Rounded.Shuffle, "Shuffle", tint = if (Engine.shuffle) Accent else Dim) }
                IconButton({ Engine.player.seekToPrevious() }, Modifier.size(60.dp)) { Icon(Icons.Rounded.SkipPrevious, "Previous", Modifier.size(48.dp), tint = Color.White) }
                IconButton({ toggle() }, Modifier.size(78.dp)) { Icon(if (Engine.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, "Play or pause", Modifier.size(66.dp), tint = Color.White) }
                IconButton({ Engine.player.seekToNext() }, Modifier.size(60.dp)) { Icon(Icons.Rounded.SkipNext, "Next", Modifier.size(48.dp), tint = Color.White) }
                IconButton({
                    Engine.repeatMode = (Engine.repeatMode + 2) % 3
                    Engine.player.repeatMode = Engine.repeatMode
                }) {
                    Icon(if (Engine.repeatMode == Player.REPEAT_MODE_ONE) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat, "Repeat", tint = if (Engine.repeatMode != Player.REPEAT_MODE_OFF) Accent else Dim) }
            }
            if (path) AlertDialog({ path = false }, confirmButton = { TextButton({ path = false }) { Text("Close") } }, title = { Text("Signal path") }, text = {
                val f = Engine.info
                val src = if (f != null && f.rate > 0) "FLAC ${f.bits}-bit / ${f.rate / 1000.0} kHz" else "FLAC"
                val eqText = if (Engine.eq == 0) "none (bit-perfect)" else Engine.eqNames[Engine.eq]
                Text(if (Engine.directInfo != null) "$src\n-> Android FLAC decoder (lossless)\n-> EQ: $eqText\n-> our USB driver, 32-bit, no Android mixer\n-> ${Usb.name}\nVolume: DAC hardware"
                else "$src\n-> Android FLAC decoder\n-> EQ: $eqText\n-> Android audio, ${Engine.output}\nVolume: Android")
            })
            Volume()
            Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), Arrangement.SpaceEvenly) {
                IconButton({ view = if (view == 1) 0 else 1 }) { Icon(Icons.Rounded.Lyrics, "Lyrics", tint = if (view == 1) Accent else Dim) }
                IconButton({ Engine.toggleFav(t) }) { Icon(if (t.uri.toString() in Engine.favs) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder, "Favorite", tint = if (t.uri.toString() in Engine.favs) Accent else Dim) }
                IconButton({ path = true }) { Icon(Icons.Rounded.Route, "Signal path", tint = if (Engine.directInfo != null) Accent else Dim) }
                Box {
                    IconButton({ timerMenu = true }) { Icon(Icons.Rounded.Bedtime, "Sleep timer", tint = if (Engine.timer > 0) Accent else Dim) }
                    DropdownMenu(timerMenu, { timerMenu = false }) {
                        listOf(0, 15, 30, 45, 60).forEach { m ->
                            DropdownMenuItem({ Text(if (m == 0) "Timer off" else "$m minutes") }, { Engine.sleepIn(m); timerMenu = false })
                        }
                    }
                }
                IconButton({ view = if (view == 2) 0 else 2 }) { Icon(Icons.Rounded.QueueMusic, "Up next", tint = if (view == 2) Accent else Dim) }
            }
        }
    }
}

@Composable
fun Volume() {
    val c = LocalContext.current
    val am = remember { c.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val max = remember { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1) }
    var v by remember { mutableStateOf(am.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max) }
    LaunchedEffect(Unit) { while (true) { delay(700); v = am.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max } }
    val direct = Engine.directInfo != null
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Rounded.VolumeDown, null, tint = Dim)
        Slider(if (direct) Engine.directVolume else v,
            { if (direct) Engine.changeDirectVolume(it) else { v = it; am.setStreamVolume(AudioManager.STREAM_MUSIC, (it * max).toInt(), 0) } },
            Modifier.weight(1f).padding(horizontal = 8.dp),
            colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White.copy(alpha = .8f)))
        if (direct) Text(Usb.dbText(Engine.directVolume), color = Dim, fontSize = 12.sp) else Icon(Icons.Rounded.VolumeUp, null, tint = Dim)
    }
}

private val stamp = Regex("""\[(\d+):(\d+(?:[.:]\d+)?)]""")

@Composable
fun Lyrics(pos: Long) {
    val raw = Engine.lyrics
    if (raw.isNullOrBlank()) {
        Box(Modifier.fillMaxSize(), Alignment.Center) { Text("No lyrics for this song", color = Dim) }
        return
    }
    val lines = remember(raw) {
        raw.lines().flatMap { line ->
            val text = line.replace(stamp, "").trim()
            stamp.findAll(line).map { m ->
                ((m.groupValues[1].toLong() * 60 + m.groupValues[2].replace(':', '.').toDouble()) * 1000).toLong() to text
            }.toList()
        }.filter { it.second.isNotEmpty() }.sortedBy { it.first }
    }
    if (lines.isEmpty()) {
        LazyColumn(Modifier.fillMaxSize()) { item { Text(raw, color = Color.White, fontSize = 22.sp, lineHeight = 34.sp) } }
        return
    }
    val now = lines.indexOfLast { it.first <= pos }
    val state = rememberLazyListState()
    LaunchedEffect(now) { if (now >= 0) state.animateScrollToItem(now, -250) }
    LazyColumn(Modifier.fillMaxSize(), state) {
        items(lines.size) { i ->
            val a by animateFloatAsState(if (i == now) 1f else .35f, tween(350), label = "line")
            Text(lines[i].second, Modifier.fillMaxWidth().clickable { Engine.player.seekTo(lines[i].first) }.padding(vertical = 12.dp).alpha(a),
                color = Color.White, fontSize = 27.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
fun Queue() {
    val list = Engine.queue
    LazyColumn(Modifier.fillMaxSize()) {
        item { Text("Up next", Modifier.padding(bottom = 8.dp), color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold) }
        items(list.size) { i ->
            val t = list[i]
            Row(Modifier.fillMaxWidth().clickable { Engine.player.seekTo(i, 0); Engine.player.play() }.padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                Cover(t.uri, Modifier.size(46.dp), 128, 8.dp)
                Text(t.title, Modifier.padding(start = 12.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (t == Engine.current) Accent else Color.White)
            }
        }
    }
}
