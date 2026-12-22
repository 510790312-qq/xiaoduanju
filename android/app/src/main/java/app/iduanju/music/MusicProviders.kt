package app.iduanju.music

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger
import java.net.Proxy
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class MusicSearchPageResult(
    val tracks: List<MusicTrack>,
    val hasMore: Boolean,
    val queriedSources: Int,
)

/**
 * 100% client-side serverless music provider hub for Android (direct upstream only, Proxy.NO_PROXY).
 * Direct upstream HTTP clients for NetEase, QQ Music, Kugou (HTTP), LRCLIB, iTunes,
 * plus personal NAS direct clients (Navidrome/OpenSubsonic, Emby/Jellyfin, fnOS).
 */
object MusicProviderHub {
    internal const val UA = "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    internal const val DESKTOP_UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    internal val stableDeviceId: String by lazy { md5Hex("iduanju-android-${UUID.randomUUID()}") }

    internal val directClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    internal val client = directClient

    /** 最近一次公共 HTTP 失败阶段（host+状态码/异常），搜索空结果时明示，不再静默吞。 */
    @Volatile internal var lastHttpDiag: String? = null

    internal val noRedirectClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    internal val longPollClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(38, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    data class ResolvedAudio(
        val url: String,
        val headers: Map<String, String>,
        val actualSource: MusicSourceKind,
        val qualityLabel: String,
        val entitlement: MusicEntitlement,
        val isCached: Boolean,
    )

    internal data class ChartCacheEntry(val fetchedAtMs: Long, val charts: List<MusicChart>)
    internal val chartCache = HashMap<MusicSourceKind, ChartCacheEntry>()
    internal val chartsById = HashMap<String, MusicChart>()

    data class DailyRecResult(
        val tracks: List<MusicTrack>,
        val isPersonalized: Boolean,
        val subtitle: String,
    )

    internal data class DailyRecCacheEntry(val key: String, val fetchedAtMs: Long, val result: DailyRecResult)
    @Volatile internal var dailyRecCache: DailyRecCacheEntry? = null

    fun findCachedChart(id: String): MusicChart? = synchronized(chartsById) { chartsById[id] }

    /** 已导入音源声明的平台（青听启用线路 + 启用洛雪源），首页内容聚合与空壳判定都算它们，
     *  不能只看 idj1 音乐插件——只导入青听/洛雪时首页曾整页空。 */
    fun importedPlatforms(): Set<String> {
        val ia = app.iduanju.IdjApp.instance
        val out = LinkedHashSet<String>()
        runCatching { QingSourceStore.get(ia).activeLines() }.getOrDefault(emptyList())
            .forEach { out += it.platform }
        runCatching { ia.lxMusicStore.sources }.getOrDefault(emptyList())
            .filter { it.enabled }.forEach { out += it.sources.keys }
        return out
    }

    /** 是否有任何可用音源（插件/MusicFree/青听线路/洛雪，可选含 NAS）。 */
    fun hasAnyImportedSource(includeNas: Boolean = true): Boolean {
        val ia = app.iduanju.IdjApp.instance
        return runCatching { ia.plugins.musicPlugins().isNotEmpty() }.getOrDefault(false) ||
            runCatching { ia.musicFreeStore.enabledPlugins().isNotEmpty() }.getOrDefault(false) ||
            importedPlatforms().isNotEmpty() ||
            (includeNas && runCatching { ia.musicStore.nasConfigs.isNotEmpty() }.getOrDefault(false))
    }

    /** 音源构成签名：导入/启停后变化，首页据此立即刷新、缓存据此失效。 */
    fun sourceSignature(): String {
        val ia = app.iduanju.IdjApp.instance
        val qing = runCatching {
            val s = QingSourceStore.get(ia)
            (if (s.cardEnabled) "on" else "off") + s.lines.joinToString(",") { "${it.id}:${it.platform}:${it.enabled}" }
        }.getOrDefault("")
        val lx = runCatching { ia.lxMusicStore.sources.joinToString(",") { "${it.id}:${it.enabled}" } }.getOrDefault("")
        val mf = runCatching { ia.musicFreeStore.enabledPlugins().joinToString(",") { it.id } }.getOrDefault("")
        val plg = runCatching { ia.plugins.musicPlugins().joinToString(",") { it.id } }.getOrDefault("")
        return "q[$qing]lx[$lx]mf[$mf]plg[$plg]"
    }

    /** 公开榜单可直连的平台子集；导入平台都不支持时退回全平台公开榜单出内容。 */
    internal fun publicChartPlatforms(imported: Set<String>): List<String> {
        val supported = listOf("wy", "tx", "kg").filter { it in imported }
        return supported.ifEmpty { listOf("wy", "tx", "kg") }
    }

    /** 无插件榜单时的公开榜单兜底（按导入平台选源，来源已标在榜单名/更新标签）。 */
    internal suspend fun fetchPublicCharts(
        cookies: Map<MusicSourceKind, String> = emptyMap(),
        force: Boolean = false,
    ): List<MusicChart> = withContext(Dispatchers.IO) {
        val platforms = publicChartPlatforms(importedPlatforms())
        val key = "public|" + platforms.joinToString(",")
        val now = System.currentTimeMillis()
        if (!force) synchronized(pluginChartCache) {
            pluginChartCache[key]?.takeIf { now - it.fetchedAtMs < 15 * 60_000L }?.let { return@withContext it.charts }
        }
        var charts = coroutineScope {
            platforms.map { p ->
                async {
                    runCatching {
                        when (p) {
                            "wy" -> fetchNetEaseCharts(cookies[MusicSourceKind.NETEASE])
                            "tx" -> fetchQQCharts()
                            else -> fetchKugouCharts()
                        }
                    }.getOrDefault(emptyList())
                }
            }.awaitAll().flatten()
        }
        if (charts.isEmpty() && platforms.size < 3) {
            // 选定平台全挂时再试其余公开榜单，避免整页空。
            charts = coroutineScope {
                listOf("wy", "tx", "kg").filter { it !in platforms }.map { p ->
                    async {
                        runCatching {
                            when (p) {
                                "wy" -> fetchNetEaseCharts(cookies[MusicSourceKind.NETEASE])
                                "tx" -> fetchQQCharts()
                                else -> fetchKugouCharts()
                            }
                        }.getOrDefault(emptyList())
                    }
                }.awaitAll().flatten()
            }
        }
        if (charts.isNotEmpty()) {
            synchronized(pluginChartCache) { pluginChartCache[key] = ChartCacheEntry(now, charts) }
            synchronized(chartsById) { charts.forEach { chartsById[it.id] = it } }
        }
        charts
    }

    fun cachedDailyTracks(limit: Int = 30): List<MusicTrack> {
        dailyRecCache?.result?.tracks?.takeIf { it.isNotEmpty() }?.let { return it.take(limit) }
        return synchronized(chartsById) {
            val nonHot = chartsById.values.filter { it.id != "ne-3778678" && !it.name.contains("热歌") }
            val buckets = (nonHot.ifEmpty { chartsById.values.toList() }).map { it.tracks }.filter { it.isNotEmpty() }
            if (buckets.isEmpty()) return emptyList()
            val out = ArrayList<MusicTrack>()
            val seen = HashSet<String>()
            val maxDepth = buckets.maxOf { it.size }
            for (d in 0 until maxDepth) {
                for (b in buckets) {
                    if (out.size >= limit) return out
                    if (d < b.size) {
                        val t = b[d]
                        if (seen.add("${t.title.lowercase(Locale.ROOT)}|${t.primaryArtistName.lowercase(Locale.ROOT)}")) {
                            out += t
                        }
                    }
                }
            }
            out
        }
    }

    suspend fun fetchDailyRecommendations(
        enabledSources: List<MusicSourceKind>,
        cookies: Map<MusicSourceKind, String>,
        force: Boolean = false,
    ): DailyRecResult = withContext(Dispatchers.IO) {
        val plugins = app.iduanju.IdjApp.instance.plugins.musicPlugins()
        val mfPlugins = app.iduanju.IdjApp.instance.musicFreeStore.enabledPlugins()
        // 无 idj1/MusicFree 插件时不直接空：青听/洛雪导入源走公开榜单混排（见 fetchCharts 兜底）。
        val cal = java.util.Calendar.getInstance()
        val dayKey = "${cal.get(java.util.Calendar.YEAR)}-${cal.get(java.util.Calendar.MONTH) + 1}-${cal.get(java.util.Calendar.DAY_OF_MONTH)}"
        val cacheKey = "plg|$dayKey|" + plugins.joinToString(",") { "${it.id}:${it.version}" } +
            "|mf:" + mfPlugins.joinToString(",") { "${it.id}:${it.version}" } +
            "|" + sourceSignature()
        val now = System.currentTimeMillis()
        if (!force) {
            dailyRecCache?.takeIf { it.key == cacheKey && now - it.fetchedAtMs < 30 * 60_000L }?.let {
                return@withContext it.result
            }
        }
        val personal = ArrayList<MusicTrack>()
        var personalName: String? = null
        val publicList = ArrayList<MusicTrack>()
        for (rec in plugins) {
            if (!app.iduanju.IdjApp.instance.plugins.hasCapability(rec.id, "daily")) continue
            val (tracks, isPers) = PluginMusic(rec.id).daily(30)
            if (tracks.isNotEmpty()) {
                if (isPers && personal.isEmpty()) {
                    personal += tracks
                    personalName = rec.name
                } else {
                    publicList += tracks
                }
            }
        }
        if (personal.isNotEmpty()) {
            val out = DailyRecResult(personal, true, "${personalName ?: "插件"}私人日推 · 共 ${personal.size} 首")
            dailyRecCache = DailyRecCacheEntry(cacheKey, now, out)
            return@withContext out
        }
        if (publicList.isNotEmpty()) {
            val dedup = publicList.distinctBy { "${it.title.lowercase(Locale.ROOT)}|${it.primaryArtistName.lowercase(Locale.ROOT)}" }.take(30)
            val out = DailyRecResult(dedup, false, "今日精选推荐 · 共 ${dedup.size} 首")
            dailyRecCache = DailyRecCacheEntry(cacheKey, now, out)
            return@withContext out
        }
        val charts = fetchCharts(enabledSources, cookies, force = false)
        val buckets = charts.map { it.tracks }.filter { it.isNotEmpty() }
        val daySeed = cal.get(java.util.Calendar.DAY_OF_YEAR)
        val picked = ArrayList<MusicTrack>()
        val seen = HashSet<String>()
        if (buckets.isNotEmpty()) {
            val maxDepth = buckets.maxOf { it.size }
            for (depth in 0 until maxDepth) {
                if (picked.size >= 30) break
                for (bIdx in buckets.indices) {
                    if (picked.size >= 30) break
                    val list = buckets[(bIdx + daySeed) % buckets.size]
                    val pos = (depth + (daySeed * 3 + bIdx * 5)) % list.size
                    val t = list[pos]
                    if (seen.add("${t.title.lowercase(Locale.ROOT)}|${t.primaryArtistName.lowercase(Locale.ROOT)}")) {
                        picked += t
                    }
                }
            }
        }
        val out = DailyRecResult(picked, false,
            if (plugins.isEmpty() && mfPlugins.isEmpty()) "公开榜单混排 · 共 ${picked.size} 首"
            else "今日混排精选 · 共 ${picked.size} 首")
        // 空结果不缓存：导入音源/网络恢复后下次进入立即重试，不被空缓存挡 30 分钟。
        if (picked.isNotEmpty()) dailyRecCache = DailyRecCacheEntry(cacheKey, now, out)
        out
    }

    internal fun fetchKugouDailyRecommendations(cookie: String): List<MusicTrack> {
        val (token, userid, _, dfid) = parseKugouCookie(cookie)
        if (token.isBlank()) return emptyList()
        val ts = (System.currentTimeMillis() / 1000L).toString()
        val bodyStr = """{"platform":"ios"}"""
        val qp = linkedMapOf(
            "dfid" to dfid, "mid" to stableDeviceId, "uuid" to "-", "appid" to "1005",
            "clientver" to "11430", "clienttime" to ts, "token" to token,
            "userid" to userid, "platform" to "ios",
        )
        qp["signature"] = kugouAndroidSign(qp, bodyStr)
        val json = postJson(
            "https://gateway.kugou.com/everyday_song_recommend?${kugouQuery(qp)}",
            bodyStr,
            mapOf(
                "User-Agent" to "Android15-1070-11083-46-0-DiscoveryDRADProtocol-wifi",
                "x-router" to "everydayrec.service.kugou.com",
                "dfid" to dfid,
                "mid" to stableDeviceId,
                "clienttime" to ts,
            ),
        ) ?: return emptyList()
        val arr = json.optJSONObject("data")?.optJSONArray("song_list") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val hash = s.optString("hash").trim().takeIf { it.isNotEmpty() } ?: continue
                val title = s.optString("songname").ifBlank { s.optString("filename") }.trim().takeIf { it.isNotEmpty() } ?: continue
                val singer = s.optString("author_name").ifBlank { s.optString("singername") }.trim().ifBlank { "未知歌手" }
                val album = s.optString("album_name").trim()
                val cover = secureHttps(s.optString("sizable_cover").replace("{size}", "400"))
                val rawDur = s.optDouble("time_length", 210_000.0)
                val durSec = (if (rawDur > 1000.0) rawDur / 1000.0 else rawDur).coerceAtLeast(30.0)
                add(
                    MusicTrack(
                        id = "kugou:$hash",
                        title = title,
                        artist = singer,
                        album = album,
                        coverURL = cover,
                        duration = durSec,
                        sourceId = MusicSourceKind.KUGOU.id,
                        sourceTrackId = hash,
                        qualityLabel = "HQ 320k",
                        entitlementName = MusicEntitlement.FULL.name,
                    ),
                )
            }
        }
    }

    // ── Personal FM, Recommended Playlists & Cloud Playlist Sync (100% Direct Zero-Proxy) ────────────

    data class PersonalFMResult(
        val tracks: List<MusicTrack>,
        val isPersonalized: Boolean,
        val sourceLabel: String,
    )

    data class RecommendPlaylistsResult(
        val playlists: List<MusicPlaylist>,
        val isPersonalized: Boolean,
    )

    internal data class RecPlCacheEntry(val key: String, val fetchedAtMs: Long, val result: RecommendPlaylistsResult)
    @Volatile internal var recPlaylistsCache: RecPlCacheEntry? = null
    internal val remotePlaylistsById = HashMap<String, MusicPlaylist>()

    fun findCachedRemotePlaylist(id: String): MusicPlaylist? =
        synchronized(remotePlaylistsById) { remotePlaylistsById[id] }

    internal fun formatPlayCount(count: Double): String = when {
        count >= 100_000_000.0 -> String.format(Locale.US, "%.1f亿", count / 100_000_000.0)
        count >= 10_000.0 -> "${(count / 10_000.0).toInt()}万"
        count > 0.0 -> "${count.toInt()}"
        else -> ""
    }

    internal fun parseNetEaseSongObj(t: JSONObject, loggedIn: Boolean = false): MusicTrack? {
        val tid = t.optLong("id", 0L).takeIf { it > 0L }?.toString() ?: return null
        val title = t.optString("name").trim().takeIf { it.isNotEmpty() } ?: return null
        val arArr = t.optJSONArray("ar") ?: t.optJSONArray("artists")
        val artists = parseJoinedNames(arArr, "name").ifBlank { "未知歌手" }
        val arId = arArr?.optJSONObject(0)?.optLong("id", 0L)?.takeIf { it > 0L }?.toString()
        val al = t.optJSONObject("al") ?: t.optJSONObject("album")
        val album = al?.optString("name").orEmpty()
        val alId = al?.optLong("id", 0L)?.takeIf { it > 0L }?.toString()
        val cover = secureHttps(al?.optString("picUrl").orEmpty().ifBlank { al?.optString("blurPicUrl").orEmpty() })
        val rawDt = t.optLong("dt", 0L).takeIf { it > 0L } ?: t.optLong("duration", 210_000L)
        val fee = t.optInt("fee", 0)
        val ent = if (!loggedIn && (fee == 1 || fee == 4)) MusicEntitlement.PREVIEW else MusicEntitlement.FULL
        return MusicTrack(
            id = "netease:$tid",
            title = title,
            artist = artists,
            album = album,
            coverURL = cover,
            duration = (rawDt / 1000.0).coerceAtLeast(30.0),
            sourceId = MusicSourceKind.NETEASE.id,
            sourceTrackId = tid,
            qualityLabel = if (ent == MusicEntitlement.FULL) "HQ 320k" else "320k / 自动换源",
            entitlementName = ent.name,
            artistId = arId,
            albumId = alId,
        )
    }

    suspend fun fetchPersonalFM(
        enabledSources: List<MusicSourceKind>,
        cookies: Map<MusicSourceKind, String>,
    ): PersonalFMResult = withContext(Dispatchers.IO) {
        val plugins = app.iduanju.IdjApp.instance.plugins.musicPlugins("fm")
        for (rec in plugins) {
            val (tracks, isPers, label) = PluginMusic(rec.id).fm(15)
            if (tracks.isNotEmpty()) return@withContext PersonalFMResult(tracks, isPers, label)
        }
        val daily = fetchDailyRecommendations(enabledSources, cookies, force = false)
        PersonalFMResult(daily.tracks.shuffled(), daily.isPersonalized, "插件探索 FM")
    }

    suspend fun fetchRecommendedPlaylists(
        enabledSources: List<MusicSourceKind>,
        cookies: Map<MusicSourceKind, String>,
        force: Boolean = false,
    ): RecommendPlaylistsResult = withContext(Dispatchers.IO) {
        val plugins = app.iduanju.IdjApp.instance.plugins.musicPlugins("playlists")
        val mfPlugins = app.iduanju.IdjApp.instance.musicFreeStore.enabledPlugins("recommendSheets")
        val key = "plg|" + plugins.joinToString(",") { "${it.id}:${it.version}" } +
            "|mf:" + mfPlugins.joinToString(",") { "${it.id}:${it.version}" } +
            "|" + sourceSignature()
        val now = System.currentTimeMillis()
        if (!force) {
            recPlaylistsCache?.takeIf { it.key == key && now - it.fetchedAtMs < 20 * 60_000L }?.let {
                return@withContext it.result
            }
        }
        val results = coroutineScope {
            val idjTasks = plugins.map { rec -> async { PluginMusic(rec.id).playlists(12) } }
            val mfTasks = mfPlugins.map { mf -> async { MusicFreeRuntime.fetchRecommendedPlaylists(mf, 10) to false } }
            (idjTasks + mfTasks).awaitAll()
        }
        val buckets = results.map { it.first }.filter { it.isNotEmpty() }
        val merged = ArrayList<MusicPlaylist>()
        val seen = HashSet<String>()
        val maxLen = buckets.maxOfOrNull { it.size } ?: 0
        for (i in 0 until maxLen) {
            for (b in buckets) {
                if (i < b.size && seen.add(b[i].id)) merged += b[i]
            }
        }
        var capped = merged.take(20)
        if (capped.isEmpty()) {
            // 无插件歌单（只导入青听/洛雪）或插件全空：公开推荐歌单兜底，副标题已标来源平台。
            capped = coroutineScope {
                listOf(
                    async { runCatching { fetchNetEasePublicRecommendPlaylists() }.getOrDefault(emptyList()) },
                    async { runCatching { fetchQQRecommendPlaylists() }.getOrDefault(emptyList()) },
                ).awaitAll().flatten().distinctBy { it.id }.take(20)
            }
        }
        synchronized(remotePlaylistsById) {
            capped.forEach { remotePlaylistsById[it.id] = it }
        }
        val out = RecommendPlaylistsResult(capped, results.any { it.second && it.first.isNotEmpty() })
        if (capped.isNotEmpty()) recPlaylistsCache = RecPlCacheEntry(key, now, out)
        out
    }

    suspend fun searchPlaylists(query: String, limit: Int = 24): List<MusicPlaylist> = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isEmpty()) return@withContext emptyList()
        val plugins = app.iduanju.IdjApp.instance.plugins.musicPlugins("searchPlaylists")
        var buckets = coroutineScope {
            plugins.map { rec -> async { PluginMusic(rec.id).searchPlaylists(q, 1, limit) } }.awaitAll()
        }.filter { it.isNotEmpty() }
        if (buckets.isEmpty()) {
            // 无歌单搜索插件：网易云公开歌单搜索兜底（来源标在副标题）。
            val pub = runCatching { searchNetEasePlaylists(q, limit) }.getOrDefault(emptyList())
            if (pub.isNotEmpty()) buckets = listOf(pub)
        }
        val merged = ArrayList<MusicPlaylist>()
        val seen = HashSet<String>()
        val maxLen = buckets.maxOfOrNull { it.size } ?: 0
        for (i in 0 until maxLen) {
            for (b in buckets) {
                if (i < b.size && seen.add(b[i].id)) merged += b[i]
            }
        }
        val capped = merged.take(limit)
        synchronized(remotePlaylistsById) {
            capped.forEach { remotePlaylistsById[it.id] = it }
        }
        capped
    }

    internal fun searchNetEasePlaylists(query: String, limit: Int = 24): List<MusicPlaylist> {
        val json = getJson(
            "https://music.163.com/api/cloudsearch/pc?s=${enc(query)}&type=1000&limit=$limit&offset=0",
            mapOf("Referer" to "https://music.163.com/", "User-Agent" to UA),
        ) ?: return emptyList()
        val arr = json.optJSONObject("result")?.optJSONArray("playlists") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val rid = it.optLong("id", 0L).takeIf { v -> v > 0L }?.toString() ?: continue
                val name = it.optString("name").trim().takeIf { s -> s.isNotEmpty() } ?: continue
                val cnt = it.optInt("trackCount", 0)
                add(MusicPlaylist("rec:netease:$rid", name,
                    "网易云歌单" + if (cnt > 0) " · $cnt 首" else "",
                    secureHttps(it.optString("coverImgUrl")), emptyList(),
                    sourceId = MusicSourceKind.NETEASE.id, remoteId = rid, trackCountHint = cnt,
                    playCountText = formatPlayCount(it.optDouble("playCount", 0.0)).takeIf { s -> s.isNotBlank() }))
            }
        }
    }

    internal fun fetchNetEasePersonalizedPlaylists(cookie: String): List<MusicPlaylist> {
        val json = getJson(
            "https://music.163.com/api/v1/discovery/recommend/resource",
            mapOf("Referer" to "https://music.163.com/", "User-Agent" to UA, "Cookie" to cookie),
        ) ?: return emptyList()
        if (json.optInt("code", 0) != 200) return emptyList()
        val arr = json.optJSONArray("recommend") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val rid = it.optLong("id", 0L).takeIf { v -> v > 0L }?.toString() ?: continue
                val name = it.optString("name").trim().takeIf { s -> s.isNotEmpty() } ?: continue
                val pic = secureHttps(it.optString("picUrl"))
                val cnt = it.optInt("trackCount", 0)
                val pc = formatPlayCount(it.optDouble("playcount", 0.0)).ifBlank { "个性推荐" }
                val copy = it.optString("copywriter").trim()
                val sub = copy.ifBlank { "网易云个性推荐" + if (cnt > 0) " · $cnt 首" else "" }
                add(MusicPlaylist("rec:netease:$rid", name, sub, pic, emptyList(), sourceId = MusicSourceKind.NETEASE.id, remoteId = rid, trackCountHint = cnt, playCountText = pc))
            }
        }
    }

    internal fun fetchNetEasePublicRecommendPlaylists(): List<MusicPlaylist> {
        val json = getJson(
            "https://music.163.com/api/personalized/playlist?limit=10",
            mapOf("Referer" to "https://music.163.com/", "User-Agent" to UA),
        ) ?: return emptyList()
        val arr = json.optJSONArray("result") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val rid = it.optLong("id", 0L).takeIf { v -> v > 0L }?.toString() ?: continue
                val name = it.optString("name").trim().takeIf { s -> s.isNotEmpty() } ?: continue
                val pic = secureHttps(it.optString("picUrl"))
                val cnt = it.optInt("trackCount", 0)
                val pc = formatPlayCount(it.optDouble("playCount", 0.0)).takeIf { s -> s.isNotBlank() }
                add(MusicPlaylist("rec:netease:$rid", name, "网易云推荐歌单" + if (cnt > 0) " · $cnt 首" else "", pic, emptyList(), sourceId = MusicSourceKind.NETEASE.id, remoteId = rid, trackCountHint = cnt, playCountText = pc))
            }
        }
    }

    /** 歌单广场分类真数据：推荐=个性推荐，其余按分类热门。 */
    internal fun fetchPlazaPlaylists(cat: String): List<MusicPlaylist> {
        if (cat == "推荐") {
            val json = getJson(
                "https://music.163.com/api/personalized/playlist?limit=30",
                mapOf("Referer" to "https://music.163.com/", "User-Agent" to UA),
            ) ?: return emptyList()
            val arr = json.optJSONArray("result") ?: return emptyList()
            return buildList {
                for (i in 0 until arr.length()) {
                    val it = arr.optJSONObject(i) ?: continue
                    val rid = it.optLong("id", 0L).takeIf { v -> v > 0L }?.toString() ?: continue
                    val name = it.optString("name").trim().takeIf { v -> v.isNotEmpty() } ?: continue
                    add(MusicPlaylist("plaza:netease:$rid", name, "网易云推荐",
                        secureHttps(it.optString("picUrl")), emptyList(),
                        sourceId = MusicSourceKind.NETEASE.id, remoteId = rid,
                        trackCountHint = it.optInt("trackCount", 0),
                        playCountText = formatPlayCount(it.optDouble("playCount", 0.0)).takeIf { v -> v.isNotBlank() }))
                }
            }
        }
        val enc = java.net.URLEncoder.encode(cat, "UTF-8")
        val json = getJson(
            "https://music.163.com/api/playlist/list?cat=$enc&order=hot&limit=30",
            mapOf("Referer" to "https://music.163.com/", "User-Agent" to UA),
        ) ?: return emptyList()
        val arr = json.optJSONArray("playlists") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val rid = it.optLong("id", 0L).takeIf { v -> v > 0L }?.toString() ?: continue
                val name = it.optString("name").trim().takeIf { v -> v.isNotEmpty() } ?: continue
                val creator = it.optJSONObject("creator")?.optString("nickname").orEmpty()
                add(MusicPlaylist("plaza:netease:$rid", name,
                    creator.ifBlank { cat }, secureHttps(it.optString("coverImgUrl")),
                    emptyList(), sourceId = MusicSourceKind.NETEASE.id, remoteId = rid,
                    trackCountHint = it.optInt("trackCount", 0),
                    playCountText = formatPlayCount(it.optDouble("playCount", 0.0)).takeIf { v -> v.isNotBlank() }))
            }
        }
    }

    internal fun fetchQQRecommendPlaylists(): List<MusicPlaylist> {
        val url = "https://c.y.qq.com/splcloud/fcgi-bin/fcg_get_diss_by_tag.fcg?picmid=1&rnd=0.5&g_tk=5381&loginUin=0&hostUin=0&format=json&inCharset=utf8&outCharset=utf-8&notice=0&platform=yqq.json&needNewCode=0&categoryId=10000000&sortId=5&sin=0&ein=5"
        val json = getJson(url, mapOf("Referer" to "https://y.qq.com/", "User-Agent" to UA)) ?: return emptyList()
        val arr = json.optJSONObject("data")?.optJSONArray("list") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val rid = it.optString("dissid").trim().takeIf { s -> s.isNotEmpty() } ?: continue
                val name = MusicLyricsParser.decodeHtmlEntities(it.optString("dissname").trim()).takeIf { s -> s.isNotEmpty() } ?: continue
                val pic = secureHttps(it.optString("imgurl"))
                val pc = formatPlayCount(it.optDouble("listennum", 0.0)).takeIf { s -> s.isNotBlank() }
                add(MusicPlaylist("rec:qq:$rid", name, "QQ 音乐精选歌单", pic, emptyList(), sourceId = MusicSourceKind.QQ.id, remoteId = rid, playCountText = pc))
            }
        }
    }

    suspend fun fetchUserCloudPlaylists(cookies: Map<MusicSourceKind, String>): List<MusicPlaylist> = withContext(Dispatchers.IO) {
        coroutineScope {
            val jobs = listOfNotNull(
                cookies[MusicSourceKind.NETEASE]?.trim()?.takeIf { it.isNotEmpty() }?.let { ck ->
                    async<Pair<Int, List<MusicPlaylist>>> { 0 to runCatching { fetchNetEaseUserPlaylists(ck) }.getOrDefault(emptyList()) }
                },
                cookies[MusicSourceKind.QQ]?.trim()?.takeIf { it.isNotEmpty() }?.let { ck ->
                    async<Pair<Int, List<MusicPlaylist>>> { 1 to runCatching { fetchQQUserPlaylists(ck) }.getOrDefault(emptyList()) }
                },
                cookies[MusicSourceKind.KUGOU]?.trim()?.takeIf { it.isNotEmpty() }?.let { ck ->
                    async<Pair<Int, List<MusicPlaylist>>> { 2 to runCatching { fetchKugouUserPlaylists(ck) }.getOrDefault(emptyList()) }
                },
                cookies[MusicSourceKind.QISHUI]?.trim()?.takeIf { it.isNotEmpty() }?.let { ck ->
                    async<Pair<Int, List<MusicPlaylist>>> { 3 to runCatching { fetchQishuiUserPlaylists(ck) }.getOrDefault(emptyList()) }
                },
            )
            jobs.map { it.await() }.sortedBy { it.first }.flatMap { it.second }
        }
    }

    internal fun fetchNetEaseUserPlaylists(cookie: String): List<MusicPlaylist> {
        val hdrs = mapOf("Referer" to "https://music.163.com/", "User-Agent" to UA, "Cookie" to cookie)
        val acc = getJson("https://music.163.com/api/nuser/account/get", hdrs) ?: return emptyList()
        val uid = acc.optJSONObject("account")?.optLong("id", 0L)?.takeIf { it > 0L }
            ?: acc.optJSONObject("profile")?.optLong("userId", 0L)?.takeIf { it > 0L }
            ?: return emptyList()
        val json = getJson("https://music.163.com/api/user/playlist?uid=$uid&limit=60&offset=0&includeVideo=true", hdrs) ?: return emptyList()
        val arr = json.optJSONArray("playlist") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val rid = it.optLong("id", 0L).takeIf { v -> v > 0L }?.toString() ?: continue
                val name = it.optString("name").trim().takeIf { s -> s.isNotEmpty() } ?: continue
                val pic = secureHttps(it.optString("coverImgUrl"))
                val cnt = it.optInt("trackCount", 0)
                val sub = it.optBoolean("subscribed", false)
                val special = it.optInt("specialType", 0)
                val tag = if (special == 5) "我喜欢的音乐" else if (sub) "收藏歌单" else "自建歌单"
                add(MusicPlaylist("cloud:netease:$rid", name, "网易云 · $tag · $cnt 首", pic, emptyList(), sourceId = MusicSourceKind.NETEASE.id, remoteId = rid, trackCountHint = cnt, playCountText = if (special == 5) "红心" else null, isSubscribed = sub))
            }
        }
    }

    internal fun fetchQQUserPlaylists(cookie: String): List<MusicPlaylist> {
        val uin = parseQQCookie(cookie).first
        if (uin.isBlank() || uin == "0") return emptyList()
        val json = getJson(
            "https://c.y.qq.com/rsc/fcgi-bin/fcg_get_profile_homepage.fcg?format=json&cid=205360838&userid=${enc(uin)}&reqfrom=1",
            mapOf("Referer" to "https://y.qq.com/", "User-Agent" to UA, "Cookie" to cookie),
        ) ?: return emptyList()
        val d = json.optJSONObject("data") ?: return emptyList()
        val out = ArrayList<MusicPlaylist>()
        d.optJSONArray("mymusic")?.let { arr ->
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val rid = it.optString("id").trim().takeIf { s -> s.isNotEmpty() && s != "0" } ?: continue
                val name = it.optString("title").trim().ifBlank { "QQ 我喜欢" }
                val cnt = it.optInt("num0", 0)
                val pic = secureHttps(it.optString("laypic").ifBlank { it.optString("picurl") })
                out += MusicPlaylist("cloud:qq:$rid", name, "QQ 音乐 · 我喜欢 · $cnt 首", pic, emptyList(), sourceId = MusicSourceKind.QQ.id, remoteId = rid, trackCountHint = cnt, playCountText = "红心")
            }
        }
        d.optJSONObject("mydiss")?.optJSONArray("list")?.let { arr ->
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val rid = it.optString("dissid").trim().takeIf { s -> s.isNotEmpty() } ?: continue
                val name = MusicLyricsParser.decodeHtmlEntities(it.optString("title").trim()).takeIf { s -> s.isNotEmpty() } ?: continue
                val pic = secureHttps(it.optString("picurl"))
                val sub = it.optString("subtitle").trim()
                out += MusicPlaylist("cloud:qq:$rid", name, if (sub.isNotBlank()) "QQ 音乐 · $sub" else "QQ 音乐 · 自建歌单", pic, emptyList(), sourceId = MusicSourceKind.QQ.id, remoteId = rid)
            }
        }
        return out
    }

    internal fun fetchKugouUserPlaylists(cookie: String): List<MusicPlaylist> {
        val (token, userid, _, dfid) = parseKugouCookie(cookie)
        if (token.isBlank()) return emptyList()
        val ts = (System.currentTimeMillis() / 1000L).toString()
        val bodyStr = """{"userid":${userid.toLongOrNull() ?: 0L},"token":"$token","total_ver":979,"type":2,"page":1,"pagesize":50}"""
        val qp = linkedMapOf("dfid" to dfid, "mid" to stableDeviceId, "uuid" to "-", "appid" to "1005", "clientver" to "11430", "clienttime" to ts, "token" to token, "userid" to userid)
        qp["signature"] = kugouAndroidSign(qp, bodyStr)
        val json = postJson(
            "https://gateway.kugou.com/v7/get_all_list?${kugouQuery(qp)}",
            bodyStr,
            mapOf("User-Agent" to "Android15-1070-11083-46-0-DiscoveryDRADProtocol-wifi", "x-router" to "cloudlist.service.kugou.com", "dfid" to dfid, "mid" to stableDeviceId, "clienttime" to ts),
        ) ?: return emptyList()
        val arr = json.optJSONObject("data")?.optJSONArray("info") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val rid = it.optString("global_collection_id").trim().ifBlank { it.optString("listid").trim() }.takeIf { s -> s.isNotEmpty() } ?: continue
                val name = it.optString("name").trim().takeIf { s -> s.isNotEmpty() } ?: continue
                val cnt = it.optInt("count", 0)
                val pic = secureHttps(it.optString("pic").replace("{size}", "400"))
                add(MusicPlaylist("cloud:kugou:$rid", name, "酷狗 · 云端歌单 · $cnt 首", pic, emptyList(), sourceId = MusicSourceKind.KUGOU.id, remoteId = rid, trackCountHint = cnt, isSubscribed = it.optInt("type", 0) == 1))
            }
        }
    }

    internal fun fetchQishuiUserPlaylists(cookie: String): List<MusicPlaylist> {
        val json = postJson(
            "https://beta-luna.douyin.com/luna/me/playlists",
            """{"count":50}""",
            mapOf("User-Agent" to "Luna/19.1.0 Android", "Cookie" to cookie),
        ) ?: return emptyList()
        val arr = json.optJSONArray("playlists") ?: json.optJSONArray("user_playlists") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val rid = it.optString("id").trim().takeIf { s -> s.isNotEmpty() } ?: continue
                val name = it.optString("title").ifBlank { it.optString("name") }.trim().takeIf { s -> s.isNotEmpty() } ?: continue
                val pic = qishuiCoverUrl(it.optJSONObject("url_cover"))
                val cnt = it.optInt("count_tracks", it.optInt("track_count", 0))
                add(MusicPlaylist("cloud:qishui:$rid", name, "汽水音乐 · 云端歌单 · $cnt 首", pic, emptyList(), sourceId = MusicSourceKind.QISHUI.id, remoteId = rid, trackCountHint = cnt))
            }
        }
    }

    suspend fun fetchRemotePlaylistTracks(
        source: MusicSourceKind,
        remoteId: String,
        cookie: String?,
        pluginId: String? = null,
    ): List<MusicTrack> = withContext(Dispatchers.IO) {
        val rid = remoteId.trim()
        if (rid.isEmpty()) return@withContext emptyList()
        if (!pluginId.isNullOrBlank()) {
            if (pluginId.startsWith("mf:")) {
                val mf = app.iduanju.IdjApp.instance.musicFreeStore.plugin(pluginId) ?: return@withContext emptyList()
                return@withContext MusicFreeRuntime.fetchPlaylistTracks(mf, rid)
            }
            return@withContext PluginMusic(pluginId).playlistDetail(rid)
        }
        for (rec in app.iduanju.IdjApp.instance.plugins.musicPlugins("playlistDetail")) {
            val tracks = PluginMusic(rec.id).playlistDetail(rid)
            if (tracks.isNotEmpty()) return@withContext tracks
        }
        // 公开推荐/搜索歌单（无插件时）详情直连，避免点开是空的。
        when (source) {
            MusicSourceKind.NETEASE -> runCatching { fetchNetEasePlaylistTracks(rid, cookie) }.getOrDefault(emptyList())
            MusicSourceKind.QQ -> runCatching { fetchQQPlaylistTracks(rid, cookie) }.getOrDefault(emptyList())
            else -> emptyList()
        }
    }


    internal fun fetchNetEasePlaylistTracks(id: String, cookie: String?): List<MusicTrack> {
        val loggedIn = !cookie.isNullOrBlank()
        val hdrs = buildMap {
            put("Referer", "https://music.163.com/")
            put("User-Agent", UA)
            if (!cookie.isNullOrBlank()) put("Cookie", cookie)
        }
        val json = getJson("https://music.163.com/api/v6/playlist/detail?id=${enc(id)}&n=100&s=0", hdrs) ?: return emptyList()
        val pl = json.optJSONObject("playlist") ?: return emptyList()
        val direct = ArrayList<MusicTrack>()
        pl.optJSONArray("tracks")?.let { arr ->
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { parseNetEaseSongObj(it, loggedIn) }?.let { direct += it }
        }
        val allIds = ArrayList<String>()
        pl.optJSONArray("trackIds")?.let { arr ->
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.optLong("id", 0L)?.takeIf { it > 0L }?.let { allIds += it.toString() }
        }
        if (allIds.size <= direct.size || allIds.isEmpty()) return direct
        val targetIds = allIds.take(150)
        val byId = HashMap<String, MusicTrack>()
        direct.forEach { byId[it.sourceTrackId] = it }
        val missing = targetIds.filter { it !in byId }
        missing.chunked(50).forEach { chunk ->
            val cPayload = "[" + chunk.joinToString(",") { """{"id":$it}""" } + "]"
            val dJson = getJson("https://music.163.com/api/v3/song/detail?c=${enc(cPayload)}", hdrs) ?: return@forEach
            val songs = dJson.optJSONArray("songs") ?: return@forEach
            for (i in 0 until songs.length()) {
                songs.optJSONObject(i)?.let { parseNetEaseSongObj(it, loggedIn) }?.let { byId[it.sourceTrackId] = it }
            }
        }
        return targetIds.mapNotNull { byId[it] }.ifEmpty { direct }
    }

    internal fun fetchQQPlaylistTracks(dissid: String, cookie: String?): List<MusicTrack> {
        val didNum = dissid.toLongOrNull() ?: return emptyList()
        val body = JSONObject().apply {
            put("comm", JSONObject().put("ct", 24).put("cv", 0).put("format", "json"))
            put("req", JSONObject().apply {
                put("module", "music.srfDissInfo.aiDissInfo")
                put("method", "uniform_get_Dissinfo")
                put("param", JSONObject().put("disstid", didNum).put("song_begin", 0).put("song_num", 100).put("onlysonglist", 0))
            })
        }.toString()
        val hdrs = buildMap {
            put("Referer", "https://y.qq.com/")
            put("User-Agent", UA)
            if (!cookie.isNullOrBlank()) put("Cookie", cookie)
        }
        val json = postJson("https://u.y.qq.com/cgi-bin/musicu.fcg", body, hdrs) ?: return emptyList()
        val arr = json.optJSONObject("req")?.optJSONObject("data")?.optJSONArray("songlist") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val mid = s.optString("mid").trim().takeIf { it.isNotEmpty() } ?: continue
                val name = MusicLyricsParser.decodeHtmlEntities(s.optString("name").ifBlank { s.optString("title") }.trim()).takeIf { it.isNotEmpty() } ?: continue
                val singers = s.optJSONArray("singer")
                val artistStr = parseJoinedNames(singers, "name").ifBlank { "未知歌手" }
                val singerMid = singers?.optJSONObject(0)?.optString("mid")?.takeIf { it.isNotBlank() }
                val al = s.optJSONObject("album")
                val alName = MusicLyricsParser.decodeHtmlEntities(al?.optString("name").orEmpty())
                val alMid = al?.optString("mid").orEmpty()
                val cover = if (alMid.isNotBlank()) "https://y.gtimg.cn/music/photo_new/T002R300x300M000$alMid.jpg" else ""
                val dur = s.optDouble("interval", 210.0).coerceAtLeast(30.0)
                add(MusicTrack("qq:$mid", name, artistStr, alName, cover, dur, MusicSourceKind.QQ.id, mid, qualityLabel = "SQ / 换源", entitlementName = MusicEntitlement.FULL.name, artistId = singerMid, albumId = alMid.takeIf { it.isNotBlank() }))
            }
        }
    }

    internal fun fetchKugouPlaylistTracks(globalCollectionId: String, cookie: String?): List<MusicTrack> {
        val (token, userid, _, dfid) = parseKugouCookie(cookie.orEmpty())
        val ts = (System.currentTimeMillis() / 1000L).toString()
        val bodyStr = """{"global_collection_id":"$globalCollectionId","page":1,"pagesize":100,"type":1}"""
        val qp = linkedMapOf("dfid" to dfid, "mid" to stableDeviceId, "uuid" to "-", "appid" to "1005", "clientver" to "11430", "clienttime" to ts)
        if (token.isNotBlank()) { qp["token"] = token; qp["userid"] = userid }
        qp["signature"] = kugouAndroidSign(qp, bodyStr)
        val json = postJson(
            "https://gateway.kugou.com/v4/get_list_info?${kugouQuery(qp)}",
            bodyStr,
            mapOf("User-Agent" to "Android15-1070-11083-46-0-DiscoveryDRADProtocol-wifi", "x-router" to "cloudlist.service.kugou.com", "dfid" to dfid, "mid" to stableDeviceId, "clienttime" to ts),
        ) ?: return emptyList()
        val songs = json.optJSONObject("data")?.optJSONArray("songs") ?: return emptyList()
        return buildList {
            for (i in 0 until songs.length()) {
                val s = songs.optJSONObject(i) ?: continue
                val hash = s.optString("hash").trim().takeIf { it.isNotEmpty() } ?: continue
                val raw = s.optString("name").trim().takeIf { it.isNotEmpty() } ?: continue
                val parts = raw.split(" - ")
                val artist = if (parts.size >= 2) parts[0].trim() else parseJoinedNames(s.optJSONArray("singerinfo"), "name").ifBlank { "未知歌手" }
                val title = if (parts.size >= 2) parts.drop(1).joinToString(" - ").trim() else raw
                val cover = secureHttps(s.optString("cover").replace("{size}", "400"))
                val dur = (s.optDouble("timelen", 210_000.0) / 1000.0).coerceAtLeast(30.0)
                add(MusicTrack("kugou:$hash", title, artist, s.optJSONObject("albuminfo")?.optString("name").orEmpty(), cover, dur, MusicSourceKind.KUGOU.id, hash, qualityLabel = "HQ 320k", entitlementName = MusicEntitlement.FULL.name))
            }
        }
    }

    // ── Charts (strictly from installed `type: "music"` plugins) ────────────────────────────────────

    internal val pluginChartCache = HashMap<String, ChartCacheEntry>()

    suspend fun fetchCharts(
        enabledSources: List<MusicSourceKind>,
        cookies: Map<MusicSourceKind, String> = emptyMap(),
        force: Boolean = false,
        pluginId: String? = null,
    ): List<MusicChart> = withContext(Dispatchers.IO) {
        val allPlugins = app.iduanju.IdjApp.instance.plugins.musicPlugins("charts")
        val allMF = app.iduanju.IdjApp.instance.musicFreeStore.enabledPlugins("topLists")
        val targets = if (!pluginId.isNullOrBlank()) allPlugins.filter { it.id == pluginId } else allPlugins
        val mfTargets = if (!pluginId.isNullOrBlank()) allMF.filter { it.pluginID == pluginId } else allMF
        // 只导入青听/洛雪（无榜单插件）时走公开榜单，按导入平台选源。
        if (targets.isEmpty() && mfTargets.isEmpty()) {
            return@withContext if (pluginId.isNullOrBlank()) fetchPublicCharts(cookies, force) else emptyList()
        }
        val now = System.currentTimeMillis()
        val buckets = coroutineScope {
            val idjTasks = targets.map { rec ->
                async {
                    val key = "${rec.id}:${rec.version}"
                    if (!force) {
                        synchronized(pluginChartCache) {
                            pluginChartCache[key]?.takeIf { now - it.fetchedAtMs < 15 * 60_000L }?.let { return@async it.charts }
                        }
                    }
                    val fetched = runCatching { PluginMusic(rec.id).charts(10) }.getOrDefault(emptyList())
                    if (fetched.isNotEmpty()) {
                        synchronized(pluginChartCache) { pluginChartCache[key] = ChartCacheEntry(now, fetched) }
                        synchronized(chartsById) { fetched.forEach { chartsById[it.id] = it } }
                    }
                    fetched
                }
            }
            val mfTasks = mfTargets.map { mf ->
                async {
                    val key = "mf:${mf.id}:${mf.version}"
                    if (!force) {
                        synchronized(pluginChartCache) {
                            pluginChartCache[key]?.takeIf { now - it.fetchedAtMs < 15 * 60_000L }?.let { return@async it.charts }
                        }
                    }
                    val fetched = runCatching { MusicFreeRuntime.fetchCharts(mf, 4) }.getOrDefault(emptyList())
                    if (fetched.isNotEmpty()) {
                        synchronized(pluginChartCache) { pluginChartCache[key] = ChartCacheEntry(now, fetched) }
                        synchronized(chartsById) { fetched.forEach { chartsById[it.id] = it } }
                    }
                    fetched
                }
            }
            (idjTasks + mfTasks).awaitAll().filter { it.isNotEmpty() }
        }
        val merged = ArrayList<MusicChart>()
        val maxDepth = buckets.maxOfOrNull { it.size } ?: 0
        for (i in 0 until maxDepth) {
            for (b in buckets) if (i < b.size) merged += b[i]
        }
        if (merged.isEmpty() && pluginId.isNullOrBlank()) fetchPublicCharts(cookies, force) else merged
    }

    internal suspend fun fetchNetEaseCharts(cookie: String?): List<MusicChart> = coroutineScope {
        val specs = listOf(
            Triple("3778678", "热歌榜", "每日更新 · 网易云最热单曲"),
            Triple("19723756", "飙升榜", "实时热度飙升 TOP30"),
            Triple("3779629", "新歌榜", "最新发行华语 / 欧美单曲"),
            Triple("2884035", "原创榜", "独立音乐人精选原创"),
        )
        specs.map { (id, name, sub) ->
            async {
                val url = "https://music.163.com/api/v6/playlist/detail?id=$id&n=30&s=0"
                val hdrs = buildMap {
                    put("Referer", "https://music.163.com/")
                    put("User-Agent", UA)
                    if (!cookie.isNullOrBlank()) put("Cookie", cookie)
                }
                val json = getJson(url, hdrs) ?: return@async null
                val tracksArr = json.optJSONObject("playlist")?.optJSONArray("tracks") ?: return@async null
                val tracks = ArrayList<MusicTrack>()
                for (i in 0 until minOf(tracksArr.length(), 30)) {
                    val t = tracksArr.optJSONObject(i) ?: continue
                    val tid = t.optLong("id", 0L).takeIf { it > 0 }?.toString() ?: continue
                    val title = t.optString("name").takeIf { it.isNotBlank() } ?: continue
                    val arArr = t.optJSONArray("ar")
                    val artists = parseJoinedNames(arArr, "name")
                    val arId = arArr?.optJSONObject(0)?.optLong("id", 0L)?.takeIf { it > 0 }?.toString()
                    val al = t.optJSONObject("al")
                    val album = al?.optString("name").orEmpty()
                    val alId = al?.optLong("id", 0L)?.takeIf { it > 0 }?.toString()
                    val cover = secureHttps(al?.optString("picUrl").orEmpty())
                    val dur = t.optDouble("dt", 0.0) / 1000.0
                    val fee = t.optInt("fee", 0)
                    val ent = if (fee == 0 || fee == 8) MusicEntitlement.FULL else MusicEntitlement.PREVIEW
                    val q = if (t.optJSONObject("sq") != null) "FLAC" else if (t.optJSONObject("h") != null) "HQ 320k" else "128k"
                    tracks += MusicTrack(
                        id = "netease:$tid",
                        title = title,
                        artist = artists.ifEmpty { "未知艺人" },
                        album = album,
                        coverURL = cover,
                        duration = dur,
                        sourceId = MusicSourceKind.NETEASE.id,
                        sourceTrackId = tid,
                        qualityLabel = q,
                        entitlementName = ent.name,
                        artistId = arId,
                        albumId = alId,
                    )
                }
                if (tracks.isEmpty()) return@async null
                MusicChart(
                    id = "netease-chart-$id",
                    name = name,
                    subtitle = sub,
                    sourceId = MusicSourceKind.NETEASE.id,
                    updatedLabel = "网易云 · 今日更新",
                    coverURLs = tracks.mapNotNull { it.coverURL.takeIf { u -> u.isNotBlank() } }.take(4),
                    tracks = tracks,
                )
            }
        }.awaitAll().filterNotNull()
    }

    internal suspend fun fetchQQCharts(): List<MusicChart> = coroutineScope {
        val specs = listOf(
            Triple(26, "QQ 热歌榜", "全站热门单曲风向标"),
            Triple(62, "QQ 飙升榜", "24 小时热度增速最快"),
            Triple(4, "QQ 流行指数榜", "全网社交流行热曲"),
            Triple(27, "QQ 新歌榜", "华语与国际新歌速递"),
        )
        specs.map { (topId, name, sub) ->
            async {
                val payload = JSONObject().apply {
                    put("detail", JSONObject().apply {
                        put("module", "musicToplist.ToplistInfoServer")
                        put("method", "GetDetail")
                        put("param", JSONObject().apply {
                            put("topId", topId)
                            put("offset", 0)
                            put("num", 30)
                        })
                    })
                }
                val json = postJson(
                    "https://u.y.qq.com/cgi-bin/musicu.fcg",
                    payload.toString(),
                    mapOf("Referer" to "https://y.qq.com/", "Origin" to "https://y.qq.com", "User-Agent" to UA),
                ) ?: return@async null
                val data = json.optJSONObject("detail")?.optJSONObject("data") ?: return@async null
                val arr = data.optJSONArray("songInfoList") ?: return@async null
                val tracks = ArrayList<MusicTrack>()
                for (i in 0 until minOf(arr.length(), 30)) {
                    val s = arr.optJSONObject(i) ?: continue
                    val mid = s.optString("mid").takeIf { it.isNotBlank() } ?: continue
                    val title = s.optString("title").ifBlank { s.optString("name") }.takeIf { it.isNotBlank() } ?: continue
                    val singerArr = s.optJSONArray("singer")
                    val artist = parseJoinedNames(singerArr, "name")
                    val singerMid = singerArr?.optJSONObject(0)?.optString("mid")?.takeIf { it.isNotBlank() }
                    val alb = s.optJSONObject("album")
                    val album = alb?.optString("name").orEmpty()
                    val albumMid = alb?.optString("mid").orEmpty()
                    val cover = if (albumMid.isNotBlank()) "https://y.gtimg.cn/music/photo_new/T002R500x500M000$albumMid.jpg" else ""
                    val dur = s.optDouble("interval", 0.0)
                    val fileObj = s.optJSONObject("file")
                    val hasFlac = (fileObj?.optLong("size_flac", 0L) ?: 0L) > 0L
                    tracks += MusicTrack(
                        id = "qq:$mid",
                        title = title,
                        artist = artist.ifEmpty { "未知艺人" },
                        album = album,
                        coverURL = cover,
                        duration = dur,
                        sourceId = MusicSourceKind.QQ.id,
                        sourceTrackId = mid,
                        qualityLabel = if (hasFlac) "FLAC" else "HQ",
                        entitlementName = MusicEntitlement.UNKNOWN.name,
                        artistId = singerMid,
                        albumId = albumMid.takeIf { it.isNotBlank() },
                    )
                }
                if (tracks.isEmpty()) return@async null
                MusicChart(
                    id = "qq-chart-$topId",
                    name = name,
                    subtitle = sub,
                    sourceId = MusicSourceKind.QQ.id,
                    updatedLabel = "QQ音乐 · 每日更新",
                    coverURLs = tracks.mapNotNull { it.coverURL.takeIf { u -> u.isNotBlank() } }.take(4),
                    tracks = tracks,
                )
            }
        }.awaitAll().filterNotNull()
    }

    internal suspend fun fetchKugouCharts(): List<MusicChart> = coroutineScope {
        // NOTE: mobilecdnbj.kugou.com has an SSL cert hostname mismatch on https://, so HTTP is required.
        val specs = listOf(
            Triple(8888, "酷狗 TOP500", "国民传唱金曲总榜"),
            Triple(6666, "酷狗飙升榜", "每日飙升黑马单曲"),
            Triple(31308, "内地榜", "华语内地热度排行"),
        )
        specs.map { (rankId, name, sub) ->
            async {
                val url = "http://mobilecdnbj.kugou.com/api/v3/rank/song?rankid=$rankId&page=1&pagesize=30&plat=0&version=9108"
                val json = getJson(url, mapOf("User-Agent" to UA)) ?: return@async null
                val list = json.optJSONObject("data")?.optJSONArray("info") ?: return@async null
                val tracks = ArrayList<MusicTrack>()
                for (i in 0 until minOf(list.length(), 30)) {
                    val item = list.optJSONObject(i) ?: continue
                    val hash = item.optString("hash").takeIf { it.isNotBlank() } ?: continue
                    val rawName = item.optString("filename").takeIf { it.isNotBlank() } ?: continue
                    val parts = rawName.split(" - ", limit = 2)
                    val artist = if (parts.size == 2) parts[0].trim() else "未知艺人"
                    val title = if (parts.size == 2) parts[1].trim() else rawName.trim()
                    val coverRaw = item.optString("trans_param").let {
                        item.optJSONObject("trans_param")?.optString("union_cover").orEmpty()
                    }
                    val cover = secureHttps(coverRaw.replace("{size}", "400"))
                    val dur = item.optDouble("duration", 0.0)
                    val q = if (item.optString("sqhash").isNotBlank()) "SQ" else "HQ"
                    tracks += MusicTrack(
                        id = "kugou:$hash",
                        title = title,
                        artist = artist,
                        album = item.optString("remark"),
                        coverURL = cover,
                        duration = dur,
                        sourceId = MusicSourceKind.KUGOU.id,
                        sourceTrackId = hash,
                        qualityLabel = q,
                        entitlementName = MusicEntitlement.UNKNOWN.name,
                    )
                }
                if (tracks.isEmpty()) return@async null
                MusicChart(
                    id = "kugou-chart-$rankId",
                    name = name,
                    subtitle = sub,
                    sourceId = MusicSourceKind.KUGOU.id,
                    updatedLabel = "酷狗 · 实时更新",
                    coverURLs = tracks.mapNotNull { it.coverURL.takeIf { u -> u.isNotBlank() } }.take(4),
                    tracks = tracks,
                )
            }
        }.awaitAll().filterNotNull()
    }

    // ── Multi-Source Search ─────────────────────────────────────────────────────────────────────────

    suspend fun searchPage(
        query: String,
        page: Int = 1,
        limitPerSource: Int = 50,
        enabledSources: List<MusicSourceKind>,
        nasTracks: List<MusicTrack>,
        cookies: Map<MusicSourceKind, String> = emptyMap(),
    ): MusicSearchPageResult = withContext(Dispatchers.IO) {
        val clean = query.trim()
        if (clean.isEmpty()) return@withContext MusicSearchPageResult(emptyList(), false, 0)
        val safePage = page.coerceAtLeast(1)
        val safeLimit = limitPerSource.coerceAtLeast(1)
        val qLower = clean.lowercase(Locale.ROOT)
        val localNas = if (safePage == 1) {
            nasTracks.filter {
                it.title.lowercase(Locale.ROOT).contains(qLower) ||
                    it.artist.lowercase(Locale.ROOT).contains(qLower) ||
                    it.album.lowercase(Locale.ROOT).contains(qLower)
            }
        } else {
            emptyList()
        }
        val plugins = app.iduanju.IdjApp.instance.plugins.musicPlugins("search")
        val mfPlugins = app.iduanju.IdjApp.instance.musicFreeStore.enabledPlugins("search")
        val queriedSources = plugins.size + mfPlugins.size + if (nasTracks.isNotEmpty()) 1 else 0
        val results = coroutineScope {
            val idjTasks = plugins.map { rec ->
                async {
                    runCatching { PluginMusic(rec.id).searchPage(clean, safePage, safeLimit) }
                        .getOrDefault(emptyList<MusicTrack>() to false)
                }
            }
            val mfTasks = mfPlugins.map { mf ->
                async {
                    runCatching { MusicFreeRuntime.searchPage(mf, clean, safePage, safeLimit) }
                        .getOrDefault(emptyList<MusicTrack>() to false)
                }
            }
            (idjTasks + mfTasks).awaitAll()
        }
        val anyHasMore = results.any { it.second }
        var buckets = results.map { it.first }.filter { it.isNotEmpty() }
        var publicQueried = 0
        if (buckets.isEmpty() && safePage == 1) {
            // 无搜索插件（只导入青听/洛雪，洛雪只解析不搜索）或插件全空：
            // 公开搜索聚合兜底秒出，播放仍走全部音源解析完整版。
            val platforms = publicChartPlatforms(importedPlatforms())
            val tasks = ArrayList<kotlinx.coroutines.Deferred<List<MusicTrack>>>()
            coroutineScope {
                if ("wy" in platforms) tasks += async {
                    runCatching { searchNetEase(clean, cookies[MusicSourceKind.NETEASE]) }.getOrDefault(emptyList())
                }
                if ("kg" in platforms) tasks += async {
                    runCatching { searchKugou(clean) }.getOrDefault(emptyList())
                }
                if (tasks.isEmpty()) tasks += async {
                    runCatching { searchNetEase(clean, cookies[MusicSourceKind.NETEASE]) }.getOrDefault(emptyList())
                }
                publicQueried = tasks.size
                buckets = tasks.awaitAll().filter { it.isNotEmpty() }
            }
        }
        val online = ArrayList<MusicTrack>()
        val maxLen = buckets.maxOfOrNull { it.size } ?: 0
        for (i in 0 until maxLen) {
            for (b in buckets) if (i < b.size) online += b[i]
        }
        val merged = (localNas + online).distinctBy { it.id }
        MusicSearchPageResult(
            tracks = merged,
            hasMore = anyHasMore && merged.isNotEmpty(),
            queriedSources = queriedSources + publicQueried,
        )
    }

    suspend fun searchAll(
        query: String,
        enabledSources: List<MusicSourceKind>,
        nasTracks: List<MusicTrack>,
        cookies: Map<MusicSourceKind, String> = emptyMap(),
    ): List<MusicTrack> = searchPage(
        query = query,
        page = 1,
        limitPerSource = 50,
        enabledSources = enabledSources,
        nasTracks = nasTracks,
        cookies = cookies,
    ).tracks

    internal fun searchNetEase(query: String, cookie: String?): List<MusicTrack> {
        // 旧 /api/search/get/web 已返回加密串解析为空；cloudsearch/pc 为当前可用公开搜索。
        val url = "https://music.163.com/api/cloudsearch/pc?s=${enc(query)}&type=1&limit=30&offset=0"
        val hdrs = buildMap {
            put("Referer", "https://music.163.com/")
            put("User-Agent", UA)
            if (!cookie.isNullOrBlank()) put("Cookie", cookie)
        }
        val json = getJson(url, hdrs) ?: return emptyList()
        val songs = json.optJSONObject("result")?.optJSONArray("songs") ?: return emptyList()
        return buildList {
            for (i in 0 until songs.length()) {
                val s = songs.optJSONObject(i) ?: continue
                val id = s.optLong("id", 0L).takeIf { it > 0 }?.toString() ?: continue
                val name = s.optString("name").takeIf { it.isNotBlank() } ?: continue
                val arArr = s.optJSONArray("ar") ?: s.optJSONArray("artists")
                val artist = parseJoinedNames(arArr, "name").ifEmpty { "未知艺人" }
                val arId = arArr?.optJSONObject(0)?.optLong("id", 0L)?.takeIf { it > 0 }?.toString()
                val alb = s.optJSONObject("al") ?: s.optJSONObject("album")
                val alId = alb?.optLong("id", 0L)?.takeIf { it > 0 }?.toString()
                val cover = secureHttps(alb?.optString("picUrl").orEmpty())
                val dur = (s.optDouble("dt", 0.0).takeIf { it > 0 } ?: s.optDouble("duration", 0.0)) / 1000.0
                val fee = s.optInt("fee", 0)
                val ent = if (fee == 0 || fee == 8) MusicEntitlement.FULL else MusicEntitlement.PREVIEW
                add(
                    MusicTrack(
                        id = "netease:$id",
                        title = name,
                        artist = artist,
                        album = alb?.optString("name").orEmpty(),
                        coverURL = cover,
                        duration = dur,
                        sourceId = MusicSourceKind.NETEASE.id,
                        sourceTrackId = id,
                        qualityLabel = "HQ",
                        entitlementName = ent.name,
                        artistId = arId,
                        albumId = alId,
                    ),
                )
            }
        }
    }


    internal fun searchKugou(query: String): List<MusicTrack> {
        val url = "https://mobileservice.kugou.com/api/v3/search/song?format=json&keyword=${enc(query)}&page=1&pagesize=15&showtype=1"
        val json = getJson(url, mapOf("User-Agent" to UA)) ?: return emptyList()
        val list = json.optJSONObject("data")?.optJSONArray("info") ?: return emptyList()
        return buildList {
            for (i in 0 until list.length()) {
                val s = list.optJSONObject(i) ?: continue
                val hash = s.optString("hash").takeIf { it.isNotBlank() } ?: continue
                val title = s.optString("songname").takeIf { it.isNotBlank() } ?: continue
                val artist = s.optString("singername").ifBlank { "未知艺人" }
                add(
                    MusicTrack(
                        id = "kugou:$hash",
                        title = title,
                        artist = artist,
                        album = s.optString("album_name"),
                        coverURL = "",
                        duration = s.optDouble("duration", 0.0),
                        sourceId = MusicSourceKind.KUGOU.id,
                        sourceTrackId = hash,
                        qualityLabel = "HQ",
                        entitlementName = MusicEntitlement.UNKNOWN.name,
                    ),
                )
            }
        }
    }

    internal fun searchITunes(query: String): List<MusicTrack> {
        val url = "https://itunes.apple.com/search?term=${enc(query)}&country=TW&entity=song&limit=10"
        val json = getJson(url, mapOf("User-Agent" to UA)) ?: return emptyList()
        val results = json.optJSONArray("results") ?: return emptyList()
        return buildList {
            for (i in 0 until results.length()) {
                val r = results.optJSONObject(i) ?: continue
                val tid = r.optLong("trackId", 0L).takeIf { it > 0 }?.toString() ?: continue
                val title = r.optString("trackName").takeIf { it.isNotBlank() } ?: continue
                val artist = r.optString("artistName").ifBlank { "未知艺人" }
                val preview = r.optString("previewUrl").takeIf { it.isNotBlank() }
                val cover = r.optString("artworkUrl100").replace("100x100", "500x500")
                add(
                    MusicTrack(
                        id = "itunes:$tid",
                        title = title,
                        artist = artist,
                        album = r.optString("collectionName"),
                        coverURL = cover,
                        duration = r.optDouble("trackTimeMillis", 0.0) / 1000.0,
                        sourceId = MusicSourceKind.ITUNES.id,
                        sourceTrackId = tid,
                        streamURL = preview,
                        qualityLabel = "AAC 试听",
                        entitlementName = MusicEntitlement.PREVIEW.name,
                    ),
                )
            }
        }
    }

    // ── Stream Resolution & Auto-Fallback ───────────────────────────────────────────────────────────


    /** Last stream-probe failure stage (for user-facing diagnostics). */
    @Volatile var lastProbeStage: String? = null
        private set

    /** Per-source resolve stages of the last race (mini-bar diagnostics). */
    @Volatile var lastResolveDiag: String? = null
        private set

    /**
     * Hard-dead probe stages: the URL itself is gone or not audio.
     * Everything else (403/5xx/timeout/connection/format) is soft: on a
     * real device the probe can be rejected (VPN egress, CDN Range/UA
     * rules) while the player would still play, so a soft failure must
     * not kill the line -- hand it to the player and auto-advance on a
     * real playback error instead (build 158: sandbox resolved fine,
     * device showed no playable line for every song).
     */
    internal fun probeStageIsHard(stage: String): Boolean =
        stage == "HTTP 404" || stage == "HTTP 410" || stage == "返回网页而非音频" ||
            stage == "地址无效" || stage == "缓存文件损坏" || stage == "本地文件无法读取"

    /** Browser UA + platform Referer defaults for probe/player requests. */
    internal fun streamHeaders(res: ResolvedAudio): Map<String, String> {
        val out = LinkedHashMap(res.headers)
        if (out.keys.none { it.equals("User-Agent", true) }) out["User-Agent"] = UA
        if (out.keys.none { it.equals("Referer", true) }) {
            val host = runCatching { java.net.URI(res.url).host.orEmpty() }.getOrDefault("")
            val ref = when {
                "163.com" in host || "126.net" in host -> "https://music.163.com/"
                "kugou" in host -> "https://www.kugou.com/"
                "kuwo" in host -> "https://www.kuwo.cn/"
                "qq.com" in host -> "https://y.qq.com/"
                "migu" in host -> "https://m.music.migu.cn/"
                else -> null
            }
            if (ref != null) out["Referer"] = ref
        }
        return out
    }

    /**
     * Verify a resolved stream is actually playable before it wins the race:
     * range-GET the first bytes with the exact headers the player will use.
     * Returns null when playable, otherwise a short failure stage
     * (e.g. "HTTP 403", "返回网页而非音频"). Resolution success alone used
     * to win, so a dead FLAC line from an aggregate source stopped playback
     * at 0:00 and manual source switching hit the same unverified lines.
     */
    suspend fun probeResolved(res: ResolvedAudio, timeoutMs: Long = 2_500L): String? = withContext(Dispatchers.IO) {
        val stage = runCatching { probeResolvedBlocking(res, timeoutMs) }
            .getOrElse { e -> "连接失败（${e.javaClass.simpleName}）" }
        if (stage != null) lastProbeStage = stage
        stage
    }

    private fun probeResolvedBlocking(res: ResolvedAudio, timeoutMs: Long = 2_500L): String? {
        if (res.url.startsWith("file://")) {
            val f = java.io.File(res.url.removePrefix("file://"))
            if (!f.isFile || f.length() <= 16_000L) return "缓存文件损坏"
            val head = ByteArray(16)
            val n = f.inputStream().use { it.read(head) }
            return if (n > 0 && looksLikeAudio(head, n)) null else "缓存文件损坏"
        }
        if (res.url.startsWith("content://")) {
            val head = ByteArray(16)
            val n = app.iduanju.IdjApp.instance.contentResolver
                .openInputStream(android.net.Uri.parse(res.url))?.use { it.read(head) } ?: -1
            return if (n > 0 && looksLikeAudio(head, n)) null else "本地文件无法读取"
        }
        if (!res.url.startsWith("http://") && !res.url.startsWith("https://")) return "地址无效"
        val b = Request.Builder().url(res.url).header("Range", "bytes=0-4095")
        streamHeaders(res).forEach { (k, v) ->
            if (!k.equals("Range", true) && !k.equals("Host", true)) b.header(k, v)
        }
        val client = directClient.newBuilder()
            .connectTimeout(minOf(timeoutMs, 2_000L), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs + 500L, TimeUnit.MILLISECONDS)
            .build()
        client.newCall(b.build()).execute().use { resp ->
            if (!resp.isSuccessful) return "HTTP ${resp.code}"
            val ct = resp.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
            if (ct.contains("text/html") || ct.contains("application/json")) return "返回网页而非音频"
            val body = resp.body ?: return "空响应"
            val src = body.source()
            src.request(1024)
            val buf = src.buffer
            val n = minOf(buf.size, 1024L).toInt()
            if (n <= 0) return "空响应"
            val head = buf.clone().readByteArray(n.toLong())
            if (head[0] == '<'.code.toByte() || head[0] == '{'.code.toByte()) return "返回网页而非音频"
            if (looksLikeAudio(head, n)) return null
            // Unknown container but served as audio: let the player try.
            if (ct.startsWith("audio/") || ct.contains("octet-stream")) return null
            return "格式无法识别"
        }
    }

    internal fun looksLikeAudio(head: ByteArray, n: Int): Boolean {
        if (n < 4) return false
        fun str(off: Int, len: Int) = String(head, off, minOf(len, n - off), Charsets.US_ASCII)
        if (str(0, 4) == "fLaC" || str(0, 3) == "ID3" || str(0, 4) == "OggS" || str(0, 4) == "RIFF") return true
        if (n >= 8 && str(4, 4) == "ftyp") return true
        if (str(0, 7) == "#EXTM3U") return true
        val b0 = head[0].toInt() and 0xFF
        val b1 = head[1].toInt() and 0xFF
        // MP3/ADTS frame sync.
        if (b0 == 0xFF && (b1 and 0xE0) == 0xE0) return true
        return false
    }

    // Resolved-line cache: replaying the same track starts instantly
    // instead of re-racing every source (QingMusic-style fast path).
    private val resolvedCache = java.util.concurrent.ConcurrentHashMap<String, Pair<ResolvedAudio, Long>>()
    private fun resolvedCacheKey(track: MusicTrack, q: MusicAudioQuality) = "${track.id}|${q.id}"
    internal fun cachedResolved(track: MusicTrack, q: MusicAudioQuality): ResolvedAudio? {
        val hit = resolvedCache[resolvedCacheKey(track, q)] ?: return null
        if (System.currentTimeMillis() - hit.second > 10 * 60_000L) {
            resolvedCache.remove(resolvedCacheKey(track, q)); return null
        }
        return hit.first
    }
    internal fun storeResolved(track: MusicTrack, q: MusicAudioQuality, res: ResolvedAudio) {
        if (res.entitlement == MusicEntitlement.FULL && !res.isCached) {
            if (resolvedCache.size > 128) resolvedCache.clear()
            resolvedCache[resolvedCacheKey(track, q)] = res to System.currentTimeMillis()
        }
    }
    fun invalidateResolved(url: String) {
        resolvedCache.entries.removeIf { it.value.first.url == url }
    }

    suspend fun resolveStream(
        track: MusicTrack,
        cachedFilePath: String?,
        enabledSources: List<MusicSourceKind>,
        nasTracks: List<MusicTrack>,
        cookies: Map<MusicSourceKind, String>,
        autoFallback: Boolean,
        preferredQuality: MusicAudioQuality = MusicAudioQuality.HIRES,
    ): ResolvedAudio? = withContext(Dispatchers.IO) {
        cachedResolved(track, preferredQuality)?.let { return@withContext it }
        if (!cachedFilePath.isNullOrBlank()) {
            val cachedFile = java.io.File(cachedFilePath)
            val ext = cachedFile.extension.lowercase(Locale.ROOT)
            val isCachedLossless = ext == "flac" || ext == "wav"
            val wantsLossless = preferredQuality == MusicAudioQuality.HIRES || preferredQuality == MusicAudioQuality.LOSSLESS
            val isLoggedInOnline = track.pluginId?.let { app.iduanju.IdjApp.instance.pluginAccounts.isLoggedIn(it) } == true
            val shouldUpgradeLossyCache = isLoggedInOnline && wantsLossless && !isCachedLossless
            val cacheHead = ByteArray(16)
            val cacheHeadN = runCatching { cachedFile.inputStream().use { it.read(cacheHead) } }.getOrDefault(0)
            val cacheValid = cacheHeadN > 0 && looksLikeAudio(cacheHead, cacheHeadN)
            if (!shouldUpgradeLossyCache && cacheValid) {
                val fileBytes = runCatching { cachedFile.length() }.getOrDefault(0L)
                val estKbps = if (track.duration > 10.0 && fileBytes > 0L) ((fileBytes * 8.0) / (track.duration * 1000.0)).toInt() else 0
                val qLabel = when {
                    isCachedLossless && estKbps >= 1200 -> "Hi-Res 母带 · 离线缓存"
                    isCachedLossless -> "FLAC 无损 · 离线缓存"
                    ext == "mp3" && estKbps >= 260 -> "HQ 320k · 离线缓存"
                    ext == "mp3" -> "MP3 · 离线缓存"
                    ext == "m4a" || ext == "aac" -> "AAC · 离线缓存"
                    else -> "${track.qualityLabel} · 离线缓存"
                }
                return@withContext ResolvedAudio(
                    url = "file://$cachedFilePath",
                    headers = emptyMap(),
                    actualSource = track.source,
                    qualityLabel = qLabel,
                    entitlement = MusicEntitlement.FULL,
                    isCached = true,
                )
            }
        }

        // Direct NAS / pre-populated stream. A marked trial stream must
        // NOT short-circuit here (recommendation tracks often carry one):
        // keep it as the preview fallback and race every source below.
        var bestPreview: ResolvedAudio? = null
        if (!track.streamURL.isNullOrBlank()) {
            val hdrs = HashMap<String, String>()
            track.extraMeta?.filterKeys { it.startsWith("header:") }
                ?.forEach { (k, v) -> hdrs[k.removePrefix("header:")] = v }
            track.extraMeta?.get("headersJson")?.let { raw ->
                runCatching {
                    val o = JSONObject(raw)
                    for (k in o.keys()) hdrs[k] = o.optString(k)
                }
            }
            val direct = ResolvedAudio(
                url = track.streamURL,
                headers = hdrs,
                actualSource = track.source,
                qualityLabel = track.qualityLabel,
                entitlement = if (track.source.isNAS) MusicEntitlement.FULL else track.entitlement,
                isCached = false,
            )
            if (direct.entitlement != MusicEntitlement.PREVIEW) {
                val stage = probeResolved(direct)
                if (stage == null) { storeResolved(track, preferredQuality, direct); return@withContext direct }
                // Soft probe failure: keep the direct line as unverified
                // fallback for the player to try; hard-dead: exclude it.
                val hard = probeStageIsHard(stage)
                return@withContext raceResolveCandidates(
                    track, nasTracks, preferredQuality,
                    excludingUrls = if (hard) setOf(direct.url) else emptySet(),
                    initialPreview = null, cookies = cookies,
                    initialUnverified = if (hard) null else direct,
                )?.also { storeResolved(track, preferredQuality, it) }
            }
            bestPreview = direct
        }

        // ALL imported/enabled sources resolve CONCURRENTLY: own plugin,
        // every LX script, NAS match, cross idj1 plugins and cross
        // MusicFree plugins race together; first FULL wins, slow sources
        // time out and are skipped. The old chain resolved the own source
        // first and walked fallbacks serially (and returned a preview
        // untouched when auto-fallback was off), so recommendation tracks
        // played 30s trials.
        raceResolveCandidates(track, nasTracks, preferredQuality, excludingUrls = emptySet(), bestPreview, cookies)
            ?.also { storeResolved(track, preferredQuality, it) }
    }

    private data class RaceResult(val res: ResolvedAudio?, val verified: Boolean, val diag: String)

    private suspend fun raceResolveCandidates(
        track: MusicTrack,
        nasTracks: List<MusicTrack>,
        preferredQuality: MusicAudioQuality,
        excludingUrls: Set<String>,
        initialPreview: ResolvedAudio?,
        cookies: Map<MusicSourceKind, String> = emptyMap(),
        initialUnverified: ResolvedAudio? = null,
    ): ResolvedAudio? = coroutineScope {
        val ia = app.iduanju.IdjApp.instance
        val (lxSources, _) = runCatching { ia.lxMusicStore.snapshotForResolver() }
            .getOrDefault(emptyList<LXMusicSourceConfig>() to false)
        // QingMusic-style fast lane: priority lines resolve immediately,
        // first probe-verified FULL line starts at once. A soft probe
        // failure (403/timeout/connection on device network) no longer
        // kills the line: it is kept unverified and handed to the
        // player if nothing verified wins; playback error then
        // auto-advances. Cross plugins hedged after 1.2s.
        val jobs = mutableListOf<Triple<Long, String, suspend () -> ResolvedAudio?>>()

        track.pluginId?.let { pid ->
            jobs += Triple(0L, "本源插件") {
                if (pid.startsWith("mf:")) {
                    ia.musicFreeStore.plugin(pid)?.let { mf ->
                        runCatching { MusicFreeRuntime.resolveAudio(mf, track, preferredQuality) }.getOrNull()
                    }
                } else {
                    runCatching { PluginMusic(pid).play(track, preferredQuality) }.getOrNull()
                }
            }
        }
        for ((idx, cfg) in lxSources.withIndex()) {
            jobs += Triple(idx * 150L, "洛雪·${cfg.name}") {
                LXMusicRuntime.resolveFromSource(cfg, track, preferredQuality, requireEnabled = false)
            }
        }
        val qingLines = runCatching { QingSourceStore.get(ia).activeLines() }.getOrDefault(emptyList())
        for ((idx, line) in qingLines.withIndex()) {
            jobs += Triple(idx * 100L, line.name) {
                var res: ResolvedAudio? = null
                val kind = line.kind
                if (kind != null) {
                    val rec = ia.plugins.musicPluginsAll("search")
                        .firstOrNull { MusicSourceKind.fromPluginId(it.id) == kind && it.id != track.pluginId }
                    if (rec != null) {
                        val prov = PluginMusic(rec.id)
                        val hits = runCatching { prov.search("${track.title} ${track.primaryArtistName}", 6) }
                            .getOrDefault(emptyList())
                        val match = bestMatch(track, hits)
                        if (match != null) res = runCatching { prov.play(match, preferredQuality) }.getOrNull()
                    }
                }
                if (res == null) {
                    val lxCfg = lxSources.firstOrNull { it.sources.containsKey(line.platform) }
                    if (lxCfg != null) {
                        res = LXMusicRuntime.resolveFromSource(lxCfg, track, preferredQuality, requireEnabled = false)
                    }
                }
                res?.copy(qualityLabel = "${line.name} · ${res.qualityLabel}")
            }
        }
        jobs += Triple(0L, "NAS") {
            bestMatch(track, nasTracks)?.takeIf { !it.streamURL.isNullOrBlank() }?.let { match ->
                ResolvedAudio(
                    url = match.streamURL!!,
                    headers = emptyMap(),
                    actualSource = match.source,
                    qualityLabel = "NAS 原声 · ${match.qualityLabel}",
                    entitlement = MusicEntitlement.FULL,
                    isCached = false,
                )
            }
        }
        // Public direct resolve in parallel: own platform + Kuwo/Migu/
        // NetEase/Kugou/QQ cross search.
        for ((delayMs, name, job) in publicResolveJobs(track, cookies, preferredQuality)) {
            jobs += Triple(delayMs, name) { job() }
        }
        for (rec in ia.plugins.musicPluginsAll("search").filter { it.id != track.pluginId }) {
            jobs += Triple(1_200L, rec.name) {
                val prov = PluginMusic(rec.id)
                val hits = runCatching { prov.search("${track.title} ${track.primaryArtistName}", 6) }
                    .getOrDefault(emptyList())
                val match = bestMatch(track, hits)
                if (match == null) null else runCatching { prov.play(match, preferredQuality) }.getOrNull()
            }
        }
        for (mf in ia.musicFreeStore.allPlugins("search").filter { it.pluginID != track.pluginId }) {
            jobs += Triple(1_200L, "MusicFree·${mf.name}") {
                val hits = runCatching { MusicFreeRuntime.search(mf, "${track.title} ${track.primaryArtistName}", 1, 6) }
                    .getOrDefault(emptyList())
                val match = bestMatch(track, hits)
                if (match == null) null else runCatching { MusicFreeRuntime.resolveAudio(mf, match, preferredQuality) }.getOrNull()
            }
        }

        val results = Channel<RaceResult>(Channel.UNLIMITED)
        val launched = jobs.map { (startDelayMs, name, job) ->
            launch {
                if (startDelayMs > 0) delay(startDelayMs)
                val outcome = runCatching { withTimeoutOrNull(7_000L) { job() } }
                val res = outcome.getOrNull()
                val result = when {
                    outcome.isFailure -> RaceResult(null, false, "$name 异常${outcome.exceptionOrNull()?.javaClass?.simpleName}")
                    res == null -> RaceResult(null, false, "$name 无结果")
                    res.url.isBlank() || res.url in excludingUrls -> RaceResult(null, false, "$name 已排除")
                    res.entitlement == MusicEntitlement.PREVIEW ->
                        RaceResult(res, false, "$name 试听")
                    else -> {
                        val stage = probeResolved(res)
                        when {
                            stage == null -> RaceResult(res, true, "$name 可播")
                            probeStageIsHard(stage) -> RaceResult(null, false, "$name 探测$stage")
                            else -> RaceResult(res, false, "$name 探测$stage·未验证试播")
                        }
                    }
                }
                results.trySend(result)
            }
        }
        val previews = mutableListOf<ResolvedAudio>()
        initialPreview?.let { previews += it }
        val unknowns = mutableListOf<ResolvedAudio>()
        val unverifiedFull = mutableListOf<ResolvedAudio>()
        initialUnverified?.let { unverifiedFull += it }
        val diags = mutableListOf<String>()
        var remaining = launched.size
        val startedAt = System.currentTimeMillis()
        var deadline = startedAt + if (previews.isNotEmpty()) 4_500L else 9_000L
        if (unverifiedFull.isNotEmpty()) deadline = minOf(deadline, startedAt + 3_000L)
        while (remaining > 0) {
            val waitMs = deadline - System.currentTimeMillis()
            if (waitMs <= 0) break
            val r = withTimeoutOrNull(waitMs) { results.receive() } ?: break
            remaining--
            diags += r.diag
            val res = r.res ?: continue
            when (res.entitlement) {
                MusicEntitlement.FULL, MusicEntitlement.CACHED -> {
                    if (r.verified) {
                        launched.forEach { it.cancel() }
                        lastResolveDiag = diags.joinToString("；")
                        return@coroutineScope res
                    }
                    if (unverifiedFull.none { it.url == res.url }) {
                        if (unverifiedFull.isEmpty()) {
                            // Short grace for a verified line to overtake.
                            deadline = minOf(deadline, System.currentTimeMillis() + 2_500L)
                        }
                        unverifiedFull += res
                    }
                }
                MusicEntitlement.UNKNOWN -> {
                    if (unknowns.none { it.url == res.url }) {
                        if (unknowns.isEmpty() && unverifiedFull.isEmpty()) {
                            deadline = minOf(deadline, System.currentTimeMillis() + 700L)
                        }
                        unknowns += res
                    }
                }
                MusicEntitlement.PREVIEW -> {
                    if (previews.none { it.url == res.url }) {
                        if (previews.isEmpty() && unknowns.isEmpty() && unverifiedFull.isEmpty()) {
                            deadline = minOf(deadline, System.currentTimeMillis() + 3_000L)
                        }
                        previews += res
                    }
                }
            }
        }
        launched.forEach { it.cancel() }
        lastResolveDiag = diags.joinToString("；").ifBlank { null }
        // Nothing verified: player tries unverified full / unknown /
        // preview in that order; a real playback error auto-advances
        // through the catalog instead of reporting no line at all.
        unverifiedFull.firstOrNull()?.let { return@coroutineScope it }
        unknowns.firstOrNull()?.let { return@coroutineScope it }
        if (previews.isNotEmpty()) {
            val probeResults = Channel<ResolvedAudio?>(Channel.UNLIMITED)
            val probeJobs = previews.map { cand ->
                launch { probeResults.trySend(if (probeResolved(cand) == null) cand else null) }
            }
            var left = probeJobs.size
            while (left > 0) {
                val cand = withTimeoutOrNull(3_000L) { probeResults.receive() } ?: break
                left--
                if (cand != null) {
                    probeJobs.forEach { it.cancel() }
                    return@coroutineScope cand
                }
            }
            probeJobs.forEach { it.cancel() }
            // Even a probe-failed preview is played (labelled) rather
            // than reporting no line; player error will surface stage.
            return@coroutineScope previews.first()
        }
        null
    }

    suspend fun resolveFallbackStream(
        track: MusicTrack,
        excludingUrls: Set<String>,
        cookies: Map<MusicSourceKind, String>,
        requireFull: Boolean = false,
    ): ResolvedAudio? = withContext(Dispatchers.IO) {
        val ia = app.iduanju.IdjApp.instance
        val prefQ = ia.musicStore.settings.preferredQuality
        val res = raceResolveCandidates(
            track = track,
            nasTracks = ia.musicStore.nasTracks,
            preferredQuality = prefQ,
            excludingUrls = excludingUrls,
            initialPreview = null,
            cookies = cookies,
        )
        if (requireFull && res?.entitlement != MusicEntitlement.FULL) null else res
    }


    @Volatile internal var cachedNetEaseAnonCookie: Pair<String, Long>? = null


    sealed class NetEaseSMSResult {
        data object Sent : NetEaseSMSResult()
        data class Failed(val message: String) : NetEaseSMSResult()
    }

    sealed class NetEasePhoneLoginResult {
        data class Authorized(val cookie: String, val nickname: String?, val avatarURL: String?) : NetEasePhoneLoginResult()
        data class RequiresWebOrQR(val message: String) : NetEasePhoneLoginResult()
        data class Failed(val message: String) : NetEasePhoneLoginResult()
    }

    data class NetEaseQRSession(
        val key: String,
        val url: String,
        val deviceId: String,
    )

    sealed class NetEaseQRPoll {
        data object Waiting : NetEaseQRPoll()
        data class Scanned(val nickname: String?) : NetEaseQRPoll()
        data object Expired : NetEaseQRPoll()
        data class Refused(val message: String) : NetEaseQRPoll()
        data class Authorized(val cookie: String) : NetEaseQRPoll()
        data class Failed(val message: String) : NetEaseQRPoll()
    }

    data class KugouQRSession(
        val key: String,
        val imageBase64: String?,
        val qrText: String,
    )

    sealed class KugouQRPoll {
        data object Waiting : KugouQRPoll()
        data class Scanned(val nickname: String?) : KugouQRPoll()
        data object Expired : KugouQRPoll()
        data class Authorized(val cookie: String, val nickname: String?, val avatarURL: String?) : KugouQRPoll()
        data class Failed(val message: String) : KugouQRPoll()
    }

    internal const val NETEASE_PC_APPVER = "3.1.17.204416"
    internal const val NETEASE_PC_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/91.0.4472.164 NeteaseMusicDesktop/3.1.17.204416 Safari/537.36"
    internal val secureRandom = java.security.SecureRandom()


    enum class KugouQRKind(val label: String) {
        KUGOU("酷狗扫码"),
        WECHAT("微信扫码"),
    }

    data class KugouWeChatQRSession(
        val uuid: String,
        val imageBase64: String?,
        val qrText: String,
    )

    internal const val KUGOU_PUB_KEY_B64 =
        "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDIAG7QOELSYoIJvTFJhMpe1s/gbjDJX51HBNnEl5HXqTW6lQ7LC8jr9fWZTwusknp+sVGzwd40MwP6U5yDE27M/X1+UR4tvOGOqp94TJtQ1EPnWGWXngpeIW5GxoQGao1rmYWAu6oi1z9XkChrsUdC6DJE5E221wf/4WLFxwAtRQIDAQAB"
    internal const val KUGOU_ANDROID_SALT = "OIlwieks28dk2k092lksi2UIkp"
    internal const val KUGOU_WX_APPID = "wx79f2c4418704b4f8"
    internal const val KUGOU_WX_SECRET = "4efcab88b700769e376e3f6087b8abc9"


    sealed class QQSMSResult {
        data object Sent : QQSMSResult()
        data class CaptchaRequired(val securityURL: String?) : QQSMSResult()
        data class Failed(val message: String) : QQSMSResult()
    }

    sealed class QQPhoneLoginResult {
        data class Authorized(val cookie: String, val nickname: String?, val avatarURL: String?) : QQPhoneLoginResult()
        data class Failed(val message: String) : QQPhoneLoginResult()
    }

    enum class QQQRKind(val label: String) {
        QQ("QQ 扫码"),
        WECHAT("微信扫码"),
    }

    data class QQQRSession(
        val kind: QQQRKind,
        val identifier: String,
        val imageBytes: ByteArray,
    )

    sealed class QQQRPoll {
        data object Waiting : QQQRPoll()
        data object Scanned : QQQRPoll()
        data object Expired : QQQRPoll()
        data object Refused : QQQRPoll()
        data class Authorized(val cookie: String, val nickname: String?, val avatarURL: String?) : QQQRPoll()
        data class Failed(val message: String) : QQQRPoll()
    }

    internal const val QQ_QIMEI_PUB_B64 =
        "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDEIxgwoutfwoJxcGQeedgP7FG9qaIuS0qzfR8gWkrkTZKM2iWHn2ajQpBRZjMSoSf6+KJGvar2ORhBfpDXyVtZCKpqLQ+FLkpncClKVIrBwv6PHyUvuCb0rIarmgDnzkfQAqVufEtR64iazGDKatvJ9y6B9NMbHddGSAUmRTCrHQIDAQAB"
    @Volatile internal var cachedQimei36: Pair<String, Long>? = null


    class QishuiQRSession(
        val token: String,
        val imageBase64: String?,
        val qrText: String,
        val initialCookie: String,
        val deviceId: String = qishuiDeviceProfile().first,
        val installId: String = qishuiDeviceProfile().second,
        val msToken: String = randomQishuiMsToken(),
        val verifyPortraitId: String = "${java.util.UUID.randomUUID().toString().lowercase(java.util.Locale.ROOT)}.login",
        val isFrontier: Boolean = false,
    ) {
        private val lock = Any()
        private val cookieJar: LinkedHashMap<String, String> = parseCookiePairs(initialCookie)
        private var cooldownUntilMs: Long = 0L
        private var lastResult: QishuiQRPoll? = null

        fun mergeCookies(pairs: Map<String, String>) {
            if (pairs.isEmpty()) return
            synchronized(lock) {
                for ((k, v) in pairs) {
                    if (k.isNotBlank() && v.isNotBlank()) cookieJar[k] = v
                }
            }
        }

        fun mergeSetCookies(headers: List<String>) {
            if (headers.isEmpty()) return
            val skipAttrs = setOf("path", "domain", "expires", "max-age", "samesite", "secure", "httponly")
            synchronized(lock) {
                for (sc in headers) {
                    val p = sc.substringBefore(';').trim()
                    val idx = p.indexOf('=')
                    if (idx > 0) {
                        val k = p.substring(0, idx).trim()
                        val v = p.substring(idx + 1).trim()
                        if (k.isNotEmpty() && v.isNotEmpty() && k.lowercase(java.util.Locale.ROOT) !in skipAttrs) {
                            cookieJar[k] = v
                        }
                    }
                }
            }
        }

        fun snapshotCookies(): LinkedHashMap<String, String> = synchronized(lock) { LinkedHashMap(cookieJar) }

        fun currentCookieHeader(): String = synchronized(lock) {
            cookieJar.entries.joinToString("; ") { "${it.key}=${it.value}" }
        }

        fun csrfToken(): String? = synchronized(lock) { cookieJar["passport_csrf_token"] }

        fun activeCooldownResult(nowMs: Long = System.currentTimeMillis()): QishuiQRPoll? = synchronized(lock) {
            if (nowMs < cooldownUntilMs) lastResult ?: QishuiQRPoll.Waiting else null
        }

        fun markCooldown(durationMs: Long, fallback: QishuiQRPoll = QishuiQRPoll.Waiting, nowMs: Long = System.currentTimeMillis()): QishuiQRPoll = synchronized(lock) {
            cooldownUntilMs = nowMs + durationMs
            if (lastResult == null) lastResult = fallback
            lastResult ?: fallback
        }

        fun recordResult(result: QishuiQRPoll) {
            synchronized(lock) { lastResult = result }
        }
    }

    sealed class QishuiQRPoll {
        data object Waiting : QishuiQRPoll()
        data object Scanned : QishuiQRPoll()
        data object Expired : QishuiQRPoll()
        data object Refused : QishuiQRPoll()
        data class Authorized(val cookie: String, val nickname: String?, val avatarURL: String?) : QishuiQRPoll()
        data class NeedWebFallback(val message: String) : QishuiQRPoll()
        data class Failed(val message: String) : QishuiQRPoll()
    }

    sealed class QishuiQRParsedEvent {
        data object Waiting : QishuiQRParsedEvent()
        data object Scanned : QishuiQRParsedEvent()
        data object Expired : QishuiQRParsedEvent()
        data object Refused : QishuiQRParsedEvent()
        data object RateLimited : QishuiQRParsedEvent()
        data class SecondVerifyRequired(val description: String) : QishuiQRParsedEvent()
        data class Confirmed(val extraCookies: Map<String, String>, val redirectUrl: String) : QishuiQRParsedEvent()
        data class Failed(val message: String) : QishuiQRParsedEvent()
    }

    @Volatile internal var cachedQishuiDiscoverTracks: List<MusicTrack> = emptyList()


    internal data class QishuiSEOResult(
        val audioUrl: String?,
        val qualityLabel: String,
        val isPreview: Boolean,
        val streamDurationSec: Double,
        val lyric: String?,
    )


    internal const val NAS_PAGE_SIZE = 200
    internal const val NAS_MAX_TRACKS = 10_000

}
