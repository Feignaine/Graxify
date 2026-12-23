package io.github.feignaine.graxear

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DiscordArtworkLookupTest {
    @Test
    fun itunesPrefersMatchingTrackAndUpgradesCoverResolution() {
        val response = JSONObject(
            """
            {
              "results": [
                {
                  "trackName": "You'll Be in My Heart",
                  "artistName": "Other Artist",
                  "collectionName": "Album",
                  "artworkUrl100": "https://example.test/other/100x100bb.jpg"
                },
                {
                  "trackName": "You’ll Be In My Heart",
                  "artistName": "NIKI",
                  "collectionName": "Album",
                  "artworkUrl100": "https://example.test/niki/100x100bb.jpg"
                }
              ]
            }
            """.trimIndent(),
        )

        assertEquals(
            "https://example.test/niki/600x600bb.jpg",
            DiscordArtworkLookup.itunesSongArtwork(response, "NIKI", "You'll Be in My Heart", "Album"),
        )
    }

    @Test
    fun deezerProvidesHttpsCoverForMatchingTrack() {
        val response = JSONObject(
            """
            {
              "data": [
                {
                  "title": "Track",
                  "artist": {"name": "Artist"},
                  "album": {"title": "Album", "cover_big": "https://example.test/cover.jpg"}
                }
              ]
            }
            """.trimIndent(),
        )

        assertEquals(
            "https://example.test/cover.jpg",
            DiscordArtworkLookup.deezerSongArtwork(response, "Artist", "Track", "Album"),
        )
    }

    @Test
    fun rejectsNonHttpsArtworkAndUnmatchedTracks() {
        val response = JSONObject(
            """
            {
              "data": [
                {
                  "title": "Other Track",
                  "artist": {"name": "Artist"},
                  "album": {"title": "Album", "cover_big": "https://example.test/cover.jpg"}
                },
                {
                  "title": "Track",
                  "artist": {"name": "Artist"},
                  "album": {"title": "Album", "cover_big": "http://example.test/insecure.jpg"}
                }
              ]
            }
            """.trimIndent(),
        )

        assertNull(DiscordArtworkLookup.deezerSongArtwork(response, "Artist", "Track", "Album"))
    }
}
