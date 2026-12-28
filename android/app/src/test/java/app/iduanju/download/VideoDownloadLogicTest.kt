package app.iduanju.download

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoDownloadLogicTest {

    @Test
    fun fileStemSanitizesAndNeverBlank() {
        assertEquals("某剧-第 3 集", downloadFileStem("某剧", "第 3 集"))
        assertEquals("a b c-c d", downloadFileStem("a/b:c", "c*d"))
        assertEquals("视频", downloadFileStem("", ""))
        assertEquals("某剧", downloadFileStem("某剧", "某剧"))
        assertTrue(downloadFileStem("剧".repeat(200), "第 1 集").length <= 80)
    }

    @Test
    fun dedupeAppendsCounter() {
        assertEquals("x.mp4", dedupeFileName("x.mp4", emptySet()))
        assertEquals("x (1).mp4", dedupeFileName("x.mp4", setOf("x.mp4")))
        assertEquals("x (2).mp4", dedupeFileName("x.mp4", setOf("x.mp4", "x (1).mp4")))
    }

    @Test
    fun classifyByUrlCoversContainers() {
        assertEquals(DownloadFormat.MP4, classifyByUrl("https://cdn.example.com/a/b.mp4?token=1")?.first)
        assertEquals(DownloadFormat.HLS, classifyByUrl("https://cdn.example.com/live/index.m3u8")?.first)
        assertEquals(DownloadFormat.TS, classifyByUrl("https://cdn.example.com/a.ts")?.first)
        assertEquals(DownloadFormat.UNSUPPORTED, classifyByUrl("https://cdn.example.com/a.mkv")?.first)
        assertEquals(DownloadFormat.UNSUPPORTED, classifyByUrl("https://cdn.example.com/a.mpd")?.first)
        assertEquals(DownloadFormat.HLS, classifyByUrl("https://cdn.example.com/play?file=x.m3u8")?.first)
        assertNull(classifyByUrl("https://cdn.example.com/play/12345"))
    }

    @Test
    fun sniffRecognizesMagicBytes() {
        assertEquals(DownloadFormat.HLS, sniffFormat("#EXTM3U\n#EXT-X-VERSION:3".toByteArray())?.first)
        val mp4 = byteArrayOf(0, 0, 0, 24) + "ftypisom".toByteArray()
        assertEquals(DownloadFormat.MP4, sniffFormat(mp4)?.first)
        val ts = ByteArray(188 * 2) { 0xFF.toByte() }
        ts[0] = 0x47; ts[188] = 0x47
        assertEquals(DownloadFormat.TS, sniffFormat(ts)?.first)
        assertEquals(DownloadFormat.UNSUPPORTED, sniffFormat("FLV\u0001".toByteArray())?.first)
        assertEquals(
            DownloadFormat.UNSUPPORTED,
            sniffFormat(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()))?.first,
        )
        assertEquals(DownloadFormat.UNSUPPORTED, sniffFormat("<html>error</html>".toByteArray())?.first)
    }

    @Test
    fun undisguiseStripsImageHeaders() {
        val ts = ByteArray(188 * 3) { 0xFF.toByte() }
        ts[0] = 0x47; ts[188] = 0x47; ts[376] = 0x47
        val gif = "GIF89a".toByteArray() + ByteArray(100) { 0x11 } + ts
        assertArrayEquals(ts, undisguiseSegment(gif))
        val jpg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) +
            ByteArray(200) { 0x22 } + ts
        assertArrayEquals(ts, undisguiseSegment(jpg))
        assertArrayEquals(ts, undisguiseSegment(ts))
        val mp4 = byteArrayOf(0, 0, 0, 24) + "ftypisom".toByteArray() + ByteArray(64)
        val disguisedMp4 = "GIF89a".toByteArray() + ByteArray(50) { 0x33 } + mp4
        assertArrayEquals(mp4, undisguiseSegment(disguisedMp4))
    }

    @Test
    fun undisguiseUnwrapsPngRoUd() {
        val ts = ByteArray(188 * 2) { 0xFF.toByte() }
        ts[0] = 0x47; ts[188] = 0x47
        val payload = byteArrayOf(0) + ts // flag 0x00 = raw
        fun chunk(type: String, body: ByteArray): ByteArray {
            val len = body.size
            return byteArrayOf(
                (len ushr 24).toByte(), (len ushr 16).toByte(), (len ushr 8).toByte(), len.toByte(),
            ) + type.toByteArray() + body + ByteArray(4)
        }
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) +
            chunk("IHDR", ByteArray(13)) + chunk("roUd", payload) + chunk("IEND", ByteArray(0))
        assertArrayEquals(ts, undisguiseSegment(png))
    }

    @Test
    fun parseMasterPlaylist() {
        val text = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="中文",DEFAULT=YES,URI="audio/index.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,CODECS="avc1.64001f,mp4a.40.2",AUDIO="aud"
            low/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1280x720,CODECS="avc1.640028,mp4a.40.2",AUDIO="aud"
            high/index.m3u8
        """.trimIndent()
        val parsed = parseHlsPlaylist(text, "https://cdn.example.com/v/master.m3u8")
        assertTrue(parsed is HlsPlaylist.Master)
        parsed as HlsPlaylist.Master
        assertEquals(2, parsed.variants.size)
        assertEquals("https://cdn.example.com/v/high/index.m3u8", parsed.variants[1].uri)
        assertEquals(2500000L, parsed.variants[1].bandwidth)
        assertEquals(1280, parsed.variants[1].width)
        assertEquals("aud", parsed.variants[1].audioGroup)
        assertEquals(1, parsed.renditions.size)
        assertEquals("https://cdn.example.com/v/audio/index.m3u8", parsed.renditions[0].uri)
        assertTrue(parsed.renditions[0].isDefault)
    }

    @Test
    fun parseMediaPlaylistWithKeyMapByteRangeDiscontinuity() {
        val text = """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:42
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-KEY:METHOD=AES-128,URI="key.bin",IV=0x0000000000000000000000000000002a
            #EXTINF:6.0,
            seg-42.m4s
            #EXT-X-DISCONTINUITY
            #EXT-X-BYTERANGE:1000@5000
            #EXTINF:5.5,
            seg-43.m4s
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:6.0,
            seg-44.m4s
            #EXT-X-ENDLIST
        """.trimIndent()
        val parsed = parseHlsPlaylist(text, "https://cdn.example.com/v/index.m3u8")
        assertTrue(parsed is HlsPlaylist.Media)
        parsed as HlsPlaylist.Media
        assertTrue(parsed.endList)
        assertEquals(3, parsed.segments.size)
        val first = parsed.segments[0]
        assertEquals("https://cdn.example.com/v/seg-42.m4s", first.uri)
        assertEquals(42L, first.mediaSequence)
        assertEquals("AES-128", first.key?.method)
        assertEquals("https://cdn.example.com/v/key.bin", first.key?.uri)
        assertEquals(0x2a.toByte(), first.key!!.iv!![15])
        assertEquals("https://cdn.example.com/v/init.mp4", first.mapUri)
        assertFalse(first.discontinuity)
        val second = parsed.segments[1]
        assertTrue(second.discontinuity)
        assertEquals(43L, second.mediaSequence)
        assertEquals(HlsByteRange(5000, 1000), second.byteRange)
        assertNull(parsed.segments[2].key)
    }

    @Test
    fun livePlaylistHasNoEndList() {
        val text = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4,\na.ts\n#EXTINF:4,\nb.ts\n"
        val parsed = parseHlsPlaylist(text, "https://example.com/live.m3u8") as HlsPlaylist.Media
        assertFalse(parsed.endList)
        assertEquals(2, parsed.segments.size)
    }

    @Test
    fun ivFallsBackToMediaSequence() {
        val key = HlsKey("AES-128", "https://example.com/k", null, null)
        val iv = hlsSegmentIv(key, 0x0102030405L)
        assertEquals(16, iv.size)
        assertEquals(1.toByte(), iv[11])
        assertEquals(5.toByte(), iv[15])
        val explicit = HlsKey("AES-128", "k", ByteArray(16) { 7 }, null)
        assertArrayEquals(ByteArray(16) { 7 }, hlsSegmentIv(explicit, 99))
    }

    @Test
    fun attrParserHandlesQuotedCommas() {
        val attrs = parseHlsAttrs("""BANDWIDTH=800000,CODECS="avc1.640028,mp4a.40.2",AUDIO="aud"""")
        assertEquals("800000", attrs["BANDWIDTH"])
        assertEquals("avc1.640028,mp4a.40.2", attrs["CODECS"])
        assertEquals("aud", attrs["AUDIO"])
    }

    @Test
    fun resolveRelativeAndFileUris() {
        assertEquals(
            "https://cdn.example.com/a/b/seg.ts",
            resolveHlsUri("https://cdn.example.com/a/b/index.m3u8", "seg.ts"),
        )
        assertEquals(
            "https://cdn.example.com/seg.ts",
            resolveHlsUri("https://cdn.example.com/a/index.m3u8", "/seg.ts"),
        )
        assertEquals(
            "file:///data/cache/key.bin",
            resolveHlsUri("file:///data/cache/list.m3u8", "key.bin"),
        )
    }
}
