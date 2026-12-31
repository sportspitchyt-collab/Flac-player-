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

import android.content.ComponentName
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture

class MainActivity : ComponentActivity() {
    private var controller: ListenableFuture<MediaController>? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val crashFile = java.io.File(filesDir, "crash.txt")
        val old = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { th, e ->
            try { crashFile.writeText(android.util.Log.getStackTraceString(e)) } catch (_: Throwable) {}
            old?.uncaughtException(th, e)
        }
        Engine.init(this)
        enableEdgeToEdge()
        volumeControlStream = AudioManager.STREAM_MUSIC
        val ask = ArrayList<String>()
        if (android.os.Build.VERSION.SDK_INT >= 33) ask.add(android.Manifest.permission.POST_NOTIFICATIONS)
        if (android.os.Build.VERSION.SDK_INT >= 31) ask.add(android.Manifest.permission.BLUETOOTH_CONNECT)
        if (ask.isNotEmpty()) requestPermissions(ask.toTypedArray(), 1)
        Engine.onIntent(intent)
        controller = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java))).buildAsync()
        setContent {
            Pal.theme = Themes.resolve(Engine.themeId, isSystemInDarkTheme())
            Pal.accentOverride = if (Engine.accentArgb != 0L) Color(Engine.accentArgb.toInt()) else null
            val gl = Pal.theme.glass
            val dialogTint = if (Pal.dark) Color(0xEB182046) else Color(0xEBF2F7FF)
            val chipTint = if (Pal.dark) Color.White.copy(alpha = .2f) else Color.White.copy(alpha = .75f)
            MaterialTheme(if (Pal.dark) darkColorScheme(primary = Accent, background = Pal.bg, surface = Pal.bg).let { if (gl) it.copy(surfaceContainerHigh = dialogTint, surfaceContainer = dialogTint, secondaryContainer = chipTint) else it }
                else lightColorScheme(primary = Accent, background = Pal.bg, surface = Pal.bg).let { if (gl) it.copy(surfaceContainerHigh = dialogTint, surfaceContainer = dialogTint, secondaryContainer = chipTint) else it },
                shapes = Shapes(small = RoundedCornerShape(14.dp), medium = RoundedCornerShape(20.dp), large = RoundedCornerShape(28.dp))) { App() }
        }
    }
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (Engine.directInfo != null && (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP || keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN)) {
            Engine.stepDac(if (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP) 1 else -1)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); Engine.onIntent(intent) }
    override fun onResume() { super.onResume(); Engine.resync() }
    override fun onDestroy() {
        controller?.let { MediaController.releaseFuture(it) }
        super.onDestroy()
    }
}

@Composable
fun App() {
    var tab by remember { mutableStateOf(0) }
    var detail by remember { mutableStateOf<Detail?>(null) }
    var open by remember { mutableStateOf(false) }
    var page by remember { mutableStateOf("") }
    var pageBack by remember { mutableStateOf("") }
    val c = LocalContext.current
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { u -> if (u != null) Library.addFolder(u) }
    var battAsk by remember { mutableStateOf(!batteryFree(c) && !c.getSharedPreferences("p", 0).getBoolean("battAsked", false)) }
    LaunchedEffect(battAsk) { if (battAsk) c.getSharedPreferences("p", 0).edit().putBoolean("battAsked", true).apply() }
    if (battAsk) AlertDialog({ battAsk = false; c.getSharedPreferences("p", 0).edit().putBoolean("battAsked", true).apply() },
        title = { Text("Keep music playing in the background") },
        text = { Text("Your phone may stop the music when the screen is off. Tap Allow, then allow it on the next screen. This is asked only once.") },
        confirmButton = { TextButton({ battAsk = false; c.getSharedPreferences("p", 0).edit().putBoolean("battAsked", true).apply(); askBatteryFree(c) }) { Text("Allow") } },
        dismissButton = { TextButton({ battAsk = false; c.getSharedPreferences("p", 0).edit().putBoolean("battAsked", true).apply() }) { Text("Not now") } })
    val crashFile = remember { java.io.File(c.filesDir, "crash.txt") }
    var crash by remember { mutableStateOf(if (crashFile.exists()) crashFile.readText().take(3500) else null) }
    crash?.let { text ->
        AlertDialog({ crash = null; crashFile.delete() }, title = { Text("The app crashed last time") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) { Text(text, fontSize = 10.sp, lineHeight = 13.sp) } },
            confirmButton = { TextButton({ c.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("crash", text)); Toast_(c, "Copied") }) { Text("Copy") } },
            dismissButton = { TextButton({ crash = null; crashFile.delete() }) { Text("Close") } })
    }
    BackHandler(page != "" || open || detail != null) {
        when {
            page != "" -> { page = pageBack; pageBack = "" }
            open -> open = false
            else -> detail = null
        }
    }
    val tabs = listOf("Home" to Icons.Rounded.Home, "Library" to Icons.Rounded.LibraryMusic, "Playlists" to Icons.Rounded.QueueMusic, "Now Playing" to Icons.Rounded.PlayCircle)
    Box(Modifier.fillMaxSize().background(Pal.bg).flowBackground()) {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).statusBarsPadding()) {
                val d = detail
                AnimatedContent(tab to (d?.title), transitionSpec = {
                    val dir = if (targetState.first >= initialState.first) 1 else -1
                    if (!Fx.use(Fx.pages)) EnterTransition.None togetherWith ExitTransition.None
                    else if (Fx.style == 2) fadeIn(tween(Fx.ms(260))) togetherWith fadeOut(tween(Fx.ms(160)))
                    else (fadeIn(tween(Fx.ms(280))) + slideInHorizontally(Fx.spec<IntOffset>()) { dir * it / 6 }) togetherWith (fadeOut(tween(Fx.ms(140))) + slideOutHorizontally(tween(Fx.ms(220))) { -dir * it / 10 })
                }, label = "page") { (t, _) ->
                    if (d != null) DetailScreen(d) { detail = null }
                    else when (t) {
                        0 -> Home({ detail = it }, { page = "settings"; pageBack = "" }, { pick.launch(null) }, { page = "dac"; pageBack = "" })
                        1 -> LibraryScreen { detail = it }
                        else -> PlaylistsScreen { detail = it }
                    }
                }
            }
            AnimatedVisibility(Engine.current != null, enter = slideInVertically { it } + fadeIn(), exit = slideOutVertically { it } + fadeOut()) { MiniPlayer { open = true } }
            Box(Modifier.navigationBarsPadding().padding(14.dp, 4.dp, 14.dp, 10.dp).shadow(14.dp, RoundedCornerShape(30.dp)).clip(RoundedCornerShape(30.dp)).background(Pal.nav).glassEdge(RoundedCornerShape(30.dp))) {
            NavigationBar(containerColor = Color.Transparent, tonalElevation = 0.dp, windowInsets = WindowInsets(0, 0, 0, 0), modifier = Modifier.height(66.dp)) {
                tabs.forEachIndexed { i, (name, icon) ->
                    NavigationBarItem(i == 3 && open || (i < 3 && tab == i && !open), {
                        if (i == 3) { if (Engine.current != null) open = true else Toast_(c, "Play a song first") } else { tab = i; detail = null; open = false }
                    }, { Icon(icon, name) }, label = { Text(name, maxLines = 1, fontSize = 11.sp) },
                        colors = NavigationBarItemDefaults.colors(selectedIconColor = Accent, selectedTextColor = Accent, indicatorColor = Accent.copy(alpha = .15f), unselectedIconColor = Pal.dim, unselectedTextColor = Pal.dim))
                }
            }
            }
        }
        AnimatedVisibility(open && Engine.current != null, enter = Fx.overlayIn(true), exit = Fx.overlayOut(true)) {
            NowPlaying({ open = false }, { page = "sound"; pageBack = "" })
        }
        AnimatedVisibility(page != "", enter = Fx.overlayIn(false), exit = Fx.overlayOut(false)) {
            SettingsHost(page.ifEmpty { "settings" }, { p -> pageBack = page; page = p }, { page = pageBack; pageBack = "" })
        }
    }
}

private fun Toast_(c: Context, s: String) = android.widget.Toast.makeText(c, s, android.widget.Toast.LENGTH_SHORT).show()

fun batteryFree(c: Context) = try { c.getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(c.packageName) } catch (_: Exception) { false }

fun askBatteryFree(c: Context) {
    try { c.startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + c.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return } catch (_: Exception) {}
    openBatteryList(c)
}

fun openBatteryList(c: Context) {
    try { c.startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) { openAppSettings(c) }
}

fun openAppSettings(c: Context) {
    try { c.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + c.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
}
