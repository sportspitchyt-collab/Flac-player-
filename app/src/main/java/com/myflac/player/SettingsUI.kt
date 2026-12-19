@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
package com.myflac.player

import android.content.Context
import android.content.Intent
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
import androidx.compose.foundation.shape.CircleShape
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

@Composable
private fun Row2(icon: ImageVector, title: String, sub: String = "", onClick: (() -> Unit)? = null, trailing: @Composable (() -> Unit)? = null) =
    ListItem({ Text(title) }, if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier,
        supportingContent = if (sub.isNotEmpty()) ({ Text(sub) }) else null, leadingContent = { Icon(icon, null, tint = Accent) }, trailingContent = trailing,
        colors = ListItemDefaults.colors(containerColor = Color.Transparent, headlineColor = Pal.fg, supportingColor = Pal.dim))

@Composable
private fun Page(title: String, back: () -> Unit, content: LazyListScope.() -> Unit) = Column(Modifier.fillMaxSize().background(Pal.bg).statusBarsPadding()) {
    Row(Modifier.fillMaxWidth().padding(4.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(back) { Icon(Icons.Rounded.ArrowBack, "Back", tint = Accent) }
        Text(title, color = Pal.fg, fontSize = 26.sp, fontWeight = FontWeight.Bold)
    }
    LazyColumn(Modifier.fillMaxSize(), content = content)
}

@Composable
private fun Opt(selected: Boolean, text: String, sub: String = "", onClick: () -> Unit) =
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick)
        Column { Text(text, color = Pal.fg); if (sub.isNotEmpty()) Text(sub, color = Pal.dim, fontSize = 12.sp) }
    }

@Composable
private fun Slide(label: String, value: Float, range: ClosedFloatingPointRange<Float>, text: String, onChange: (Float) -> Unit) =
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(78.dp), color = Pal.fg, fontSize = 13.sp)
        Slider(value, onChange, Modifier.weight(1f), valueRange = range)
        Text(text, Modifier.width(62.dp), color = Pal.dim, fontSize = 12.sp, textAlign = TextAlign.End)
    }

@Composable
fun SettingsHost(page: String, go: (String) -> Unit, back: () -> Unit) {
    val c = LocalContext.current
    when (page) {
        "settings" -> Page("Settings", back) {
            item { Row2(Icons.Rounded.Speaker, "Audio Output", Engine.badge().first, { go("audio") }) }
            item { Row2(Icons.Rounded.Usb, "DAC Management", if (Engine.usbPresent) (Usb.find(c)?.productName ?: "USB DAC") + " detected" else "No DAC detected", { go("dac") }) }
            item { Row2(Icons.Rounded.Folder, "Music Folders", "${Library.folders.size} folders, ${Library.tracks.size} songs", { go("folders") }) }
            item { Row2(Icons.Rounded.Refresh, "Library Scanning", if (Library.scanning) "Scanning..." else "Last scan: ${Library.lastScan}", { go("scan") }) }
            item { Row2(Icons.Rounded.PlayCircle, "Playback Settings", "Sleep timer, gapless, audio focus", { go("playback") }) }
            item { Row2(Icons.Rounded.Tune, "Equalizer and Sound", Sound.profileNames[Sound.profile] + if (Sound.dspActive) " (DSP on)" else "", { go("sound") }) }
            item { Row2(Icons.Rounded.GraphicEq, "Bass Enhancer", if (Bass.on) Bass.modeNames[Bass.mode] + " " + Bass.intensity + "%" else "Off", { go("bass") }) }
            item { Row2(Icons.Rounded.BatteryChargingFull, "Background and battery", if (batteryFree(c)) "Unrestricted. Playback can continue with the screen off" else "Restricted. Tap to fix gaps and stops", { go("battery") }) }
            item { Row2(Icons.Rounded.Palette, "Personalization", (if (Engine.themeId == "auto") "Follow system" else Themes.resolve(Engine.themeId, true).name) + ", animations " + (if (Fx.on) "on" else "off"), { go("personalize") }) }
            item { Row2(Icons.Rounded.Info, "About", "FLAC Music Player 9.2", { go("about") }) }
        }
        "audio" -> Page("Audio Output", back) {
            item { Label("Mode") }
            item { Opt(!Sound.dspOn, "Bit-perfect mode", "No EQ, no bass enhancement, no processing. Your settings are kept.") { Sound.useDsp(false) } }
            item { Opt(Sound.dspOn, "Audiophile DSP mode", "Parametric EQ, deep bass and profiles. Not bit-perfect while any of them is active.") { Sound.useDsp(true) } }
            item { Note("Status: " + Engine.badge().first, if (Engine.badge().second == 1) Color(0xFFFBBF24) else Pal.dim) }
            item { Label("Output") }
            item {
                Row2(Icons.Rounded.Usb, "Direct USB (your USB DAC)", when {
                    Engine.directInfo != null -> Engine.directInfo!!
                    Engine.directWanted && !Usb.present(c) -> "On, waiting for a USB DAC to be plugged in"
                    Engine.directWanted -> "On. Starts with the next song"
                    else -> "Off. Using Android audio" }, null) { Switch(Engine.directWanted, { Engine.setDirect(it) }) }
            }
            if (Engine.notice.isNotEmpty()) item { Note(Engine.notice, Accent) }
            item { Note("Direct mode sends music to the DAC with our own driver and skips Android's mixer. Volume then controls the DAC itself, or a digital level if the DAC has no volume control. Android's own bit-perfect path is used only when Direct USB is off, and only for 16-bit files.") }
        }
        "dac" -> DacPage(back)
        "battery" -> {
            var tick by remember { mutableStateOf(0) }
            LaunchedEffect(Unit) { while (true) { delay(1000); tick++ } }
            Page("Background and battery", back) {
                item { Note(if (tick >= 0 && batteryFree(c)) "Battery optimisation is off for this app. Good." else "Battery optimisation is on. Your phone may pause the music or cause gaps when the screen is off.", if (batteryFree(c)) Color(0xFF34D399) else Color(0xFFFBBF24)) }
                item { Row2(Icons.Rounded.BatteryChargingFull, "Allow unrestricted background use", "Shows the system question. Choose Allow.", { askBatteryFree(c) }) }
                item { Row2(Icons.Rounded.BatteryChargingFull, "Open the battery optimisation list", "Choose All apps, My FLAC, Don't optimize", { openBatteryList(c) }) }
                item { Row2(Icons.Rounded.Settings, "Open this app's phone settings", "For the manufacturer's own battery switch", { openAppSettings(c) }) }
                item { Note("On OnePlus and OxygenOS also do this: Settings, Apps, My FLAC, Battery usage, turn on Allow background activity. In the recent apps screen, lock My FLAC so it is not cleaned up. The app keeps the CPU awake while a song plays and shows a notification so Android treats it as a music player.") }
            }
        }
        "folders" -> FoldersPage(back)
        "scan" -> Page("Library Scanning", back) {
            item { Row2(Icons.Rounded.Refresh, "Rescan all folders", if (Library.scanning) Library.progress.replace("\n", ": ") else "Only changed files are re-read", { Library.scan(null) }) }
            item { Row2(Icons.Rounded.Autorenew, "Scan when the app opens", "Runs in the background", null) { Switch(Library.autoScan, { Library.changeAutoScan(it) }) } }
            item { Row2(Icons.Rounded.ContentCopy, "Hide duplicate songs", "${Library.dupes} duplicates found (same title, artist, album and length)", null) { Switch(Library.hideDupes, { Library.changeHideDupes(it) }) } }
            item { Row2(Icons.Rounded.Info, "Last scan", Library.lastScan) }
            item { Note("Formats scanned: FLAC, WAV, AIFF, MP3, AAC/M4A, OGG, Opus. APE is not supported by Android. ALAC plays only if your phone's decoder supports it.") }
        }
        "playback" -> Page("Playback Settings", back) {
            item { Label("Sleep timer") }
            item { Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { listOf(0, 15, 30, 45, 60).forEach { m -> FilterChip(Engine.timer == m, { Engine.sleepIn(m) }, { Text(if (m == 0) "Off" else "$m min") }) } } }
            item { Row2(Icons.Rounded.SkipNext, "Gapless playback", "On. Songs in the same format join without a gap. A change of sample rate adds a short gap while the DAC switches.") }
            item { Row2(Icons.Rounded.Bluetooth, "Current output", Engine.outNow) }
            item { Note("Bluetooth, wired and phone speaker play through Android's normal output, and the equalizer works there. Bluetooth compresses the audio, so it is never lossless or bit-perfect. Direct USB is used only when a USB DAC is connected and allowed.") }
            item { Row2(Icons.Rounded.Headphones, "Audio focus", "Handled automatically. Calls and other apps pause the music, and unplugging pauses it.") }
            item { Row2(Icons.Rounded.Notifications, "Notification and lock screen", "Media controls and headset buttons work while playing.") }
        }
        "sound" -> SoundPage(back)
        "bass" -> BassPage(back)
        "personalize", "appearance" -> Page("Personalization", back) {
            item { Label("Theme") }
            item { Opt(Engine.themeId == "auto", "Follow system", "Midnight when the phone is dark, Daylight when it is light") { Engine.useTheme("auto") } }
            items(Themes.list.chunked(2)) { row ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    row.forEach { th -> ThemeCard(th, Engine.themeId == th.id, Modifier.weight(1f)) { Engine.useTheme(th.id) } }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
            item { Label("Accent colour") }
            item {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton({ Engine.useAccent(0L) }) { Text(if (Engine.accentArgb == 0L) "Theme colour ✓" else "Theme colour") }
                    Themes.accents.forEach { v ->
                        Box(Modifier.size(38.dp).clip(CircleShape).background(Color(v.toInt())).border(if (Engine.accentArgb == v) 3.dp else 0.dp, Pal.fg, CircleShape).clickable { Engine.useAccent(v) })
                    }
                }
            }
            item { Label("Animations") }
            item { Row2(Icons.Rounded.AutoAwesome, "Animations", "Master switch. Off makes the app calm and saves battery.", null) { Switch(Fx.on, { Fx.putFlag("on", it) }) } }
            if (Fx.on) {
                item { Slide("Speed", Fx.speed, 0.5f..2f, "%.1fx".format(Fx.speed)) { Fx.putSpeed(Math.round(it * 10) / 10f) } }
                item { Row2(Icons.Rounded.Waves, "Flowing background", "Slow drifting colour glows, and a moving album backdrop in Now Playing", null) { Switch(Fx.flow, { Fx.putFlag("flow", it) }) } }
                item { Row2(Icons.Rounded.SwapHoriz, "Page slide", "Screens slide and fade when you change tab", null) { Switch(Fx.pages, { Fx.putFlag("pages", it) }) } }
                item { Row2(Icons.Rounded.TouchApp, "Press bounce", "Songs and cards spring back when tapped", null) { Switch(Fx.bounce, { Fx.putFlag("bounce", it) }) } }
                item { Row2(Icons.Rounded.FormatListBulleted, "List motion", "Songs move smoothly when lists change", null) { Switch(Fx.list, { Fx.putFlag("list", it) }) } }
                item { Row2(Icons.Rounded.Album, "Album art breathing", "Cover gently pulses while music plays", null) { Switch(Fx.art, { Fx.putFlag("art", it) }) } }
                item { Row2(Icons.Rounded.Equalizer, "Playing bars", "Dancing bars beside the song that is playing", null) { Switch(Fx.bars, { Fx.putFlag("bars", it) }) } }
            }
            item { Note("Changes apply at once. Flowing background keeps the screen drawing, so turn it off if you want the lowest battery use.") }
        }
        "about" -> Page("About", back) {
            item {
                Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.size(110.dp).clip(RoundedCornerShape(28.dp)).background(Brush.linearGradient(listOf(Color(0xFF22D3EE), Color(0xFF6366F1), Color(0xFFEC4899)))), Alignment.Center) {
                        Icon(Icons.Rounded.GraphicEq, null, Modifier.size(64.dp), tint = Color.White)
                    }
                    Text("FLAC Music Player", Modifier.padding(top = 18.dp), color = Pal.fg, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                    Text("Version 9.2", color = Accent, modifier = Modifier.padding(top = 4.dp))
                    Text("Premium Local Music & Hi-Res Audio Player", Modifier.padding(top = 14.dp), color = Pal.dim, textAlign = TextAlign.Center)
                    Text("Developer / Builder", Modifier.padding(top = 28.dp), color = Pal.dim, fontSize = 12.sp)
                    Text("Muzaffar Shaik", color = Pal.fg, fontSize = 18.sp)
                    Text("Works fully offline. No internet permission, no account, no ads.", Modifier.padding(top = 28.dp), color = Pal.dim, fontSize = 12.sp, textAlign = TextAlign.Center)
                    Text("© 2026", Modifier.padding(top = 20.dp), color = Pal.dim, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun FoldersPage(back: () -> Unit) {
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { u -> if (u != null) Library.addFolder(u) }
    var remove by remember { mutableStateOf<MusicFolder?>(null) }
    var subs by remember { mutableStateOf<MusicFolder?>(null) }
    var tab by remember { mutableStateOf(0) }
    val c = LocalContext.current
    var granted by remember { mutableStateOf(hasAllFiles(c)) }
    LaunchedEffect(tab) { while (true) { granted = hasAllFiles(c); delay(1000) } }
    val readPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = hasAllFiles(c) }
    var cur by remember { mutableStateOf<String?>(null) }
    val root = remember { android.os.Environment.getExternalStorageDirectory() }
    val here = java.io.File(cur ?: root.path)
    val extra = remember(granted) { java.io.File("/storage").listFiles { f -> f.isDirectory && f.name != "emulated" && f.name != "self" && f.canRead() }?.toList() ?: emptyList() }
    val kids = remember(here.path, granted) { here.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }?.sortedBy { it.name.lowercase() } ?: emptyList() }
    val audio = remember(here.path, granted) { here.listFiles { f -> f.isFile && f.extension.lowercase() in setOf("flac", "wav", "mp3", "m4a", "aac", "ogg", "opus", "aif", "aiff") }?.size ?: 0 }
    Page("Music Folders", back) {
        item {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(tab == 0, { tab = 0 }, { Text("Chosen folders") })
                FilterChip(tab == 1, { tab = 1 }, { Text("All files") })
            }
        }
        if (tab == 1) {
            item { Note("All-files access lets the app read your whole storage by real path, so you can add any folder or the whole phone. The app only reads. It never changes or deletes your files.") }
            if (!granted) {
                item { Row2(Icons.Rounded.Folder, "Allow all-files access", "Opens the phone setting. Turn it on for this app, then come back.", {
                    if (android.os.Build.VERSION.SDK_INT >= 30) {
                        try { c.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + c.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        catch (_: Exception) { c.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    } else readPerm.launch(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                }) }
            } else {
                item { Row2(Icons.Rounded.CreateNewFolder, "Add whole phone storage", root.path, { Library.addPath(root.path) }) }
                items(extra) { v -> Row2(Icons.Rounded.CreateNewFolder, "Add SD card or USB storage", v.path, { Library.addPath(v.path) }) }
                item { Label("Browse") }
                val added = Library.folders.any { it.uri == Uri.fromFile(here).toString() }
                item { Row2(Icons.Rounded.Folder, here.path, "$audio audio files directly in this folder" + if (added) ". Already in your library." else "", null) }
                if (!added) item { Row2(Icons.Rounded.CreateNewFolder, "Add this folder with all its subfolders", "", { Library.addPath(here.path) }) }
                if (here.path != root.path && here.parentFile != null) item { Row2(Icons.Rounded.KeyboardArrowUp, "Up one folder", here.parentFile!!.path, { cur = here.parentFile!!.path }) }
                if (kids.isEmpty()) item { Note("No subfolders here.") }
                items(kids) { k -> Row2(Icons.Rounded.Folder, k.name, "", { cur = k.path }) }
            }
            item { Label("In your library") }
        }
        if (tab == 0) {
        item { Label("Leave out") }
        item { Row2(Icons.Rounded.MicOff, "Call recordings and voice notes", "Hides files in recorder, call, voice and WhatsApp audio folders or named like recordings. Ringtone, alarm and notification folders too.", null) { Switch(Library.skipRec, { Library.changeSkipRec(it) }) } }
        item { Row2(Icons.Rounded.Timer, "Short audio files", "Hides songs shorter than ${Library.minSeconds} seconds", null) { Switch(Library.skipShort, { Library.changeSkipShort(it) }) } }
        if (Library.skipShort) item { Slide("Minimum", Library.minSeconds.toFloat(), 5f..120f, "${Library.minSeconds} s") { Library.changeMinSeconds((it / 5).toInt() * 5) } }
        item { Note("${Library.hidden} files are hidden by these rules. Your files are not touched. Switch a rule off to see them again.") }
        item { Label("Folders") }
        item { Row2(Icons.Rounded.CreateNewFolder, "Add folder", "Internal storage, SD card or USB storage. Tap and pick a folder.", { pick.launch(null) }) }
        }
        if (Library.scanning) item { Note("Scanning...\n" + Library.progress, Accent) }
        if (Library.folders.isEmpty()) item { Note("No folders yet.") }
        items(Library.folders) { f ->
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp).clip(RoundedCornerShape(14.dp)).background(Pal.card).padding(14.dp)) {
                Text(f.name, color = Pal.fg, fontWeight = FontWeight.Bold)
                Text(if (f.error != null) f.error else "${f.count} audio files", color = if (f.error != null) Color(0xFFF87171) else Pal.dim, fontSize = 13.sp)
                Row {
                    TextButton({ subs = f }, enabled = !Library.scanning) { Text("Subfolders") }
                    TextButton({ Library.scan(f.uri) }, enabled = !Library.scanning) { Text("Refresh") }
                    TextButton({ remove = f }) { Text("Remove") }
                }
            }
        }
        item { Note("Removing a folder only removes it from this app's library. Your files are never deleted.") }
    }
    subs?.let { f -> SubfolderDialog(f) { subs = null } }
    remove?.let { f -> AlertDialog({ remove = null }, title = { Text("Remove folder?") }, text = { Text("${f.name}\nOnly the library entry is removed. Your files stay where they are.") },
        confirmButton = { TextButton({ Library.removeFolder(f.uri); remove = null }) { Text("Remove") } }, dismissButton = { TextButton({ remove = null }) { Text("Cancel") } }) }
}

@Composable
private fun SoundPage(back: () -> Unit) {
    var adv by remember { mutableStateOf(false) }
    var para by remember { mutableStateOf(false) }
    var sel by remember { mutableStateOf(0) }
    var saveName by remember { mutableStateOf("") }
    val c = LocalContext.current
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { u ->
        if (u != null) try { c.contentResolver.openOutputStream(u)?.use { it.write(Sound.exportJson().toByteArray()) }; Engine.notice = "Sound settings exported." } catch (_: Exception) { Engine.notice = "Export failed." }
    }
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        if (u != null) try { val s = c.contentResolver.openInputStream(u)!!.use { String(it.readBytes()) }; Engine.notice = if (Sound.importJson(s)) "Sound settings imported." else "That file is not a sound settings backup." } catch (_: Exception) { Engine.notice = "Import failed." }
    }
    Page("Equalizer and Sound", back) {
        item {
            val (txt, kind) = Engine.badge()
            val col = if (kind == 0) Color(0xFF34D399) else if (kind == 1) Color(0xFFFBBF24) else Pal.dim
            Text(txt + if (kind == 1) "\nDigital processing is active, so the output is not bit-perfect." else "", Modifier.padding(20.dp, 8.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(col.copy(alpha = .14f)).padding(14.dp), color = col, fontSize = 13.sp)
        }
        item { Opt(!Sound.dspOn, "Bit-perfect mode", "All processing bypassed") { Sound.useDsp(false) } }
        item { Opt(Sound.dspOn, "Audiophile DSP mode", "EQ, bass and profiles are applied") { Sound.useDsp(true) } }
        item { Label("KZ CASTOR PRO SILVER  -  HARMAN TARGET") }
        item { Note("The reference profile adds nothing: flat EQ and zero bass boost. It does not claim to be a measured curve. Deep Bass and Powerful Bass are adjustable starting points built from the controls below.") }
        items(3) { i ->
            val sub = listOf("No extra bass. Balanced vocals and instruments.", "Stronger sub-bass (+3 dB at 80 Hz, +1.5 dB at 40 Hz). Clean mid-bass.", "Strong impact (+6 dB shelf, +1.5 dB mid-bass, punch). Vocals kept clear.")[i]
            Opt(Sound.profile == i, Sound.profileNames[i].uppercase(), sub) { Sound.applyProfile(i) }
        }
        if (Sound.profile == 3) item { Note("Current profile: Custom (you changed a bass control).", Accent) }
        item { Label("DEEP BASS ENHANCEMENT") }
        item { Slide("${Sound.bass}%", Sound.bass / 100f, 0f..1f, "+%.1f dB".format(Sound.bassDb(Sound.bass))) { Sound.putBass((it * 100).roundToInt()) } }
        item { Note("Low shelf at 80 Hz, Q 0.7. 0% = 0 dB, 20% = +1.2, 30% = +1.8, 50% = +3.0, 75% = +4.5, 100% = +6.0. The whole signal is lowered by the peak boost (${"%.1f".format(Sound.headroomDb)} dB now) so it cannot clip and does not get louder.") }
        item { TextButton({ adv = !adv }) { Text(if (adv) "Hide advanced bass" else "Advanced bass control") } }
        if (adv) {
            item { Slide("Sub-bass", Sound.sub, -6f..6f, "%+.1f dB".format(Sound.sub)) { Sound.putSub((it * 2).roundToInt() / 2f) } }
            item { Note("Peaking filter at 40 Hz (20-60 Hz region).") }
            item { Slide("Mid-bass", Sound.mid, -6f..6f, "%+.1f dB".format(Sound.mid)) { Sound.putMid((it * 2).roundToInt() / 2f) } }
            item { Note("Peaking filter at 100 Hz (60-150 Hz region).") }
            item { Slide("Impact", Sound.impact / 100f, 0f..1f, "${Sound.impact}%") { Sound.putImpact((it * 100).roundToInt()) } }
            item { Note("Adds a tight boost at 60 Hz (up to +4 dB) for punch. It is a tonal boost, not a transient shaper, so it changes the level of the kick and not its attack time.") }
        }
        item { Label("Equalizer presets") }
        item {
            FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Sound.presets.forEach { (n, b) -> FilterChip(Sound.presetName == n, { Sound.applyBands(n, b) }, { Text(n) }) }
                Sound.userPresets.forEach { (n, b) -> FilterChip(Sound.presetName == n, { Sound.applyBands(n, b) }, { Text("★ $n") }, trailingIcon = { Icon(Icons.Rounded.Close, "Delete preset", Modifier.size(16.dp).clickable { Sound.deletePreset(n) }) }) }
            }
        }
        item { Note("Presets other than Harman Reference and the Castor AutoEq ones are generic starting points, not measurements of your earphone.") }
        item { Label("10-band graphic equalizer") }
        items(10) { i ->
            val b = Sound.bands[i]
            Slide(if (b.hz >= 1000) "%.1fk".format(b.hz / 1000).replace(".0k", "k") else "%.0f".format(b.hz), b.gain, -12f..12f, "%+.1f".format(b.gain)) { Sound.setBand(i, b.copy(gain = (it * 2).roundToInt() / 2f)) }
        }
        item { TextButton({ para = !para }) { Text(if (para) "Hide parametric editor" else "Parametric editor (frequency, Q, filter type)") } }
        if (para) {
            item {
                Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { items(10) { i -> FilterChip(sel == i, { sel = i }, { Text("${i + 1}") }) } }
                }
            }
            item {
                val b = Sound.bands[sel]
                Column {
                    Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("Low shelf", "Peaking", "High shelf").forEachIndexed { t, n -> FilterChip(b.type == t, { Sound.setBand(sel, b.copy(type = t)) }, { Text(n) }) }
                    }
                    Slide("Freq", (ln(b.hz / 20.0) / ln(1000.0)).toFloat(), 0f..1f, if (b.hz >= 1000) "%.2fk".format(b.hz / 1000) else "%.0f Hz".format(b.hz)) { Sound.setBand(sel, b.copy(hz = (20.0 * 1000.0.pow(it.toDouble())).toFloat())) }
                    Slide("Gain", b.gain, -12f..12f, "%+.1f dB".format(b.gain)) { Sound.setBand(sel, b.copy(gain = (it * 2).roundToInt() / 2f)) }
                    Slide("Q", b.q, 0.3f..8f, "%.2f".format(b.q)) { Sound.setBand(sel, b.copy(q = (it * 20).roundToInt() / 20f)) }
                }
            }
        }
        item { Label("Preamp, tone and balance") }
        item { Slide("Preamp", Sound.preamp, -12f..0f, "%.1f dB".format(Sound.preamp)) { Sound.putPreamp((it * 2).roundToInt() / 2f) } }
        item { Slide("Bass", Sound.bassTrim, -6f..6f, "%+.1f dB".format(Sound.bassTrim)) { Sound.putBassTrim((it * 2).roundToInt() / 2f) } }
        item { Slide("Treble", Sound.trebleTrim, -6f..6f, "%+.1f dB".format(Sound.trebleTrim)) { Sound.putTrebleTrim((it * 2).roundToInt() / 2f) } }
        item { Slide("Balance", Sound.balance, -1f..1f, if (Sound.balance == 0f) "centre" else "%+.0f%%".format(Sound.balance * 100)) { Sound.putBalance((it * 20).roundToInt() / 20f) } }
        item { Label("Crossfeed (for IEMs and headphones)") }
        item { Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { listOf("Off", "Light", "Medium", "Strong").forEachIndexed { i, n -> FilterChip(Sound.cross == i, { Sound.putCross(i) }, { Text(n) }) } } }
        item { Note("Mixes a softened, slightly delayed copy of each channel into the other ear, like listening to speakers. Reduces the 'inside your head' feel on hard-panned music. It is processing, so output is no longer bit-perfect. Direct USB only.") }
        item { Label("ReplayGain (even volume between songs)") }
        item { Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { listOf("Off", "Track", "Album").forEachIndexed { i, n -> FilterChip(Engine.rgMode == i, { Engine.setRg(i) }, { Text(n) }) } } }
        item { Note("Uses ReplayGain tags in FLAC files and never boosts past the stored peak, so it cannot clip. Songs without tags are left alone. When it is applied, output is not bit-perfect. The level change at a song change can land up to about a third of a second early or late.") }
        item { Note("Balance and the tone controls work in Direct USB. On Android output only the EQ filters and bass are applied; balance is not.") }
        item { Label("Back up or share your sound settings") }
        item { Row(Modifier.padding(horizontal = 12.dp)) {
            TextButton({ export.launch("flac-player-sound.json") }) { Text("Export") }
            TextButton({ import.launch(arrayOf("*/*")) }) { Text("Import") }
        } }
        item { Label("Save current EQ as a preset") }
        item {
            Row(Modifier.padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(saveName, { saveName = it }, Modifier.weight(1f), singleLine = true, placeholder = { Text("Preset name") })
                TextButton({ if (Sound.savePreset(saveName)) saveName = "" }, enabled = saveName.isNotBlank()) { Text("Save") }
            }
        }
        item { TextButton({ Sound.resetAll() }, Modifier.padding(horizontal = 12.dp)) { Text("Reset all sound settings") } }
        item { Spacer(Modifier.height(40.dp)) }
    }
}

@Composable
private fun BassPage(back: () -> Unit) {
    var saveName by remember { mutableStateOf("") }
    Page("Bass Enhancer", back) {
        item { Row2(Icons.Rounded.GraphicEq, "Bass Enhancer", if (Bass.on) "On" else "Off", null) { Switch(Bass.on, { Bass.useOn(it) }) } }
        item { Note(if (!Engine.directWanted) "Works only in Direct USB. Turn Direct USB on in DAC Management." else if (Bass.on) "Active. This is digital processing, so output is NOT bit-perfect. Level is lowered ${"%.1f".format(Bass.headroomDb)} dB to avoid clipping, and a peak limiter guards the output." else "Off. No bass processing is done and bit-perfect output is not affected.") }
        item { Label("Presets") }
        item { Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { Bass.builtIn.take(2).forEach { p -> FilterChip(Bass.presetName == p.name, { Bass.apply(p) }, { Text(p.name, fontSize = 12.sp) }) } } }
        item { Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { Bass.builtIn.drop(2).forEach { p -> FilterChip(Bass.presetName == p.name, { Bass.apply(p) }, { Text(p.name, fontSize = 12.sp) }) } } }
        items(Bass.userPresets.size) { i ->
            val p = Bass.userPresets[i]
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton({ Bass.apply(p) }) { Text(p.name) }
                TextButton({ Bass.deletePreset(p.name) }) { Text("Delete", color = Pal.dim) }
            }
        }
        item { Label("Mode") }
        item { Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { Bass.modeNames.forEachIndexed { i, n -> FilterChip(Bass.mode == i, { Bass.putMode(i) }, { Text(n.removeSuffix(" Bass"), fontSize = 12.sp) }) } } }
        item { Note(listOf("Parametric low-frequency boost with controlled gain.", "Adds harmonics of the deep bass so it is heard on drivers that cannot reproduce very low notes. Stereo image is untouched.", "Boosts mid-bass and kick-drum attacks.")[Bass.mode]) }
        item { Label("Intensity and tuning") }
        item { Slide("Intensity", Bass.intensity.toFloat(), 0f..100f, "${Bass.intensity}%") { Bass.putIntensity(it.toInt()) } }
        item { Slide("Frequency", Bass.freq.toFloat(), 20f..100f, "${Bass.freq} Hz") { Bass.putFreq(it.toInt()) } }
        item { Slide("Bandwidth Q", Bass.q, 0.3f..2.5f, "%.2f".format(Bass.q)) { Bass.putQ(it) } }
        item { Label("Sub-bass") }
        item { Slide("All sub", Bass.sub, -6f..6f, "%+.1f dB".format(Bass.sub)) { Bass.putSub(it) } }
        for (i in 0..2) item { Slide(Bass.rangeNames[i], Bass.gains[i], -6f..6f, "%+.1f".format(Bass.gains[i])) { Bass.putGain(i, it) } }
        item { Label("Mid-bass") }
        item { Slide("All mid", Bass.mid, -6f..6f, "%+.1f dB".format(Bass.mid)) { Bass.putMid(it) } }
        for (i in 3..5) item { Slide(Bass.rangeNames[i], Bass.gains[i], -6f..6f, "%+.1f".format(Bass.gains[i])) { Bass.putGain(i, it) } }
        item { Label("Save current settings as a preset") }
        item { Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(saveName, { saveName = it }, Modifier.weight(1f), singleLine = true, label = { Text("Preset name") })
            TextButton({ Bass.savePreset(saveName); saveName = "" }) { Text("Save") }
        } }
        item { TextButton({ Bass.reset() }, Modifier.padding(horizontal = 12.dp)) { Text("Reset to default") } }
        item { Note("Order: preamp, equalizer, bass enhancer, crossfeed, ReplayGain, peak limiter, USB DAC. Settings are remembered. When the enhancer is off it costs no processing.") }
    }
}

@Composable
private fun SubfolderDialog(f: MusicFolder, close: () -> Unit) {
    var list by remember { mutableStateOf<List<Triple<String, Int, String>>?>(null) }
    var off by remember { mutableStateOf(Library.excluded[f.uri] ?: emptySet()) }
    LaunchedEffect(f.uri) { Library.subfolders(Uri.parse(f.uri)) { list = it } }
    AlertDialog(close, title = { Text("Subfolders in ${f.name}") },
        text = {
            val l = list
            if (l == null) Text("Reading folders...")
            else if (l.isEmpty()) Text("This folder has no subfolders.")
            else LazyColumn(Modifier.heightIn(max = 380.dp)) {
                item { Text("Tick the subfolders to include. Unticking a folder also leaves out everything inside it.", color = Pal.dim, fontSize = 12.sp) }
                items(l) { (id, depth, name) ->
                    Row(Modifier.fillMaxWidth().padding(start = (depth * 16).dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(id !in off, { on -> off = if (on) off - id else off + id })
                        Text(name, color = Pal.fg, fontSize = 14.sp)
                    }
                }
            }
        },
        confirmButton = { TextButton({ Library.setExcluded(f.uri, off); close() }) { Text("Save and rescan") } },
        dismissButton = { TextButton(close) { Text("Cancel") } })
}

@Composable
private fun DacPage(back: () -> Unit) {
    val c = LocalContext.current
    var tick by remember { mutableStateOf(0) }
    val devs = remember(Engine.usbPresent, tick) { Usb.list(c) }
    val sel = remember(Engine.usbPresent, tick) { Usb.find(c) }
    var info by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(sel?.deviceName, tick, Usb.ready(c)) {
        info = if (sel == null) emptyList() else withContext(Dispatchers.IO) { Usb.describe(c, sel) }
    }
    Page("DAC Management", back) {
        if (devs.isEmpty()) item { Row2(Icons.Rounded.Usb, "No DAC detected", "Plug in a USB DAC or dongle") }
        items(devs.size) { i ->
            val d = devs[i]
            Row2(Icons.Rounded.Usb, d.productName ?: "USB audio device", "%04x:%04x".format(d.vendorId, d.productId) + if (sel != null && Usb.key(sel) == Usb.key(d)) "  ·  in use" else "  ·  tap to use", { Usb.choose(c, d); Usb.close(); Engine.refreshOutputs(); Engine.reapply(null); tick++ }) {
                RadioButton(sel != null && Usb.key(sel) == Usb.key(d), { Usb.choose(c, d); Usb.close(); Engine.refreshOutputs(); Engine.reapply(null); tick++ })
            }
        }
        if (sel != null) {
            item { Row2(Icons.Rounded.Key, "USB permission", if (Usb.ready(c)) "Granted" else "Not granted. Tap to ask", { Usb.ask(c); tick++ }) }
            info.forEach { line -> item { Row2(Icons.Rounded.Info, line) } }
            item { Row2(Icons.Rounded.Refresh, "Reconnect DAC", "Restart the USB connection", { Usb.close(); Engine.reapply(null); Engine.notice = "DAC connection restarted." }) }
        }
        item { Row2(Icons.Rounded.Usb, "Switch to the DAC automatically", "When a DAC is plugged in, pick it, ask for access and turn Direct USB on by itself", null) { Switch(Engine.autoDac, { Engine.changeAutoDac(it) }) } }
        item { Row2(Icons.Rounded.CheckCircle, "Direct driver status", Engine.directInfo ?: "Not streaming") }
        if (Usb.log.isNotEmpty()) item { Note("Details of the last attempt:\n" + Usb.log) }
        item { Label(if (Usb.isOpen && !Usb.hwVolume) "DAC volume (digital, this DAC has no hardware control)" else "DAC volume (hardware)") }
        item { Slide("Volume", Engine.directVolume, 0f..1f, Usb.dbText(Engine.directVolume)) { Engine.changeDirectVolume(it) } }
        item { Label("App volume (digital gain)") }
        item { Slide("Gain", Engine.appGainDb, -40f..12f, "%+.1f dB".format(Engine.appGainDb)) { Engine.changeAppGain((it * 2).roundToInt() / 2f) } }
        item { Note("Use the DAC volume first. If it is still too quiet with the DAC volume at the top, raise the app gain. Above 0 dB a limiter stops clipping. Any app gain other than 0 is processing, so output is not bit-perfect.") }
        item { Note("Works with USB Audio Class 1 and 2 DACs and dongles, in stereo, at the rates and bit depths each one reports. If a DAC cannot play a song's sample rate, that song plays through Android's output instead. DACs with no hardware volume get a digital level, which is processing and not bit-perfect. Asynchronous DACs use their feedback endpoint to stay in time. Only the Audiocular Spark has been tested on a real phone; other DACs are untested, so tell me if one misbehaves.") }
        if (Engine.notice.isNotEmpty()) item { Note(Engine.notice, Accent) }
    }
}

@Composable
private fun ThemeCard(th: ThemeDef, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Column(modifier.clip(RoundedCornerShape(16.dp)).background(th.bg).border(if (selected) 3.dp else 1.dp, if (selected) th.accent else th.fg.copy(alpha = .15f), RoundedCornerShape(16.dp)).clickable(onClick = onClick).padding(12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(22.dp).clip(CircleShape).background(Brush.linearGradient(listOf(th.accent, th.accent2))))
            Box(Modifier.weight(1f).height(22.dp).clip(RoundedCornerShape(8.dp)).background(th.card))
        }
        Text(th.name + if (selected) "  ✓" else "", Modifier.padding(top = 8.dp), color = th.fg, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        Text(if (th.dark) "Dark" else "Light", color = th.fg.copy(alpha = .6f), fontSize = 11.sp)
    }
}
