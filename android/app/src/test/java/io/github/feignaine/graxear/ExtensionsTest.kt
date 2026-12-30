package io.github.feignaine.graxear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ExtensionsTest {
    private fun manifest(
        hosts: String = """["api.example.com"]""",
        url: String = "https://api.example.com/find?t={title}&a={artist}&d={duration}",
        capabilities: String = """["lyrics"]""",
    ) = """{"id":"example.lyrics","name":"Example","version":"1.0","capabilities":$capabilities,"hosts":$hosts,
        "lyrics":{"url":"$url","paths":["data.0.synced","data.0.plain"]}}"""

    @Test fun fillsInTheSongSafely() {
        val address = LyricsExtension.parse(manifest()).address("A&B {artist}/x", "C D", "", 200)
        assertEquals("https://api.example.com/find?t=A%26B%20%7Bartist%7D%2Fx&a=C%20D&d=200", address)
    }

    @Test fun readsTheReply() {
        val extension = LyricsExtension.parse(manifest())
        assertEquals(listOf("[00:01.00]Hi", "Hi"), extension.texts("""{"data":[{"synced":"[00:01.00]Hi","plain":"Hi"}]}"""))
        assertEquals(listOf("Hi"), extension.texts("""{"data":[{"synced":null,"plain":"Hi"}]}"""))
        assertEquals(emptyList<String>(), extension.texts("""{"data":[]}"""))
    }

    @Test fun survivesSaving() {
        val extension = LyricsExtension.parse(manifest())
        assertEquals(extension, LyricsExtension.parse(extension.toJson().toString()))
    }

    @Test fun refusesWhatIsNotAllowed() {
        val bad = listOf(
            manifest(hosts = """["*.example.com"]"""),
            manifest(hosts = """["192.168.1.1"]""", url = "https://192.168.1.1/"),
            manifest(hosts = """["router.local"]""", url = "https://router.local/"),
            manifest(hosts = "[]"),
            manifest(url = "http://api.example.com/"),
            manifest(url = "https://evil.com/?x=api.example.com"),
            manifest(url = "https://api.example.com@evil.com/"),
            manifest(url = "https://api.example.com:8443/"),
            manifest(url = "https://{title}.example.com/"),
            manifest(url = "https://api.example.com/{token}"),
            manifest(capabilities = """["lyrics","download"]"""),
            "{}", "not json",
        )
        for (raw in bad) assertThrows(raw, Exception::class.java) { LyricsExtension.parse(raw) }
    }
}
