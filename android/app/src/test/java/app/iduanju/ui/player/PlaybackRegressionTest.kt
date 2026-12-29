package app.iduanju.ui.player

import org.junit.Assert.*
import org.junit.Test

class PlaybackRegressionTest {
    @Test fun localPlaylistStillExpiresWithItsSegments() {
        val now = 1_800_000_000_000L
        val local = Playable("/cache/v.m3u8", null, "", false, hls = true, lan = false)
            .asRewrittenPlaylist(true, now)
        assertTrue(local.sniffed)
        assertFalse(local.lan)
        assertTrue(isExpired(local.expiresAt, now))
        assertFalse(isExpired(local.expiresAt, now - 1))
        assertTrue(isExpired(now / 1000, now))
        assertFalse(isExpired(0, now))
    }

    @Test fun exactScriptWinsAndLabelsStillWork() {
        val scores = listOf("zh-Hans", "zh-Hant", "en").map { subtitlePreferenceScore(it, "", "zh-Hant") }
        assertEquals(listOf(2, 3, 0), scores)
        assertEquals(1, subtitlePreferenceScore(null, "双语", "双语"))
    }
}
