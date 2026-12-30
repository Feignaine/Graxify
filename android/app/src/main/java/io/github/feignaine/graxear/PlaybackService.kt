package io.github.feignaine.graxear

import android.app.PendingIntent
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioManager
import android.media.audiofx.Equalizer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ShuffleOrder
import androidx.media3.common.MediaMetadata
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import org.json.JSONArray
import org.json.JSONObject

/** The sleep timer fades the music out over this long before pausing. */
private const val SleepFadeMs = 15_000L

private const val AndroidAuto = "com.google.android.projection.gearhead"

/**
 * Plays music in the background, with controls in the notification, on the lock screen, on Bluetooth
 * devices and in Android Auto, which also shows the library ([CarLibrary]). Settings come from the shared preferences the app writes.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {
    private var session: MediaLibrarySession? = null
    private lateinit var car: CarLibrary
    /** Reads the library and asks the internet for the car. */
    private val background = MoreExecutors.listeningDecorator(java.util.concurrent.Executors.newFixedThreadPool(3))
    private lateinit var player: ExoPlayer
    private var newPlaylist = false
    private lateinit var prefs: SharedPreferences
    private var discordPresence: DiscordPresencePublisher? = null
    private var equalizer: Equalizer? = null
    private var appliedPreset = Int.MIN_VALUE

    private lateinit var audioManager: AudioManager
    private val handler = Handler(Looper.getMainLooper())
    private var sharingWithCall = false
    private var lastCallSeen = 0L
    private var focusLostAt = 0L
    private var retriedLink: String? = null
    private var retries = 0
    private var retriedAt = 0L
    /** Songs skipped in a row because they could not play; stops a whole broken playlist from spinning. */
    private var brokenInARow = 0
    private val callCheck = object : Runnable {
        override fun run() {
            checkCall()
            if (prefs.getBoolean(Keys.PLAY_IN_CALLS, false)) handler.postDelayed(this, 1000)
        }
    }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            Keys.SKIP_SILENCE -> applySkipSilence()
            Keys.PLAY_IN_CALLS -> watchCalls()
            Keys.EQ_ENABLED, Keys.EQ_PRESET, Keys.EQ_LEVELS -> applyEqualizer()
            Keys.SLEEP_AT -> applySleep()
            Keys.DISCORD_PRESENCE, Keys.DISCORD_PAUSED -> refreshDiscordPresence()
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(Keys.PREFS, MODE_PRIVATE)
        audioManager = getSystemService(AudioManager::class.java)
        car = CarLibrary(applicationContext, prefs)
        car.connectServer()
        // Streams (music server, radio): a clear user agent, and redirects between http and https are followed.
        // The user agent is a default header so YouTube streams can send their own.
        val http = DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(mapOf("User-Agent" to "Graxify/${BuildConfig.VERSION_NAME} (Android; +$ProjectUrl)"))
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000)
            .setReadTimeoutMs(20000)
        // YouTube Music songs ("ytm:<id>") get their stream link only when they are about to play.
        val sources = ResolvingDataSource.Factory(DefaultDataSource.Factory(this, http)) { spec ->
            if (spec.uri.scheme == YouTubeScheme) YouTube.resolve(spec, youTubeKbps()) else spec
        }
        player = ExoPlayer.Builder(this)
            // Songs saved for offline listening play from the phone.
            .setMediaSourceFactory(DefaultMediaSourceFactory(Offline.playerSources(this, sources)))
            .setAudioAttributes(musicAttributes(C.USAGE_MEDIA), /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true) // pause when headphones are unplugged
            .setWakeMode(C.WAKE_MODE_NETWORK) // keeps Wi-Fi awake while streaming with the screen off
            .build()
        discordPresence = DiscordPresencePublisher(this, player, prefs)
        player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                discordPresence?.update()
                NowPlayingWidget.update(this@PlaybackService, player)
                savePlaybackSoon()
            }

            override fun onAudioSessionIdChanged(audioSessionId: Int) = attachEqualizer(audioSessionId)

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                val lost = !playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS
                focusLostAt = if (lost) SystemClock.elapsedRealtime() else 0L
                // The sleep timer's "end of this song" has paused the music: the timer is done.
                if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM &&
                    prefs.getLong(Keys.SLEEP_AT, 0L) == -1L) {
                    prefs.edit().putLong(Keys.SLEEP_AT, 0L).apply()
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                retriedLink = null
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) brokenInARow = 0
            }

            // A YouTube link expired or was refused: get a new one and carry on where it stopped.
            // A song that still can't play is skipped, so one broken song doesn't stop the whole queue.
            override fun onPlayerError(error: PlaybackException) {
                val uri = player.currentMediaItem?.localConfiguration?.uri ?: return
                if (uri.scheme == YouTubeScheme) {
                    val id = uri.schemeSpecificPart
                    // A refused link (or "not a bot" while getting one): a new link first, then the other way to YouTube.
                    val code = (error.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
                    val refused = code in listOf(403, 410, 429) || error.cause is java.io.IOException ||
                        error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED
                    val now = SystemClock.elapsedRealtime()
                    // A song that played fine for a while (and was then paused until its link expired) gets fresh tries.
                    if (retriedLink != id || now - retriedAt > 60_000) {
                        retriedLink = id
                        retries = 0
                    }
                    if (refused && retries < 2) {
                        retries++
                        retriedAt = now
                        YouTube.forget(id, switchWay = retries == 2)
                        player.prepare()
                        player.play()
                        return
                    }
                    // YouTube refuses this network for now: every other song would fail the same way, so the
                    // music stops here with the "not a bot" message instead of running through the queue.
                    val cause = error.cause
                    if (cause != null && (YouTubeVision.isBlocked(cause) || cause.suppressed.any(YouTubeVision::isBlocked))) return
                }
                skipBroken()
            }

            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                if (shuffleModeEnabled) shuffleFromCurrent()
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (!newPlaylist || reason != Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) return
                newPlaylist = false
                if (player.shuffleModeEnabled) shuffleFromCurrent()
            }
        })

        val launch = packageManager.getLaunchIntentForPackage(packageName) ?: Intent(this, MainActivity::class.java)
        val openApp = PendingIntent.getActivity(
            this, 0, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaLibrarySession.Builder(this, player, object : MediaLibrarySession.Callback {
                override fun onSetMediaItems(
                    mediaSession: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    mediaItems: MutableList<MediaItem>,
                    startIndex: Int,
                    startPositionMs: Long,
                ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                    newPlaylist = true
                    // From the car: one entry, or only what the driver said.
                    val single = mediaItems.singleOrNull()
                    val spoken = single?.requestMetadata?.searchQuery
                    if (single != null && (spoken != null || CarId.parse(single.mediaId) != null)) {
                        return background.submit(java.util.concurrent.Callable {
                            val choice = (if (spoken != null) car.chooseSpoken(spoken) else car.choose(single.mediaId))
                                ?: throw IllegalStateException("Nothing to play")
                            choice.followWith?.let(::followWithSimilar)
                            MediaSession.MediaItemsWithStartPosition(choice.items, choice.start, C.TIME_UNSET)
                        })
                    }
                    return super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
                }

                override fun onAddMediaItems(
                    mediaSession: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    mediaItems: MutableList<MediaItem>,
                ): ListenableFuture<MutableList<MediaItem>> {
                    if (mediaItems.any { CarId.parse(it.mediaId) != null }) return background.submit(java.util.concurrent.Callable {
                        mediaItems.mapNotNull { item -> car.choose(item.mediaId)?.let { it.items[it.start] } }.toMutableList()
                    })
                    val resolved = mediaItems.map { item ->
                        val uri = item.requestMetadata.mediaUri ?: item.localConfiguration?.uri
                        if (uri == null) item else item.buildUpon().setUri(uri).build()
                    }.toMutableList()
                    return Futures.immediateFuture(resolved)
                }

                // Shown at once: Android waits for it on the main thread.
                override fun onGetLibraryRoot(
                    session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?,
                ): ListenableFuture<LibraryResult<MediaItem>> = Futures.immediateFuture(
                    if (mayBrowse(browser)) LibraryResult.ofItem(CarLibrary.root(), params) else LibraryResult.ofError(LibraryResult.RESULT_ERROR_PERMISSION_DENIED),
                )

                override fun onGetChildren(
                    session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String, page: Int, pageSize: Int, params: LibraryParams?,
                ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = browse(browser) {
                    val items = car.children(parentId)
                    if (items == null) LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE) else LibraryResult.ofItemList(paged(items, page, pageSize), params)
                }

                override fun onGetItem(
                    session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String,
                ): ListenableFuture<LibraryResult<MediaItem>> = browse(browser) {
                    val item = if (mediaId == CarLibrary.ROOT) CarLibrary.root() else car.item(mediaId)
                    if (item == null) LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE) else LibraryResult.ofItem(item, null)
                }

                override fun onSearch(
                    session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, params: LibraryParams?,
                ): ListenableFuture<LibraryResult<Void>> {
                    if (!mayBrowse(browser)) return Futures.immediateFuture(LibraryResult.ofError(LibraryResult.RESULT_ERROR_PERMISSION_DENIED))
                    background.execute {
                        val count = try { car.search(query).size } catch (e: Exception) { 0 }
                        handler.post { if (this@PlaybackService.session != null) session.notifySearchResultChanged(browser, query, count, params) }
                    }
                    return Futures.immediateFuture(LibraryResult.ofVoid(params))
                }

                override fun onGetSearchResult(
                    session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, page: Int, pageSize: Int, params: LibraryParams?,
                ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = browse(browser) {
                    LibraryResult.ofItemList(paged(car.searchItems(query), page, pageSize), params)
                }
            })
            .setSessionActivity(openApp)
            .build()

        // Radio: until a station sends the song title, the notification shows the station's name.
        setMediaNotificationProvider(object : DefaultMediaNotificationProvider(this) {
            override fun getNotificationContentTitle(metadata: MediaMetadata): CharSequence? =
                metadata.title ?: metadata.displayTitle ?: metadata.station
        })

        prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        refreshDiscordPresence()
        applySkipSilence()
        watchCalls()
        attachEqualizer(player.audioSessionId)
        applySleep()
        restorePlaybackState()
    }

    /** Only the car, the system and apps the user lets control media may read the library; not just any app. */
    private fun mayBrowse(browser: MediaSession.ControllerInfo): Boolean {
        if (browser.packageName == packageName || browser.packageName == AndroidAuto || browser.isTrusted) return true
        return try {
            packageManager.getApplicationInfo(browser.packageName, 0).flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0
        } catch (e: android.content.pm.PackageManager.NameNotFoundException) {
            false
        }
    }

    private fun <T : Any> browse(browser: MediaSession.ControllerInfo, read: () -> LibraryResult<T>): ListenableFuture<LibraryResult<T>> {
        if (!mayBrowse(browser)) return Futures.immediateFuture(LibraryResult.ofError<T>(LibraryResult.RESULT_ERROR_PERMISSION_DENIED))
        return background.submit(java.util.concurrent.Callable<LibraryResult<T>> {
            try {
                read()
            } catch (e: Exception) {
                android.util.Log.w("Graxify", "car library", e)
                LibraryResult.ofError<T>(LibraryResult.RESULT_ERROR_IO)
            }
        })
    }

    private fun paged(items: List<MediaItem>, page: Int, size: Int): List<MediaItem> {
        val from = (page.toLong() * size).coerceAtMost(items.size.toLong()).toInt()
        return items.subList(from, (from.toLong() + size).coerceAtMost(items.size.toLong()).toInt())
    }

    /** One song from a search in the car: songs like it come after it, as the app does with Smart autoplay. */
    private fun followWithSimilar(song: Song) {
        if (!prefs.getBoolean(Keys.AUTOPLAY, true)) return
        background.execute {
            val similar = try {
                YouTube.radio(song).drop(1).take(25).map { it.toMediaItem() }
            } catch (e: Exception) {
                emptyList()
            }
            handler.post {
                if (session != null && similar.isNotEmpty() && player.currentMediaItem?.mediaId == song.id.toString() && !player.hasNextMediaItem()) {
                    player.addMediaItems(similar)
                }
            }
        }
    }

    private val savePlaybackRunnable = Runnable { savePlaybackState() }

    private fun savePlaybackSoon() {
        handler.removeCallbacks(savePlaybackRunnable)
        handler.postDelayed(savePlaybackRunnable, 750)
    }

    private fun savePlaybackState() {
        if (!::player.isInitialized) return
        val count = player.mediaItemCount
        if (count == 0) {
            prefs.edit()
                .remove(Keys.PLAYBACK_QUEUE)
                .remove(Keys.PLAYBACK_INDEX)
                .remove(Keys.PLAYBACK_POSITION)
                .apply()
            return
        }
        val queue = JSONArray()
        for (index in 0 until count) {
            val item = player.getMediaItemAt(index)
            val uri = item.localConfiguration?.uri ?: item.requestMetadata.mediaUri
            queue.put(JSONObject()
                .put("id", item.mediaId)
                .put("uri", uri?.toString() ?: "")
                .put("title", item.mediaMetadata.title?.toString() ?: "")
                .put("artist", item.mediaMetadata.artist?.toString() ?: "")
                .put("album", item.mediaMetadata.albumTitle?.toString() ?: "")
                .put("duration", item.mediaMetadata.durationMs ?: 0L)
                .put("artwork", item.mediaMetadata.artworkUri?.toString() ?: "")
            )
        }
        prefs.edit()
            .putString(Keys.PLAYBACK_QUEUE, queue.toString())
            .putInt(Keys.PLAYBACK_INDEX, player.currentMediaItemIndex)
            .putLong(Keys.PLAYBACK_POSITION, player.currentPosition.coerceAtLeast(0L))
            .apply()
    }

    private fun restorePlaybackState() {
        val saved = prefs.getString(Keys.PLAYBACK_QUEUE, null) ?: return
        val items = try {
            val queue = JSONArray(saved)
            (0 until queue.length()).mapNotNull { index ->
                val item = queue.optJSONObject(index) ?: return@mapNotNull null
                val id = item.optString("id")
                val uri = item.optString("uri")
                if (id.isBlank() || uri.isBlank()) null else {
                    val artwork = item.optString("artwork").takeIf { it.isNotBlank() }?.let(android.net.Uri::parse)
                    val duration = item.optLong("duration").takeIf { it > 0 }
                    val metadata = MediaMetadata.Builder()
                        .setTitle(item.optString("title").takeIf { it.isNotBlank() })
                        .setArtist(item.optString("artist").takeIf { it.isNotBlank() })
                        .setAlbumTitle(item.optString("album").takeIf { it.isNotBlank() })
                        .setArtworkUri(artwork)
                        .setDurationMs(duration)
                        .setIsPlayable(true)
                        .setIsBrowsable(false)
                        .build()
                    val parsedUri = android.net.Uri.parse(uri)
                    MediaItem.Builder()
                        .setMediaId(id)
                        .setUri(parsedUri)
                        .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(parsedUri).build())
                        .setMediaMetadata(metadata)
                        .build()
                }
            }
        } catch (e: Exception) {
            emptyList()
        }
        if (items.isEmpty()) return
        val index = prefs.getInt(Keys.PLAYBACK_INDEX, 0).coerceIn(0, items.lastIndex)
        val position = prefs.getLong(Keys.PLAYBACK_POSITION, 0L).coerceAtLeast(0L)
        player.setMediaItems(items, index, position)
        player.prepare()
        player.pause()
    }

    // ── Sleep timer ──
    private val sleepCheck = object : Runnable {
        override fun run() = applySleep()
    }

    private val discordHeartbeat = object : Runnable {
        override fun run() {
            discordPresence?.update()
            if (prefs.getBoolean(Keys.DISCORD_PRESENCE, false)) {
                handler.postDelayed(this, DiscordPresence.RETRY_MS)
            }
        }
    }

    private fun refreshDiscordPresence() {
        discordPresence?.update()
        handler.removeCallbacks(discordHeartbeat)
        if (prefs.getBoolean(Keys.DISCORD_PRESENCE, false)) {
            handler.postDelayed(discordHeartbeat, DiscordPresence.RETRY_MS)
        }
    }

    /** Pauses at the chosen time, fading out over the last [SleepFadeMs]; or at the end of the current song. */
    private fun applySleep() {
        handler.removeCallbacks(sleepCheck)
        val at = prefs.getLong(Keys.SLEEP_AT, 0L)
        player.pauseAtEndOfMediaItems = at == -1L
        if (at <= 0L) {
            if (player.volume < 1f) player.volume = 1f
            return
        }
        val left = at - System.currentTimeMillis()
        if (left <= 0L) {
            player.pause()
            player.volume = 1f
            prefs.edit().putLong(Keys.SLEEP_AT, 0L).apply()
            return
        }
        if (left <= SleepFadeMs) {
            player.volume = (left.toFloat() / SleepFadeMs).coerceIn(0.05f, 1f)
            handler.postDelayed(sleepCheck, 250)
        } else {
            if (player.volume < 1f) player.volume = 1f
            handler.postDelayed(sleepCheck, left - SleepFadeMs)
        }
    }

    private fun skipBroken() {
        if (!player.playWhenReady || brokenInARow >= 5 || !player.hasNextMediaItem()) return
        brokenInARow++
        player.seekToNextMediaItem()
        player.prepare()
        player.play()
    }

    /** The current song first, then all others in random order. Otherwise songs "before" it would never play. */
    private fun shuffleFromCurrent() {
        val count = player.mediaItemCount
        if (count < 2) return
        val current = player.currentMediaItemIndex
        val order = intArrayOf(current) + (0 until count).filter { it != current }.shuffled()
        player.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(order, System.nanoTime()))
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    // Explicitly stop playback when the app is dismissed from Recents.
    override fun onTaskRemoved(rootIntent: Intent?) {
        savePlaybackState()
        val p = session?.player
        p?.stop()
        discordPresence?.close()
        stopSelf()
    }

    override fun onDestroy() {
        savePlaybackState()
        NowPlayingWidget.stopped(this)
        handler.removeCallbacks(savePlaybackRunnable)
        prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        discordPresence?.close()
        discordPresence = null
        handler.removeCallbacksAndMessages(null)
        background.shutdownNow()
        equalizer?.release()
        equalizer = null
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }

    /** YouTube only has lossy streams; request a suitable ceiling or its highest available stream. */
    private fun youTubeKbps(): Int {
        val metered = try {
            getSystemService(android.net.ConnectivityManager::class.java).isActiveNetworkMetered
        } catch (e: Exception) {
            false
        }
        return youtubeMaxKbps(
            prefs.getString(Keys.STREAM_QUALITY, "auto") ?: "auto",
            metered,
            prefs.getInt(Keys.MOBILE_BITRATE, 192),
        )
    }

    private fun musicAttributes(usage: Int) =
        AudioAttributes.Builder().setUsage(usage).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build()

    private fun watchCalls() {
        handler.removeCallbacks(callCheck)
        callCheck.run()
    }

    /**
     * "Keep playing during calls": a call in an app such as Discord or WhatsApp takes the audio focus, which
     * pauses music. While such a call runs, Graxify plays without audio focus. Outside calls (and in normal phone
     * calls, where Android silences music anyway) other apps pause it as usual.
     */
    private fun checkCall() {
        val now = SystemClock.elapsedRealtime()
        val enabled = prefs.getBoolean(Keys.PLAY_IN_CALLS, false)
        val mode = audioManager.mode
        val inCall = enabled && mode == AudioManager.MODE_IN_COMMUNICATION
        if (inCall) lastCallSeen = now
        if (inCall && !sharingWithCall) {
            sharingWithCall = true
            // The call may have paused the music just before it was noticed (or while the phone was ringing).
            val pausedByCall = focusLostAt != 0L && now - focusLostAt < 60_000
            // Android can mute "media" sound for calls, so the music is not labelled as such here.
            player.setAudioAttributes(musicAttributes(C.USAGE_UNKNOWN), /* handleAudioFocus = */ false)
            if (pausedByCall) player.play()
        } else if (sharingWithCall && !inCall &&
            // Call apps can leave the call mode for a moment; taking the focus back then would disturb the call.
            (!enabled || mode == AudioManager.MODE_IN_CALL || now - lastCallSeen > 5_000)
        ) {
            sharingWithCall = false
            player.setAudioAttributes(musicAttributes(C.USAGE_MEDIA), /* handleAudioFocus = */ true)
        }
    }

    private fun applySkipSilence() {
        player.skipSilenceEnabled = prefs.getBoolean(Keys.SKIP_SILENCE, false)
    }

    private fun attachEqualizer(audioSessionId: Int) {
        equalizer?.release()
        equalizer = null
        appliedPreset = Int.MIN_VALUE
        if (audioSessionId != C.AUDIO_SESSION_ID_UNSET && audioSessionId != 0) {
            equalizer = try {
                Equalizer(0, audioSessionId)
            } catch (e: Exception) {
                null
            }
        }
        publishEqualizerInfo()
        applyEqualizer()
    }

    // Tells the app which bands and presets this phone's equalizer has.
    private fun publishEqualizerInfo() {
        val eq = equalizer
        val info = if (eq == null) "" else try {
            val range = eq.bandLevelRange
            val bands = (0 until eq.numberOfBands).map { eq.getCenterFreq(it.toShort()) / 1000 }
            val presets = (0 until eq.numberOfPresets).map {
                eq.getPresetName(it.toShort()).replace(";", " ").replace("|", " ")
            }
            "${range[0]},${range[1]}|${bands.joinToString(",")}|${presets.joinToString(";")}"
        } catch (e: Exception) {
            ""
        }
        prefs.edit().putString(Keys.EQ_INFO, info).apply()
    }

    private fun applyEqualizer() {
        val eq = equalizer ?: return
        try {
            val preset = prefs.getInt(Keys.EQ_PRESET, -1)
            if (preset >= 0 && preset < eq.numberOfPresets) {
                if (preset != appliedPreset) {
                    eq.usePreset(preset.toShort())
                    appliedPreset = preset
                    // Show the preset's band levels on the sliders.
                    val levels = (0 until eq.numberOfBands).map { eq.getBandLevel(it.toShort()).toInt() }
                    prefs.edit().putString(Keys.EQ_LEVELS, levels.joinToString(",")).apply()
                }
            } else {
                appliedPreset = -1
                val range = eq.bandLevelRange
                parseLevels(prefs.getString(Keys.EQ_LEVELS, "")).forEachIndexed { band, level ->
                    if (band < eq.numberOfBands) {
                        eq.setBandLevel(band.toShort(), level.coerceIn(range[0].toInt(), range[1].toInt()).toShort())
                    }
                }
            }
            eq.setEnabled(prefs.getBoolean(Keys.EQ_ENABLED, false))
        } catch (e: Exception) {
            // Some phones refuse equalizer changes while another app owns the audio effects.
        }
    }
}
