package io.github.feignaine.graxear

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscordPresenceTest {
    @Test
    fun activityIncludesTrackAndTimelineButNeverLocalArtwork() {
        val frame = JSONObject(
            DiscordPresence.activityFrame(
                title = "Song",
                artist = "Artist",
                artworkUrl = "content://media/album/1",
                playing = true,
                positionMs = 30_000,
                durationMs = 180_000,
                nowMs = 1_800_000_000_000,
                pid = 123,
            ),
        )
        val activity = frame.getJSONObject("args").getJSONObject("activity")

        assertEquals("SET_ACTIVITY", frame.getString("cmd"))
        assertEquals(2, activity.getInt("type"))
        assertEquals("Graxify", activity.getString("name"))
        assertEquals("Song", activity.getString("details"))
        assertEquals("Artist", activity.getString("state"))
        assertEquals(1_799_999_970_000L, activity.getJSONObject("timestamps").getLong("start"))
        assertFalse(activity.has("assets"))
    }

    @Test
    fun pausedActivityHasNoTimelineAndUsesRemoteArtwork() {
        val frame = JSONObject(
            DiscordPresence.activityFrame(
                title = "Song",
                artist = "Artist",
                artworkUrl = "https://example.test/cover.jpg",
                playing = false,
                positionMs = 30_000,
                durationMs = 180_000,
                nowMs = 1_800_000_000_000,
                pid = 123,
            ),
        )
        val activity = frame.getJSONObject("args").getJSONObject("activity")

        assertEquals("Paused · Artist", activity.getString("state"))
        assertFalse(activity.has("timestamps"))
        assertEquals("https://example.test/cover.jpg", activity.getJSONObject("assets").getString("large_image"))
        assertTrue(JSONObject(DiscordPresence.clearFrame(123)).getJSONObject("args").isNull("activity"))
    }
}
