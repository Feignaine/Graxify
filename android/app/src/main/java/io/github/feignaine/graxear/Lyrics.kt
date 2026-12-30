package io.github.feignaine.graxear

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import kotlin.math.abs

/** What to look lyrics up by. [song] is null for a radio station, where only the title it sends is known. */
data class LyricsQuery(val title: String, val artist: String, val album: String, val durationMs: Long, val song: Song?) {
    val key: String get() = song?.path ?: "$RadioPrefix$artist - $title"
}

enum class LyricsSource { FILE, TAGS, SERVER, LRCLIB, CHOSEN, EXTENSION }

data class FoundLyrics(val lyrics: Lyrics, val source: LyricsSource)

/**
 * Looks for lyrics in this order: a file the user chose, an .lrc file next to the song, timed lyrics inside the song,
 * lyrics found earlier, the music server, LRCLIB, lyrics extensions; plain lyrics inside the song are used when nothing is timed.
 * Lyrics from the internet are kept on the phone, so they also work offline later.
 */
class LyricsRepository(private val context: Context, private val store: Store) {
    private val folder = File(context.filesDir, "lyrics")
    private val extensions = ExtensionRegistry(context)

    private fun file(key: String) = File(folder, java.lang.Long.toHexString(remoteId(key)) + ".json")

    private fun saved(key: String): JSONObject? = try {
        JSONObject(file(key).readText())
    } catch (e: Exception) {
        null
    }

    private fun save(key: String, change: JSONObject.() -> Unit) {
        val data = (saved(key) ?: JSONObject()).apply(change)
        folder.mkdirs()
        if (data.length() == 0) file(key).delete() else file(key).writeSafely(data.toString())
    }

    private fun keep(key: String, text: String, source: LyricsSource) = save(key) { put("text", text).put("source", source.name) }

    fun offset(key: String): Long = saved(key)?.optLong("offset") ?: 0L

    fun saveOffset(key: String, offsetMs: Long) = save(key) { if (offsetMs == 0L) remove("offset") else put("offset", offsetMs) }

    fun loadTranslation(key: String, lang: String): List<String>? {
        val arr = saved(key)?.optJSONArray("trans_$lang") ?: return null
        return (0 until arr.length()).map { arr.optString(it, "") }
    }

    fun saveTranslation(key: String, lang: String, lines: List<String>) = save(key) {
        val arr = JSONArray()
        lines.forEach { arr.put(it) }
        put("trans_$lang", arr)
    }

    fun loadMeaning(key: String): SongMeaning? {
        val obj = saved(key)?.optJSONObject("meaning") ?: return null
        val url = obj.optString("url", "")
        if (url.isBlank() && obj.optString("description", "").isBlank()) return null
        return SongMeaning(
            title = obj.optString("title", ""),
            artist = obj.optString("artist", ""),
            description = obj.optString("description", ""),
            url = url,
            releaseDate = obj.optString("releaseDate", ""),
        )
    }

    fun saveMeaning(key: String, meaning: SongMeaning) = save(key) {
        put("meaning", JSONObject()
            .put("title", meaning.title)
            .put("artist", meaning.artist)
            .put("description", meaning.description)
            .put("url", meaning.url)
            .put("releaseDate", meaning.releaseDate))
    }

    /** Keeps the lyrics of a text file the user picked. Returns false when there are none in it. */
    fun choose(key: String, uri: Uri): Boolean {
        val text = readText(uri) ?: return false
        if (Lrc.parse(text) == null) return false
        keep(key, text, LyricsSource.CHOSEN)
        return true
    }

    private fun readText(uri: Uri): String? = context.contentResolver.openInputStream(uri)?.use { input ->
        val buffer = ByteArray(1024 * 1024)
        var size = 0
        while (size < buffer.size) {
            val count = input.read(buffer, size, buffer.size - size)
            if (count < 0) break
            size += count
        }
        Lrc.decode(buffer.copyOf(size))
    }

    /** [refresh] forgets what was found or chosen before. Throws when only the connection kept it from finding lyrics. */
    fun load(query: LyricsQuery, refresh: Boolean): FoundLyrics? {
        val key = query.key
        if (refresh) save(key) { remove("text"); remove("source") }
        val kept = saved(key)?.let { data ->
            val source = LyricsSource.entries.firstOrNull { it.name == data.optString("source") }
            val lyrics = Lrc.parse(data.optString("text"))
            if (source == null || lyrics == null) null else FoundLyrics(lyrics, source)
        }
        if (kept?.source == LyricsSource.CHOSEN) return kept

        val song = query.song
        var plain: FoundLyrics? = null
        if (song != null && song.local) {
            sideFile(song)?.let { Lrc.parse(it) }?.let { return FoundLyrics(it, LyricsSource.FILE) }
            val inside = tags(song)?.let { Lrc.parse(it) }?.let { FoundLyrics(it, LyricsSource.TAGS) }
            if (inside?.lyrics?.synced == true) return inside
            plain = inside
        }
        if (kept != null) return if (kept.lyrics.synced) kept else plain ?: kept

        var problem: Exception? = null
        val config = ServerLinks.config
        if (song != null && song.remote && config != null) {
            try {
                val text = Subsonic.lyrics(config, song)
                val lyrics = text?.let { Lrc.parse(it) }
                if (text != null && lyrics != null) {
                    if (lyrics.synced) {
                        keep(key, text, LyricsSource.SERVER)
                        return FoundLyrics(lyrics, LyricsSource.SERVER)
                    }
                    plain = FoundLyrics(lyrics, LyricsSource.SERVER)
                }
            } catch (e: Exception) {
                problem = e
            }
        }
        if (store.lyricsOnline) {
            var fromWeb: Pair<String, FoundLyrics>? = null
            try {
                val text = LrcLib.find(query)
                val lyrics = text?.let { Lrc.parse(it) }
                if (text != null && lyrics != null) fromWeb = text to FoundLyrics(lyrics, LyricsSource.LRCLIB)
                problem = null
            } catch (e: Exception) {
                problem = e
            }
            if (fromWeb?.second?.lyrics?.synced != true) {
                val text = extensions.findLyrics(query)
                val lyrics = text?.let { Lrc.parse(it) }
                if (text != null && lyrics != null && (lyrics.synced || fromWeb == null)) {
                    fromWeb = text to FoundLyrics(lyrics, LyricsSource.EXTENSION)
                }
            }
            fromWeb?.let { (text, found) ->
                if (found.lyrics.synced || plain == null) {
                    keep(key, text, found.source)
                    return found
                }
            }
        }
        if (plain == null && problem != null) throw problem
        return plain
    }

    private fun tags(song: Song): String? = try {
        context.contentResolver.openFileDescriptor(song.uri, "r")?.use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).channel.use { TagLyrics.read(it) }
        }
    } catch (e: Exception) {
        null
    }

    /** "Song.lrc" next to "Song.flac". Newer Android versions hide such files unless the user opens the folder to Graxify. */
    private fun sideFile(song: Song): String? {
        val lrcPath = song.path.substringBeforeLast('.') + ".lrc"
        try {
            val direct = File(lrcPath)
            if (direct.canRead()) return Lrc.decode(direct.readBytes())
        } catch (e: Exception) {
        }
        val tree = store.lyricsFolder.takeIf { it.isNotEmpty() }?.let { Uri.parse(it) } ?: return null
        // Document IDs look like "primary:Music/Album/Song.lrc", or "1234-ABCD:…" on an SD card.
        val primary = "/storage/emulated/0/"
        val inPlace = if (lrcPath.startsWith(primary)) "primary:" + lrcPath.removePrefix(primary)
            else lrcPath.removePrefix("/storage/").let { it.substringBefore('/') + ":" + it.substringAfter('/') }
        val root = DocumentsContract.getTreeDocumentId(tree)
        val inRoot = root + (if (root.endsWith(":")) "" else "/") + lrcPath.substringAfterLast('/')
        for (id in listOf(inPlace, inRoot)) {
            try {
                readText(DocumentsContract.buildDocumentUriUsingTree(tree, id))?.let { return it }
            } catch (e: Exception) {
                // not there
            }
        }
        return null
    }
}

/** lrclib.net: a free, open lyrics database. It is sent the song's title, artist, album and length, nothing else. */
object LrcLib {
    private const val BASE = "https://lrclib.net/api"

    fun find(query: LyricsQuery): String? {
        if (query.title.isBlank() || query.artist.isBlank()) return null
        val seconds = query.durationMs / 1000
        var exact: JSONObject? = null
        if (seconds > 0 && query.album.isNotBlank()) {
            exact = get("$BASE/get?track_name=${enc(query.title)}&artist_name=${enc(query.artist)}&album_name=${enc(query.album)}&duration=$seconds")
                ?.let { JSONObject(it) }
            timed(exact)?.let { return it }
        }
        // Without "(feat. …)", "[Remastered]" and second artists, more songs are found.
        val title = query.title.replace(Regex("""\s*[(\[](feat|ft|with|remaster|live|official|lyric|audio|explicit)[^)\]]*[)\]]""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+-\s+.*(remaster|version|mono|stereo).*$""", RegexOption.IGNORE_CASE), "")
        val artist = query.artist.split(Regex("""\s*[;/]\s*|,\s+|\s+(feat\.?|ft\.?|&)\s+""", RegexOption.IGNORE_CASE)).first()
        val results = get("$BASE/search?track_name=${enc(title.ifBlank { query.title })}&artist_name=${enc(artist.ifBlank { query.artist })}")
            ?.let { JSONArray(it) } ?: JSONArray()
        val list = (0 until results.length()).map { results.getJSONObject(it) }
        fun distance(item: JSONObject) = if (seconds <= 0) 0.0 else abs(item.optDouble("duration", 0.0) - seconds)
        // Timed lyrics only fit the same recording, so the length has to match.
        list.filter { timed(it) != null && distance(it) <= 3 }.minByOrNull { distance(it) }?.let { return timed(it) }
        return plain(exact) ?: list.filter { plain(it) != null }.minByOrNull { distance(it) }?.let { plain(it) }
    }

    private fun timed(item: JSONObject?): String? = text(item, "syncedLyrics")
    private fun plain(item: JSONObject?): String? = text(item, "plainLyrics")
    private fun text(item: JSONObject?, name: String): String? =
        if (item == null || item.isNull(name)) null else item.optString(name).takeIf { it.isNotBlank() }

    private fun get(url: String): String? = try {
        httpGet(url, 12000)
    } catch (e: IOException) {
        if (e.message == "HTTP 404") null else throw e
    }
}

data class SongMeaning(
    val title: String,
    val artist: String,
    val description: String,
    val url: String,
    val releaseDate: String,
)

object LyricsExtras {
    fun translate(lines: List<String>, targetLang: String): List<String> {
        if (lines.isEmpty()) return emptyList()
        val out = MutableList(lines.size) { "" }
        var i = 0
        while (i < lines.size) {
            val sb = StringBuilder()
            val start = i
            while (i < lines.size && (sb.length + lines[i].length < 2400 || i == start)) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(lines[i].replace('\n', ' '))
                i++
            }
            val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=${enc(targetLang)}&dt=t&q=${enc(sb.toString())}"
            val raw = httpGet(url, 12000)
            val top = JSONArray(raw)
            val joined = StringBuilder()
            val segments = top.optJSONArray(0)
            if (segments != null) {
                for (s in 0 until segments.length()) {
                    val pair = segments.optJSONArray(s) ?: continue
                    val piece = pair.optString(0, "")
                    joined.append(piece)
                }
            }
            val split = joined.toString().replace("\r\n", "\n").split('\n')
            val count = i - start
            for (k in 0 until count) out[start + k] = split.getOrNull(k)?.trim() ?: ""
        }
        return out
    }

    fun findGeniusMeaning(title: String, artist: String): SongMeaning? {
        if (title.isBlank()) return null
        val cleanTitle = title.replace(Regex("""\s*[(\[](feat|ft|with|remaster|live|official|lyric|audio|explicit|from)[^)\]]*[)\]]""", RegexOption.IGNORE_CASE), "").trim()
        val firstArtist = artist.split(Regex("""\s*[;/]\s*|,\s+|\s+(feat\.?|ft\.?|&|x)\s+""", RegexOption.IGNORE_CASE)).firstOrNull()?.trim().orEmpty()
        val query = "$firstArtist $cleanTitle".trim()
        val searchRaw = httpGet("https://genius.com/api/search/multi?q=${enc(query)}", 12000)
        val sections = JSONObject(searchRaw).optJSONObject("response")?.optJSONArray("sections") ?: return null
        var songId = 0
        for (s in 0 until sections.length()) {
            val sec = sections.optJSONObject(s) ?: continue
            if (sec.optString("type") != "song") continue
            val hit = sec.optJSONArray("hits")?.optJSONObject(0)?.optJSONObject("result") ?: continue
            songId = hit.optInt("id", 0)
            if (songId > 0) break
        }
        if (songId <= 0) return null
        val songRaw = httpGet("https://genius.com/api/songs/$songId?text_format=plain", 12000)
        val song = JSONObject(songRaw).optJSONObject("response")?.optJSONObject("song") ?: return null
        var description = song.optJSONObject("description")?.optString("plain", "")?.trim().orEmpty()
        if (description == "?") description = ""
        return SongMeaning(
            title = song.optString("title", title),
            artist = song.optString("artist_names", artist),
            description = description,
            url = song.optString("url", ""),
            releaseDate = song.optString("release_date_for_display", ""),
        )
    }
}

// ───── Screen ─────

@Composable
fun LyricsScreen(state: AppState) {
    val player = state.player
    val query = state.lyricsQuery()
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val repo = remember(context, state.store) { LyricsRepository(context, state.store) }
    val targetLang = if (state.store.language == "id") "id" else "en"
    LaunchedEffect(query?.key) { state.loadLyrics() }
    DisposableEffect(Unit) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) state.chooseLyrics(uri) }
    val pick = { picker.launch(arrayOf("*/*")) }
    var timing by remember { mutableStateOf(false) }
    var showTranslation by remember(query?.key) { mutableStateOf(false) }
    var translation by remember(query?.key) { mutableStateOf<List<String>?>(null) }
    var translationLoading by remember(query?.key) { mutableStateOf(false) }
    var translationError by remember(query?.key) { mutableStateOf<String?>(null) }
    var showMeaning by remember(query?.key) { mutableStateOf(false) }
    var meaning by remember(query?.key) { mutableStateOf<SongMeaning?>(null) }
    var meaningLoading by remember(query?.key) { mutableStateOf(false) }
    val found = state.lyrics
    val translateFailed = tr("lyricsTranslateFailed")

    fun requestTranslation() {
        val current = found ?: return
        val key = query?.key ?: return
        if (translation?.size == current.lyrics.lines.size) return
        if (translationLoading) return
        translationLoading = true
        translationError = null
        scope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    val cached = repo.loadTranslation(key, targetLang)
                    if (cached != null && cached.size == current.lyrics.lines.size) cached
                    else LyricsExtras.translate(current.lyrics.lines.map { it.text }, targetLang).also {
                        if (it.size == current.lyrics.lines.size) repo.saveTranslation(key, targetLang, it)
                    }
                }
                translation = res
            } catch (e: Exception) {
                translationError = translateFailed
                showTranslation = false
            } finally {
                translationLoading = false
            }
        }
    }

    fun requestMeaning() {
        val q = query ?: return
        if (meaning != null || meaningLoading) return
        meaningLoading = true
        scope.launch {
            try {
                meaning = withContext(Dispatchers.IO) {
                    repo.loadMeaning(q.key) ?: LyricsExtras.findGeniusMeaning(q.title, q.artist)?.also {
                        repo.saveMeaning(q.key, it)
                    }
                }
            } catch (e: Exception) {
                meaning = null
            } finally {
                meaningLoading = false
            }
        }
    }

    Column(Modifier.fillMaxSize().swipeToClose(onDown = { state.back() })) {
        TopBar(query?.title?.ifEmpty { null } ?: tr("lyrics"), state, back = true, modifier = Modifier.onSwipe(down = { state.back() })) {
            var menu by remember { mutableStateOf(false) }
            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = tr("lyricsOptions")) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                if (found != null && query != null && found.lyrics.lines.any { it.text.isNotBlank() }) {
                    DropdownMenuItem(text = { Text(tr("lyricsTranslate")) }, onClick = {
                        menu = false
                        showMeaning = false
                        showTranslation = !showTranslation
                        if (showTranslation) requestTranslation()
                    })
                    DropdownMenuItem(text = { Text(tr("lyricsShareStory")) }, onClick = {
                        menu = false
                        val active = if (found.lyrics.synced) found.lyrics.indexAt(player.position + state.lyricsOffset).coerceAtLeast(0) else 0
                        shareLyricsStory(
                            context,
                            query.title,
                            query.artist,
                            query.song?.artworkUri ?: player.current?.mediaMetadata?.artworkUri,
                            found.lyrics.lines.map { it.text },
                            active,
                        )
                    })
                }
                if (query != null) {
                    DropdownMenuItem(text = { Text(tr("lyricsMeaning")) }, onClick = {
                        menu = false
                        showMeaning = !showMeaning
                        if (showMeaning) requestMeaning()
                    })
                }
                if (found?.lyrics?.synced == true) {
                    DropdownMenuItem(text = { Text(tr("lyricsTiming")) }, onClick = { menu = false; timing = !timing })
                }
                DropdownMenuItem(text = { Text(tr("lyricsChoose")) }, onClick = { menu = false; pick() })
                DropdownMenuItem(text = { Text(tr("lyricsAgain")) }, onClick = { menu = false; state.loadLyrics(refresh = true) })
            }
        }
        if (translationLoading || translationError != null) {
            Text(
                if (translationLoading) tr("lyricsTranslating") else translationError.orEmpty(),
                color = GxMuted,
                fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 2.dp),
            )
        }
        if (!showMeaning && timing && found?.lyrics?.synced == true) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(onClick = { state.shiftLyrics(-500) }) { Text(tr("lyricsLater"), color = GxText) }
                Text("%+.1f s".format(state.lyricsOffset / 1000f), color = GxMuted, fontSize = 13.sp)
                OutlinedButton(onClick = { state.shiftLyrics(500) }) { Text(tr("lyricsEarlier"), color = GxText) }
            }
        }
        when {
            showMeaning -> SongMeaningView(meaning, meaningLoading)
            query == null -> Hint(tr("nothingPlaying"))
            state.lyricsLoading -> Centered {
                CircularProgressIndicator(color = GxLime)
                Text(tr("lyricsLoading"), color = GxMuted, modifier = Modifier.padding(top = 16.dp))
            }
            found == null -> Centered {
                Text(tr("lyricsNone"), color = GxText, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
                Text(
                    state.lyricsError ?: tr(if (state.store.lyricsOnline) "lyricsNoneHint" else "lyricsOfflineHint"),
                    color = GxMuted,
                    fontSize = 14.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 6.dp, bottom = 16.dp),
                )
                OutlinedButton(onClick = { state.loadLyrics(refresh = true) }) { Text(tr("lyricsAgain"), color = GxText) }
                OutlinedButton(onClick = pick) { Text(tr("lyricsChoose"), color = GxText) }
            }
            else -> LyricsView(state, player, found, if (showTranslation) translation else null)
        }
    }
}

@Composable
private fun SongMeaningView(meaning: SongMeaning?, loading: Boolean) {
    val context = LocalContext.current
    if (loading) {
        Centered {
            CircularProgressIndicator(color = GxLime)
            Text(tr("lyricsMeaningLoading"), color = GxMuted, modifier = Modifier.padding(top = 16.dp))
        }
        return
    }
    if (meaning == null) {
        Hint(tr("lyricsMeaningNone"))
        return
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 12.dp).padding(bottom = LocalBarSpace.current)) {
        Text(meaning.title, color = GxText, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        val meta = listOf(meaning.artist, meaning.releaseDate).filter { it.isNotBlank() }.joinToString(" · ")
        if (meta.isNotEmpty()) Text(meta, color = GxLime, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp, bottom = 14.dp))
        Text(
            meaning.description.ifBlank { tr("lyricsMeaningNone") },
            color = if (meaning.description.isBlank()) GxMuted else GxText,
            fontSize = 15.sp,
            lineHeight = 23.sp,
        )
        Row(Modifier.padding(top = 18.dp, bottom = 24.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(tr("lyricsMeaningSource"), color = GxMuted, fontSize = 12.sp)
            if (meaning.url.isNotBlank()) {
                OutlinedButton(onClick = {
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(meaning.url)))
                    } catch (e: Exception) {
                    }
                }) { Text(tr("lyricsOpenGenius"), color = GxText) }
            }
        }
    }
}

@Composable
private fun LyricsView(state: AppState, player: PlayerConnection, found: FoundLyrics, translation: List<String>?) {
    val lyrics = found.lyrics
    val list = rememberLazyListState()
    val dragged by list.interactionSource.collectIsDraggedAsState()
    var active by remember(found) { mutableIntStateOf(-1) }
    var posMs by remember(found) { mutableLongStateOf(0L) }
    // Scrolling by hand wins for a few seconds, then the lyrics follow the song again.
    var follow by remember(found) { mutableStateOf(true) }
    LaunchedEffect(dragged) {
        if (dragged) follow = false else {
            delay(3500)
            follow = true
        }
    }
    if (lyrics.synced) {
        LaunchedEffect(found) {
            while (true) {
                posMs = player.position + state.lyricsOffset
                active = lyrics.indexAt(posMs)
                delay(60)
            }
        }
        LaunchedEffect(active, follow) { if (follow) list.animateScrollToItem(active.coerceAtLeast(0)) }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val center = if (lyrics.synced) maxHeight * 0.38f else 12.dp
        LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(top = center, bottom = center + 24.dp + LocalBarSpace.current)) {
            itemsIndexed(lyrics.lines) { index, line ->
                val trans = translation?.getOrNull(index)?.takeIf { it.isNotBlank() && !it.equals(line.text, ignoreCase = true) }
                if (!lyrics.synced) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 2.dp)) {
                        Text(line.text, color = GxText, fontSize = 17.sp, lineHeight = 25.sp)
                        if (trans != null) Text(trans, color = GxMuted, fontSize = 13.5.sp, lineHeight = 19.sp, modifier = Modifier.padding(top = 1.dp))
                    }
                } else {
                    val now = index == active
                    val wordText = if (now && line.words.isNotEmpty()) {
                        buildAnnotatedString {
                            val activeWord = line.words.indexOfLast { it.timeMs <= posMs }
                            line.words.forEachIndexed { wi, w ->
                                val color = when {
                                    wi == activeWord -> GxLime
                                    wi < activeWord -> GxText
                                    else -> GxMuted
                                }
                                withStyle(SpanStyle(color = color)) { append(w.text) }
                            }
                        }
                    } else null
                    Column(
                        Modifier.fillMaxWidth()
                            .clickable {
                                player.seekTo((line.timeMs - state.lyricsOffset).coerceAtLeast(0))
                                follow = true
                            }
                            .semantics { selected = now }
                            .padding(horizontal = 24.dp, vertical = 9.dp),
                    ) {
                        if (wordText != null) {
                            Text(wordText, fontSize = 22.sp, lineHeight = 30.sp, fontWeight = FontWeight.Bold)
                        } else {
                            Text(
                                line.text.ifEmpty { "♪" },
                                color = if (now) GxLime else if (index < active) GxFaint else GxMuted,
                                fontSize = 22.sp,
                                lineHeight = 30.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        if (trans != null) {
                            Text(trans, color = GxMuted, fontSize = 14.sp, lineHeight = 20.sp, modifier = Modifier.padding(top = 2.dp))
                        }
                    }
                }
            }
            item {
                val source = when (found.source) {
                    LyricsSource.FILE, LyricsSource.CHOSEN -> tr("lyricsFromFile")
                    LyricsSource.TAGS -> tr("lyricsFromTags")
                    LyricsSource.SERVER -> tr("fromServer")
                    LyricsSource.LRCLIB -> "LRCLIB"
                    LyricsSource.EXTENSION -> tr("extSource")
                }
                Box(Modifier.fillMaxWidth().padding(24.dp)) {
                    Text(
                        source + if (lyrics.synced) "" else " · " + tr("lyricsPlain"),
                        color = GxMuted,
                        fontSize = 12.sp,
                        modifier = Modifier.widthIn(max = 480.dp),
                    )
                }
            }
        }
    }
}
