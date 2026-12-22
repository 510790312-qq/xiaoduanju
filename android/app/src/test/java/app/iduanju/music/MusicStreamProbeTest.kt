package app.iduanju.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicStreamProbeTest {
    @Test fun flacHeader() = assertTrue(MusicProviderHub.looksLikeAudio("fLaCxxxx".toByteArray(), 8))
    @Test fun mp3Id3() = assertTrue(MusicProviderHub.looksLikeAudio("ID3xxxx".toByteArray(), 7))
    @Test fun mp3FrameSync() = assertTrue(MusicProviderHub.looksLikeAudio(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0, 0), 4))
    @Test fun m4aFtyp() = assertTrue(MusicProviderHub.looksLikeAudio(byteArrayOf(0,0,0,24)+"ftypM4A ".toByteArray(), 12))
    @Test fun hlsPlaylist() = assertTrue(MusicProviderHub.looksLikeAudio("#EXTM3U\n".toByteArray(), 8))
    @Test fun htmlRejected() = assertFalse(MusicProviderHub.looksLikeAudio("<html>403".toByteArray(), 9))
    @Test fun jsonRejected() = assertFalse(MusicProviderHub.looksLikeAudio("{\"code\":403}".toByteArray(), 12))

    @Test fun resolvedCacheHitAndInvalidate() {
        val track = MusicTrack(id = "test:cache1", title = "t", artist = "a")
        val res = MusicProviderHub.ResolvedAudio(
            "https://example.com/a.flac", emptyMap(), MusicSourceKind.NETEASE,
            "FLAC", MusicEntitlement.FULL, false,
        )
        MusicProviderHub.storeResolved(track, MusicAudioQuality.HIRES, res)
        assertEquals(res, MusicProviderHub.cachedResolved(track, MusicAudioQuality.HIRES))
        assertNull(MusicProviderHub.cachedResolved(track, MusicAudioQuality.STANDARD))
        MusicProviderHub.invalidateResolved(res.url)
        assertNull(MusicProviderHub.cachedResolved(track, MusicAudioQuality.HIRES))
    }

    @Test fun previewNotCached() {
        val track = MusicTrack(id = "test:cache2", title = "t", artist = "a")
        val res = MusicProviderHub.ResolvedAudio(
            "https://example.com/p.mp3", emptyMap(), MusicSourceKind.NETEASE,
            "试听", MusicEntitlement.PREVIEW, false,
        )
        MusicProviderHub.storeResolved(track, MusicAudioQuality.HIRES, res)
        assertNull(MusicProviderHub.cachedResolved(track, MusicAudioQuality.HIRES))
    }

    @Test fun kuwoClipIsPreviewFullIsFull() {
        // Measured 2026-12-22: VIP clip is 181521 bytes for a 231s song;
        // a free full track is 3345531 bytes for 209s (~128k).
        assertEquals(MusicEntitlement.PREVIEW, kuwoEntitlement(181_521L, 231.0))
        assertEquals(MusicEntitlement.FULL, kuwoEntitlement(3_345_531L, 209.0))
        assertEquals(MusicEntitlement.FULL, kuwoEntitlement(-1L, 231.0))
        assertEquals(MusicEntitlement.FULL, kuwoEntitlement(181_521L, 30.0))
    }

    @Test fun bestMatchRejectsDifferentLengthVersion() {
        val target = MusicTrack(id = "netease:1", title = "无地自容", artist = "黑豹乐队", duration = 335.0)
        val dj = MusicTrack(id = "kuwo:2", title = "无地自容 (DJ版)", artist = "黑豹乐队", duration = 296.0)
        val exact = MusicTrack(id = "kuwo:3", title = "无地自容", artist = "黑豹乐队", duration = 336.0)
        assertEquals(exact, MusicProviderHub.bestMatch(target, listOf(dj, exact)))
        assertNull(MusicProviderHub.bestMatch(target, listOf(dj)))
    }

    @Test fun probeSoftFailuresDoNotKillLine() {
        // Device probe can be rejected (VPN/CDN) while player plays.
        assertFalse(MusicProviderHub.probeStageIsHard("HTTP 403"))
        assertFalse(MusicProviderHub.probeStageIsHard("HTTP 500"))
        assertFalse(MusicProviderHub.probeStageIsHard("连接失败（SocketTimeoutException）"))
        assertFalse(MusicProviderHub.probeStageIsHard("格式无法识别"))
        assertTrue(MusicProviderHub.probeStageIsHard("HTTP 404"))
        assertTrue(MusicProviderHub.probeStageIsHard("返回网页而非音频"))
    }

    @Test fun streamHeadersAddBrowserUaAndReferer() {
        val res = MusicProviderHub.ResolvedAudio(
            "https://kw-lv.kuwo.cn/a.mp3", emptyMap(), MusicSourceKind.PLUGIN,
            "MP3", MusicEntitlement.FULL, false,
        )
        val h = MusicProviderHub.streamHeaders(res)
        assertTrue(h["User-Agent"]!!.contains("Mozilla"))
        assertEquals("https://www.kuwo.cn/", h["Referer"])
        val custom = res.copy(headers = mapOf("User-Agent" to "X", "Referer" to "https://e.com/"))
        assertEquals("X", MusicProviderHub.streamHeaders(custom)["User-Agent"])
    }
}
