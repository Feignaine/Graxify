package io.github.feignaine.graxear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CarIdTest {
    private fun song(title: String, artist: String, album: String = "") =
        Song(1, title, artist, album, "", 1, 1000, 1, 1, 0, "", "/music/$title.flac")

    @Test fun keepsPageAndSong() {
        val page = CarId.page("artist", "A|B: C/D é")
        assertEquals(page to "/music/a|b.flac", CarId.parse(CarId.of(page, "/music/a|b.flac")))
        assertEquals("A|B: C/D é", CarId.argument(page))
        assertEquals("", CarId.argument("songs"))
        assertNull(CarId.parse("123"))
        assertNull(CarId.parse("root"))
    }

    @Test fun groupsByLetter() {
        assertEquals(listOf("A", "#", "#", "É"), listOf("abc", "24K Magic", "", "école").map { CarId.letter(it) })
    }

    @Test fun findsSongsByAllWords() {
        val songs = listOf(song("Other", "Mean It Band"), song("Mean It (Live)", "Lauv"), song("Mean It", "Lauv"), song("Mean", "Taylor"))
        assertEquals(listOf("Mean It", "Mean It (Live)", "Other"), CarId.match(songs, "mean it").map { it.title })
        assertEquals(listOf("Mean It (Live)", "Mean It"), CarId.match(songs, "lauv mean it").map { it.title })
        assertEquals(emptyList<Song>(), CarId.match(songs, "  "))
    }
}
