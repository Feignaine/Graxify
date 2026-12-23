package io.github.feignaine.graxear

import android.content.SharedPreferences
import android.util.Base64
import java.security.MessageDigest

internal class DiscordArtworkCache(private val preferences: SharedPreferences) {
    internal data class Entry(val artworkUrl: String?, val cachedAtMs: Long)

    private val memory = mutableMapOf<String, Entry>()

    fun get(key: String, nowMs: Long = System.currentTimeMillis()): Entry? {
        memory[key]?.let { entry ->
            val ttl = if (entry.artworkUrl == null) MISS_TTL_MS else CACHE_TTL_MS
            if (isFresh(entry.cachedAtMs, nowMs, ttl)) return entry
            memory.remove(key)
        }

        val storageKey = storageKey(key)
        val stored = preferences.getString(storageKey, null) ?: return null
        val separator = stored.indexOf('\n')
        val cachedAt = stored.substring(0, separator.coerceAtLeast(0)).toLongOrNull()
        val url = stored.substring((separator + 1).coerceAtMost(stored.length))
        if (separator <= 0 || cachedAt == null || !url.startsWith("https://") ||
            !isFresh(cachedAt, nowMs, CACHE_TTL_MS)
        ) {
            preferences.edit().remove(storageKey).apply()
            return null
        }

        return Entry(url, cachedAt).also { memory[key] = it }
    }

    fun put(key: String, artworkUrl: String?, nowMs: Long = System.currentTimeMillis()) {
        val entry = Entry(artworkUrl, nowMs)
        memory[key] = entry
        if (artworkUrl != null && artworkUrl.startsWith("https://")) {
            preferences.edit().putString(storageKey(key), "$nowMs\n$artworkUrl").apply()
        }
    }

    internal fun isFresh(cachedAtMs: Long, nowMs: Long, ttlMs: Long): Boolean =
        cachedAtMs <= nowMs && nowMs - cachedAtMs < ttlMs

    private fun storageKey(key: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        return "artwork_${Base64.encodeToString(digest, Base64.NO_WRAP)}"
    }

    private companion object {
        const val CACHE_TTL_MS = 24 * 60 * 60 * 1000L
        const val MISS_TTL_MS = 10 * 60 * 1000L
    }
}
