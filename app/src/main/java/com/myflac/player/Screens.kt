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
import androidx.compose.ui.composed
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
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

val Accent: Color get() = Pal.accent
val Accent2: Color get() = Pal.accent2

object Pal {
    var theme by mutableStateOf(Themes.list[0])
    var accentOverride by mutableStateOf<Color?>(null)
    val dark get() = theme.dark
    val bg get() = theme.bg
    val card get() = theme.card
    val nav get() = theme.nav
    val fg get() = theme.fg
    val dim get() = theme.fg.copy(alpha = if (theme.dark) .6f else .55f)
    val accent get() = accentOverride ?: theme.accent
    val accent2 get() = accentOverride?.let { lerp(it, Color.White, .35f) } ?: theme.accent2
}

private val covers = object : LruCache<String, ImageBitmap>(48 * 1024) {
    override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4 / 1024
}
private val noArt = HashSet<String>()

private fun loadPicture(c: Context, uri: Uri): ByteArray? {
    readFlac(c, uri, true).picture?.let { return it }
    val r = MediaMetadataRetriever()
    return try { r.setDataSource(c, uri); r.embeddedPicture } catch (_: Exception) { null } finally { try { r.release() } catch (_: Exception) {} }
}

@Composable
fun Cover(uri: Uri?, modifier: Modifier, px: Int = 256, corner: Dp = 10.dp) {
    val c = LocalContext.current
    val key = "$uri@$px"
    val img by produceState(covers.get(key), key) {
        value = covers.get(key) ?: if (uri == null || key in noArt) null else withContext(Dispatchers.IO) {
            try {
                loadPicture(c, uri)?.let { b ->
                    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(b, 0, b.size, o)
                    o.inSampleSize = maxOf(1, maxOf(o.outWidth, o.outHeight) / px)
                    o.inJustDecodeBounds = false
                    BitmapFactory.decodeByteArray(b, 0, b.size, o)?.asImageBitmap()
                }
            } catch (_: Exception) { null }
        }?.also { covers.put(key, it) }
        if (value == null && uri != null) noArt.add(key)
    }
    Box(modifier.clip(RoundedCornerShape(corner)).background(Brush.linearGradient(listOf(Color(0xFF1E1B4B), Color(0xFF7C3AED), Color(0xFFEC4899)))), Alignment.Center) {
        val i = img
        if (i != null) Image(i, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(Icons.Rounded.MusicNote, null, Modifier.fillMaxSize(.45f), tint = Color.White)
    }
}

/** Three little bars that dance while the song plays and rest when it is paused. */
@Composable
fun EqBars(active: Boolean, color: Color = Accent) {
    val t = rememberInfiniteTransition(label = "eq")
    val a by t.animateFloat(.25f, 1f, infiniteRepeatable(tween(520, easing = LinearEasing), RepeatMode.Reverse), label = "a")
    val b by t.animateFloat(.3f, 1f, infiniteRepeatable(tween(410, easing = LinearEasing), RepeatMode.Reverse), label = "b")
    val c by t.animateFloat(.2f, 1f, infiniteRepeatable(tween(640, easing = LinearEasing), RepeatMode.Reverse), label = "c")
    val rest by animateFloatAsState(if (active && Fx.use(Fx.bars)) 1f else 0f, tween(300), label = "rest")
    Row(Modifier.size(22.dp).padding(end = 2.dp), horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.Bottom) {
        listOf(a, b, c).forEach { h -> Box(Modifier.width(4.dp).fillMaxHeight(.25f + (h - .25f) * rest).clip(RoundedCornerShape(2.dp)).background(color)) }
    }
}

@Composable
fun HeroButton(text: String, icon: ImageVector, modifier: Modifier, filled: Boolean, onClick: () -> Unit) {
    val bg = if (filled) Brush.horizontalGradient(listOf(Accent, Accent2)) else Brush.horizontalGradient(listOf(Pal.card, Pal.card))
    Row(modifier.height(52.dp).clip(RoundedCornerShape(26.dp)).background(bg).let { if (filled) it else it.glassEdge(RoundedCornerShape(26.dp)) }.bounce(onClick), Arrangement.Center, Alignment.CenterVertically) {
        Icon(icon, null, tint = if (filled) Color.White else Accent)
        Text("  $text", color = if (filled) Color.White else Pal.fg, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun Title(text: String, actions: @Composable RowScope.() -> Unit = {}) =
    Row(Modifier.fillMaxWidth().padding(20.dp, 24.dp, 12.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), fontSize = 34.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.8).sp, color = Pal.fg)
        actions()
    }

@Composable
fun Heading(text: String) = Text(text, Modifier.padding(20.dp, 24.dp, 20.dp, 8.dp), color = Pal.fg, fontSize = 22.sp, fontWeight = FontWeight.Bold)

@Composable
fun Label(text: String) = Text(text, Modifier.padding(20.dp, 18.dp, 20.dp, 4.dp), color = Pal.dim, fontSize = 13.sp)

@Composable
fun Note(text: String, color: Color = Pal.dim) = Text(text, Modifier.padding(20.dp, 4.dp), color = color, fontSize = 12.sp, lineHeight = 17.sp)

@Composable
fun AddToPlaylistDialog(t: Track, close: () -> Unit) {
    var name by remember { mutableStateOf("") }
    AlertDialog(close, confirmButton = { TextButton(close) { Text("Close") } }, title = { Text("Add to playlist") }, text = {
        Column {
            Library.playlists.forEach { (n, _) -> TextButton({ Library.addToPlaylist(n, t); close() }) { Text(n) } }
            OutlinedTextField(name, { name = it }, singleLine = true, placeholder = { Text("New playlist name") })
            TextButton({ if (Library.createPlaylist(name)) { Library.addToPlaylist(name.trim(), t); close() } }, enabled = name.isNotBlank()) { Text("Create and add") }
        }
    })
}

@Composable
fun TrackRow(t: Track, onClick: () -> Unit, onRemove: (() -> Unit)? = null, modifier: Modifier = Modifier) {
    val on = Engine.current?.id == t.id
    var menu by remember { mutableStateOf(false) }
    var add by remember { mutableStateOf(false) }
    Row(modifier.fillMaxWidth().glassRow().bounce(onClick).padding(20.dp, 6.dp, 4.dp, 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Cover(t.uri, Modifier.size(52.dp), 128, 10.dp)
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Text(t.title, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (on) Accent else Pal.fg, fontSize = 16.sp)
            Text(t.artist + "  ·  " + t.ext.uppercase() + if (t.rate > 0) " " + (if (t.bits > 0) "${t.bits}/" else "") + t.rate / 1000.0 else "", maxLines = 1, overflow = TextOverflow.Ellipsis, color = Pal.dim, fontSize = 12.sp)
        }
        if (on) EqBars(Engine.playing)
        Box {
            IconButton({ menu = true }) { Icon(Icons.Rounded.MoreVert, "More", tint = Pal.dim) }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem({ Text("Play next") }, { Engine.playNext(t); menu = false })
                DropdownMenuItem({ Text("Add to queue") }, { Engine.addToQueue(t); menu = false })
                DropdownMenuItem({ Text(if (t.id in Library.favs) "Remove favorite" else "Favorite") }, { Library.toggleFav(t); menu = false })
                DropdownMenuItem({ Text("Add to playlist") }, { menu = false; add = true })
                if (onRemove != null) DropdownMenuItem({ Text("Remove from this list") }, { onRemove(); menu = false })
            }
        }
    }
    if (add) AddToPlaylistDialog(t) { add = false }
}

@Composable
fun AlbumCard(name: String, t: Track, modifier: Modifier, onClick: () -> Unit) {
    Column(modifier.glassCard().bounce(onClick)) {
        Cover(t.uri, Modifier.fillMaxWidth().aspectRatio(1f), 384, 12.dp)
        Text(name, Modifier.padding(top = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, color = Pal.fg, fontSize = 14.sp)
        Text(t.artist, maxLines = 1, overflow = TextOverflow.Ellipsis, color = Pal.dim, fontSize = 12.sp)
    }
}

/** Springy press feedback: the item shrinks slightly under the finger and bounces back. */
fun Modifier.bounce(onClick: () -> Unit): Modifier = composed {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val s by animateFloatAsState(if (pressed && Fx.use(Fx.bounce)) .95f else 1f, spring(dampingRatio = .5f, stiffness = 520f), label = "bounce")
    this.scale(s).clickable(src, LocalIndication.current, onClick = onClick)
}

@Composable
fun TrackCard(t: Track, onClick: () -> Unit) = Column(Modifier.width(if (Pal.theme.glass) 166.dp else 150.dp).glassCard().bounce(onClick)) {
    Cover(t.uri, Modifier.size(150.dp), 320, 12.dp)
    Text(t.title, Modifier.padding(top = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, color = Pal.fg, fontSize = 14.sp)
    Text(t.artist, maxLines = 1, overflow = TextOverflow.Ellipsis, color = Pal.dim, fontSize = 12.sp)
}

data class Detail(val title: String, val subtitle: String, val art: Uri?, val playlist: String? = null, val tracks: () -> List<Track>)

fun albumDetail(name: String) = Detail(name, Library.tracks.firstOrNull { it.album == name }?.artist ?: "", Library.tracks.firstOrNull { it.album == name }?.uri) {
    Library.tracks.filter { it.album == name }.sortedWith(compareBy({ it.disc }, { it.no }))
}

@Composable
fun DetailScreen(d: Detail, back: () -> Unit) {
    val list = d.tracks()
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.fillMaxWidth()) {
                    IconButton(back, Modifier.padding(8.dp)) { Icon(Icons.Rounded.ArrowBack, "Back", tint = Accent) }
                    Spacer(Modifier.weight(1f))
                    if (d.playlist != null) IconButton({ Library.deletePlaylist(d.playlist); back() }, Modifier.padding(8.dp)) { Icon(Icons.Rounded.Delete, "Delete playlist", tint = Pal.dim) }
                }
                Cover(d.art ?: list.firstOrNull()?.uri, Modifier.size(230.dp), 720, 16.dp)
                Text(d.title, Modifier.padding(20.dp, 16.dp, 20.dp, 2.dp), color = Pal.fg, fontSize = 22.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                Text(d.subtitle.ifEmpty { "${list.size} songs" }, color = Accent)
                Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Button({ Engine.play(list, 0) }, enabled = list.isNotEmpty()) { Icon(Icons.Rounded.PlayArrow, null); Text("  Play") }
                    FilledTonalButton({ if (list.isNotEmpty()) Engine.play(list, list.indices.random(), true) }, enabled = list.isNotEmpty()) { Icon(Icons.Rounded.Shuffle, null); Text("  Shuffle") }
                }
            }
        }
        if (list.isEmpty()) item { Text("Nothing here yet.", Modifier.padding(20.dp), color = Pal.dim) }
        items(list.size) { i ->
            val t = list[i]
            TrackRow(t, { Engine.play(list, i) }, if (d.playlist != null) ({ Library.removeFromPlaylist(d.playlist, t) }) else null)
        }
    }
}

@Composable
fun Home(open: (Detail) -> Unit, settings: () -> Unit, addMusic: () -> Unit, dacSettings: () -> Unit = {}) {
    val t = Library.tracks
    val recent = Library.history.mapNotNull { Library.byId[it] }.take(15)
    val added = remember(t) { t.sortedByDescending { it.added }.take(15) }
    val albums = remember(t) { t.groupBy { it.album }.toList().take(20) }
    val favs = t.filter { it.id in Library.favs }
    LazyColumn(Modifier.fillMaxSize()) {
        item { Title("Listen now") { IconButton(settings) { Icon(Icons.Rounded.Settings, "Settings", tint = Pal.fg) } } }
        if (Engine.usbPresent) item { OutputCard(dacSettings) }
        if (t.isEmpty()) item {
            Column(Modifier.padding(20.dp)) {
                Text(if (Library.scanning) "Reading your music...\n" + Library.progress else "No music yet. Add a folder to get started.", color = Pal.dim)
                if (!Library.scanning) Button(addMusic, Modifier.padding(top = 12.dp)) { Text("Add music folder") }
            }
        } else {
            item {
                Row(Modifier.padding(horizontal = 20.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    HeroButton("Play all", Icons.Rounded.PlayArrow, Modifier.weight(1f), true) { Engine.play(t, 0) }
                    HeroButton("Shuffle", Icons.Rounded.Shuffle, Modifier.weight(1f), false) { Engine.play(t, t.indices.random(), true) }
                }
            }
            if (recent.isNotEmpty()) { item { Heading("Recently played") }; item { LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) { items(recent) { x -> TrackCard(x) { Engine.play(recent, recent.indexOf(x)) } } } } }
            item { Heading("Recently added") }
            item { LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) { items(added) { x -> TrackCard(x) { Engine.play(added, added.indexOf(x)) } } } }
            item { Heading("Albums") }
            item { LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) { items(albums) { (n, l) -> AlbumCard(n, l.first(), Modifier.width(160.dp)) { open(albumDetail(n)) } } } }
            if (favs.isNotEmpty()) { item { Heading("Favorites") }; items(favs.take(10)) { x -> TrackRow(x, { Engine.play(favs, favs.indexOf(x)) }) } }
        }
    }
}

@Composable
fun LibraryScreen(open: (Detail) -> Unit) {
    var sec by rememberSaveable { mutableStateOf(0) }
    var sort by rememberSaveable { mutableStateOf(0) }
    var q by rememberSaveable { mutableStateOf("") }
    var sortMenu by remember { mutableStateOf(false) }
    val secs = listOf("Songs", "Albums", "Artists", "Genres", "Folders", "Favorites", "Recently added", "Recently played")
    val sorts = listOf("Title", "Artist", "Album", "Genre", "Date added")
    val all = Library.tracks
    val sorted = remember(all, sort) {
        when (sort) {
            0 -> all.sortedBy { it.title.lowercase() }
            1 -> all.sortedWith(compareBy({ it.artist.lowercase() }, { it.album.lowercase() }, { it.disc }, { it.no }))
            2 -> all.sortedWith(compareBy({ it.album.lowercase() }, { it.disc }, { it.no }))
            3 -> all.sortedWith(compareBy({ it.genre.lowercase() }, { it.title.lowercase() }))
            else -> all.sortedByDescending { it.added }
        }
    }
    val hits = remember(q, all) { if (q.isBlank()) emptyList() else all.filter { listOf(it.title, it.artist, it.album, it.genre, it.composer).any { s -> s.contains(q.trim(), true) } } }
    Column(Modifier.fillMaxSize()) {
        Title("Library") {
            Box {
                IconButton({ sortMenu = true }) { Icon(Icons.Rounded.Sort, "Sort", tint = Pal.fg) }
                DropdownMenu(sortMenu, { sortMenu = false }) { sorts.forEachIndexed { i, s -> DropdownMenuItem({ Text(s + if (i == sort) "  ✓" else "") }, { sort = i; sortMenu = false }) } }
            }
        }
        OutlinedTextField(q, { q = it }, Modifier.fillMaxWidth().padding(20.dp, 0.dp, 20.dp, 4.dp), singleLine = true, placeholder = { Text("Search songs, artists, albums, genres") },
            leadingIcon = { Icon(Icons.Rounded.Search, null) }, shape = RoundedCornerShape(14.dp),
            trailingIcon = { if (q.isNotEmpty()) IconButton({ q = "" }) { Icon(Icons.Rounded.Close, "Clear") } })
        if (q.isBlank()) LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(secs.size) { i -> FilterChip(sec == i, { sec = i }, { Text(secs[i]) }) }
        }
        val show: List<Track>? = when {
            q.isNotBlank() -> hits
            sec == 0 -> sorted
            sec == 5 -> all.filter { it.id in Library.favs }
            sec == 6 -> all.sortedByDescending { it.added }.take(100)
            sec == 7 -> Library.history.mapNotNull { Library.byId[it] }
            else -> null
        }
        if (show != null) {
            if (show.isEmpty()) Text(if (all.isEmpty()) "Add a music folder in Settings." else "Nothing here.", Modifier.padding(20.dp), color = Pal.dim)
            LazyColumn { items(show.size) { i -> TrackRow(show[i], { Engine.play(show, i) }, modifier = if (Fx.use(Fx.list)) Modifier.animateItem() else Modifier) } }
        } else if (sec == 1) {
            val albums = remember(all) { all.groupBy { it.album }.toList().sortedBy { it.first.lowercase() } }
            LazyVerticalGrid(GridCells.Fixed(2), Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp, 8.dp, 20.dp, 20.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                items(albums) { (n, l) -> AlbumCard(n, l.first(), Modifier) { open(albumDetail(n)) } }
            }
        } else {
            val groups: List<Pair<String, List<Track>>> = remember(all, sec) {
                when (sec) {
                    2 -> all.groupBy { it.artist }
                    3 -> all.groupBy { it.genre }
                    else -> all.groupBy { it.dir.ifEmpty { "(root)" } }
                }.toList().sortedBy { it.first.lowercase() }
            }
            LazyColumn {
                items(groups) { (n, l) ->
                    val label = if (sec == 4) n.substringAfter(':').split('/').takeLast(2).joinToString(" / ").ifEmpty { n } else n
                    ListItem({ Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }, Modifier.glassRow().clickable { open(Detail(label, "${l.size} songs", l.first().uri) { l.sortedWith(compareBy({ it.album }, { it.disc }, { it.no })) }) },
                        supportingContent = { Text("${l.size} songs") }, leadingContent = { Cover(l.first().uri, Modifier.size(48.dp), 96, 8.dp) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent, headlineColor = Pal.fg, supportingColor = Pal.dim))
                }
            }
        }
    }
}

@Composable
fun PlaylistsScreen(open: (Detail) -> Unit) {
    var newName by remember { mutableStateOf("") }
    var creating by remember { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxSize()) {
        item { Title("Playlists") { IconButton({ creating = true }) { Icon(Icons.Rounded.Add, "New playlist", tint = Pal.fg) } } }
        item {
            ListItem({ Text("Favorites") }, Modifier.glassRow().clickable { open(Detail("Favorites", "", null) { Library.tracks.filter { it.id in Library.favs } }) },
                supportingContent = { Text("${Library.favs.count { it in Library.byId }} songs") }, leadingContent = { Icon(Icons.Rounded.Favorite, null, tint = Accent) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent, headlineColor = Pal.fg, supportingColor = Pal.dim))
        }
        item {
            ListItem({ Text("Recently played") }, Modifier.glassRow().clickable { open(Detail("Recently played", "", null) { Library.history.mapNotNull { Library.byId[it] } }) },
                supportingContent = { Text("${Library.history.size} songs") }, leadingContent = { Icon(Icons.Rounded.History, null, tint = Accent) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent, headlineColor = Pal.fg, supportingColor = Pal.dim))
        }
        items(Library.playlists) { (n, ids) ->
            ListItem({ Text(n) }, Modifier.glassRow().clickable { open(Detail(n, "", null, n) { Library.playlistTracks(n) }) },
                supportingContent = { Text("${ids.size} songs") }, leadingContent = { Icon(Icons.Rounded.QueueMusic, null, tint = Accent) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent, headlineColor = Pal.fg, supportingColor = Pal.dim))
        }
        if (Library.playlists.isEmpty()) item { Note("Tap + to create a playlist, or use the ⋮ menu on any song.") }
    }
    if (creating) AlertDialog({ creating = false }, title = { Text("New playlist") },
        text = { OutlinedTextField(newName, { newName = it }, singleLine = true, placeholder = { Text("Name") }) },
        confirmButton = { TextButton({ if (Library.createPlaylist(newName)) { newName = ""; creating = false } }) { Text("Create") } },
        dismissButton = { TextButton({ creating = false }) { Text("Cancel") } })
}

/** Shown on Home while a USB DAC is plugged in: pick Android output or the DAC and set the DAC volume. */
@Composable
fun OutputCard(more: () -> Unit) {
    val c = LocalContext.current
    val name = remember(Engine.usbPresent) { Usb.find(c)?.productName ?: "USB DAC" }
    val direct = Engine.directWanted
    Column(Modifier.padding(20.dp, 6.dp).fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Pal.card).glassEdge(RoundedCornerShape(20.dp)).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Usb, null, tint = Accent)
            Column(Modifier.padding(start = 12.dp).weight(1f)) {
                Text(name, color = Pal.fg, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(Engine.directInfo ?: if (direct) "Direct USB starts with the next song" else "Playing through Android audio", color = Pal.dim, fontSize = 12.sp, maxLines = 2)
            }
            TextButton(more) { Text("DAC settings") }
        }
        Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!direct, { Engine.setDirect(false) }, { Text("Android output") })
            FilterChip(direct, { Engine.setDirect(true) }, { Text("DAC (Direct USB)") })
        }
        if (direct && Engine.directInfo != null) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.VolumeUp, null, tint = Pal.dim, modifier = Modifier.size(20.dp))
            Slider(Engine.directVolume, { Engine.changeDirectVolume(it) }, Modifier.weight(1f).padding(horizontal = 8.dp))
            Text(Usb.dbText(Engine.directVolume), color = Pal.dim, fontSize = 12.sp)
        }
        if (Engine.notice.isNotEmpty()) Text(Engine.notice, color = Accent, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
    }
}
