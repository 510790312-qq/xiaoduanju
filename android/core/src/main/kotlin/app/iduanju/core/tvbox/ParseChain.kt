package app.iduanju.core.tvbox

import app.iduanju.core.hongguo.HGSubtitle
import app.iduanju.core.util.Bytes
import app.iduanju.core.util.J
import app.iduanju.core.util.ProviderException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** Normalised `playerContent` result. */
data class PlayerResult(
    val parse: Int, val jx: Int, val urls: List<Pair<String, String>>, val headers: Map<String, String>, val playUrl: String,
    val subs: List<HGSubtitle>, val danmaku: String, val format: String = "", val click: String = "", val flag: String = "", val message: String = "",
    /** The result said `parse` itself (both TVBox lineages treat a missing one as "needs parsing"). */
    val parseGiven: Boolean = true,
) {
    companion object {
        fun parse(text: String): PlayerResult = fromJSON(LenientJson.objectOrNull(text) ?: throw ProviderException.upstream("站点没有返回播放信息"))

        fun fromJSON(o: JSONObject): PlayerResult = PlayerResult(
            if (o.has("parse") && !o.isNull("parse")) J.int(o.opt("parse")) else 1, J.int(o.opt("jx")), urls(o.opt("url")).ifEmpty { urls(o.opt("urls")) },
            TVBoxConfig.headerMap(o.opt("header")).ifEmpty { TVBoxConfig.headerMap(o.opt("headers")) }, J.str(o.opt("playUrl")).trim(),
            J.arr(o.opt("subs")).mapNotNull { s -> (s as? JSONObject)?.let { HGSubtitle(J.str(it.opt("name")).ifEmpty { "字幕" }, J.str(it.opt("url")), J.str(it.opt("lang")).ifEmpty { null }, J.str(it.opt("format")).ifEmpty { null }) } }
                .filter { it.url.isNotEmpty() }.ifEmpty { J.str(o.opt("subt")).takeIf { it.contains("://") }?.let { listOf(HGSubtitle("字幕", it)) } ?: emptyList() },
            danmaku(o.opt("danmaku")), J.str(o.opt("format")).let { if (it.isEmpty()) "" else LiveParser.mime(it) }, J.str(o.opt("click")), J.str(o.opt("flag")),
            J.firstNonEmpty(J.str(o.opt("msg")), J.str(o.opt("error"))), o.has("parse") && !o.isNull("parse"),
        )

        /** `"url"`, `["name", "url", …]`, the same as JSON text, or `{"values":[{"n","v"}]}`. */
        private fun urls(v: Any?): List<Pair<String, String>> = when (v) {
            is JSONArray -> {
                val a = J.arr(v)
                when {
                    a.all { it is JSONObject } -> a.mapNotNull { e -> (e as? JSONObject)?.let { J.firstNonEmpty(J.str(it.opt("n")), J.str(it.opt("name"))) to J.firstNonEmpty(J.str(it.opt("v")), J.str(it.opt("url"))) } }
                    a.size == 1 -> listOf("" to J.str(a[0]))
                    else -> a.map { J.str(it) }.chunked(2).filter { it.size == 2 }.map { it[0] to it[1] }
                }.filter { it.second.isNotBlank() }
            }
            is JSONObject -> urls(v.optJSONArray("values")).ifEmpty { urls(J.str(v.opt("url"))) }
            is String -> { val t = v.trim(); if (t.startsWith("[")) LenientJson.arrayOrNull(t)?.let { urls(it) }?.ifEmpty { null } ?: listOf("" to t) else if (t.isEmpty()) emptyList() else listOf("" to t) }
            else -> emptyList()
        }

        private fun danmaku(v: Any?): String = when (v) {
            is String -> v.trim()
            is JSONArray -> J.arr(v).firstNotNullOfOrNull { e -> (if (e is JSONObject) J.str(e.opt("url")) else J.str(e)).ifEmpty { null } }.orEmpty()
            is JSONObject -> J.str(v.opt("url"))
            else -> ""
        }
    }
}

data class SniffRequest(
    val url: String, val headers: Map<String, String>, val scripts: List<String>, val rules: List<TVBoxRule>, val ads: List<String>,
    val allowPrivate: Boolean, val timeoutMs: Long = 15_000,
    /** Spider-side check (`manualVideoCheck` sites); null = the built-in rule. */
    val isVideo: (suspend (String) -> Boolean)? = null,
    /**
     * Candidate check before the browser is torn down: returns the headers to play with, or
     * null to reject this address and keep the page playing (muted) for [recoveryMs] so the
     * site's own player can switch CDN node and request a fresh playlist. Null = accept the
     * first address at once, as before.
     */
    val verify: (suspend (SniffResult) -> Map<String, String>?)? = null,
    val recoveryMs: Long = 15_000,
)

data class SniffResult(val url: String, val headers: Map<String, String>, val diag: String = "")

/**
 * Headers the player must replay for a sniffed address. The browser's request-header map omits
 * Referer/Cookie (and a page can suppress Referer entirely), so the spider's own headers and the
 * page address fill the gaps; segment CDNs commonly 403 a request that arrives without them.
 */
object SniffHeaders {
    private val keep = listOf("user-agent", "referer", "origin", "cookie", "accept", "accept-language",
        "sec-fetch-site", "sec-fetch-mode", "sec-fetch-dest", "sec-ch-ua", "sec-ch-ua-mobile", "sec-ch-ua-platform")

    fun merge(sent: Map<String, String>?, requested: Map<String, String>, page: String, cookie: String?, fallbackUa: String): Map<String, String> {
        val h = LinkedHashMap<String, String>()
        sent?.forEach { (k, v) -> if (keep.any { it.equals(k, true) } && v.isNotEmpty()) h[TVBoxUrl.headerName(k)] = v }
        requested.forEach { (k, v) ->
            if (v.isNotEmpty() && keep.any { it.equals(k, true) }) h.putIfAbsent(TVBoxUrl.headerName(k), v)
        }
        if ("User-Agent" !in h) h["User-Agent"] = fallbackUa
        if ("Referer" !in h && TVBoxUrl.isHttp(page)) h["Referer"] = page
        if (!cookie.isNullOrEmpty()) h["Cookie"] = cookie
        return h
    }
}

/** Hidden browser that watches a page's requests for a media address. */
fun interface Sniffer { suspend fun sniff(r: SniffRequest): SniffResult }

object SniffRules {
    /** Looked at for every request of a page: a pattern is compiled once (null = not a regular expression). */
    private val compiled = object : LinkedHashMap<String, Regex?>(64, 0.75f, true) { override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Regex?>) = size > 2000 }
    private fun regex(p: String): Regex? = synchronized(compiled) { if (p in compiled) compiled[p] else runCatching { Regex(p) }.getOrNull().also { compiled[p] = it } }

    fun rulesFor(host: String, rules: List<TVBoxRule>): List<TVBoxRule> = rules.filter { it.matches(host.lowercase()) }

    /** [page] decides which rules apply, [u] is the request being looked at. */
    fun isVideo(u: String, page: String, rules: List<TVBoxRule>): Boolean {
        if (!TVBoxUrl.isHttp(u) && !TVBoxUrl.isVideo(u)) return false
        val mine = (rulesFor(TVBoxUrl.host(u), rules) + rulesFor(TVBoxUrl.host(page), rules)).distinct()
        if (mine.any { r -> r.exclude.any { hit(u, it) } }) return false
        // several regexes of one old-style rule must all match; new-style rules list alternatives
        if (mine.any { r -> r.regex.any { hit(u, it) } }) return true
        return TVBoxUrl.isVideo(u)
    }

    private fun hit(u: String, pattern: String) = u.contains(pattern) || runCatching { regex(pattern)?.containsMatchIn(u) }.getOrNull() == true

    fun isAd(host: String, ads: List<String>): Boolean = ads.any { a -> a.isNotEmpty() && (host == a || host.endsWith(".$a") || (a.length > 4 && host.contains(a)) || runCatching { regex(a)?.matches(host) }.getOrNull() == true) }
}

/** `com.github.catvod.parser.Json* / Mix*` of the config's jar. */
interface JarParsers {
    suspend fun json(key: String, jxs: LinkedHashMap<String, String>, url: String): JSONObject?
    suspend fun mix(key: String, name: String, flag: String, jxs: LinkedHashMap<String, HashMap<String, String>>, url: String): JSONObject?
}

data class ParsedVideo(
    val urls: List<Pair<String, String>>, val headers: Map<String, String>, val via: String = "",
    /** Play page the address was sniffed from (empty for direct/JSON results): the web-play fallback opens it. */
    val webPage: String = "",
    /** Config ad hosts, reused to block ads/popups in web play. */
    val webAds: List<String> = emptyList(),
    /** Script headers for loading the play page itself (segment headers must not be reused there). */
    val webHeaders: Map<String, String> = emptyMap(),
    /** Config click scripts the sniffer ran on the play page; web play runs them too. */
    val webScripts: List<String> = emptyList(),
)


/** Browser-fetch header shapes for segment CDNs that refuse the player's plain header set. */
object SegmentHeaders {
    fun variants(headers: Map<String, String>, page: String, segment: String): List<Map<String, String>> {
        val origin = originOf(page)
        val site = if (TVBoxUrl.host(page) == TVBoxUrl.host(segment)) "same-site" else "cross-site"
        fun browser(base: Map<String, String>): LinkedHashMap<String, String> {
            val h = LinkedHashMap(base)
            if (origin != null) h.putIfAbsent("Origin", origin)
            h.putIfAbsent("Accept", "*/*")
            h.putIfAbsent("Accept-Language", "zh-CN,zh;q=0.9")
            h["Sec-Fetch-Site"] = site; h["Sec-Fetch-Mode"] = "cors"; h["Sec-Fetch-Dest"] = "empty"
            return h
        }
        val noCookie = headers.filterKeys { !it.equals("cookie", true) }
        val bare = noCookie.filterKeys { !it.equals("referer", true) }
        val chromeUa = LinkedHashMap(browser(bare)).apply {
            this["User-Agent"] = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
            if (page.isNotEmpty()) this["Referer"] = page
        }
        return listOf(browser(headers), browser(noCookie), browser(bare), chromeUa).distinct()
    }

    /**
     * Browser-automatic fetch headers the WebView request map never exposes (Sec-Fetch-*) and
     * neither OkHttp nor Cronet adds on its own: a sniffed stream replayed without them does
     * not look like the browser fetch that found it. Fill only what is missing; Origin stays
     * out (the 403 variants add it) so healthy streams change as little as possible.
     */
    fun browserDefaults(headers: Map<String, String>, page: String, target: String): Map<String, String> {
        val h = LinkedHashMap(headers)
        fun put(name: String, value: String) { if (h.keys.none { it.equals(name, true) }) h[name] = value }
        put("Accept", "*/*")
        put("Accept-Language", "zh-CN,zh;q=0.9")
        put("Sec-Fetch-Site", if (TVBoxUrl.host(page) == TVBoxUrl.host(target)) "same-site" else "cross-site")
        put("Sec-Fetch-Mode", "cors")
        put("Sec-Fetch-Dest", "empty")
        return h
    }

    private fun originOf(page: String): String? {
        val host = TVBoxUrl.host(page)
        if (host.isEmpty() || !TVBoxUrl.isHttp(page)) return null
        return page.substringBefore("://") + "://" + host
    }
}

/** Contract §3 "播放解析": what still has to happen between `playerContent` and a playable address. */
class ParseChain(
    private val config: TVBoxConfig, private val http: TVBoxHttp, private val sniffer: Sniffer, private val jar: JarParsers?,
    private val allowPrivate: Boolean, private val preferred: String = "", private val timeoutMs: Long = 15_000,
) {
    /** [manual] = the spider asked to judge sniffed requests itself. */
    suspend fun resolve(r: PlayerResult, flag: String, click: String = "", manual: (suspend (String) -> Boolean)? = null): ParsedVideo {
        val first = r.urls.firstOrNull()?.second ?: throw ProviderException.upstream(r.message.ifEmpty { "站点没有返回播放地址" })
        TVBoxUrl.p2p(first)?.let { throw ProviderException.unsupported("$it 链接需要 P2P 内核，暂不支持") }
        val scripts = listOf(r.click, click).filter { it.isNotBlank() }
        val ctx = Ctx(r.headers, flag.ifEmpty { r.flag }, scripts, manual, first)
        val named = r.playUrl.startsWith("json:") || r.playUrl.startsWith("parse:")
        val flagged = r.playUrl.isEmpty() && flag.isNotEmpty() && config.flags.any { it.equals(flag, true) }
        return when {
            named && r.playUrl.startsWith("json:") -> json(TVBoxParse("json", 1, r.playUrl.substring(5)), first, ctx)
            named -> {
                val name = r.playUrl.substring(6)
                run(config.parses.firstOrNull { it.name == name } ?: throw ProviderException.unsupported("配置里没有名为「$name」的解析"), first, ctx)
            }
            r.jx == 1 -> parses(first, ctx)
            r.parse == 0 -> ParsedVideo(r.urls.map { (n, u) -> n to r.playUrl + u }, r.headers)
            flagged -> parses(first, ctx)
            r.playUrl.isEmpty() && (TVBoxUrl.isVideo(TVBoxUrl.vod(first).url) || (!r.parseGiven && ownProxy(first))) -> ParsedVideo(r.urls, r.headers)
            else -> sniff(r.playUrl + first, r.headers, ctx)
        }
    }

    /** A stream of the app's own proxy: only an explicit `parse=1` sends it through the browser. */
    private fun ownProxy(u: String) = u.startsWith("proxy://") || u.startsWith("http://127.0.0.1:") && u.contains("/proxy?")

    private class Ctx(val headers: Map<String, String>, val flag: String, val scripts: List<String>, val manual: (suspend (String) -> Boolean)?, val origin: String = "")

    /** Parse entries for a flag: the ones that name it, else the ones that name none, else all. */
    private fun candidates(type: Int, flag: String): List<TVBoxParse> {
        val all = config.parses.filter { it.type == type }
        return all.filter { p -> p.flags.any { it.equals(flag, true) } }.ifEmpty { all.filter { it.flags.isEmpty() } }.ifEmpty { all }
    }

    private suspend fun parses(url: String, ctx: Ctx): ParsedVideo {
        if (config.parses.isEmpty()) return sniff(url, ctx.headers, ctx)
        try {
            config.parses.firstOrNull { preferred.isNotEmpty() && it.name == preferred }?.let { p ->
                try { return run(p, url, ctx) } catch (e: CancellationException) { throw e } catch (e: Exception) { if (config.parses.size == 1) throw e }
            }
            return superParse(url, ctx)
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            // Every parse failed (dead keys, expired plans, error placeholders): the address
            // itself is usually the site's own play page, so sniff it before giving up.
            if (!TVBoxUrl.isHttp(url)) throw e
            try { return sniff(url, ctx.headers, ctx) } catch (s: CancellationException) { throw s } catch (s: Exception) {
                throw ProviderException.upstream("所有解析都没有返回播放地址，网页嗅探也未找到（${SpiderErrors.text(e)}）")
            }
        }
    }

    private suspend fun run(p: TVBoxParse, url: String, ctx: Ctx): ParsedVideo = when (p.type) {
        0 -> sniff(p.url + url, p.headers.ifEmpty { ctx.headers }, ctx, p.name)
        1 -> json(p, url, ctx)
        2 -> ext(p.name, ctx) { needJar().json(p.url, LinkedHashMap<String, String>().apply { config.parses.filter { it.type == 1 }.forEach { put(it.name, extUrl(it)) } }, url) }
        3 -> ext(p.name, ctx) {
            needJar().mix(p.url, p.name, ctx.flag, LinkedHashMap<String, HashMap<String, String>>().apply {
                config.parses.forEach { put(it.name, hashMapOf("type" to it.type.toString(), "ext" to it.ext, "url" to it.url)) }
            }, url)
        }
        4 -> superParse(url, ctx)
        else -> throw ProviderException.unsupported("不支持的解析类型 ${p.type}")
    }

    private fun needJar() = jar ?: throw ProviderException.unsupported("这个解析依赖 JAR，当前配置未信任或没有 JAR")

    /** JSON parses receive their own options as `cat_ext` (CatVod convention). */
    private fun extUrl(p: TVBoxParse): String {
        val i = p.url.indexOf('?')
        return if (p.ext.isEmpty() || i < 0) p.url else p.url.substring(0, i + 1) + "cat_ext=" + Bytes.b64(p.ext.toByteArray()).replace('+', '-').replace('/', '_') + "&" + p.url.substring(i + 1)
    }

    private suspend fun json(p: TVBoxParse, url: String, ctx: Ctx): ParsedVideo {
        val r = http.fetch(NetRequest(p.url + url, headers = p.headers, timeoutMs = timeoutMs))
        if (!r.ok) throw ProviderException.upstream("解析「${p.name}」HTTP ${r.code}")
        val o = LenientJson.objectOrNull(r.text()) ?: throw ProviderException.upstream("解析「${p.name}」没有返回 JSON")
        return result(o, p.name, ctx)
    }

    private suspend fun ext(name: String, ctx: Ctx, call: suspend () -> JSONObject?): ParsedVideo = result(call() ?: throw ProviderException.upstream("解析「$name」没有结果"), name, ctx)

    private suspend fun result(root: JSONObject, name: String, ctx: Ctx): ParsedVideo {
        val o = root.optJSONObject("data")?.takeIf { it.has("url") } ?: root
        // Failed parses often still carry a `url` — an error/promo placeholder video.
        // An explicit error code (or success=0) means that address must not win the race.
        val code = listOf(o, root).firstNotNullOfOrNull { x -> J.str(x.opt("code")).trim().toIntOrNull() }
        val success = listOf(o, root).firstNotNullOfOrNull { x -> if (x.has("success")) J.str(x.opt("success")).trim() else null }
        if ((code != null && (code < 0 || code >= 400)) || success == "0" || success.equals("false", true)) {
            val msg = listOf(o, root).firstNotNullOfOrNull { x -> J.firstNonEmpty(J.str(x.opt("msg")), J.str(x.opt("message")), J.str(x.opt("error"))).ifEmpty { null } }.orEmpty()
            throw ProviderException.upstream("解析「$name」失败" + (if (msg.isEmpty()) "" else "：$msg"))
        }
        val r = PlayerResult.fromJSON(o)
        val url = r.urls.firstOrNull()?.second.orEmpty()
        val headers = LinkedHashMap(r.headers)
        for (k in o.keys()) if (k.equals("user-agent", true) || k.equals("referer", true) || k.equals("ua", true)) J.str(o.opt(k)).takeIf { it.isNotEmpty() }?.let { headers[TVBoxUrl.headerName(k)] = it }
        if (!TVBoxUrl.isHttp(url) && !TVBoxUrl.isVideo(url) && !url.startsWith("proxy://")) throw ProviderException.upstream("解析「$name」没有给出播放地址" + (if (r.message.isEmpty()) "" else "：${r.message}"))
        if ((J.int(o.opt("parse")) == 1 || r.jx == 1) && !TVBoxUrl.isVideo(url)) return sniff(url, headers, ctx, name)
        return ParsedVideo(r.urls, headers, name)
    }

    private suspend fun sniff(url: String, headers: Map<String, String>, ctx: Ctx, via: String = ""): ParsedVideo {
        if (!TVBoxUrl.isHttp(url)) throw ProviderException.unsupported("无法解析的播放地址：${url.take(60)}")
        val host = TVBoxUrl.host(url)
        val scripts = ctx.scripts + SniffRules.rulesFor(host, config.rules).flatMap { it.script }
        // The candidate is probed while the page is still alive: a playlist whose segments
        // 403 under every header shape is rejected and the page keeps playing (muted) so the
        // site's own node-switching can produce a fresh playlist on another CDN host.
        var accepted: Triple<String, Map<String, String>, Boolean>? = null
        val rejected = HashSet<String>()
        val probeNotes = HashMap<String, String>()
        val s = sniffer.sniff(SniffRequest(url, headers, scripts.distinct(), config.rules, config.ads, allowPrivate, timeoutMs, ctx.manual,
            verify = { c ->
                val enriched = SegmentHeaders.browserDefaults(c.headers, url, c.url)
                val (picked, note) = probeSegmentHeaders(c.url, enriched, url)
                synchronized(probeNotes) { probeNotes[c.url] = note }
                picked?.also { accepted = Triple(c.url, it, c.headers.keys.any { k -> k.equals("cookie", true) }) }
                    .also { if (it == null) synchronized(rejected) { rejected += c.url } }
            }))
        val wasRejected = synchronized(rejected) { s.url in rejected }
        val acc = accepted?.takeIf { it.first == s.url }
        var chosen = acc?.second
            ?: if (wasRejected) SegmentHeaders.variants(SegmentHeaders.browserDefaults(s.headers, url, s.url), url, s.url).firstOrNull() ?: s.headers
            else {
                // Sniffer that never ran verify (or a candidate it accepted silently): probe now
                // and record the outcome, or the diag would claim 未探测 for a probed stream.
                val (picked, note) = probeSegmentHeaders(s.url, SegmentHeaders.browserDefaults(s.headers, url, s.url), url)
                synchronized(probeNotes) { probeNotes[s.url] = note }
                picked ?: SegmentHeaders.variants(SegmentHeaders.browserDefaults(s.headers, url, s.url), url, s.url).firstOrNull() ?: s.headers
            }
        // The sniffer re-reads the cookie jar after page playback (finish); an accepted
        // candidate's probe headers predate that, so refresh the session cookie — unless
        // the accepted variant deliberately dropped it to get past the CDN.
        val freshCookie = s.headers.entries.firstOrNull { it.key.equals("cookie", true) }?.value
        val droppedCookie = acc != null && acc.third && acc.second.keys.none { it.equals("cookie", true) }
        if (!freshCookie.isNullOrEmpty() && !droppedCookie) {
            chosen = chosen.filterKeys { !it.equals("cookie", true) } + ("Cookie" to freshCookie)
        }
        // Always carry what the sniff saw (probe outcome + in-page segment counts), not only
        // for rejected candidates: a probe that passed or errored can still 403 in the player,
        // and the error card must say which stages ran (filtered out before any request).
        val note = synchronized(probeNotes) { probeNotes[s.url] } ?: if (wasRejected) "探测分片403" else "未探测"
        val diag = listOf(note, s.diag).filter { it.isNotEmpty() }.joinToString("·")
        val out = chosen + ("X-Idj-Diag" to diag)
        // Web play must reopen the episode's own play page, never a parse-service page:
        // a type-0 (browser) parse sniffs `parseUrl + playPage`, and that service page is
        // a dead end when its plan/key expires (poster wall, no player). The spider's
        // original address is the page the user can actually watch in a browser.
        val origin = ctx.origin.takeIf { TVBoxUrl.isHttp(it) && !TVBoxUrl.isVideo(it) }
        val webPage = origin ?: url
        val webHeaders = if (origin != null && origin != url) ctx.headers else headers
        val webScripts = if (origin != null && origin != url)
            (ctx.scripts + SniffRules.rulesFor(TVBoxUrl.host(origin), config.rules).flatMap { it.script }).distinct()
        else scripts.distinct()
        return ParsedVideo(listOf("" to s.url), out, via, webPage = webPage, webAds = config.ads, webHeaders = webHeaders, webScripts = webScripts)
    }

    /**
     * A sniffed playlist can load while its segments 403: segment CDNs (often a different host
     * than the playlist) may refuse the player's header shape while the browser fetch that
     * found the address got through. Probe playlist + first segment with the sniffed headers;
     * only on a segment 403 try browser-fetch header variants and hand the player the first
     * shape the CDN accepts. Healthy streams cost one playlist + a capped segment read and
     * keep their headers untouched; any probe failure leaves the original headers in place.
     * Null only when the first segment 403s under every variant — the caller then keeps the
     * page playing for a node switch instead of handing the player a refused address.
     */
    /** Picked headers (null = every shape refused) plus a short outcome for the 403 card. */
    private suspend fun probeSegmentHeaders(url: String, headers: Map<String, String>, page: String): Pair<Map<String, String>?, String> {
        if (!url.substringBefore('?').endsWith(".m3u8", true)) return headers to "未探测非清单"
        return try {
            val list = http.fetch(NetRequest(url, headers = headers, timeoutMs = 6_000, maxBytes = 1 shl 20))
            if (!list.ok) return headers to "探测清单${list.code}"
            var seg = firstEntry(list.text(), url) ?: return headers to "探测清单空"
            if (seg.substringBefore('?').endsWith(".m3u8", true)) {
                val sub = http.fetch(NetRequest(seg, headers = headers, timeoutMs = 6_000, maxBytes = 1 shl 20))
                if (!sub.ok) return headers to "探测清单${sub.code}"
                seg = firstEntry(sub.text(), seg) ?: return headers to "探测清单空"
            }
            if (probe(seg, headers) != 403) return headers to "探测通过"
            for (variant in SegmentHeaders.variants(headers, page, seg)) {
                if (probe(seg, variant) in 200..299) return variant to "探测换头通过"
            }
            null to "探测分片403"
        } catch (e: CancellationException) { throw e } catch (e: Exception) { headers to "探测异常${e.javaClass.simpleName}" }
    }

    private suspend fun probe(url: String, headers: Map<String, String>): Int =
        http.fetch(NetRequest(url, headers = headers, timeoutMs = 6_000, maxBytes = 64 shl 10)).code

    private fun firstEntry(playlist: String, base: String): String? =
        playlist.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            ?.let { java.net.URI(base).resolve(it).toString() }

    /** 超级解析: JSON parses and (at most two) browser parses race; the first playable address wins and cancels the rest. */
    private suspend fun superParse(url: String, ctx: Ctx): ParsedVideo = withContext(Dispatchers.Default) {
        val jsons = candidates(1, ctx.flag)
        val webs = candidates(0, ctx.flag)
        val exts = if (jar == null) emptyList() else candidates(2, ctx.flag) + candidates(3, ctx.flag)
        if (jsons.isEmpty() && webs.isEmpty() && exts.isEmpty()) return@withContext sniff(url, ctx.headers, ctx)
        val results = Channel<Result<ParsedVideo>>(Channel.UNLIMITED)
        // Configs repeat the same parse under several names; racing duplicates only
        // burns the two browser slots and the overall deadline.
        val tasks = (jsons + exts + webs).distinctBy { it.type to it.url }
        val web = Semaphore(2)
        var last: Throwable? = null
        coroutineScope {
            val racers = tasks.map { p ->
                launch {
                    val r = try { Result.success(if (p.type == 0) web.withPermit { run(p, url, ctx) } else run(p, url, ctx)) } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }
                    results.send(r)
                }
            }
            var winner: ParsedVideo? = null
            withTimeoutOrNull(timeoutMs * 2) {
                repeat(tasks.size) {
                    val r = results.receive()
                    r.onSuccess { winner = it }.onFailure { last = it }
                    if (winner != null) return@withTimeoutOrNull
                }
            }
            racers.forEach { it.cancel() }
            winner ?: throw (last as? ProviderException ?: ProviderException.upstream("所有解析都没有返回播放地址"))
        }
    }
}
