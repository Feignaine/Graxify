package io.github.feignaine.graxear

import android.util.Log
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.TimeUnit

internal object DiscordArtworkLookup {
    private const val TAG = "DiscordArtworkLookup"
    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()

    fun find(artist: String, album: String, title: String): String? {
        if (album.isNotBlank()) {
            itunesAlbum(artist, album)?.let { return it }
            deezerAlbum(artist, album)?.let { return it }
        }
        if (title.isNotBlank()) {
            itunesSong(artist, title, album)?.let { return it }
            deezerSong(artist, title, album)?.let { return it }
        }
        return null
    }

    internal fun itunesSongArtwork(json: JSONObject, artist: String, title: String, album: String): String? {
        val results = json.optJSONArray("results") ?: return null
        var fallback: String? = null
        for (index in 0 until results.length()) {
            val item = results.optJSONObject(index) ?: continue
            if (!sameText(item.optString("trackName"), title) ||
                !sameArtist(item.optString("artistName"), artist)) continue
            val artwork = itunesUrl(item.optString("artworkUrl100")) ?: continue
            if (sameText(item.optString("collectionName"), album)) return artwork
            if (fallback == null) fallback = artwork
        }
        return fallback
    }

    private fun itunesAlbum(artist: String, album: String): String? {
        val results = itunes("$artist $album", "album").optJSONArray("results") ?: return null
        for (index in 0 until results.length()) {
            val item = results.optJSONObject(index) ?: continue
            if (sameText(item.optString("collectionName"), album) &&
                sameArtist(item.optString("artistName"), artist)) {
                itunesUrl(item.optString("artworkUrl100"))?.let { return it }
            }
        }
        return null
    }

    private fun itunesSong(artist: String, title: String, album: String): String? =
        itunes("$artist $title", "song").let { itunesSongArtwork(it, artist, title, album) }

    private fun deezerSong(artist: String, title: String, album: String): String? =
        deezer("track", "$artist $title").let { deezerSongArtwork(it, artist, title, album) }

    private fun deezerAlbum(artist: String, album: String): String? {
        val results = deezer("album", "$artist $album").optJSONArray("data") ?: return null
        for (index in 0 until results.length()) {
            val item = results.optJSONObject(index) ?: continue
            val itemArtist = item.optJSONObject("artist")?.optString("name").orEmpty()
            if (sameText(item.optString("title"), album) && sameArtist(itemArtist, artist)) {
                httpsUrl(item.optString("cover_big"))?.let { return it }
            }
        }
        return null
    }

    internal fun deezerSongArtwork(json: JSONObject, artist: String, title: String, album: String): String? {
        val results = json.optJSONArray("data") ?: return null
        var fallback: String? = null
        for (index in 0 until results.length()) {
            val item = results.optJSONObject(index) ?: continue
            val itemArtist = item.optJSONObject("artist")?.optString("name").orEmpty()
            val itemAlbum = item.optJSONObject("album") ?: continue
            if (!sameText(item.optString("title"), title) || !sameArtist(itemArtist, artist)) continue
            val artwork = httpsUrl(itemAlbum.optString("cover_big")) ?: continue
            if (sameText(itemAlbum.optString("title"), album)) return artwork
            if (fallback == null) fallback = artwork
        }
        return fallback
    }

    private fun itunes(term: String, entity: String): JSONObject =
        request(
            HttpUrl.Builder()
                .scheme("https")
                .host("itunes.apple.com")
                .addPathSegment("search")
                .addQueryParameter("media", "music")
                .addQueryParameter("limit", "10")
                .addQueryParameter("entity", entity)
                .addQueryParameter("term", term.trim())
                .build()
                .toString(),
        )

    private fun deezer(kind: String, term: String): JSONObject =
        request(
            HttpUrl.Builder()
                .scheme("https")
                .host("api.deezer.com")
                .addPathSegment("search")
                .addPathSegment(kind)
                .addQueryParameter("limit", "10")
                .addQueryParameter("q", term.trim())
                .build()
                .toString(),
        )

    private fun request(url: String): JSONObject {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Graxify/${BuildConfig.VERSION_NAME} (Android)")
            .build()
        return try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "Artwork catalogue returned HTTP ${response.code}")
                    JSONObject()
                } else {
                    JSONObject(response.body?.string().orEmpty())
                }
            }
        } catch (error: IOException) {
            Log.w(TAG, "Artwork catalogue request failed", error)
            JSONObject()
        } catch (error: JSONException) {
            Log.w(TAG, "Artwork catalogue returned invalid JSON", error)
            JSONObject()
        }
    }

    private fun itunesUrl(value: String?): String? {
        val url = value?.replace("100x100bb", "600x600bb") ?: return null
        return httpsUrl(url)
    }

    private fun httpsUrl(value: String?): String? {
        val url = value?.trim().orEmpty()
        val uri = try {
            URI(url)
        } catch (_: URISyntaxException) {
            return null
        }
        return url.takeIf { uri.scheme == "https" && !uri.host.isNullOrBlank() }
    }

    private fun sameArtist(left: String, right: String): Boolean =
        normalize(left) == normalize(right)

    private fun sameText(left: String, right: String): Boolean =
        right.isBlank() || normalize(left) == normalize(right)

    private fun normalize(value: String): String =
        Normalizer.normalize(value.trim(), Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .filter { it.isLetterOrDigit() }
            .lowercase(Locale.ROOT)
}
