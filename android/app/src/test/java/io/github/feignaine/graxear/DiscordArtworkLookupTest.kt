package io.github.feignaine.graxear

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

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

    @Test
    fun musicBrainzRequiresMatchingReleaseAndArtist() {
        val response = JSONObject(
            """
            {
              "releases": [
                {
                  "id": "wrong-release",
                  "title": "Album",
                  "artist-credit": [{"artist": {"name": "Other Artist"}}]
                },
                {
                  "id": "matching-release",
                  "title": "Álbum",
                  "artist-credit": [{"artist": {"name": "NIKI"}}]
                }
              ]
            }
            """.trimIndent(),
        )

        assertEquals("matching-release", DiscordArtworkLookup.musicBrainzReleaseId(response, "NIKI", "Album"))
    }

    @Test
    fun coverArtArchiveSelectsFrontCoverOnly() {
        val response = JSONObject(
            """
            {
              "images": [
                {
                  "front": false,
                  "image": "https://example.test/back.jpg",
                  "thumbnails": {"500": "https://example.test/back-thumb.jpg"}
                },
                {
                  "front": true,
                  "image": "https://example.test/front.jpg",
                  "thumbnails": {"500": "https://example.test/front-500.jpg"}
                }
              ]
            }
            """.trimIndent(),
        )

        assertEquals("https://example.test/front-500.jpg", DiscordArtworkLookup.coverArtArchiveUrl(response))
    }

    @Test
    fun retryAfterSupportsSecondsAndHttpDates() {
        val now = Instant.parse("2026-10-21T07:28:00Z").toEpochMilli()

        assertEquals(120_000L, DiscordArtworkLookup.retryAfterDelayMs("120", now))
        assertEquals(5_000L, DiscordArtworkLookup.retryAfterDelayMs("Wed, 21 Oct 2026 07:28:05 GMT", now))
        assertNull(DiscordArtworkLookup.retryAfterDelayMs("not-a-date", now))
    }
}
