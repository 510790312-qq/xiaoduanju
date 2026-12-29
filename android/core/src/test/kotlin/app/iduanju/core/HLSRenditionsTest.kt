package app.iduanju.core

import app.iduanju.core.hls.HLSLocal
import org.junit.Assert.*
import org.junit.Test

/** SUB3: a master playlist's separate-rendition declarations must be detected before the local
 * rewrite, or the rewrite drops them — the variant media playlist carries no #EXT-X-MEDIA lines.
 * Previously only TYPE=AUDIO was detected, so an HLS stream whose master declared subtitle
 * renditions lost them whenever the playlist went through `EpisodeCache.localPlaylist`. */
class HLSRenditionsTest {
    private val masterSubsOnly = """
        #EXTM3U
        #EXT-X-VERSION:3
        #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="中文",DEFAULT=YES,FORCED=NO,LANGUAGE="chi",URI="subs.m3u8"
        #EXT-X-STREAM-INF:BANDWIDTH=244866,RESOLUTION=720x1280,CODECS="avc1.64001f,mp4a.40.2",SUBTITLES="subs"
        v0.m3u8
    """.trimIndent()

    private val masterAudioOnly = """
        #EXTM3U
        #EXT-X-VERSION:3
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aac",NAME="English",DEFAULT=YES,LANGUAGE="en",URI="audio.m3u8"
        #EXT-X-STREAM-INF:BANDWIDTH=244866,RESOLUTION=720x1280,CODECS="avc1.64001f,mp4a.40.2",AUDIO="aac"
        v0.m3u8
    """.trimIndent()

    private val masterBoth = """
        #EXTM3U
        #EXT-X-VERSION:3
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aac",NAME="English",DEFAULT=YES,LANGUAGE="en",URI="audio.m3u8"
        #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="中文",DEFAULT=YES,LANGUAGE="zh",URI="https://cdn.example.com/subs/zh.m3u8"
        #EXT-X-STREAM-INF:BANDWIDTH=244866,RESOLUTION=720x1280,CODECS="avc1.64001f,mp4a.40.2",AUDIO="aac",SUBTITLES="subs"
        v0.m3u8
    """.trimIndent()

    private val mediaPlaylist = """
        #EXTM3U
        #EXT-X-VERSION:3
        #EXT-X-TARGETDURATION:8
        #EXT-X-MEDIA-SEQUENCE:0
        #EXTINF:8.333000,
        seg0.ts
        #EXTINF:3.630000,
        seg1.ts
        #EXT-X-ENDLIST
    """.trimIndent()

    @Test fun subtitlesOnlyRenditionDetected() {
        assertTrue(HLSLocal.hasSeparateRenditions(masterSubsOnly))
    }

    @Test fun audioRenditionStillDetected() {
        assertTrue(HLSLocal.hasSeparateRenditions(masterAudioOnly))
    }

    @Test fun bothRenditionsDetected() {
        assertTrue(HLSLocal.hasSeparateRenditions(masterBoth))
    }

    @Test fun mediaPlaylistHasNoRenditions() {
        assertFalse(HLSLocal.hasSeparateRenditions(mediaPlaylist))
    }

    @Test fun subtitlesGroupWithoutMediaLineNotDetected() {
        // A SUBTITLES="subs" attribute on the variant line alone names a group that does not
        // exist; there is no #EXT-X-MEDIA declaration to lose, so no bail-out is needed.
        val master = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-STREAM-INF:BANDWIDTH=244866,RESOLUTION=720x1280,SUBTITLES="subs"
            v0.m3u8
        """.trimIndent()
        assertFalse(HLSLocal.hasSeparateRenditions(master))
    }

    @Test fun closedCaptionsInstreamIdNotDetected() {
        // TYPE=CLOSED-CAPTIONS carries only an INSTREAM-ID: the captions ride inside the
        // segments, so the variant-only rewrite does not lose them.
        val master = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-MEDIA:TYPE=CLOSED-CAPTIONS,GROUP-ID="cc",LANGUAGE="en",INSTREAM-ID="CC1"
            #EXT-X-STREAM-INF:BANDWIDTH=244866,RESOLUTION=720x1280,CLOSED-CAPTIONS="cc"
            v0.m3u8
        """.trimIndent()
        assertFalse(HLSLocal.hasSeparateRenditions(master))
    }

    @Test fun reorderedAttributesKeepInlineMasterAndAbsolutizeAllRenditions() {
        val master = """
            #EXTM3U
            #EXT-X-MEDIA:URI="sub.m3u8",GROUP-ID="sub",NAME="中文,繁體",TYPE=SUBTITLES
            #EXT-X-STREAM-INF:BANDWIDTH=100,SUBTITLES="sub"
            v.m3u8
        """.trimIndent()
        assertTrue(HLSLocal.hasSeparateRenditions(master))
        val result = HLSLocal.prepare("https://cdn.example.com/a/index.m3u8") { url ->
            assertTrue(url.endsWith("/index.m3u8"))
            master
        }
        assertTrue(result.text.contains("https://cdn.example.com/a/sub.m3u8"))
        assertTrue(result.text.contains("https://cdn.example.com/a/v.m3u8"))
        assertFalse(HLSLocal.hasSeparateRenditions("""#EXT-X-MEDIA:NAME="x,TYPE=AUDIO",URI="x",TYPE=VIDEO"""))
    }
}
