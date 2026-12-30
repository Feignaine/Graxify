package io.github.feignaine.graxear

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Names of the entries shown in the car. A page is a word, sometimes with an argument ("album:12"); a song also carries
 * the page it was chosen from, so the whole list plays from there.
 */
object CarId {
    private const val MARK = "car|"
    const val SHUFFLE = "*shuffle"

    fun of(page: String, song: String): String = MARK + page + "|" + song

    /** The page and the song of an entry made by [of], or null for anything else. */
    fun parse(id: String): Pair<String, String>? {
        if (!id.startsWith(MARK)) return null
        val rest = id.substring(MARK.length)
        val split = rest.indexOf('|')
        return if (split <= 0) null else rest.substring(0, split) to rest.substring(split + 1)
    }

    /** A page with an argument; the argument may hold any text. */
    fun page(name: String, argument: String): String = name + ":" + enc(argument)

    fun argument(page: String): String = java.net.URLDecoder.decode(page.substringAfter(':', ""), "UTF-8")

    /** The heading a name goes under in a long list: its first letter, or "#". */
    fun letter(name: String): String =
        name.trim().firstOrNull()?.takeIf { it.isLetter() }?.toString()?.uppercase() ?: "#"

    /** Songs that hold every word of [query] in their title, artist or album; those with the words in the title first. */
    fun match(songs: List<Song>, query: String): List<Song> {
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        return songs.filter { song ->
            val text = (song.title + " " + song.artist + " " + song.album).lowercase()
            words.all { it in text }
        }.sortedBy { song ->
            val title = song.title.lowercase()
            when {
                title == query.trim().lowercase() -> 0
                words.all { it in title } -> 1
                else -> 2
            }
        }
    }
}

/**
 * What Android Auto shows: Home, Playlists, Library and Radio. Read from the files the app keeps, because the app itself
 * is usually closed in the car. Everything here may take a while, so it runs off the main thread.
 */
@UnstableApi
class CarLibrary(private val context: Context, private val prefs: SharedPreferences) {
    private class Data(val library: Library, val kept: Map<String, Song>, val at: Long)

    private var data: Data? = null
    private val stations = ConcurrentHashMap<String, Station>()
    private val searches = object : LinkedHashMap<String, List<Song>>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, List<Song>>) = size > 5
    }

    private fun t(key: String): String {
        val language = prefs.getString(Keys.LANGUAGE, null) ?: if (Locale.getDefault().language in setOf("in", "id")) "id" else "en"
        return Texts.get(language, key)
    }

    /** The library is read again when it is older than two minutes; favorites and playlists are always current. */
    @Synchronized
    private fun data(): Data {
        data?.takeIf { System.currentTimeMillis() - it.at in 0..120_000 }?.let { return it }
        connectServer()
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
        val phone = if (ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED) emptyList() else try {
            MediaStoreScanner.load(context)
        } catch (e: Exception) {
            emptyList()
        }
        val minimum = prefs.getInt(Keys.MIN_DURATION, 30) * 1000L
        val server = if (ServerLinks.config == null) emptyList() else read("server-library.json")?.let { Subsonic.fromJson(it) }.orEmpty()
        val kept = (songs("youtube-recent.json") + songs("youtube-songs.json")).associateBy { it.path }
        return Data(Library(phone.filter { it.durationMs <= 0 || it.durationMs >= minimum } + server), kept, System.currentTimeMillis()).also { data = it }
    }

    /** Without the app, nobody else tells where the music server is. */
    fun connectServer() {
        if (ServerLinks.config != null) return
        ServerLinks.config = readServer(prefs) ?: return
        ServerLinks.maxBitRateProvider = {
            val metered = try {
                context.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered
            } catch (e: Exception) {
                false
            }
            if (metered) prefs.getInt(Keys.MOBILE_BITRATE, 192) else 0
        }
    }

    private fun read(name: String): String? = try {
        File(context.filesDir, name).takeIf { it.exists() }?.readText()
    } catch (e: Exception) {
        null
    }

    private fun songs(name: String): List<Song> = read(name)?.let { YouTube.fromJson(it) }.orEmpty()

    private fun byPath(path: String): Song? = data().let { it.library.byPath[path] ?: it.kept[path] }

    private fun favorites(): List<Song> = prefs.getStringSet(Keys.FAVORITES, emptySet()).orEmpty().mapNotNull(::byPath)
        .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER, Song::title))

    private fun downloads(): List<Song> {
        Offline.init(context)
        return Offline.saved().mapNotNull(::byPath).sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER, Song::title))
    }

    /** Heard lately, newest first, one each. */
    private fun recent(): List<Song> {
        val paths = try {
            File(context.filesDir, "plays.tsv").takeIf { it.exists() }?.useLines { lines ->
                val last = ArrayDeque<String>()
                lines.forEach { line ->
                    last.addLast(line)
                    if (last.size > 400) last.removeFirst()
                }
                last.mapNotNull { it.split('\t').getOrNull(2) }
            }.orEmpty().asReversed()
        } catch (e: Exception) {
            emptyList()
        }
        return (paths.distinct().mapNotNull(::byPath) + songs("youtube-recent.json")).distinctBy { it.path }.take(50)
    }

    private fun feed(): JSONObject? = try {
        read("home-shelves.json")?.let { JSONObject(it) }
    } catch (e: Exception) {
        null
    }

    private fun card(shelf: String, index: Int): Pair<String, List<Song>>? {
        val card = feed()?.optJSONArray(shelf)?.optJSONObject(index) ?: return null
        val songs = YouTube.fromJson((card.optJSONArray("songs") ?: JSONArray()).toString())
        return if (songs.isEmpty()) null else card.optString("title") to songs
    }

    /** The songs of a page, in the order they play. */
    fun songsOf(page: String): List<Song> {
        val library = data().library
        val argument = CarId.argument(page)
        return when (page.substringBefore(':')) {
            "recent" -> recent()
            "similar" -> feed()?.optJSONArray("similar")?.let { YouTube.fromJson(it.toString()) }.orEmpty()
            "stations", "mixes" -> argument.toIntOrNull()?.let { card(page.substringBefore(':'), it)?.second }.orEmpty()
            "favorites" -> favorites()
            "downloads" -> downloads()
            "playlist" -> readPlaylists(prefs).firstOrNull { it.id == argument }?.paths?.mapNotNull(::byPath).orEmpty()
            "songs" -> library.songsByTitle
            "album" -> argument.toLongOrNull()?.let { library.albumById[it]?.songs }.orEmpty()
            "artist" -> library.artist(argument)?.songs.orEmpty()
            "search" -> search(argument)
            else -> emptyList()
        }
    }

    /** What a page shows, or null when there is no such page. */
    fun children(page: String): List<MediaItem>? {
        val argument = CarId.argument(page)
        return when (page.substringBefore(':')) {
            ROOT -> listOf(
                folder("home", t("carHome"), icon = R.drawable.car_home),
                folder("playlists", t("tabPlaylists"), icon = R.drawable.car_playlists),
                folder("library", t("carLibrary"), icon = R.drawable.car_library),
                folder("radio", t("tabRadio"), icon = R.drawable.car_radio),
            )
            "home" -> buildList {
                recent().firstOrNull()?.let { add(folder("recent", t("fyRecent"), cover = it.artworkUri)) }
                val feed = feed()
                val similarTo = feed?.optString("similarTo").orEmpty()
                val similar = songsOf("similar")
                if (similar.isNotEmpty()) add(folder("similar", t("carSimilar"), similarTo, similar.first().artworkUri))
                for (shelf in listOf("stations", "mixes")) for (index in 0 until (feed?.optJSONArray(shelf)?.length() ?: 0)) {
                    val (title, songs) = card(shelf, index) ?: continue
                    add(folder(CarId.page(shelf, index.toString()), title, songs.first().artist, songs.first().artworkUri))
                }
                // A new phone has none of these yet.
                if (isEmpty()) add(folder("favorites", t("favorites")))
            }
            "playlists" -> buildList {
                add(folder("favorites", t("favorites"), cover = favorites().firstOrNull()?.artworkUri))
                add(folder("downloads", t("downloads"), cover = downloads().firstOrNull()?.artworkUri))
                for (list in readPlaylists(prefs)) {
                    add(folder(CarId.page("playlist", list.id), list.name, cover = list.paths.firstNotNullOfOrNull { byPath(it)?.artworkUri }))
                }
            }
            "library" -> listOf(
                folder("albums", t("tabAlbums"), grid = true),
                folder("artists", t("tabArtists")),
                folder("songs", t("tabSongs")),
            )
            "albums" -> lettered("albums", argument, data().library.albums, { it.title }) { albumFolder(it) }
            "artists" -> lettered("artists", argument, data().library.artists, { artistName(it.name) }) { artist ->
                folder(CarId.page("artist", artist.name), artistName(artist.name), cover = artist.albums.firstNotNullOfOrNull { it.artworkUri })
            }
            "songs" -> lettered("songs", argument, data().library.songsByTitle, { it.title }) { songItem("songs", it) }
            "radio" -> readStations(prefs).map { stationItem(it) } + folder("radio-id", "Indonesia") + folder("radio-top", t("radioTop"))
            "radio-id" -> RadioBrowser.indonesia("").take(60).map { stationItem(it) }
            "radio-top" -> RadioBrowser.top().take(60).map { stationItem(it) }
            "recent", "similar", "stations", "mixes", "favorites", "downloads", "playlist", "album", "artist" -> {
                val songs = songsOf(page)
                val shuffle = if (songs.size < 2) emptyList() else listOf(entry(CarId.of(page, CarId.SHUFFLE), t("shuffle"), null, iconUri(R.drawable.car_shuffle)))
                shuffle + songs.map { songItem(page, it) }
            }
            else -> null
        }
    }

    /** One entry by its ID. */
    fun item(id: String): MediaItem? {
        CarId.parse(id)?.let { (page, path) ->
            if (page == "radio") return stations[path]?.let { stationItem(it) }
            return byPath(path)?.let { songItem(page, it) }
        }
        if (children(id) == null) return null
        return folder(id, CarId.argument(id).ifEmpty { id })
    }

    /** Long lists are split by first letter: a car shows only part of a very long page. */
    private fun <T> lettered(page: String, letter: String, all: List<T>, name: (T) -> String, show: (T) -> MediaItem): List<MediaItem> {
        if (letter.isNotEmpty()) return all.filter { CarId.letter(name(it)) == letter }.map(show)
        if (all.size <= 150) return all.map(show)
        return all.map { CarId.letter(name(it)) }.distinct().sorted().map { folder(CarId.page(page, it), it, grid = page == "albums") }
    }

    /** Songs on the phone or server first, then YouTube Music. */
    fun search(query: String): List<Song> {
        val key = query.trim().lowercase()
        if (key.isEmpty()) return emptyList()
        synchronized(searches) { searches[key] }?.let { return it }
        val here = data().let { CarId.match(it.library.songs + it.kept.values, key) }.distinctBy { it.path }.take(15)
        var complete = true
        val online = try {
            YouTube.search(query.trim()).songs.take(20)
        } catch (e: Exception) {
            complete = false
            emptyList()
        }
        val found = (here + online).distinctBy { it.path }
        if (complete) synchronized(searches) { searches[key] = found }
        return found
    }

    fun searchItems(query: String): List<MediaItem> = search(query).map { songItem(CarId.page("search", query.trim()), it) }

    /** What to play: the items, where to start, and a song to go on from with similar ones (null: the list is enough). */
    class Choice(val items: List<MediaItem>, val start: Int, val followWith: Song? = null)

    /** The list behind a tapped entry. Null when it is gone. */
    fun choose(id: String): Choice? {
        val (page, path) = CarId.parse(id) ?: return null
        if (page == "radio") return (stations[path] ?: readStations(prefs).firstOrNull { it.id == path })?.let { Choice(listOf(it.toMediaItem()), 0) }
        val songs = songsOf(page)
        if (path == CarId.SHUFFLE) return if (songs.isEmpty()) null else Choice(songs.shuffled().map { it.toMediaItem() }, 0)
        val index = songs.indexOfFirst { it.path == path }
        if (index < 0) return byPath(path)?.let { Choice(listOf(it.toMediaItem()), 0) }
        // Search results are different versions of the same song: play the chosen one, then songs like it.
        if (page.startsWith("search:") && songs[index].youtube) return Choice(listOf(songs[index].toMediaItem()), 0, songs[index])
        return Choice(songs.map { it.toMediaItem() }, index)
    }

    /** "Play … on Graxify". Without a name: what was heard lately. */
    fun chooseSpoken(spoken: String): Choice? {
        val query = spoken.trim()
        fun list(songs: List<Song>) = if (songs.isEmpty()) null else Choice(songs.map { it.toMediaItem() }, 0)
        if (query.isEmpty()) return list(recent()) ?: list(favorites().shuffled()) ?: list(data().library.songs.shuffled())
        if (query.equals(t("favorites"), true)) list(favorites().shuffled())?.let { return it }
        readPlaylists(prefs).firstOrNull { it.name.trim().equals(query, true) }?.let { list(it.paths.mapNotNull(::byPath)) }?.let { return it }
        val library = data().library
        library.artists.firstOrNull { it.name.equals(query, true) }?.let { return list(it.songs.shuffled()) }
        library.albums.firstOrNull { it.title.equals(query, true) }?.let { return list(it.songs) }
        val best = search(query).firstOrNull() ?: return null
        return Choice(listOf(best.toMediaItem()), 0, best.takeIf { it.youtube })
    }

    // ── Entries ──

    private fun artistName(name: String) = when (name) {
        "" -> t("unknownArtist")
        VARIOUS -> t("variousArtists")
        else -> name
    }

    private fun albumFolder(album: Album) =
        folder(CarId.page("album", album.id.toString()), album.title.ifEmpty { t("unknownAlbum") }, artistName(album.artist), album.artworkUri)

    private fun songItem(page: String, song: Song) =
        entry(CarId.of(page, song.path), song.title, artistName(song.artist), song.artworkUri?.let { CarArt.uri(context, it) })

    private fun stationItem(station: Station): MediaItem {
        stations[station.id] = station
        val icon = station.favicon.takeIf { it.startsWith("http") }?.let { CarArt.uri(context, Uri.parse(it)) }
        return entry(CarId.of("radio", station.id), station.name, station.detail, icon ?: iconUri(R.drawable.car_radio))
    }

    private fun entry(id: String, title: String, detail: String?, picture: Uri?) = MediaItem.Builder().setMediaId(id).setMediaMetadata(
        MediaMetadata.Builder().setTitle(title).setArtist(detail).setArtworkUri(picture).setIsPlayable(true).setIsBrowsable(false).build(),
    ).build()

    private fun folder(id: String, title: String, detail: String? = null, cover: Uri? = null, icon: Int? = null, grid: Boolean = false): MediaItem {
        val picture = icon?.let(::iconUri) ?: cover?.let { CarArt.uri(context, it) }
        val metadata = MediaMetadata.Builder().setTitle(title).setSubtitle(detail?.ifEmpty { null }).setArtworkUri(picture)
            .setIsPlayable(false).setIsBrowsable(true)
        if (grid || id == "home" || id == "playlists") metadata.setExtras(Bundle().apply { putInt("android.media.browse.CONTENT_STYLE_BROWSABLE_HINT", 2) })
        return MediaItem.Builder().setMediaId(id).setMediaMetadata(metadata.build()).build()
    }

    private fun iconUri(icon: Int): Uri =
        Uri.parse("android.resource://" + context.packageName + "/drawable/" + context.resources.getResourceEntryName(icon))

    companion object {
        const val ROOT = "root"

        /** Must be ready at once, so it reads nothing. */
        fun root(): MediaItem = MediaItem.Builder().setMediaId(ROOT).setMediaMetadata(
            MediaMetadata.Builder().setTitle("Graxify").setIsPlayable(false).setIsBrowsable(true).build(),
        ).build()
    }
}
