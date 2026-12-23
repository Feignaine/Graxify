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
import java.time.DateTimeException
import java.time.Instant
import java.time.format.DateTimeFormatter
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
    private val requestPolicyLock = Any()
    private val lastRequestAt = mutableMapOf<String, Long>()
    private val throttledUntil = mutableMapOf<String, Long>()

    fun find(artist: String, album: String, title: String): String? {
        if (album.isNotBlank()) {
            itunesAlbum(artist, album)?.let { return it }
            deezerAlbum(artist, album)?.let { return it }
        }
        if (title.isNotBlank()) {
            itunesSong(artist, title, album)?.let { return it }
            deezerSong(artist, title, album)?.let { return it }
        }
        val releaseTitle = album.ifBlank { title }
        if (artist.isNotBlank() && releaseTitle.isNotBlank()) {
            musicBrainzArtwork(artist, releaseTitle)?.let { return it }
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

    internal fun musicBrainzReleaseId(json: JSONObject, artist: String, releaseTitle: String): String? {
        val releases = json.optJSONArray("releases") ?: return null
        for (index in 0 until releases.length()) {
            val release = releases.optJSONObject(index) ?: continue
            if (!sameText(release.optString("title"), releaseTitle) ||
                !hasMatchingArtist(release.optJSONArray("artist-credit"), artist)) continue
            release.optString("id").takeIf { it.isNotBlank() }?.let { return it }
        }
        return null
    }

    internal fun coverArtArchiveUrl(json: JSONObject): String? {
        val images = json.optJSONArray("images") ?: return null
        for (index in 0 until images.length()) {
            val image = images.optJSONObject(index) ?: continue
            if (!image.optBoolean("front")) continue
            val thumbnails = image.optJSONObject("thumbnails")
            httpsUrl(thumbnails?.optString("500"))
                ?.let { return it }
            httpsUrl(thumbnails?.optString("large"))
                ?.let { return it }
            httpsUrl(image.optString("image"))
                ?.let { return it }
        }
        return null
    }

    private fun musicBrainzArtwork(artist: String, releaseTitle: String): String? {
        val query = "artist:${lucenePhrase(artist)} AND release:${lucenePhrase(releaseTitle)}"
        val response = request(
            HttpUrl.Builder()
                .scheme("https")
                .host("musicbrainz.org")
                .addPathSegments("ws/2/release")
                .addQueryParameter("query", query)
                .addQueryParameter("fmt", "json")
                .addQueryParameter("limit", "5")
                .build()
                .toString(),
        )
        val releaseId = musicBrainzReleaseId(response, artist, releaseTitle) ?: return null
        val coverResponse = request(
            HttpUrl.Builder()
                .scheme("https")
                .host("coverartarchive.org")
                .addPathSegments("release/$releaseId")
                .build()
                .toString(),
        )
        return coverArtArchiveUrl(coverResponse)
    }

    private fun hasMatchingArtist(credits: org.json.JSONArray?, artist: String): Boolean {
        if (credits == null) return false
        for (index in 0 until credits.length()) {
            val credit = credits.optJSONObject(index) ?: continue
            val name = credit.optJSONObject("artist")?.optString("name")
                ?: credit.optString("name")
            if (sameArtist(name, artist)) return true
        }
        return false
    }

    private fun lucenePhrase(value: String): String =
        "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""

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
            .header("User-Agent", "Graxify/${BuildConfig.VERSION_NAME} (Android; https://github.com/Feignaine/Graxify)")
            .build()
        if (!awaitRequestAllowance(request.url.host)) return JSONObject()
        return try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    if (response.code == 429 || response.code == 503) {
                        throttleHost(request.url.host, response.code, response.header("Retry-After"))
                    } else {
                        Log.w(TAG, "Artwork catalogue returned HTTP ${response.code}")
                    }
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

    private fun awaitRequestAllowance(host: String): Boolean = synchronized(requestPolicyLock) {
        var now = System.currentTimeMillis()
        val cooldown = (throttledUntil[host] ?: 0L) - now
        if (cooldown > 0L) {
            Log.i(TAG, "Skipping $host while its rate-limit cooldown is active")
            return@synchronized false
        }
        throttledUntil.remove(host)

        if (host == MUSICBRAINZ_HOST) {
            val spacing = MUSICBRAINZ_MIN_INTERVAL_MS - (now - (lastRequestAt[host] ?: 0L))
            if (spacing > 0L) {
                try {
                    Thread.sleep(spacing)
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@synchronized false
                }
                now = System.currentTimeMillis()
            }
        }
        lastRequestAt[host] = now
        true
    }

    private fun throttleHost(host: String, status: Int, retryAfter: String?) {
        val now = System.currentTimeMillis()
        val fallback = if (status == 429) DEFAULT_429_COOLDOWN_MS else DEFAULT_503_COOLDOWN_MS
        val delay = retryAfterDelayMs(retryAfter, now) ?: fallback
        synchronized(requestPolicyLock) {
            throttledUntil[host] = now + delay.coerceIn(1_000L, MAX_RETRY_AFTER_MS)
        }
        Log.i(TAG, "Pausing requests to $host for ${delay / 1000}s after HTTP $status")
    }

    internal fun retryAfterDelayMs(value: String?, nowMs: Long): Long? {
        val retryAfter = value?.trim().orEmpty()
        if (retryAfter.isEmpty()) return null
        val seconds = retryAfter.toLongOrNull()
        if (seconds != null) {
            if (seconds <= 0L) return 0L
            return if (seconds > MAX_RETRY_AFTER_MS / 1_000L) MAX_RETRY_AFTER_MS else seconds * 1_000L
        }
        return try {
            (Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(retryAfter)).toEpochMilli() - nowMs)
                .takeIf { it > 0L }
                ?.coerceAtMost(MAX_RETRY_AFTER_MS)
        } catch (_: DateTimeException) {
            null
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

    private const val MUSICBRAINZ_HOST = "musicbrainz.org"
    private const val MUSICBRAINZ_MIN_INTERVAL_MS = 1_100L
    private const val DEFAULT_429_COOLDOWN_MS = 60_000L
    private const val DEFAULT_503_COOLDOWN_MS = 30_000L
    private const val MAX_RETRY_AFTER_MS = 24 * 60 * 60 * 1_000L
}
