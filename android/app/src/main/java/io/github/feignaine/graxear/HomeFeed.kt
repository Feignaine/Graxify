package io.github.feignaine.graxear

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** A station or mix on Home: a name, a few of its artists and its songs (streamed). */
class FeedCard(val title: String, val artists: String, val songs: List<Song>) {
    val cover get() = songs.firstNotNullOfOrNull { it.artworkUri }
}

/** A mood on Home: what it is called and what to look for. */
class Mood(val key: String, val query: String, val tint: Long, val queryId: String = query)

/**
 * The online part of Home: song radios from what you play most, mixes around your top artists,
 * and songs like the one you just played, all streamed from YouTube Music. Kept on disk, so Home shows them at once, and
 * fetched again a few times a day.
 */
class HomeFeed(private val app: AppState, private val scope: CoroutineScope) {
    var stations by mutableStateOf<List<FeedCard>>(emptyList())
        private set
    var mixes by mutableStateOf<List<FeedCard>>(emptyList())
        private set
    /** Smart listening: songs like the one you played last, without ones you know. */
    var similar by mutableStateOf<List<Song>>(emptyList())
        private set
    var similarTo by mutableStateOf("")
        private set
    var loading by mutableStateOf(false)
        private set

    private val file = File(app.context.filesDir, "home-shelves.json")
    private var fetchedAt = 0L
    private var seedsUsed = ""
    private var similarSeed = ""
    private var similarBusy = false
    private var activated = false

    /** Loads the cached shelves and refreshes Home-only content when Home is first opened. */
    fun activate() {
        if (activated) return
        activated = true
        scope.launch {
            val saved = withContext(Dispatchers.IO) { read() }
            if (saved != null && stations.isEmpty() && mixes.isEmpty()) {
                stations = saved.first
                mixes = saved.second
                if (similar.isEmpty()) similar = saved.third
            }
            refresh()
            followLatest()
        }
    }

    /** Fetches again when the shelves are old, or when what you listen to has changed a lot. */
    fun refresh(force: Boolean = false) {
        if (!activated || loading) return
        val seeds = seedSongs()
        val artists = topArtists()
        val key = (seeds.map { it.path } + artists).joinToString("|")
        val since = System.currentTimeMillis() - fetchedAt
        // Every play can reorder the seeds a little: follow them at most every half hour.
        if (!force && since < 6 * 3600_000L && (key == seedsUsed || since < 30 * 60_000L)) return
        loading = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { fetch(seeds, artists) }
                // A failed fetch (offline, YouTube busy) keeps what was shown.
                if (result.first.isNotEmpty()) stations = result.first
                if (result.second.isNotEmpty()) mixes = result.second
                if (result.first.isNotEmpty() || result.second.isNotEmpty()) {
                    fetchedAt = System.currentTimeMillis()
                    seedsUsed = key
                    save()
                }
            } finally {
                loading = false
            }
        }
    }

    /** Follows the song you played last: its radio, minus what you already know, becomes Smart listening. */
    fun followLatest() {
        val seed = app.recentYouTube.firstOrNull { it.youtube } ?: return
        if (seed.path == similarSeed || similarBusy) return
        similarBusy = true
        similar = emptyList()
        similarTo = seed.title
        scope.launch {
            try {
                val songs = withContext(Dispatchers.IO) { try { YouTube.radio(seed) } catch (e: Exception) { emptyList() } }
                val heard = app.plays.all.mapTo(HashSet()) { it.path }
                val seen = HashSet<String>()
                val picked = songs.filter { it.path != seed.path && it.path !in heard && !Compilation.containsMatchIn(it.title) }
                    .filter { seen.add(it.title.lowercase().substringBefore(" (").trim() + "|" + it.artist.lowercase()) }
                    .take(20)
                // Too few new songs: also show ones you know from that radio rather than nothing.
                val list = if (picked.size >= 6) picked else (picked + songs.filter { it.path != seed.path && it !in picked }).take(20)
                if (list.isNotEmpty()) {
                    similar = list
                    similarTo = seed.title
                    similarSeed = seed.path
                    save()
                }
            } finally {
                similarBusy = false
                if (app.recentYouTube.firstOrNull { it.youtube }?.path != seed.path) followLatest()
            }
        }
    }

    private suspend fun save() {
        val text = write(stations, mixes, similar)
        withContext(Dispatchers.IO) { try { file.writeSafely(text) } catch (e: Exception) { } }
    }

    /** Plays songs for a mood (searched now, as moods aren't kept). */
    fun playMood(mood: Mood, name: String) {
        app.toast(app.t("hfLoading").format(name))
        scope.launch {
            val songs = withContext(Dispatchers.IO) {
                try { YouTube.search(if (app.store.language == "id") mood.queryId else mood.query).songs } catch (e: Exception) { emptyList() }
            }
            if (songs.isEmpty()) app.toast(app.t("hfFailed")) else app.player.play(songs.shuffled().take(30))
        }
    }

    /** YouTube songs you played most in the last two months, one per artist; your latest ones if there are few. */
    private fun seedSongs(): List<Song> {
        val from = System.currentTimeMillis() - 60 * 86400_000L
        val log = app.plays.all.filter { it.at >= from && it.path.startsWith(YouTubePrefix) }
        val ranked = log.groupBy { it.path }.values
            .sortedWith(compareByDescending<List<PlayRecord>> { it.size }.thenByDescending { it.last().at })
            .map { plays ->
                val r = plays.last()
                val id = r.path.removePrefix(YouTubePrefix)
                app.songByPath(r.path) ?: YouTube.song(id, r.title, r.artist, 0, "https://i.ytimg.com/vi/$id/hqdefault.jpg")
            }
        val seeds = (ranked + app.recentYouTube.filter { it.youtube })
        return seeds.distinctBy { it.artist.lowercase().ifEmpty { it.path } }.take(5)
    }

    /** The artists you play most (from any source: songs on the phone tell what to find online too). */
    private fun topArtists(): List<String> {
        val from = System.currentTimeMillis() - 90 * 86400_000L
        return app.plays.all.filter { it.at >= from && it.artist.isNotBlank() }.groupBy { it.artist.lowercase() }.values
            .sortedByDescending { it.size }.map { it.first().artist }.take(4)
    }

    private suspend fun fetch(seeds: List<Song>, artists: List<String>): Pair<List<FeedCard>, List<FeedCard>> =
        kotlinx.coroutines.coroutineScope {
            val radios = seeds.map { seed ->
                async {
                    try {
                        val songs = YouTube.radio(seed)
                        if (songs.size < 5) null else FeedCard(seed.title, names(songs), songs)
                    } catch (e: Exception) { null }
                }
            }
            val artistMixes = artists.map { artist ->
                async {
                    try {
                        // The artist's best-known song, then its radio: the artist with others like them.
                        val first = YouTube.search(artist).songs.firstOrNull { it.artist.contains(artist, true) || artist.contains(it.artist, true) }
                            ?: return@async null
                        val songs = YouTube.radio(first)
                        if (songs.size < 5) null else FeedCard(artist, names(songs), songs)
                    } catch (e: Exception) { null }
                }
            }
            Pair(radios.awaitAll().filterNotNull(), artistMixes.awaitAll().filterNotNull())
        }

    private fun names(songs: List<Song>): String =
        songs.map { it.artist.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }.take(4).joinToString(", ")

    private fun write(stations: List<FeedCard>, mixes: List<FeedCard>, similar: List<Song>): String {
        fun cards(list: List<FeedCard>) = JSONArray().apply {
            list.forEach { put(JSONObject().put("title", it.title).put("artists", it.artists).put("songs", JSONArray(YouTube.toJson(it.songs)))) }
        }
        return JSONObject().put("at", fetchedAt).put("key", seedsUsed).put("stations", cards(stations)).put("mixes", cards(mixes))
            .put("similar", JSONArray(YouTube.toJson(similar))).put("similarTo", similarTo).put("similarSeed", similarSeed).toString()
    }

    private fun read(): Triple<List<FeedCard>, List<FeedCard>, List<Song>>? = try {
        if (!file.exists()) null else {
            val o = JSONObject(file.readText())
            fun cards(a: JSONArray?) = (0 until (a?.length() ?: 0)).mapNotNull { i ->
                val c = a!!.getJSONObject(i)
                val songs = YouTube.fromJson(c.optJSONArray("songs")?.toString() ?: "[]")
                if (songs.isEmpty()) null else FeedCard(c.optString("title"), c.optString("artists"), songs)
            }
            fetchedAt = o.optLong("at")
            seedsUsed = o.optString("key")
            similarSeed = o.optString("similarSeed")
            similarTo = o.optString("similarTo")
            Triple(cards(o.optJSONArray("stations")), cards(o.optJSONArray("mixes")), YouTube.fromJson(o.optJSONArray("similar")?.toString() ?: "[]"))
        }
    } catch (e: Exception) { null }

    companion object {
        private val Compilation = Regex("\\b(top|best|hits|mix|playlist|compilation|non ?stop|full album|lagu terbaik|terpopuler)\\b|\\b20\\d\\d\\b.*songs", RegexOption.IGNORE_CASE)
        val Moods = listOf(
            Mood("hfChill", "chill songs", 0xFF3B4A6B),
            Mood("hfFocus", "lofi focus music", 0xFF3E3A63),
            Mood("hfWorkout", "workout songs", 0xFF5A3B4F),
            Mood("hfSad", "sad songs", 0xFF2F3E57, "lagu galau"),
            Mood("hfParty", "party hits", 0xFF4E3B66),
            Mood("hfAcoustic", "acoustic covers", 0xFF3F4F4A),
            Mood("hfThrowback", "throwback 2000s hits", 0xFF54463A),
            Mood("hfIndie", "indie pop", 0xFF3A5060),
        )
    }
}
