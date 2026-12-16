package app.iduanju.plugin

import app.iduanju.core.hongguo.HGEpisode
import app.iduanju.core.plugin.PluginBundle
import app.iduanju.core.plugin.PluginEngine
import app.iduanju.core.plugin.PluginException
import app.iduanju.core.plugin.PluginHost
import app.iduanju.core.plugin.PluginInstance
import app.iduanju.core.plugin.PluginManifest
import app.iduanju.core.plugin.PluginType
import app.iduanju.core.plugin.PluginVideo
import app.iduanju.data.WatchProgress
import app.iduanju.ui.tv.shouldResumeAt
import app.iduanju.ui.tv.tvResumeTarget
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class PluginLiveSupportTest {

    private class FakePluginEngine(
        private val exports: Set<String>,
        private val handler: (fn: String, arg: JSONObject) -> Any?,
    ) : PluginEngine {
        val calls = mutableListOf<Pair<String, JSONObject>>()
        private var state = ""
        private var result = ""

        override fun install(hostRaw: (String, String) -> String?) = Unit

        override fun eval(src: String, name: String): Any? = when (name) {
            "prelude.js", "main.js" -> null
            "has.js" -> {
                val fn = JSONArray("[" + src.removePrefix("__idjHas(").removeSuffix(")") + "]").getString(0)
                fn in exports
            }
            "call.js" -> {
                val args = JSONArray("[" + src.removePrefix("__idjCall(").removeSuffix(")") + "]")
                val fn = args.getString(0)
                val arg = JSONObject(args.getString(1))
                calls += fn to arg
                if (fn !in exports) {
                    state = "error"
                    result = JSONObject().put("code", "E_UNSUPPORTED").put("message", "插件未实现 $fn").toString()
                } else {
                    try {
                        val v = handler(fn, arg)
                        state = "ok"
                        result = when (v) {
                            null -> "null"
                            is JSONObject, is JSONArray -> v.toString()
                            else -> JSONObject.quote(v.toString())
                        }
                    } catch (e: PluginException) {
                        state = "error"
                        result = e.json()
                    }
                }
                null
            }
            "st.js" -> state
            "r.js" -> result
            else -> null
        }

        override fun close() = Unit
    }

    private fun liveVideo(
        capabilities: List<String>,
        exports: Set<String>,
        handler: (fn: String, arg: JSONObject) -> Any?,
    ): Pair<PluginVideo, FakePluginEngine> {
        val manifest = JSONObject()
            .put("schema", 1)
            .put("id", "com.idj.hope.tvlive")
            .put("name", "电视直播")
            .put("version", "1.0.356")
            .put("author", JSONObject().put("name", "test"))
            .put("type", "live")
            .put("adult", false)
            .put("minAppVersion", "1.0")
            .put("entry", "main.js")
            .put(
                "permissions",
                JSONObject()
                    .put("http", JSONArray(listOf("*.example.com")))
                    .put("media", JSONArray(listOf("*.example.com"))),
            )
            .put("capabilities", JSONArray(capabilities))
        val bundleJson = JSONObject()
            .put("manifest", manifest)
            .put("files", JSONObject().put("main.js", "export default { play() {} }"))
            .toString()
        val bundle = PluginBundle.parse(bundleJson)
        assertEquals(PluginType.live, bundle.manifest.type)
        assertEquals(emptyList<String>(), bundle.manifest.problems())
        val host = PluginHost(bundle.manifest, Files.createTempDirectory("live-plg").toFile()).apply {
            // Skip real DNS lookup during offline unit tests.
            fixture = { _, _ -> null }
        }
        val engine = FakePluginEngine(exports, handler)
        val instance = PluginInstance(bundle, host) { engine }
        return PluginVideo(instance) to engine
    }

    @Test
    fun pluginTypeClassificationIncludesLiveForPlayableAndExcludesLiveFromVod() {
        assertTrue(PluginStore.isPlayableVideoType("live"))
        assertTrue(PluginStore.isPlayableVideoType("video"))
        assertTrue(PluginStore.isPlayableVideoType("shortdrama"))
        assertFalse(PluginStore.isPlayableVideoType("comic"))
        assertFalse(PluginStore.isPlayableVideoType("novel"))
        assertFalse(PluginStore.isPlayableVideoType("music"))
        assertFalse(PluginStore.isPlayableVideoType(""))

        assertFalse(PluginStore.isVodType("live"))
        assertTrue(PluginStore.isVodType("video"))
        assertTrue(PluginStore.isVodType("shortdrama"))
        assertFalse(PluginStore.isVodType("comic"))
        assertFalse(PluginStore.isVodType("novel"))
        assertFalse(PluginStore.isVodType("music"))
    }

    @Test
    fun livePluginWithoutDetailCapabilitySynthesizesPlayableDetailAndResolvesStream() {
        val (video, engine) = liveVideo(
            capabilities = listOf("home", "category", "search", "play"),
            exports = setOf("home", "play"),
        ) { fn, arg ->
            when (fn) {
                "home" -> JSONObject()
                    .put("categories", JSONArray().put(JSONObject().put("id", "cctv").put("name", "央视")))
                    .put(
                        "items",
                        JSONArray().put(
                            JSONObject()
                                .put("id", "cctv1")
                                .put("title", "CCTV-1 综合")
                                .put("cover", "https://cdn.example.com/cctv1.png")
                                .put("remarks", "高清直播"),
                        ),
                    )
                "play" -> {
                    assertEquals("cctv1", arg.getString("id"))
                    assertEquals("cctv1", arg.getString("episodeId"))
                    JSONObject().put(
                        "streams",
                        JSONArray().put(
                            JSONObject()
                                .put("name", "主线路")
                                .put("url", "https://stream.example.com/live/cctv1.m3u8")
                                .put("format", "hls"),
                        ),
                    )
                }
                else -> throw AssertionError("unexpected call: $fn")
            }
        }
        try {
            val page = video.list("", 1)
            assertEquals(1, page.items.size)
            val channel = page.items.first()
            assertTrue(channel.isLive)
            assertEquals("CCTV-1 综合", channel.title)

            // Detail synthesis by seriesId (cached from list) and by HGSeries never calls detail() on JS engine.
            val detail = video.detail(channel.seriesId)
            assertTrue(detail.isLive)
            assertEquals("CCTV-1 综合", detail.title)
            assertEquals("https://cdn.example.com/cctv1.png", detail.cover)
            assertEquals("直播", detail.episodeLabel)
            assertEquals(1, detail.episodes.size)
            assertEquals("CCTV-1 综合", detail.episodes.first().title)
            assertTrue(engine.calls.none { it.first == "detail" })

            // Resolving the synthesized episode invokes play({ id, episodeId }).
            val resolved = video.resolve(detail.episodes.first())
            assertEquals("https://stream.example.com/live/cctv1.m3u8", resolved.url)
            assertEquals("主线路", resolved.streams.first().quality)

            // Defensive fallback: an episode whose vid is the raw seriesId also resolves cleanly.
            val fallbackResolved = video.resolve(HGEpisode(1, channel.seriesId, title = channel.title))
            assertEquals("https://stream.example.com/live/cctv1.m3u8", fallbackResolved.url)
        } finally {
            video.inst.close()
        }
    }

    @Test
    fun livePluginWithEmptyDetailSynthesizesPlayableEpisodeAndKeepsLiveFlag() {
        val (video, engine) = liveVideo(
            capabilities = listOf("home", "detail", "play"),
            exports = setOf("home", "detail", "play"),
        ) { fn, _ ->
            when (fn) {
                "home" -> JSONObject().put(
                    "items",
                    JSONArray().put(
                        JSONObject()
                            .put("id", "hnws")
                            .put("title", "湖南卫视")
                            .put("cover", "https://cdn.example.com/hnws.png"),
                    ),
                )
                "detail" -> JSONObject()
                    .put("title", "湖南卫视 HD")
                    .put("desc", "24小时实时信号")
                    .put("lines", JSONArray())
                "play" -> JSONObject().put(
                    "streams",
                    JSONArray().put(
                        JSONObject()
                            .put("name", "线路 1")
                            .put("url", "https://stream.example.com/live/hnws.m3u8")
                            .put("format", "hls"),
                    ),
                )
                else -> JSONObject()
            }
        }
        try {
            val channel = video.list("", 1).items.first()
            val detail = video.detail(channel)
            assertTrue(engine.calls.any { it.first == "detail" })
            assertTrue(detail.isLive)
            assertEquals("湖南卫视 HD", detail.title)
            assertEquals("https://cdn.example.com/hnws.png", detail.cover)
            assertEquals("24小时实时信号", detail.desc)
            assertEquals(1, detail.episodes.size)
            assertEquals("湖南卫视 HD", detail.episodes.first().title)

            val resolved = video.resolve(detail.episodes.first())
            assertEquals("https://stream.example.com/live/hnws.m3u8", resolved.url)
        } finally {
            video.inst.close()
        }
    }

    @Test
    fun livePluginWithChannelListDetailPreservesAllChannelsAndSetsLiveFlag() {
        val (video, _) = liveVideo(
            capabilities = listOf("home", "detail", "play"),
            exports = setOf("detail", "play"),
        ) { fn, _ ->
            when (fn) {
                "detail" -> JSONObject()
                    .put("title", "央视频道")
                    .put(
                        "lines",
                        JSONArray().put(
                            JSONObject()
                                .put("name", "央视")
                                .put(
                                    "episodes",
                                    JSONArray()
                                        .put(JSONObject().put("id", "c1").put("name", "CCTV-1"))
                                        .put(JSONObject().put("id", "c2").put("name", "CCTV-2")),
                                ),
                        ),
                    )
                else -> JSONObject()
            }
        }
        try {
            val sid = PluginVideo.sid("com.idj.hope.tvlive", "group-cctv")
            val detail = video.detail(sid)
            assertTrue(detail.isLive)
            assertEquals(2, detail.episodes.size)
            assertEquals("共2个频道", detail.episodeLabel)
            assertEquals(listOf("CCTV-1", "CCTV-2"), detail.episodes.map { it.title })
        } finally {
            video.inst.close()
        }
    }

    @Test
    fun liveWatchProgressIsDetectedAndNeverResumesAtTimestamp() {
        val liveProgress = WatchProgress(
            seriesId = PluginVideo.sid("com.idj.hope.tvlive", "cctv1"),
            title = "CCTV-1 综合",
            cover = "",
            episodeIndex = 0,
            episodeNumber = 1,
            seconds = 0.0,
            duration = 0.0,
            updatedAt = 1_765_000_000_000L,
            episodeTitle = "CCTV-1 综合",
            episodeGroup = "央视",
        )
        assertTrue(liveProgress.isLive)
        assertEquals("直播 · CCTV-1 综合", liveProgress.resumeLabel)
        assertFalse(shouldResumeAt(liveProgress, 1))
        assertEquals("观看直播", tvResumeTarget(liveProgress.seriesId, 1, liveProgress).label)

        val vodProgress = WatchProgress(
            seriesId = PluginVideo.sid("com.example.drama", "d1"),
            title = "短剧A",
            cover = "",
            episodeIndex = 2,
            episodeNumber = 3,
            seconds = 25.0,
            duration = 120.0,
            updatedAt = 1_765_000_000_000L,
        )
        assertFalse(vodProgress.isLive)
        assertEquals("看到第3集", vodProgress.resumeLabel)
        assertTrue(shouldResumeAt(vodProgress, 3))
    }
}
