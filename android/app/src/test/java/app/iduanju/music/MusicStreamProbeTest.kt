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
}
