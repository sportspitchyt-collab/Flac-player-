package com.myflac.player

import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.compose.runtime.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.concurrent.thread

fun hasAllFiles(c: Context): Boolean =
    if (android.os.Build.VERSION.SDK_INT >= 30) android.os.Environment.isExternalStorageManager()
    else c.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED

private class DocFile(val id: String, val name: String, val mod: Long, val size: Long)

object Library {
    private lateinit var app: Context
    private val h = Handler(Looper.getMainLooper())
    private var started = false
    private val audioExt = setOf("flac", "wav", "mp3", "m4a", "aac", "ogg", "opus", "aif", "aiff")
    var folders by mutableStateOf(listOf<MusicFolder>())
    var all by mutableStateOf(listOf<Track>())
    var tracks by mutableStateOf(listOf<Track>())
    var byId by mutableStateOf(mapOf<String, Track>())
    var dupes by mutableStateOf(0)
    var scanning by mutableStateOf(false)
    var progress by mutableStateOf("")
    var lastScan by mutableStateOf("Never")
    var hideDupes by mutableStateOf(true)
    var autoScan by mutableStateOf(true)
    var skipRec by mutableStateOf(true)
    var skipShort by mutableStateOf(true)
    var minSeconds by mutableStateOf(30)
    var hidden by mutableStateOf(0)
    /** Folder tree uri -> ids of sub-folders the user switched off. */
    var excluded by mutableStateOf(mapOf<String, Set<String>>())
    var playlists by mutableStateOf(listOf<Pair<String, List<String>>>())
    var history by mutableStateOf(listOf<String>())
    var favs by mutableStateOf(setOf<String>())
    private fun prefs() = app.getSharedPreferences("lib", 0)

    fun init(c: Context) {
        if (started) return
        started = true
        app = c.applicationContext
        val p = prefs()
        hideDupes = p.getBoolean("hideDupes", true)
        autoScan = p.getBoolean("autoScan", true)
        skipRec = p.getBoolean("skipRec", true); skipShort = p.getBoolean("skipShort", true); minSeconds = p.getInt("minSec", 30)
        try {
            val o = JSONObject(p.getString("excl", "{}")!!)
            excluded = o.keys().asSequence().associateWith { k -> o.getJSONArray(k).let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } }
        } catch (_: Exception) {}
        lastScan = p.getString("lastScan", "Never") ?: "Never"
        favs = p.getStringSet("favs", emptySet())!!.toSet()
        history = (p.getString("history", "") ?: "").split("\n").filter { it.isNotEmpty() }
        val fl = ArrayList<MusicFolder>()
        try {
            val a = JSONArray(p.getString("folders", "[]"))
            for (i in 0 until a.length()) { val o = a.getJSONObject(i); fl.add(MusicFolder(o.getString("uri"), o.getString("name"), o.optInt("count"), null)) }
        } catch (_: Exception) {}
        // Migrate the single folder saved by older versions
        app.getSharedPreferences("p", 0).getString("folder", null)?.let { old ->
            if (fl.none { it.uri == old }) fl.add(MusicFolder(old, folderName(Uri.parse(old)), 0, null))
            app.getSharedPreferences("p", 0).edit().remove("folder").apply()
        }
        folders = fl
        saveFolders()
        try {
            val o = JSONObject(File(app.filesDir, "playlists.json").takeIf { it.exists() }?.readText() ?: "{}")
            playlists = o.keys().asSequence().map { k -> k to (0 until o.getJSONArray(k).length()).map { o.getJSONArray(k).getString(it) } }.toList()
        } catch (_: Exception) {}
        thread {
            val loaded = loadCache()
            h.post {
                assign(loaded)
                if (autoScan && folders.isNotEmpty()) scan(null)
            }
        }
    }

    fun folderName(t: Uri): String {
        if (t.scheme == "file") return "Phone: " + t.path
        val id = DocumentsContract.getTreeDocumentId(t)
        val vol = id.substringBefore(':'); val path = id.substringAfter(':', "").ifEmpty { "Storage root" }
        return (if (vol == "primary") "Internal: " else "SD/USB ($vol): ") + path
    }

    private fun saveFolders() {
        val a = JSONArray()
        folders.forEach { a.put(JSONObject().put("uri", it.uri).put("name", it.name).put("count", it.count)) }
        prefs().edit().putString("folders", a.toString()).apply()
    }

    fun addFolder(u: Uri) {
        try { app.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        if (folders.any { it.uri == u.toString() }) return
        folders = folders + MusicFolder(u.toString(), folderName(u), 0, null)
        saveFolders()
        scan(u.toString())
    }

    /** Adds a folder by its real path. Needs all-files access. */
    fun addPath(path: String) {
        val u = Uri.fromFile(File(path)).toString()
        if (folders.any { it.uri == u }) return
        folders = folders + MusicFolder(u, folderName(Uri.parse(u)), 0, null)
        saveFolders()
        scan(u)
    }

    fun removeFolder(uri: String) {
        folders = folders.filter { it.uri != uri }
        saveFolders()
        assign(all.filter { it.folder != uri })
        thread { saveCache() }
    }

    fun changeHideDupes(v: Boolean) { hideDupes = v; prefs().edit().putBoolean("hideDupes", v).apply(); assign(all) }
    fun changeSkipRec(v: Boolean) { skipRec = v; prefs().edit().putBoolean("skipRec", v).apply(); assign(all) }
    fun changeSkipShort(v: Boolean) { skipShort = v; prefs().edit().putBoolean("skipShort", v).apply(); assign(all) }
    fun changeMinSeconds(v: Int) { minSeconds = v; prefs().edit().putInt("minSec", v).apply(); assign(all) }

    private val recWords = listOf("call recording", "callrecord", "call_record", "call rec", "/recorder", "/recordings", "voice recorder", "voicerecorder", "voice note",
        "whatsapp voice", "whatsapp audio", "ptt-", "/voice", "sound recorder", "/ringtones", "/notifications", "/alarms", "/ringtone", "/notification")
    private val recNames = listOf("recording", "voice_", "voice 0", "call_", "call recording", "ptt-", "aud-", "rec_", "new recording")

    /** Call recordings, voice notes, ringtones: judged by folder and file name only, so nothing is guessed from the sound itself. */
    fun isNoise(t: Track): Boolean {
        val path = ("/" + t.dir + "/").lowercase()
        if (recWords.any { path.contains(it) }) return true
        val n = t.title.lowercase(); val f = t.uri.toString().substringAfterLast("%2F").substringAfterLast('/').lowercase()
        return recNames.any { n.startsWith(it) || f.startsWith(it) }
    }

    fun setExcluded(tree: String, ids: Set<String>) {
        excluded = excluded + (tree to ids)
        val o = JSONObject(); excluded.forEach { (k, v) -> o.put(k, JSONArray(v.toList())) }
        prefs().edit().putString("excl", o.toString()).apply()
        scan(tree)
    }

    /** Lists the sub-folders (depth-first) of a music folder as (document id, depth, name). */
    fun subfolders(tree: Uri, done: (List<Triple<String, Int, String>>) -> Unit) {
        thread {
            val out = ArrayList<Triple<String, Int, String>>()
            if (tree.scheme == "file") {
                fun walkF(d: File, depth: Int) {
                    val kids = d.listFiles { x -> x.isDirectory && !x.name.startsWith(".") && x.name != "Android" }?.sortedBy { it.name.lowercase() } ?: return
                    for (k in kids) { out.add(Triple(k.absolutePath, depth, k.name)); if (depth < 6) walkF(k, depth + 1) }
                }
                walkF(File(tree.path!!), 0)
                h.post { done(out) }
                return@thread
            }
            fun walk(id: String, depth: Int) {
                try {
                    app.contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id),
                        arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE), null, null, null)?.use {
                        val kids = ArrayList<Pair<String, String>>()
                        while (it.moveToNext()) if (it.getString(2) == Document.MIME_TYPE_DIR) kids.add(it.getString(0) to (it.getString(1) ?: ""))
                        kids.sortedBy { k -> k.second.lowercase() }.forEach { k -> out.add(Triple(k.first, depth, k.second)); if (depth < 6) walk(k.first, depth + 1) }
                    }
                } catch (_: Exception) {}
            }
            walk(DocumentsContract.getTreeDocumentId(tree), 0)
            h.post { done(out) }
        }
    }

    fun changeAutoScan(v: Boolean) { autoScan = v; prefs().edit().putBoolean("autoScan", v).apply() }

    private fun assign(list: List<Track>) {
        val sorted = list.filter { it.ext != "mp4" }.sortedBy { it.title.lowercase() }
        all = sorted
        val seen = HashSet<String>(); val out = ArrayList<Track>(); var d = 0
        val shown = sorted.filter { t -> !((skipRec && isNoise(t)) || (skipShort && t.durationMs in 1 until minSeconds * 1000L)) }
        hidden = sorted.size - shown.size
        for (t in shown) {
            val k = "${t.title.lowercase()}|${t.artist.lowercase()}|${t.album.lowercase()}|${t.durationMs / 1000}"
            if (seen.add(k)) out.add(t) else d++
        }
        dupes = d
        tracks = if (hideDupes) out else shown
        byId = all.associateBy { it.id }
    }

    fun scan(only: String?) {
        if (scanning) return
        scanning = true; progress = "Starting..."
        val cache = all.associateBy { it.id }
        val targets = folders.filter { only == null || it.uri == only }
        val order = folders.map { it.uri }
        thread {
            try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_LOWEST) } catch (_: Throwable) {}
            val kept = all.filter { only != null && it.folder != only }
            val found = ArrayList<Track>()
            val status = HashMap<String, Pair<Int, String?>>()
            val now = System.currentTimeMillis()
            for (f in targets) {
                val tree = Uri.parse(f.uri)
                val isFile = tree.scheme == "file"
                if (isFile && !hasAllFiles(app)) { status[f.uri] = 0 to "All-files access is off. Allow it in Music Folders, All files tab."; continue }
                if (!isFile && app.contentResolver.persistedUriPermissions.none { it.uri == tree && it.isReadPermission }) {
                    status[f.uri] = 0 to "Permission lost. Remove the folder and add it again."; continue
                }
                var n = 0
                try {
                    val files = ArrayList<DocFile>(); val mimes = HashMap<String, String>()
                    val skip = excluded[f.uri] ?: emptySet()
                    fun walk(id: String) {
                        if (id in skip) return
                        val q = app.contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id),
                            arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_SIZE), null, null, null)
                            ?: throw IllegalStateException("Folder is not readable")
                        q.use {
                            while (it.moveToNext()) {
                                if (it.getString(2) == Document.MIME_TYPE_DIR) walk(it.getString(0))
                                else files.add(DocFile(it.getString(0), it.getString(1) ?: "", if (it.isNull(3)) 0 else it.getLong(3), if (it.isNull(4)) 0 else it.getLong(4)))
                            }
                        }
                    }
                    if (isFile) {
                        val root = File(tree.path!!)
                        fun walkF(d: File) {
                            if (d.absolutePath in skip) return
                            for (k in d.listFiles() ?: return) {
                                if (k.isDirectory) { if (k.name.startsWith(".") || (d == root && k.name == "Android")) continue; walkF(k) }
                                else files.add(DocFile(k.absolutePath, k.name, k.lastModified(), k.length()))
                            }
                        }
                        walkF(root)
                    } else walk(DocumentsContract.getTreeDocumentId(tree))
                    val lrc = files.filter { it.name.endsWith(".lrc", true) }.associate { it.id.substringBeforeLast('.') to it.id }
                    for (d in files) {
                        val ext = d.name.substringAfterLast('.', "").lowercase()
                        if (ext !in audioExt) continue
                        val c = cache[d.id]
                        val lrcUri = lrc[d.id.substringBeforeLast('.')]?.let { if (isFile) Uri.fromFile(File(it)).toString() else DocumentsContract.buildDocumentUriUsingTree(tree, it).toString() }
                        val tr = if (c != null && c.modified == d.mod && c.size == d.size && c.folder == f.uri) c.copy(lrc = lrcUri) else { if (Engine.playing) try { Thread.sleep(6) } catch (_: Exception) {}; readTrack(tree, f.uri, d, ext, lrcUri, c?.added ?: now) }
                        if (tr == null) continue   // a video file, not music
                        found.add(tr)
                        n++
                        if (n % 15 == 0) h.post { progress = "${f.name}\n$n files" }
                    }
                    status[f.uri] = n to null
                } catch (e: Exception) {
                    status[f.uri] = n to ("Cannot read this folder: " + (e.message ?: e.javaClass.simpleName))
                }
            }
            val merged = (kept + found).sortedBy { order.indexOf(it.folder) }
            saveCache(merged)
            val stamp = java.text.SimpleDateFormat("d MMM yyyy, HH:mm", java.util.Locale.getDefault()).format(java.util.Date())
            h.post {
                folders = folders.map { f -> status[f.uri]?.let { f.copy(count = it.first, error = it.second) } ?: f }
                saveFolders()
                assign(merged)
                scanning = false; progress = ""
                lastScan = "$stamp, ${merged.size} files"
                prefs().edit().putString("lastScan", lastScan).apply()
            }
        }
    }

    private fun num(s: String?) = s?.substringBefore('/')?.trim()?.toIntOrNull() ?: 0

    private fun readTrack(tree: Uri, folder: String, d: DocFile, ext: String, lrc: String?, added: Long): Track? {
        val u = if (tree.scheme == "file") Uri.fromFile(File(d.id)) else DocumentsContract.buildDocumentUriUsingTree(tree, d.id)
        var title = d.name.substringBeforeLast('.'); var artist = ""; var album = ""; var genre = ""; var composer = ""
        var no = 0; var disc = 0; var year = 0; var dur = 0L; var rate = 0; var bits = 0; var ch = 2; var br = 0
        var rgT = Float.NaN; var rgA = Float.NaN; var pkT = 0f; var pkA = 0f
        if (ext == "flac") {
            val f = readFlac(app, u, false); val t = f.tags
            t["TITLE"]?.let { title = it }; artist = t["ARTIST"] ?: ""; album = t["ALBUM"] ?: ""; genre = t["GENRE"] ?: ""; composer = t["COMPOSER"] ?: ""
            no = num(t["TRACKNUMBER"]); disc = num(t["DISCNUMBER"]); year = (t["DATE"] ?: t["YEAR"])?.take(4)?.toIntOrNull() ?: 0
            rate = f.rate; bits = f.bits; ch = f.channels.coerceAtLeast(1)
            fun gain(s: String?) = s?.replace("dB", "", true)?.trim()?.toFloatOrNull() ?: Float.NaN
            rgT = gain(t["REPLAYGAIN_TRACK_GAIN"]); rgA = gain(t["REPLAYGAIN_ALBUM_GAIN"])
            pkT = t["REPLAYGAIN_TRACK_PEAK"]?.trim()?.toFloatOrNull() ?: 0f; pkA = t["REPLAYGAIN_ALBUM_PEAK"]?.trim()?.toFloatOrNull() ?: 0f
            if (f.rate > 0) dur = f.total * 1000 / f.rate
            if (dur > 0) br = (d.size * 8 / dur).toInt()
        } else {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(app, u)
                if (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes") return null
                r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }?.let { title = it }
                artist = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST) ?: ""
                album = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM) ?: ""
                genre = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE) ?: ""
                composer = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COMPOSER) ?: ""
                no = num(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER))
                disc = num(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER))
                year = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR)?.take(4)?.toIntOrNull() ?: 0
                dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
                br = (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0).toInt() / 1000
                rate = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)?.toIntOrNull() ?: 0
                bits = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITS_PER_SAMPLE)?.toIntOrNull() ?: 0
            } catch (_: Exception) {} finally { try { r.release() } catch (_: Exception) {} }
        }
        return Track(d.id, u, title, artist.ifBlank { "Unknown artist" }, album.ifBlank { "Unknown album" }, genre.ifBlank { "Unknown genre" },
            no, disc, year, composer, lrc, d.id.substringBeforeLast('/', ""), folder, ext, d.size, d.mod, added, dur, br, rate, bits, ch, rgT, rgA, pkT, pkA)
    }

    private fun saveCache(list: List<Track> = all) {
        try {
            val a = JSONArray()
            for (t in list) a.put(JSONObject().put("id", t.id).put("uri", t.uri.toString()).put("title", t.title).put("artist", t.artist).put("album", t.album)
                .put("genre", t.genre).put("no", t.no).put("disc", t.disc).put("year", t.year).put("composer", t.composer).put("lrc", t.lrc ?: JSONObject.NULL)
                .put("dir", t.dir).put("folder", t.folder).put("ext", t.ext).put("size", t.size).put("mod", t.modified).put("added", t.added)
                .put("dur", t.durationMs).put("br", t.bitrate).put("rate", t.rate).put("bits", t.bits).put("ch", t.channels)
                .put("rgt", if (t.rgTrack.isNaN()) JSONObject.NULL else t.rgTrack.toDouble()).put("rga", if (t.rgAlbum.isNaN()) JSONObject.NULL else t.rgAlbum.toDouble())
                .put("pkt", t.peakTrack.toDouble()).put("pka", t.peakAlbum.toDouble()))
            val tmp = File(app.filesDir, "library2.tmp"); tmp.writeText(a.toString())
            tmp.renameTo(File(app.filesDir, "library2.json"))
        } catch (_: Exception) {}
    }

    private fun loadCache(): List<Track> = try {
        val f = File(app.filesDir, "library2.json")
        if (!f.exists()) emptyList() else {
            val a = JSONArray(f.readText())
            (0 until a.length()).map { val o = a.getJSONObject(it)
                Track(o.getString("id"), Uri.parse(o.getString("uri")), o.getString("title"), o.getString("artist"), o.getString("album"), o.getString("genre"),
                    o.getInt("no"), o.getInt("disc"), o.getInt("year"), o.getString("composer"), if (o.isNull("lrc")) null else o.getString("lrc"),
                    o.getString("dir"), o.getString("folder"), o.getString("ext"), o.getLong("size"), o.getLong("mod"), o.getLong("added"),
                    o.getLong("dur"), o.getInt("br"), o.getInt("rate"), o.getInt("bits"), o.getInt("ch"),
                    if (o.isNull("rgt")) Float.NaN else o.getDouble("rgt").toFloat(), if (o.isNull("rga")) Float.NaN else o.getDouble("rga").toFloat(), o.optDouble("pkt", 0.0).toFloat(), o.optDouble("pka", 0.0).toFloat()) }
        }
    } catch (_: Exception) { emptyList() }

    // ---- favorites, history, playlists ----
    fun toggleFav(t: Track) {
        favs = if (t.id in favs) favs - t.id else favs + t.id
        prefs().edit().putStringSet("favs", favs).apply()
    }

    fun played(t: Track) {
        history = (listOf(t.id) + history.filter { it != t.id }).take(100)
        prefs().edit().putString("history", history.joinToString("\n")).apply()
    }

    private fun savePlaylists() {
        val o = JSONObject()
        playlists.forEach { (n, ids) -> o.put(n, JSONArray(ids)) }
        thread { try { File(app.filesDir, "playlists.json").writeText(o.toString()) } catch (_: Exception) {} }
    }

    fun createPlaylist(name: String, ids: List<String> = emptyList()): Boolean {
        val n = name.trim()
        if (n.isEmpty() || playlists.any { it.first == n }) return false
        playlists = playlists + (n to ids); savePlaylists(); return true
    }
    fun deletePlaylist(name: String) { playlists = playlists.filter { it.first != name }; savePlaylists() }
    fun addToPlaylist(name: String, t: Track) {
        playlists = playlists.map { if (it.first == name && t.id !in it.second) it.first to (it.second + t.id) else it }; savePlaylists()
    }
    fun removeFromPlaylist(name: String, t: Track) {
        playlists = playlists.map { if (it.first == name) it.first to it.second.filter { id -> id != t.id } else it }; savePlaylists()
    }
    fun playlistTracks(name: String): List<Track> = playlists.firstOrNull { it.first == name }?.second?.mapNotNull { byId[it] } ?: emptyList()
}
