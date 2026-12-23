package io.github.feignaine.graxear

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.discord.socialsdk.rpc.IDiscordRpcCallback
import com.discord.socialsdk.rpc.IDiscordRpcConnection
import com.discord.socialsdk.rpc.IDiscordRpcService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.RejectedExecutionException
import kotlin.math.abs

internal class DiscordPresencePublisher(
    context: Context,
    private val player: ExoPlayer,
    private val prefs: SharedPreferences,
) {
    private data class Snapshot(
        val enabled: Boolean,
        val showPaused: Boolean,
        val title: String,
        val artist: String,
        val album: String,
        val artworkUrl: String?,
        val playing: Boolean,
        val hasActiveItem: Boolean,
        val positionMs: Long,
        val durationMs: Long,
    )

    private val appContext = context.applicationContext
    private val artworkCache = DiscordArtworkCache(
        appContext.getSharedPreferences("discord_artwork_cache", Context.MODE_PRIVATE),
    )
    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "Graxify Discord Presence").apply { isDaemon = true }
    }
    private val artworkWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "Graxify Discord artwork").apply { isDaemon = true }
    }
    @Volatile private var closed = false
    @Volatile private var latestSnapshot: Snapshot? = null
    private val pendingArtwork = mutableSetOf<String>()
    private var serviceBound = false
    private var serviceBinding = false
    private var rpc: IDiscordRpcConnection? = null
    private var lastAttemptMs = -DiscordPresence.RETRY_MS
    private var lastKey = ""
    private var lastEndMs = 0L
    private var lastPushMs = 0L
    private var pausedAtMs: Long? = null
    private var scheduledPauseAtMs: Long? = null
    private var wasPlaying = false
    private var pendingFrame: String? = null

    private val callback = object : IDiscordRpcCallback.Stub() {
        override fun onFrame(frame: String?) = Unit

        override fun onClose(code: Int, message: String?) {
            Log.w(TAG, "Discord RPC closed ($code): ${message.orEmpty()}")
            dispatch { dropConnection(clear = false) }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            dispatch {
                if (closed || binder == null) {
                    dropConnection(clear = false)
                    return@dispatch
                }
                try {
                    val service = IDiscordRpcService.Stub.asInterface(binder)
                    val connection = service.connect(DiscordPresence.APPLICATION_ID.toLong(), RPC_VERSION, callback)
                    if (connection == null) {
                        Log.w(TAG, "Discord returned no RPC connection")
                        dropConnection(clear = false)
                        return@dispatch
                    }
                    rpc = connection
                    serviceBinding = false
                    pendingFrame?.let {
                        if (!sendFrame(it)) dropConnection(clear = false)
                    }
                } catch (error: Exception) {
                    Log.w(TAG, "Could not establish Discord RPC connection", error)
                    dropConnection(clear = false)
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            dispatch { dropConnection(clear = false) }
        }

        override fun onBindingDied(name: ComponentName?) {
            dispatch { dropConnection(clear = false) }
        }

        override fun onNullBinding(name: ComponentName?) {
            dispatch { dropConnection(clear = false) }
        }
    }

    fun update() {
        if (closed) return
        val item = player.currentMediaItem
        val metadata = player.mediaMetadata
        val itemMetadata = item?.mediaMetadata ?: MediaMetadata.EMPTY
        val title = (metadata.title ?: itemMetadata.title ?: metadata.displayTitle ?: itemMetadata.displayTitle
            ?: metadata.station ?: "").toString().trim()
        val artist = (metadata.artist ?: itemMetadata.artist ?: "").toString().trim()
        val album = (metadata.albumTitle ?: itemMetadata.albumTitle ?: "").toString().trim()
        val artwork = (metadata.artworkUri ?: itemMetadata.artworkUri)?.toString()
            ?.takeIf { it.startsWith("https://") }
        val state = player.playbackState
        val activeItem = item != null && state != Player.STATE_IDLE && state != Player.STATE_ENDED
        val snapshot = Snapshot(
            enabled = prefs.getBoolean(Keys.DISCORD_PRESENCE, false),
            showPaused = prefs.getBoolean(Keys.DISCORD_PAUSED, false),
            title = title,
            artist = artist,
            album = album,
            artworkUrl = artwork,
            playing = activeItem && player.playWhenReady,
            hasActiveItem = activeItem && title.isNotBlank(),
            positionMs = player.currentPosition.coerceAtLeast(0L),
            durationMs = player.duration.takeIf { it > 0L && it != C.TIME_UNSET } ?: 0L,
        )
        latestSnapshot = snapshot
        dispatch { publish(snapshot) }
    }

    fun close() {
        if (closed) return
        closed = true
        artworkWorker.shutdownNow()
        worker.execute {
            dropConnection(clear = true)
            worker.shutdownNow()
        }
    }

    private fun dispatch(task: () -> Unit) {
        if (closed) return
        try {
            worker.execute(task)
        } catch (error: RejectedExecutionException) {
            if (!closed) Log.w(TAG, "Discord presence worker is unavailable", error)
        }
    }

    private fun publish(snapshot: Snapshot) {
        if (closed) return
        val now = SystemClock.elapsedRealtime()
        if (snapshot.playing) {
            pausedAtMs = null
            scheduledPauseAtMs = null
        } else if (wasPlaying && snapshot.hasActiveItem) {
            pausedAtMs = now
            scheduledPauseAtMs = null
        } else if (!snapshot.hasActiveItem) {
            pausedAtMs = null
            scheduledPauseAtMs = null
        }
        wasPlaying = snapshot.playing

        val pauseAge = pausedAtMs?.let { now - it }
        val show = snapshot.enabled && snapshot.hasActiveItem &&
            (snapshot.playing || (snapshot.showPaused && pauseAge != null && pauseAge < DiscordPresence.PAUSED_TTL_MS))
        if (!show) {
            dropConnection(clear = true)
            return
        }
        if (!snapshot.playing && snapshot.showPaused && pauseAge != null) {
            schedulePauseExpiry(pausedAtMs!!, pauseAge)
        }

        val artworkKey = artworkKey(snapshot)
        val cachedArtwork = artworkCache.get(artworkKey)
        val artwork = snapshot.artworkUrl ?: cachedArtwork?.artworkUrl
        if (snapshot.artworkUrl == null && cachedArtwork == null) {
            requestArtwork(snapshot, artworkKey)
        }
        val cardSnapshot = if (artwork == snapshot.artworkUrl) snapshot else snapshot.copy(artworkUrl = artwork)

        val wallNow = System.currentTimeMillis()
        val endMs = if (cardSnapshot.playing && cardSnapshot.durationMs > 0L) {
            wallNow + cardSnapshot.durationMs - cardSnapshot.positionMs.coerceIn(0L, cardSnapshot.durationMs)
        } else 0L
        val key = listOf(cardSnapshot.title, cardSnapshot.artist, cardSnapshot.artworkUrl.orEmpty(), cardSnapshot.playing).joinToString("|")
        val seeked = cardSnapshot.playing && abs(endMs - lastEndMs) > SEEK_TOLERANCE_MS
        if (key == lastKey && !seeked && wallNow - lastPushMs < PUSH_INTERVAL_MS) return

        val frame = DiscordPresence.activityFrame(
            title = cardSnapshot.title,
            artist = cardSnapshot.artist,
            artworkUrl = cardSnapshot.artworkUrl,
            playing = cardSnapshot.playing,
            positionMs = cardSnapshot.positionMs,
            durationMs = cardSnapshot.durationMs,
            nowMs = wallNow,
            pid = Process.myPid(),
        )
        pendingFrame = frame
        lastKey = key
        lastEndMs = endMs
        lastPushMs = wallNow

        if (ensureConnected(now) == null) return
        if (!sendFrame(frame)) {
            Log.w(TAG, "Discord rejected the activity frame; reconnecting on the next update")
            dropConnection(clear = false)
            lastAttemptMs = now
            return
        }
    }

    private fun requestArtwork(snapshot: Snapshot, key: String) {
        if (!pendingArtwork.add(key)) return
        try {
            artworkWorker.execute {
                val result = DiscordArtworkLookup.find(snapshot.artist, snapshot.album, snapshot.title)
                dispatch {
                    pendingArtwork.remove(key)
                    artworkCache.put(key, result)
                    if (result == null) Log.d(TAG, "No public cover found for ${snapshot.artist} - ${snapshot.title}")
                    val latest = latestSnapshot
                    if (latest != null && artworkKey(latest) == key) publish(latest)
                }
            }
        } catch (error: RejectedExecutionException) {
            pendingArtwork.remove(key)
            if (!closed) Log.w(TAG, "Discord artwork lookup worker is unavailable", error)
        }
    }

    private fun artworkKey(snapshot: Snapshot): String =
        listOf(snapshot.artist, snapshot.album, snapshot.title)
            .joinToString("|") { it.trim().lowercase() }

    private fun schedulePauseExpiry(pauseAt: Long, pauseAge: Long) {
        if (scheduledPauseAtMs == pauseAt) return
        scheduledPauseAtMs = pauseAt
        val remaining = (DiscordPresence.PAUSED_TTL_MS - pauseAge).coerceAtLeast(0L)
        worker.schedule({
            if (!closed && pausedAtMs == pauseAt && !wasPlaying) {
                dropConnection(clear = true)
                scheduledPauseAtMs = null
            }
        }, remaining, TimeUnit.MILLISECONDS)
    }

    private fun ensureConnected(now: Long): IDiscordRpcConnection? {
        rpc?.takeIf { it.asBinder().isBinderAlive }?.let { return it }
        if (serviceBinding || now - lastAttemptMs < DiscordPresence.RETRY_MS) return null
        lastAttemptMs = now
        val component = findRpcService()
        if (component == null) {
            Log.w(TAG, "Discord Android RPC service not found")
            return null
        }
        serviceBinding = true
        val intent = Intent(DiscordPresence.RPC_ACTION).setComponent(component)
        serviceBound = try {
            appContext.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        } catch (error: Exception) {
            Log.w(TAG, "Could not bind to Discord RPC service", error)
            false
        }
        if (!serviceBound) {
            serviceBinding = false
            Log.w(TAG, "Discord refused the RPC service binding")
            return null
        }
        return null
    }

    private fun findRpcService(): ComponentName? {
        val packageManager = appContext.packageManager
        for (packageName in DISCORD_PACKAGES) {
            val intent = Intent(DiscordPresence.RPC_ACTION).setPackage(packageName)
            val serviceInfo = try {
                if (Build.VERSION.SDK_INT >= 33) {
                    packageManager.resolveService(
                        intent,
                        PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()),
                    )?.serviceInfo
                } else {
                    @Suppress("DEPRECATION")
                    packageManager.resolveService(intent, PackageManager.MATCH_ALL)?.serviceInfo
                }
            } catch (error: PackageManager.NameNotFoundException) {
                null
            } ?: continue
            if (serviceInfo.exported) return ComponentName(serviceInfo.packageName, serviceInfo.name)
        }
        return null
    }

    private fun sendFrame(frame: String): Boolean {
        val connection = rpc ?: return false
        if (!connection.asBinder().isBinderAlive) return false
        return try {
            connection.sendFrame(frame)
            pendingFrame = null
            true
        } catch (error: Exception) {
            Log.w(TAG, "Sending Discord activity failed", error)
            false
        }
    }

    private fun dropConnection(clear: Boolean) {
        val active = rpc
        rpc = null
        serviceBinding = false
        pendingFrame = null
        if (active != null) {
            if (clear && active.asBinder().isBinderAlive) {
                try {
                    active.sendFrame(DiscordPresence.clearFrame(Process.myPid()))
                } catch (error: Exception) {
                    Log.w(TAG, "Clearing Discord activity failed", error)
                }
            }
            try {
                active.disconnect()
            } catch (error: Exception) {
                Log.d(TAG, "Discord RPC disconnect failed", error)
            }
        }
        if (serviceBound) {
            serviceBound = false
            try {
                appContext.unbindService(serviceConnection)
            } catch (error: IllegalArgumentException) {
                Log.d(TAG, "Discord RPC service was already unbound", error)
            }
        }
        if (clear) {
            lastKey = ""
            lastEndMs = 0L
            lastAttemptMs = 0L
        }
    }

    private companion object {
        const val TAG = "GraxifyDiscordPresence"
        const val RPC_VERSION = "1"
        const val PUSH_INTERVAL_MS = 15_000L
        const val SEEK_TOLERANCE_MS = 2_500L
        val DISCORD_PACKAGES = listOf("com.discord", "com.discord.canary", "com.discord.ptb")
    }
}
