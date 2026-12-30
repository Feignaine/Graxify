package io.github.feignaine.graxear

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.widget.RemoteViews
import androidx.core.graphics.drawable.toBitmap
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import coil.imageLoader
import coil.request.ImageRequest
import coil.size.Scale
import coil.transform.RoundedCornersTransformation
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Home screen widget: cover, title, artist and the previous / play / next buttons. Drawn again only when these change. */
class NowPlayingWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = draw(context)

    override fun onReceive(context: Context, intent: Intent) {
        when (val action = intent.action) {
            PREVIOUS, TOGGLE, NEXT -> control(context.applicationContext, action!!, goAsync())
            else -> super.onReceive(context, intent)
        }
    }

    /** Starts the player when needed (it restores the last queue by itself) and passes the button on. */
    private fun control(context: Context, action: String, pending: BroadcastReceiver.PendingResult) {
        val future = MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync()
        val handler = Handler(Looper.getMainLooper())
        var done = false
        val finish = Runnable {
            if (!done) {
                done = true
                MediaController.releaseFuture(future)
                pending.finish()
            }
        }
        handler.postDelayed(finish, 8_000) // a broadcast may take 10 seconds at most
        future.addListener({
            if (!done) {
                try {
                    val player = future.get()
                    when (action) {
                        PREVIOUS -> player.seekToPrevious()
                        NEXT -> player.seekToNext()
                        else -> if (showsPause(player)) player.pause() else {
                            if (player.playbackState == Player.STATE_IDLE) player.prepare()
                            if (player.playbackState == Player.STATE_ENDED) player.seekToDefaultPosition()
                            player.play()
                        }
                    }
                } catch (e: Exception) {
                    // The player could not start; the widget stays as it is.
                }
                // Stay connected until the player runs in the foreground, or Android would stop it again.
                handler.postDelayed(finish, 2_500)
            }
        }, MoreExecutors.directExecutor())
    }

    private data class Shown(val title: String, val artist: String, val artwork: String, val playing: Boolean)

    companion object {
        private const val PREVIOUS = "io.github.feignaine.graxear.widget.PREVIOUS"
        private const val TOGGLE = "io.github.feignaine.graxear.widget.TOGGLE"
        private const val NEXT = "io.github.feignaine.graxear.widget.NEXT"
        private const val PREFS = "widget"
        private const val COVER_PX = 220
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        private var drawing: Job? = null
        private var last: Shown? = null

        private fun showsPause(player: Player) =
            player.playWhenReady && player.playbackState != Player.STATE_IDLE && player.playbackState != Player.STATE_ENDED

        /** Called by the player on every change; does nothing when the widget would look the same. */
        fun update(context: Context, player: Player) {
            val item = player.currentMediaItem
            val meta = player.mediaMetadata
            show(context, Shown(
                (meta.title ?: item?.mediaMetadata?.title ?: meta.station ?: "").toString(),
                (meta.artist ?: item?.mediaMetadata?.artist ?: "").toString(),
                (meta.artworkUri ?: item?.mediaMetadata?.artworkUri)?.toString() ?: "",
                item != null && showsPause(player),
            ))
        }

        /** The player is gone: the last song stays, with a play button. */
        fun stopped(context: Context) = show(context, read(context).copy(playing = false))

        private fun show(context: Context, now: Shown) {
            if (now == last) return
            last = now
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("title", now.title).putString("artist", now.artist).putString("artwork", now.artwork).apply()
            draw(context)
        }

        private fun read(context: Context): Shown {
            last?.let { return it }
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            // This process has no running player yet, so nothing plays.
            return Shown(prefs.getString("title", "")!!, prefs.getString("artist", "")!!, prefs.getString("artwork", "")!!, false)
        }

        private fun draw(context: Context) {
            val app = context.applicationContext
            val manager = AppWidgetManager.getInstance(app) ?: return
            val widget = ComponentName(app, NowPlayingWidget::class.java)
            if (manager.getAppWidgetIds(widget).isEmpty()) return
            val now = read(app)
            drawing?.cancel()
            drawing = scope.launch {
                // Pausing keeps the cover on screen while it is loaded again.
                val cover = if (now.artwork.isEmpty()) null else cover(app, now.artwork)
                manager.updateAppWidget(widget, views(app, now, cover))
            }
        }

        private suspend fun cover(context: Context, artwork: String): Bitmap? = withTimeoutOrNull(4_000) {
            val request = ImageRequest.Builder(context).data(artwork).size(COVER_PX).scale(Scale.FILL)
                .allowHardware(false).transformations(RoundedCornersTransformation(28f)).build()
            context.imageLoader.execute(request).drawable?.toBitmap()
        }

        private fun views(context: Context, now: Shown, cover: Bitmap?): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_now_playing)
            views.setTextViewText(R.id.widget_title, now.title.ifEmpty { context.getString(R.string.app_name) })
            views.setTextViewText(R.id.widget_artist, now.artist.ifEmpty {
                if (now.title.isEmpty()) context.getString(R.string.widget_empty) else ""
            })
            if (cover != null) views.setImageViewBitmap(R.id.widget_cover, cover)
            else views.setImageViewResource(R.id.widget_cover, R.drawable.widget_cover_empty)
            views.setImageViewResource(R.id.widget_play, if (now.playing) R.drawable.widget_pause else R.drawable.widget_play)
            views.setContentDescription(R.id.widget_play, context.getString(if (now.playing) R.string.widget_pause else R.string.widget_play))

            val open = PendingIntent.getActivity(
                context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            views.setOnClickPendingIntent(R.id.widget_root, open)
            // With nothing to play, the buttons open Graxify too.
            fun button(action: String) = if (now.title.isEmpty()) open else PendingIntent.getBroadcast(
                context, 0, Intent(context, NowPlayingWidget::class.java).setAction(action),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            views.setOnClickPendingIntent(R.id.widget_previous, button(PREVIOUS))
            views.setOnClickPendingIntent(R.id.widget_play, button(TOGGLE))
            views.setOnClickPendingIntent(R.id.widget_next, button(NEXT))
            return views
        }
    }
}
