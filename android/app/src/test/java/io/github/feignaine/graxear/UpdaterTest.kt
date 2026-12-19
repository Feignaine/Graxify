package io.github.feignaine.graxear

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdaterTest {
    @Test
    fun comparesVersionsNumberByNumber() {
        assertTrue(Updater.isNewer("1.10.0", "1.9.2"))
        assertTrue(Updater.isNewer("2.0", "1.9.9"))
        assertTrue(Updater.isNewer("1.9.1", "1.9.0"))
        assertFalse(Updater.isNewer("1.9.0", "1.9.0"))
        assertFalse(Updater.isNewer("1.8.9", "1.9.0"))
    }

    @Test
    fun findsTheAndroidFileAndItsChecksum() {
        val release = JSONObject(
            """{"tag_name":"v1.9.1","body":"notes","assets":[
            {"name":"Graxify-1.9.1-Setup.exe","browser_download_url":"https://x/setup.exe"},
            {"name":"Graxify-1.9.1-android.apk","browser_download_url":"https://x/app.apk"},
            {"name":"Graxify-1.9.1-android.apk.sha256","browser_download_url":"https://x/app.apk.sha256"}]}"""
        )
        val info = Updater.parse(release)
        assertEquals("1.9.1", info.version)
        assertEquals("https://x/app.apk", info.apkUrl)
        assertEquals("https://x/app.apk.sha256", info.shaUrl)
    }
}
