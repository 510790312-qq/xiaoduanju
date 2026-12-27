package app.iduanju.core.tvbox

import app.iduanju.core.util.ProviderException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class ParseChainTest {
    private val bodies = HashMap<String, String>()
    private val requests = CopyOnWriteArrayList<NetRequest>()
    private val sniffs = CopyOnWriteArrayList<SniffRequest>()
    private val cancelled = AtomicInteger()
    private var sniff: suspend (SniffRequest) -> SniffResult = { SniffResult("https://sniffed.example/v.m3u8", mapOf("Referer" to it.url)) }
    private var segmentGate: ((NetRequest) -> Int)? = null
    private val http = TVBoxHttp { r -> requests += r; Thread.sleep(if (r.url.contains("slow")) 300 else 0)
        val code = segmentGate?.invoke(r) ?: 200
        NetResponse(code, r.url, emptyMap(), (bodies.entries.firstOrNull { r.url.startsWith(it.key) }?.value ?: throw IOException("offline")).toByteArray()) }

    private fun config(json: String) = (TVBoxConfig.parse("""{"sites":[{"key":"a","type":1,"api":"https://a.example"}],$json}""", "") as ParsedConfig.Config).config
    private fun chain(json: String = "\"flags\":[]", jar: JarParsers? = null, preferred: String = "") = ParseChain(config(json), http, { sniffs += it; sniff(it) }, jar, false, preferred, 2000)
    private fun run(c: ParseChain, r: String, flag: String = "qq", click: String = "") = runBlocking { c.resolve(PlayerResult.parse(r), flag, click) }

    @Test fun directResultsAreNotTouched() {
        val c = chain(""""flags":["qq"],"parses":[{"name":"w","type":0,"url":"https://w.example/?u="}]""")
        assertEquals(listOf("" to "https://v.example/a.m3u8"), run(c, """{"parse":0,"url":"https://v.example/a.m3u8"}""").urls)
        assertEquals(listOf("" to "https://pre.example/?u=abc"), run(c, """{"parse":0,"playUrl":"https://pre.example/?u=","url":"abc"}""").urls)
        assertEquals("https://v.example/b.mp4", run(chain(), """{"parse":1,"url":"https://v.example/b.mp4"}""").urls.single().second)
        assertEquals("http://127.0.0.1:9978/proxy?do=x", run(chain(), """{"url":"http://127.0.0.1:9978/proxy?do=x"}""").urls.single().second)
        assertTrue(sniffs.isEmpty())
        run(chain(), """{"url":"https://page.example/play/1"}"""); assertEquals("https://page.example/play/1", sniffs.single().url) // a missing parse means "needs parsing"
        sniffs.clear(); run(chain(), """{"parse":1,"url":"http://127.0.0.1:9978/proxy?do=page"}"""); assertEquals(1, sniffs.size) // explicit: the proxied page is opened
        assertTrue(assertThrows(ProviderException::class.java) { run(c, """{"parse":0,"url":"magnet:?xt=1"}""") }.message!!.contains("P2P"))
        assertTrue(assertThrows(ProviderException::class.java) { run(c, """{"parse":0,"msg":"需要登录"}""") }.message!!.contains("需要登录"))
    }

    @Test fun playUrlPrefixesPickTheirParse() {
        bodies["https://p.example/?url=abc"] = """{"code":200,"url":"https://v.example/j.m3u8","User-Agent":"P","header":{"Referer":"https://r.example"}}"""
        val c = chain(""""parses":[{"name":"甲","type":1,"url":"https://p2.example/?url=","ext":{"header":{"X":"1"}}}]""")
        val j = run(c, """{"parse":0,"playUrl":"json:https://p.example/?url=","url":"abc"}""")
        assertEquals("https://v.example/j.m3u8", j.urls.single().second); assertEquals(mapOf("Referer" to "https://r.example", "User-Agent" to "P"), j.headers)
        bodies["https://p2.example/?url=abc"] = """{"data":{"url":"https://v.example/k.mp4"}}"""
        assertEquals("https://v.example/k.mp4", run(c, """{"playUrl":"parse:甲","url":"abc"}""").urls.single().second); assertEquals("1", requests.last().headers["X"])
        assertTrue(assertThrows(ProviderException::class.java) { run(c, """{"playUrl":"parse:没有","url":"abc"}""") }.message!!.contains("没有"))
    }

    @Test fun pagesAreSniffedWithRulesClickAndHeaders() {
        val c = chain(""""rules":[{"hosts":["page.example"],"regex":["\\.php\\?v="],"exclude":["ad\\."],"script":["document.x()"]}],"ads":["ad.example"]""")
        val r = run(c, """{"parse":1,"url":"https://page.example/1.html","header":{"User-Agent":"U"},"click":"a()"}""", "", "b()")
        // web-play fallback reopens the page exactly as sniffed: script headers + click scripts
        assertEquals("https://page.example/1.html", r.webPage)
        assertEquals("U", r.webHeaders["User-Agent"])
        assertEquals(listOf("a()", "b()", "document.x()"), r.webScripts)
        val s = sniffs.single()
        assertEquals("https://page.example/1.html", s.url); assertEquals("U", s.headers["User-Agent"]); assertEquals(listOf("a()", "b()", "document.x()"), s.scripts); assertEquals(listOf("ad.example"), s.ads)
        assertTrue(SniffRules.isVideo("https://cdn.example/x.php?v=1", s.url, s.rules)); assertEquals(false, SniffRules.isVideo("https://ad.example/ad.m3u8", s.url, s.rules)); assertEquals(false, SniffRules.isVideo("https://cdn.example/x.js", s.url, s.rules))
        assertTrue(SniffRules.isAd("x.ad.example", s.ads)); assertEquals(false, SniffRules.isAd("good.example", s.ads))
    }

    @Test fun flaggedAndJxResultsRaceAllParses() {
        bodies["https://slow.example/"] = """{"url":"https://v.example/slow.m3u8"}"""
        bodies["https://bad.example/"] = """{"code":404,"msg":"解析失败"}"""
        sniff = { try { awaitCancellation() } finally { cancelled.incrementAndGet() } }
        val parses = """"flags":["qq"],"parses":[{"name":"坏","type":1,"url":"https://bad.example/?u="},{"name":"慢","type":1,"url":"https://slow.example/?u="},{"name":"网","type":0,"url":"https://w.example/?u="},{"name":"超级","type":4,"url":""}]"""
        val t = System.currentTimeMillis()
        val r = run(chain(parses), """{"parse":1,"url":"https://v.qq.example/x.html"}""")
        assertEquals("https://v.example/slow.m3u8", r.urls.single().second); assertEquals("慢", r.via); assertTrue(System.currentTimeMillis() - t < 1500); assertEquals(1, cancelled.get())
        // the browser parse wins when it is faster
        sniff = { delay(20); SniffResult("https://v.example/web.mp4", emptyMap()) }
        assertEquals("https://v.example/web.mp4", run(chain(parses), """{"parse":0,"jx":1,"url":"https://v.qq.example/x.html"}""").urls.single().second)
        // not flagged: only the page itself is sniffed
        sniffs.clear(); run(chain(parses), """{"parse":1,"url":"https://v.other.example/x.html"}""", "other"); assertEquals("https://v.other.example/x.html", sniffs.single().url)
    }

    @Test fun parsesMayBeLimitedToFlagsAndAUserChoice() {
        bodies["https://one.example/"] = """{"url":"https://v.example/one.m3u8"}"""; bodies["https://two.example/"] = """{"url":"https://v.example/two.m3u8"}"""
        val parses = """"flags":["qq","iqiyi"],"parses":[{"name":"一","type":1,"url":"https://one.example/?u=","ext":{"flag":["iqiyi"]}},{"name":"二","type":1,"url":"https://two.example/?u=","ext":{"flag":["qq"]}}]"""
        assertEquals("https://v.example/two.m3u8", run(chain(parses), """{"parse":1,"url":"https://x.example/1.html"}""").urls.single().second)
        assertTrue(requests.none { it.url.startsWith("https://one.example") })
        assertEquals("https://v.example/one.m3u8", run(chain(parses, preferred = "一"), """{"parse":1,"url":"https://x.example/1.html"}""").urls.single().second)
        bodies.remove("https://one.example/")
        assertEquals("https://v.example/two.m3u8", run(chain(parses, preferred = "一"), """{"parse":1,"url":"https://x.example/1.html"}""").urls.single().second)
        bodies.clear()
        // all parses down: the play page itself is sniffed as the last resort
        assertEquals("https://sniffed.example/v.m3u8", run(chain(parses), """{"parse":1,"url":"https://x.example/1.html"}""").urls.single().second)
    }

    @Test fun jsonResultsThatStillNeedABrowserAreSniffed() {
        bodies["https://p.example/"] = """{"parse":1,"url":"https://player.example/?id=1","header":{"Referer":"https://p.example"}}"""
        val r = run(chain(""""parses":[{"name":"p","type":1,"url":"https://p.example/?u="}]"""), """{"jx":1,"url":"https://v.qq.example/x.html"}""")
        assertEquals("https://sniffed.example/v.m3u8", r.urls.single().second); assertEquals("https://player.example/?id=1", sniffs.single().url); assertEquals("https://p.example", sniffs.single().headers["Referer"])
    }

    @Test fun errorPlaceholdersNeverWinAndPageSniffIsTheLastResort() {
        // a failed parse carrying an error-video url must not beat a real result
        bodies["https://err.example/"] = """{"code":400,"msg":"仅支持其他平台","url":"https://v.example/error.mp4"}"""
        bodies["https://ok.example/"] = """{"code":200,"url":"https://v.example/real.m3u8"}"""
        val parses = """"parses":[{"name":"错","type":1,"url":"https://err.example/?u="},{"name":"对","type":1,"url":"https://ok.example/?u="}]"""
        assertEquals("https://v.example/real.m3u8", run(chain(parses), """{"jx":1,"url":"https://page.example/play/1"}""").urls.single().second)
        // every parse failed: sniff the play page itself
        bodies.remove("https://ok.example/")
        bodies["https://ok.example/"] = """{"code":-6,"msg":"无可用套餐","url":"https://v.example/error.mp4"}"""
        val r = run(chain(parses), """{"jx":1,"url":"https://page.example/play/1"}""")
        assertEquals("https://sniffed.example/v.m3u8", r.urls.single().second)
        assertEquals("https://page.example/play/1", sniffs.last().url)
        // sniffing fails too: the error names both stages
        sniff = { throw ProviderException.upstream("解析超时，没有嗅探到播放地址") }
        val e = assertThrows(ProviderException::class.java) { run(chain(parses), """{"jx":1,"url":"https://page.example/play/1"}""") }
        assertTrue(e.message!!.contains("所有解析") && e.message!!.contains("嗅探"))
    }

    @Test fun jarExtensionsReceiveTheOtherParses() {
        val calls = ArrayList<String>()
        val jar = object : JarParsers {
            override suspend fun json(key: String, jxs: LinkedHashMap<String, String>, url: String): JSONObject { calls += "json $key $jxs $url"; return JSONObject().put("url", "https://v.example/x.m3u8") }
            override suspend fun mix(key: String, name: String, flag: String, jxs: LinkedHashMap<String, HashMap<String, String>>, url: String): JSONObject { calls += "mix $key $name $flag ${jxs["一"]!!["type"]} $url"; return JSONObject().put("url", "https://v.example/y.m3u8") }
        }
        val parses = """"parses":[{"name":"一","type":1,"url":"https://one.example/?url=","ext":{"a":1}},{"name":"包","type":2,"url":"Demo"},{"name":"混","type":3,"url":"M"}]"""
        assertEquals("https://v.example/x.m3u8", run(chain(parses, jar, "包"), """{"jx":1,"url":"u"}""").urls.single().second)
        assertEquals("https://v.example/y.m3u8", run(chain(parses, jar, "混"), """{"jx":1,"url":"u"}""").urls.single().second)
        assertTrue(calls[0].startsWith("json Demo {一=https://one.example/?cat_ext=eyJhIjoxfQ==&url=}")); assertEquals("mix M 混 qq 1 u", calls[1])
        // preferred parse needs a jar this config does not have: sniff the page instead
        assertEquals("https://sniffed.example/v.m3u8", run(chain(""""parses":[{"name":"包","type":2,"url":"Demo"}]""", null, "包"), """{"jx":1,"url":"https://u.example/1"}""").urls.single().second)
    }

    @Test fun sniffHeadersFillBrowserGaps() {
        // browser request map without Referer/Cookie: spider headers and page address fill in
        val h = SniffHeaders.merge(mapOf("Origin" to "https://site.example"), mapOf("User-Agent" to "UA1", "Referer" to "https://site.example/"),
            "https://site.example/play/1", "a=b", "UA0")
        assertEquals(mapOf("Origin" to "https://site.example", "User-Agent" to "UA1", "Referer" to "https://site.example/", "Cookie" to "a=b"), h)
        // sent values win over requested ones; fallback UA when neither carries one
        val h2 = SniffHeaders.merge(mapOf("referer" to "https://sent.example/"), mapOf("Referer" to "https://site.example/"),
            "https://site.example/play/1", null, "UA0")
        assertEquals("https://sent.example/", h2["Referer"]); assertEquals("UA0", h2["User-Agent"])
        // no referer anywhere: the play page itself
        val h3 = SniffHeaders.merge(null, emptyMap(), "https://site.example/play/1", "", "UA0")
        assertEquals("https://site.example/play/1", h3["Referer"])
    }

    @Test fun segment403PicksBrowserFetchHeaders() {
        bodies["https://sniffed.example/v.m3u8"] = "#EXTM3U\nhttps://seg.example/0.ts\n"
        bodies["https://seg.example/0.ts"] = "ts"
        // segment CDN refuses the plain sniffed headers, accepts browser-fetch shape
        segmentGate = { r -> if (r.url.contains("seg.example") && r.headers["Sec-Fetch-Site"] == null) 403 else 200 }
        val r = run(chain(), "{\"parse\":1,\"url\":\"https://page.example/play/1\"}")
        // browser-automatic Sec-Fetch headers are filled before probing, so the plain
        // enriched shape already passes; Origin only joins via the 403 variants
        assertEquals("cross-site", r.headers["Sec-Fetch-Site"])
        assertEquals("empty", r.headers["Sec-Fetch-Dest"])
        // healthy segment: no variant probing; browser-automatic headers filled, diag + web page carried
        segmentGate = null; requests.clear()
        val ok = run(chain(), "{\"parse\":1,\"url\":\"https://page.example/play/1\"}")
        assertEquals("https://page.example/play/1", ok.headers["Referer"])
        assertEquals("empty", ok.headers["Sec-Fetch-Dest"]); assertEquals("cors", ok.headers["Sec-Fetch-Mode"])
        assertTrue(ok.headers["X-Idj-Diag"]!!.contains("探测通过"))
        assertEquals("https://page.example/play/1", ok.webPage)
        assertEquals(1, requests.count { it.url.contains("seg.example") })
        // variants drop cookie/referer progressively and end with a Chrome UA shape
        val v = SegmentHeaders.variants(mapOf("User-Agent" to "UA1", "Referer" to "https://site.example/", "Cookie" to "a=b"),
            "https://site.example/play/1", "https://seg.example/0.ts")
        assertTrue(v[0].containsKey("Cookie")); assertTrue(!v[1].containsKey("Cookie"))
        assertEquals("https://site.example", v[0]["Origin"])
        assertTrue(!v[2].containsKey("Referer")); assertTrue(v[3]["User-Agent"]!!.contains("Chrome"))
    }

    @Test fun sniffDiagAlwaysCarriedEvenWhenProbeCannotTell() {
        // playlist fetch fails in the probe: candidate is accepted, but the diag must still
        // reach the player so a later 403 card shows probe outcome + in-page segment counts
        sniff = { SniffResult("https://sniffed.example/v.m3u8", mapOf("Referer" to it.url), diag = "清单候选1·拒0·页内分片7·页内403 0") }
        val r = run(chain(), "{\"parse\":1,\"url\":\"https://page.example/play/1\"}")
        val diag = r.headers["X-Idj-Diag"]!!
        assertTrue(diag.contains("页内分片7") && diag.contains("页内403 0"))
        assertEquals("https://page.example/play/1", r.webPage)
        // direct (non-sniffed) results never offer web play
        val direct = run(chain(), "{\"parse\":0,\"url\":\"https://v.example/a.m3u8\"}")
        assertEquals("", direct.webPage)
        assertTrue(direct.headers.keys.none { it.equals("x-idj-diag", true) })
    }

    @Test fun segment403EverywhereRejectsCandidateForNodeSwitch() {
        bodies["https://bad.example/v.m3u8"] = "#EXTM3U\nhttps://seg.example/0.ts\n"
        bodies["https://good.example/v.m3u8"] = "#EXTM3U\nhttps://seg2.example/0.ts\n"
        bodies["https://seg.example/0.ts"] = "ts"; bodies["https://seg2.example/0.ts"] = "ts"
        segmentGate = { r -> if (r.url.contains("seg.example")) 403 else 200 }
        val offered = ArrayList<String>()
        // the browser offers the refused playlist first; rejection keeps it playing and the
        // site's node switch produces a second playlist whose segments pass
        sniff = { req ->
            val first = SniffResult("https://bad.example/v.m3u8", mapOf("Referer" to req.url))
            offered += first.url
            if (req.verify?.invoke(first) != null) first else SniffResult("https://good.example/v.m3u8", mapOf("Referer" to req.url)).also {
                offered += it.url; req.verify?.invoke(it)
            }
        }
        val r = run(chain(), "{\"parse\":1,\"url\":\"https://page.example/play/1\"}")
        assertEquals("https://good.example/v.m3u8", r.urls.single().second)
        assertEquals(listOf("https://bad.example/v.m3u8", "https://good.example/v.m3u8"), offered)
        assertEquals("https://page.example/play/1", r.headers["Referer"])
        assertTrue(r.headers["X-Idj-Diag"]!!.contains("探测通过"))
        // no better node appears: the refused address still reaches the player (stack ladder)
        sniff = { req -> SniffResult("https://bad.example/v.m3u8", mapOf("Referer" to req.url)).also { req.verify?.invoke(it) } }
        val last = run(chain(), "{\"parse\":1,\"url\":\"https://page.example/play/1\"}")
        assertEquals("https://bad.example/v.m3u8", last.urls.single().second)
        assertEquals("cross-site", last.headers["Sec-Fetch-Site"])
        assertTrue(last.headers["X-Idj-Diag"]!!.contains("探测分片403"))
        assertEquals("https://page.example/play/1", last.webPage)
    }

    @Test fun webParseSniffKeepsEpisodePageForWebPlay() {
        // a type-0 browser parse sniffs the parse-service page; web play must reopen the
        // episode's own play page with the spider headers, not the dead parse page
        val parses = """"flags":["qq"],"parses":[{"name":"网","type":0,"url":"https://jiexi.example/?u="}]"""
        val r = run(chain(parses), """{"parse":1,"url":"https://page.example/play/1","header":{"User-Agent":"U"}}""")
        assertEquals("https://jiexi.example/?u=https://page.example/play/1", sniffs.single().url)
        assertEquals("https://page.example/play/1", r.webPage)
        assertEquals("U", r.webHeaders["User-Agent"])
    }
}
