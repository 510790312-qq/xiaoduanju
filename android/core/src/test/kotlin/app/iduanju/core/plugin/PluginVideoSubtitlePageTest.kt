package app.iduanju.core.plugin

import app.iduanju.core.hongguo.HGEpisode
import app.iduanju.core.util.NetGuard
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.nio.file.Files

/**
 * SUB2: website subtitle extraction — the app-side fallback when play() returns no
 * subtitles at all. The plugin names its detail/play page in the play() result
 * (`subtitlePage`, spec §4); the app fetches that page once (guarded host fetch,
 * 5 s timeout) and scans it for subtitle addresses (`<track>`, subtitle file
 * links, JSON `subtitles` fields), reusing SUB1's [PluginVideo.parseSubtitles]
 * for lang/format/name fallbacks and the P4 public-HTTPS guard.
 *
 * Same ScriptedEngine pattern as [PluginVideoSubtitlesTest]: `__idjCall("play", …)`
 * answers with the canned play() JSON, no JS runs. The page fetch is stubbed with
 * `inst.host.fixture` (the same hook the host fetch uses in production), so no
 * test touches the real network; a counter records every fetch attempt.
 */
class PluginVideoSubtitlePageTest {

    private val manifestJSON = """{"schema":1,"id":"com.example.test.video","name":"Test","version":"1.0.0","author":{"name":"t"},
        "type":"video","adult":false,"minAppVersion":"1.0","entry":"main.js","permissions":{"http":["site.example.com","cdn.example.com"]},
        "capabilities":["home","detail","play"]}"""

    private val pageUrl = "https://site.example.com/play/s1/e1"

    /** Fake engine: `__idjCall("play", …)` answers with the canned play() JSON, nothing else runs JS. */
    private class ScriptedEngine(private val playJson: String) : PluginEngine {
        override fun install(hostRaw: (String, String) -> String?) {}
        override fun eval(src: String, name: String): Any? = when {
            src.startsWith("__idjCall(") -> null
            src == "globalThis.__idjState" -> "ok"
            src == "globalThis.__idjResult" -> playJson
            else -> null
        }
        override fun close() {}
    }

    private class Setup(val video: PluginVideo, val inst: PluginInstance) {
        var fetchCount = 0
        var fetchedUrls = ArrayList<String>()
    }

    private fun setup(playJson: String, pageHtml: String?, pageStatus: Int = 200): Setup {
        val bundle = PluginBundle.parse(
            JSONObject().put("manifest", JSONObject(manifestJSON))
                .put("files", JSONObject().put("main.js", "export default { play() {} }")).toString()
        )
        val dir = Files.createTempDirectory("plg-subpage").toFile()
        val inst = PluginInstance(bundle, PluginHost(bundle.manifest, dir), { ScriptedEngine(playJson) })
        val s = Setup(PluginVideo(inst), inst)
        inst.host.fixture = { _, url ->
            s.fetchCount++
            s.fetchedUrls += url
            if (pageHtml != null && url == pageUrl) Triple(pageStatus, mapOf("content-type" to "text/html; charset=utf-8"), pageHtml.toByteArray(Charsets.UTF_8))
            else Triple(404, emptyMap(), ByteArray(0))
        }
        return s
    }

    private fun ep() = HGEpisode(1, PluginVideo.epVid("com.example.test.video", "s1", "e1"))

    private fun stream(url: String = "https://cdn.example.com/v.m3u8") =
        """{"url":"$url","name":"高清"}"""

    private fun playJson(subtitlePage: String?, extra: String = "") =
        """{"streams":[${stream()},${stream("https://cdn.example.com/v2.m3u8")}]""" +
            (if (subtitlePage != null) ""","subtitlePage":"$subtitlePage"""" else "") + extra + "}"

    @Before fun setupResolver() {
        // Hosts used in these tests are not real. Public hosts resolve to a public address;
        // bad1.example.com resolves to a private address (DNS-private case). Distinct hostnames
        // per case: NetGuard caches "not blocked" results for 5 minutes.
        NetGuard.resolverOverride = { h ->
            if (h == "bad1.example.com") listOf("10.0.0.5") else listOf("93.184.216.34")
        }
    }

    @After fun cleanup() { NetGuard.resolverOverride = null }

    @Test fun trackTagSubtitlesFound() {
        val html = """<html><body><video>
            <track kind="subtitles" src="/subs/zh.vtt" srclang="zh" label="中文">
            <track kind="captions" src="https://site.example.com/subs/en.srt" srclang="en">
            </video></body></html>"""
        val s = setup(playJson(pageUrl), html)
        val r = s.video.resolve(ep())
        assertEquals("page must be fetched once", 1, s.fetchCount)
        assertEquals(pageUrl, s.fetchedUrls.single())
        assertEquals(2, r.streams.size)
        for (st in r.streams) {
            assertEquals("track subtitles must reach every stream", 2, st.subtitles.size)
            val zh = st.subtitles[0]
            assertEquals("https://site.example.com/subs/zh.vtt", zh.url)
            assertEquals("zh", zh.language)
            assertEquals("vtt", zh.format)
            assertEquals("中文", zh.name)
            assertEquals("en", st.subtitles[1].language)
            assertEquals("srt", st.subtitles[1].format)
        }
    }

    @Test fun directLinkSubtitlesFound() {
        val html = """<html><body><a href="https://cdn.example.com/subs/a.srt">字幕下载</a></body></html>"""
        val s = setup(playJson(pageUrl), html)
        val r = s.video.resolve(ep())
        assertEquals(1, s.fetchCount)
        val subs = r.streams[0].subtitles
        assertEquals(1, subs.size)
        assertEquals("https://cdn.example.com/subs/a.srt", subs[0].url)
        assertEquals("srt", subs[0].format)
    }

    @Test fun jsonSubtitlesFieldFound() {
        val html = """<html><head><script>window.__DATA__={"subtitles":[
            {"url":"https://site.example.com/s/zh.vtt","lang":"zh","format":"vtt"},
            {"url":"https://site.example.com/s/en.srt","lang":"en"}]};</script></head><body></body></html>"""
        val s = setup(playJson(pageUrl), html)
        val r = s.video.resolve(ep())
        assertEquals(1, s.fetchCount)
        val subs = r.streams[0].subtitles
        assertEquals(2, subs.size)
        assertEquals("https://site.example.com/s/zh.vtt", subs[0].url)
        assertEquals("zh", subs[0].language)
        assertEquals("vtt", subs[0].format)
        assertEquals("en", subs[1].language)
        assertEquals("srt", subs[1].format)
    }

    @Test fun crossSiteSubtitleDropped() {
        val html = """<html><body><video>
            <track kind="subtitles" src="https://evil.example.com/x.vtt" srclang="en">
            <track kind="subtitles" src="https://site.example.com/subs/zh.vtt" srclang="zh">
            </video></body></html>"""
        val s = setup(playJson(pageUrl), html)
        val r = s.video.resolve(ep())
        val subs = r.streams[0].subtitles
        assertEquals("only the same-site track survives", 1, subs.size)
        assertEquals("https://site.example.com/subs/zh.vtt", subs[0].url)
    }

    @Test fun playSubtitlesWinNoPageFetch() {
        val json = playJson(pageUrl, ""","subtitles":[{"url":"https://cdn.example.com/play.vtt","lang":"zh","format":"vtt"}]""")
        val s = setup(json, "<html><body><track src=\"/subs/zh.vtt\"></body></html>")
        val r = s.video.resolve(ep())
        assertEquals("page must not be fetched when play() already has subtitles", 0, s.fetchCount)
        assertEquals(1, r.streams[0].subtitles.size)
        assertEquals("https://cdn.example.com/play.vtt", r.streams[0].subtitles[0].url)
    }

    @Test fun partialSubtitlesNoFallback() {
        // Only one stream carries subtitles: play() subtitles are not empty, so no fallback.
        val json = """{"streams":[${stream()},{"url":"https://cdn.example.com/v2.m3u8","name":"标清",
            "subtitles":[{"url":"https://cdn.example.com/s2.vtt","lang":"zh"}]}],"subtitlePage":"$pageUrl"}"""
        val s = setup(json, "<html><body><track src=\"/subs/zh.vtt\"></body></html>")
        val r = s.video.resolve(ep())
        assertEquals("no fallback when any stream already has subtitles", 0, s.fetchCount)
        assertEquals(0, r.streams[0].subtitles.size)
        assertEquals(1, r.streams[1].subtitles.size)
    }

    @Test fun pageFetchFailureSilent() {
        val s = setup(playJson(pageUrl), null, 404)
        val r = s.video.resolve(ep())
        assertEquals(1, s.fetchCount)
        assertEquals("failed fetch must not fail the episode", 2, r.streams.size)
        assertTrue(r.streams.all { it.subtitles.isEmpty() })
    }

    @Test fun noSubtitlePageNoFetch() {
        val s = setup(playJson(null), "<html></html>")
        val r = s.video.resolve(ep())
        assertEquals("no subtitlePage means no fetch", 0, s.fetchCount)
        assertTrue(r.streams.all { it.subtitles.isEmpty() })
    }

    @Test fun subtitlePageOffManifestNotFetched() {
        val s = setup(playJson("https://other.example.com/play/s1/e1"), "<html></html>")
        val r = s.video.resolve(ep())
        assertEquals("page on an undeclared domain must not be fetched", 0, s.fetchCount)
        assertTrue(r.streams.all { it.subtitles.isEmpty() })
    }

    @Test fun subtitlePageHttpRejected() {
        val s = setup(playJson("http://site.example.com/play/s1/e1"), "<html></html>")
        val r = s.video.resolve(ep())
        assertEquals("plain-http subtitlePage must not be fetched", 0, s.fetchCount)
        assertTrue(r.streams.all { it.subtitles.isEmpty() })
    }

    @Test fun pageTooLargeDropped() {
        val big = "<html><body>" + "x".repeat(2 * 1024 * 1024 + 1) + "</body></html>"
        val s = setup(playJson(pageUrl), big)
        val r = s.video.resolve(ep())
        assertEquals(1, s.fetchCount)
        assertEquals("oversize page must be dropped, playback unaffected", 2, r.streams.size)
        assertTrue(r.streams.all { it.subtitles.isEmpty() })
    }

    @Test fun noSubtitlesBehaviorUnchanged() {
        val s = setup(playJson(null), null)
        val r = s.video.resolve(ep())
        assertEquals(0, s.fetchCount)
        assertEquals(2, r.streams.size)
        assertTrue(r.streams.all { it.subtitles.isEmpty() })
    }

    @Test fun fallbackDoesNotFollowRedirectOrTriggerConsentOrChallenge() {
        val s = setup(playJson(pageUrl), null)
        val host = s.inst.host
        host.onDomainPermissionRequired = { fail("unexpected consent"); false }
        host.onCfAutoSolve = { fail("unexpected challenge"); false }
        host.onVerifyRequired = { fail("unexpected verification"); false }
        for (status in listOf(302, 403, 503)) {
            var requests = 0
            host.fixture = { _, url ->
                assertEquals(pageUrl, url)
                requests++
                Triple(status, mapOf("location" to "https://other.example.org/", "cf-mitigated" to "challenge"),
                    "<title>Just a moment...</title>".toByteArray())
            }
            assertTrue(s.video.resolve(ep()).streams.all { it.subtitles.isEmpty() })
            assertEquals(1, requests)
        }
    }

    @Test fun pageBudgetIsInBytesAndIndependentOfJsRequestCounter() {
        val s = setup(playJson(pageUrl), "中".repeat(750_000) + """<track src="/a.vtt">""")
        val host = s.inst.host
        assertTrue(s.video.resolve(ep()).streams.all { it.subtitles.isEmpty() })
        host.beginCall()
        try {
            host.fixture = { _, _ -> Triple(200, emptyMap(), "ok".toByteArray()) }
            repeat(PluginHost.MAX_REQUESTS_PER_CALL) {
                host.handle("http.request", JSONObject().put("url", pageUrl).toString())
            }
            assertEquals("ok", host.subtitlePage(pageUrl))
            val ex = assertThrows(PluginException::class.java) {
                host.handle("http.request", JSONObject().put("url", pageUrl).toString())
            }
            assertEquals("E_RATE_LIMIT", ex.code)
        } finally {
            host.endCall()
        }
    }
}
