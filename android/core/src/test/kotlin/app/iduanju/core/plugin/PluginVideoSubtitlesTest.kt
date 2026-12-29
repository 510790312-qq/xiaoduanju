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
 * SUB1: `PluginVideo.resolve()` parses play() subtitles — the missing source end of the
 * subtitle chain. Top-level `subtitles` and per-stream `subtitles` are both parsed
 * (`[{url, lang, format}]`, spec §4), merged stream-first and deduped by URL, mirroring
 * upstream iOS #148 (3fd653b), and attached to each [HGStream] so the existing
 * `HGStream.subtitles` → `EpisodeCache` → `Playable` → `PlayerMedia.subtitle()` chain
 * (P4 guard + format sniffing already in place) can mount them on the ExoPlayer item.
 *
 * Same ScriptedEngine pattern as [PluginVideoResolveLanTest]: `__idjCall("play", …)` answers
 * with the canned play() JSON, no JS runs.
 */
class PluginVideoSubtitlesTest {

    private val manifestJSON = """{"schema":1,"id":"com.example.test.video","name":"Test","version":"1.0.0","author":{"name":"t"},
        "type":"video","adult":false,"minAppVersion":"1.0","entry":"main.js","permissions":{"http":["cdn.example.com"]},
        "capabilities":["home","detail","play"]}"""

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

    private fun video(playJson: String): PluginVideo {
        val bundle = PluginBundle.parse(
            JSONObject().put("manifest", JSONObject(manifestJSON))
                .put("files", JSONObject().put("main.js", "export default { play() {} }")).toString()
        )
        val dir = Files.createTempDirectory("plg-subtitles").toFile()
        val inst = PluginInstance(bundle, PluginHost(bundle.manifest, dir), { ScriptedEngine(playJson) })
        return PluginVideo(inst)
    }

    private fun ep() = HGEpisode(1, PluginVideo.epVid("com.example.test.video", "s1", "e1"))

    private fun stream(url: String = "https://cdn.example.com/v.m3u8") =
        """{"url":"$url","name":"高清"}"""

    @Before fun setup() {
        // Hosts used in these tests are not real. Public hosts resolve to a public address;
        // bad1.example.com resolves to a private address (DNS-private case). Distinct hostnames
        // per case: NetGuard caches "not blocked" results for 5 minutes.
        NetGuard.resolverOverride = { h ->
            if (h == "bad1.example.com") listOf("10.0.0.5") else listOf("93.184.216.34")
        }
    }

    @After fun cleanup() { NetGuard.resolverOverride = null }

    @Test fun topLevelSubtitlesParsedOntoEveryStream() {
        val v = video("""{"streams":[${stream()},${stream("https://cdn.example.com/v2.m3u8")}],
            "subtitles":[
              {"url":"https://cdn.example.com/zh.vtt","lang":"zh","format":"vtt"},
              {"url":"https://cdn.example.com/en.srt","lang":"en","format":"srt","name":"English"}]}""")
        val r = v.resolve(ep())
        assertEquals(2, r.streams.size)
        for (s in r.streams) {
            assertEquals("top-level subtitles must reach every stream", 2, s.subtitles.size)
            val zh = s.subtitles[0]
            assertEquals("https://cdn.example.com/zh.vtt", zh.url)
            assertEquals("zh", zh.language)
            assertEquals("vtt", zh.format)
            assertEquals("English", s.subtitles[1].name)
            assertEquals("en", s.subtitles[1].language)
            assertEquals("srt", s.subtitles[1].format)
        }
    }

    @Test fun streamSubtitlesMergedWithTopLevelStreamFirstDeduped() {
        val v = video("""{"streams":[
            {"url":"https://cdn.example.com/v.m3u8","name":"高清",
             "subtitles":[{"url":"https://cdn.example.com/stream.srt","lang":"zh","format":"srt"},
                          {"url":"https://cdn.example.com/shared.vtt","lang":"zh","format":"vtt","name":"流内"}]}],
            "subtitles":[
              {"url":"https://cdn.example.com/shared.vtt","lang":"zh","format":"vtt","name":"顶层"},
              {"url":"https://cdn.example.com/top.ass","lang":"ja","format":"ass"}]}""")
        val r = v.resolve(ep())
        val subs = r.streams.single().subtitles
        assertEquals("stream + top-level, same URL counted once", 3, subs.size)
        assertEquals("stream subtitles come first", "https://cdn.example.com/stream.srt", subs[0].url)
        assertEquals("dedupe keeps the stream copy of the shared URL", "流内", subs[1].name)
        assertEquals("top-level-only track appended last", "https://cdn.example.com/top.ass", subs[2].url)
        assertEquals("ja", subs[2].language)
    }

    @Test fun invalidSubtitleUrlsDroppedStreamUnaffected() {
        val v = video("""{"streams":[${stream()}],
            "subtitles":[
              {"url":"http://cdn.example.com/a.vtt","lang":"zh","format":"vtt"},
              {"url":"file:///sdcard/a.vtt","lang":"zh","format":"vtt"},
              {"url":"https://192.168.1.1/a.vtt","lang":"zh","format":"vtt"},
              {"url":"https://cdn.example.com:8443/a.vtt","lang":"zh","format":"vtt"},
              {"url":"https://bad1.example.com/a.vtt","lang":"zh","format":"vtt"},
              {"url":"/subs/a.vtt","lang":"zh","format":"vtt"},
              {"url":"","lang":"zh","format":"vtt"},
              {"url":"https://cdn.example.com/ok.vtt","lang":"zh","format":"vtt"}]}""")
        val r = v.resolve(ep())
        assertEquals("the stream itself must still resolve", 1, r.streams.size)
        val subs = r.streams.single().subtitles
        assertEquals("only the valid public HTTPS track survives", 1, subs.size)
        assertEquals("https://cdn.example.com/ok.vtt", subs.single().url)
    }

    @Test fun langFormatNameFallbacks() {
        val v = video("""{"streams":[${stream()}],
            "subtitles":[
              {"url":"https://cdn.example.com/a.srt","language":"en"},
              {"url":"https://cdn.example.com/b.vtt","lang":"zh","label":"中文字幕"},
              {"url":"https://cdn.example.com/c.ass","lang":"zh"},
              {"url":"https://cdn.example.com/d.ttml"}]}""")
        val r = v.resolve(ep())
        val subs = r.streams.single().subtitles
        assertEquals(4, subs.size)
        assertEquals("`language` is used when `lang` is absent", "en", subs[0].language)
        assertEquals("format falls back to the URL extension", "srt", subs[0].format)
        assertEquals("display name derived from lang + format", "English (SRT)", subs[0].name)
        assertEquals("name falls back to `label`", "中文字幕", subs[1].name)
        assertEquals("no name: language-derived display name", "简体中文 (ASS)", subs[2].name)
        assertEquals("no lang/name: generic display name + derived format suffix", "外挂字幕 (TTML)", subs[3].name)
        assertNull("no lang stays null", subs[3].language)
        assertEquals("explicit format is kept as-is (lowercased)", "ttml", subs[3].format)
    }

    @Test fun noSubtitlesBehaviorUnchanged() {
        val v = video("""{"streams":[${stream()}]}""")
        val r = v.resolve(ep())
        assertTrue("no subtitles field -> empty list, nothing else changes", r.streams.single().subtitles.isEmpty())
        assertEquals("https://cdn.example.com/v.m3u8", r.streams.single().url)
    }

    @Test fun subtitleCapAtTwenty() {
        val items = (1..21).joinToString(",") {
            """{"url":"https://cdn.example.com/s$it.vtt","lang":"zh","format":"vtt"}"""
        }
        val v = video("""{"streams":[${stream()}],"subtitles":[$items]}""")
        val r = v.resolve(ep())
        assertEquals("at most MAX_SUBTITLES tracks are kept", 20, r.streams.single().subtitles.size)
    }

    @Test fun duplicateUrlsDedupedFirstWins() {
        val v = video("""{"streams":[${stream()}],
            "subtitles":[
              {"url":"https://cdn.example.com/a.vtt","lang":"zh","format":"vtt","name":"第一条"},
              {"url":"https://cdn.example.com/a.vtt","lang":"en","format":"vtt","name":"第二条"}]}""")
        val r = v.resolve(ep())
        val subs = r.streams.single().subtitles
        assertEquals(1, subs.size)
        assertEquals("first copy wins", "第一条", subs.single().name)
        assertEquals("zh", subs.single().language)
    }

    @Test fun mergedCapIsPerStreamAndStreamSpecificSubtitlesWin() {
        fun items(prefix: String) = (1..20).joinToString(",") {
            """{"url":"https://cdn.example.com/$prefix$it.vtt","lang":"zh","format":"vtt"}"""
        }
        val v = video("""{"streams":[{"url":"https://cdn.example.com/v.m3u8","subtitles":[${items("stream")}]}],"subtitles":[${items("global")}]}""")
        val subs = v.resolve(ep()).streams.single().subtitles
        assertEquals(20, subs.size)
        assertTrue(subs.all { it.url.contains("/stream") })
    }
}
