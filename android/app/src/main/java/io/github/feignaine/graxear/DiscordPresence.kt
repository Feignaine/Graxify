package io.github.feignaine.graxear

import org.json.JSONObject
import java.util.UUID

internal object DiscordPresence {
    const val APPLICATION_ID = "1583096438135717981"
    const val RPC_ACTION = "com.discord.socialsdk.rpc.IDiscordRpcService"
    const val PAUSED_TTL_MS = 10 * 60_000L
    const val RETRY_MS = 15_000L

    fun activityFrame(
        title: String,
        artist: String,
        artworkUrl: String?,
        playing: Boolean,
        positionMs: Long,
        durationMs: Long,
        nowMs: Long,
        pid: Int,
    ): String {
        val activity = JSONObject()
            .put("type", 2)
            .put("name", "Graxify")
            .put("details", clip(title))
            .put("state", clip(if (playing) artist.ifBlank { "Graxify" } else "Paused · ${artist.ifBlank { "Graxify" }}"))
            .put("instance", true)

        if (playing && durationMs > 0L) {
            val start = nowMs - positionMs.coerceIn(0L, durationMs)
            activity.put("timestamps", JSONObject().put("start", start).put("end", start + durationMs))
        }

        artworkUrl?.takeIf { it.startsWith("https://") }?.let {
            activity.put("assets", JSONObject().put("large_image", it))
        }

        return JSONObject()
            .put("cmd", "SET_ACTIVITY")
            .put("args", JSONObject().put("pid", pid).put("activity", activity))
            .put("nonce", UUID.randomUUID().toString())
            .toString()
    }

    fun clearFrame(pid: Int): String =
        JSONObject()
            .put("cmd", "SET_ACTIVITY")
            .put("args", JSONObject().put("pid", pid).put("activity", JSONObject.NULL))
            .put("nonce", UUID.randomUUID().toString())
            .toString()

    private fun clip(value: String): String =
        value.trim().take(128)
}
