package app.iduanju.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerTuningTest {
    @Test fun startAndRebufferThresholdsAreFast() {
        assertTrue(PlayerTuning.BUFFER_FOR_PLAYBACK_MS <= 500)
        assertTrue(PlayerTuning.BUFFER_AFTER_REBUFFER_MS <= 1_500)
        assertTrue(PlayerTuning.BUFFER_FOR_PLAYBACK_MS < PlayerTuning.BUFFER_AFTER_REBUFFER_MS)
        assertTrue(PlayerTuning.MIN_BUFFER_MS < PlayerTuning.MAX_BUFFER_MS)
    }

    @Test fun playlistHeadTakesKeyInitAndFirstTwoSegments() {
        val text = """
            #EXTM3U
            #EXT-X-KEY:METHOD=AES-128,URI="key.bin"
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:4.0,
            seg0.ts
            #EXTINF:4.0,
            seg1.ts
            #EXTINF:4.0,
            seg2.ts
        """.trimIndent()
        assertEquals(
            listOf(
                "https://cdn.example.com/v/key.bin",
                "https://cdn.example.com/v/init.mp4",
                "https://cdn.example.com/v/seg0.ts",
                "https://cdn.example.com/v/seg1.ts",
            ),
            playlistHead(text, "https://cdn.example.com/v/index.m3u8"),
        )
    }

    @Test fun playlistHeadSkipsByteRangePlaylists() {
        val text = "#EXTM3U\n#EXT-X-BYTERANGE:1000@0\n#EXTINF:4.0,\nall.ts\n"
        assertEquals(emptyList<String>(), playlistHead(text, "https://cdn.example.com/v/index.m3u8"))
    }
}
