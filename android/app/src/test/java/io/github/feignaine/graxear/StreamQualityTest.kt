package io.github.feignaine.graxear

import org.junit.Assert.assertEquals
import org.junit.Test

class StreamQualityTest {
    @Test
    fun autoPreservesNetworkAdaptiveBehavior() {
        assertEquals(192, youtubeMaxKbps("auto", metered = true, mobileBitRate = 192))
        assertEquals(0, youtubeMaxKbps("auto", metered = false, mobileBitRate = 192))
    }

    @Test
    fun qualityChoicesSetBitrateCeilingsOrRequestBestAvailable() {
        assertEquals(64, youtubeMaxKbps("low", metered = false, mobileBitRate = 192))
        assertEquals(128, youtubeMaxKbps("medium", metered = true, mobileBitRate = 192))
        assertEquals(320, youtubeMaxKbps("high", metered = true, mobileBitRate = 192))
        assertEquals(0, youtubeMaxKbps("original", metered = true, mobileBitRate = 192))
    }
}
