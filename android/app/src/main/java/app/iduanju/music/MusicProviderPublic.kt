package app.iduanju.music

import app.iduanju.music.MusicProviderHub.ResolvedAudio
import okhttp3.Request

/**
 * Public direct resolvers for chart/playlist tracks.
 *
 * Build 157 home content comes from public charts/playlists when no
 * chart plugin is installed. Those tracks carry no streamURL and no
 * pluginId, and the resolve race only contained plugin/LX/QingMusic
 * delegation jobs -- with only a QingMusic config imported (no plugin,
 * no LX script to delegate to) NO job could resolve, so tapping a song
 * silently failed while the mini bar showed the track. These resolvers
 * give every public track a real path: own-platform direct resolve
 * (NetEase enhance/outer, Kugou, QQ vkey with login cookie) plus
 * cross-platform public search (Kuwo/NetEase/Kugou) racing alongside
 * the imported sources. Full version wins; a preview is returned only
 * as a labelled fallback.
 */

internal fun MusicProviderHub.netEaseLevel(q: MusicAudioQuality): Pair<String, String> = when (q) {
    MusicAudioQuality.HIRES -> "hires" to "flac"
    MusicAudioQuality.LOSSLESS -> "lossless" to "flac"
    MusicAudioQuality.EXHIGH -> "exhigh" to "mp3"
    MusicAudioQuality.STANDARD -> "standard" to "mp3"
}

/** Own-platform direct resolve for a public chart/playlist track. */
internal fun MusicProviderHub.resolvePublicOwn(
    track: MusicTrack,
    cookies: Map<MusicSourceKind, String>,
    preferredQuality: MusicAudioQuality,
): ResolvedAudio? {
    val sid = track.sourceTrackId.trim()
    if (sid.isEmpty() || track.pluginId != null) return null
    return when (track.source) {
        MusicSourceKind.NETEASE -> {
            if (!sid.all { it.isDigit() }) return null
            val cookie = cookies[MusicSourceKind.NETEASE]
            val (level, enc) = netEaseLevel(preferredQuality)
            fetchNetEaseEnhance(sid, level, enc, cookie)
                ?: if (level != "exhigh") fetchNetEaseEnhance(sid, "exhigh", "mp3", cookie) else null
                ?: resolveNetEaseOuter(sid)?.let { outer ->
                    // Outer URL of a fee track is a trial clip, not full.
                    if (track.entitlement == MusicEntitlement.PREVIEW) {
                        outer.copy(
                            qualityLabel = "MP3 直连 · 试听",
                            entitlement = MusicEntitlement.PREVIEW,
                        )
                    } else {
                        outer
                    }
                }
        }
        MusicSourceKind.KUGOU ->
            resolveKugouStream(sid, cookies[MusicSourceKind.KUGOU].orEmpty(), preferredQuality = preferredQuality, expectedDurationSec = track.duration)
                ?: resolveKugouPublic(sid, track.duration)
        MusicSourceKind.QQ ->
            resolveQQStream(sid, cookies[MusicSourceKind.QQ].orEmpty(), preferredQuality = preferredQuality)
        else -> null
    }
}

/** Kugou web play-data endpoint (no login); preview when timelength is a clip. */
internal fun MusicProviderHub.resolveKugouPublic(hash: String, expectedDurationSec: Double): ResolvedAudio? {
    val json = getJson(
        "https://wwwapi.kugou.com/yy/index.php?r=play/getdata&hash=${enc(hash)}",
        mapOf("Referer" to "https://www.kugou.com/", "User-Agent" to UA),
    ) ?: return null
    val data = json.optJSONObject("data") ?: return null
    val url = secureHttps(data.optString("play_url").trim())
    if (url.isBlank()) return null
    val rawLen = data.optDouble("timelength", 0.0)
    val lenSec = if (rawLen > 1000.0) rawLen / 1000.0 else rawLen
    val isPreview = expectedDurationSec > 75.0 && lenSec > 5.0 && lenSec <= 65.0 &&
        lenSec < expectedDurationSec * 0.6
    return ResolvedAudio(
        url = url,
        headers = mapOf("Referer" to "https://www.kugou.com/"),
        actualSource = MusicSourceKind.KUGOU,
        qualityLabel = if (isPreview) "酷狗直连 · 试听" else "酷狗直连 · MP3",
        entitlement = if (isPreview) MusicEntitlement.PREVIEW else MusicEntitlement.FULL,
        isCached = false,
    )
}

/**
 * Kuwo anti.s returns a full file for free tracks but a ~30s clip for
 * VIP tracks; the clip is ~180KB regardless of song length, so total
 * size vs duration separates them (full 64k+ is >= 8000 bytes/sec).
 */
internal fun kuwoEntitlement(totalBytes: Long, durationSec: Double): MusicEntitlement =
    if (durationSec > 75.0 && totalBytes > 0L && totalBytes < durationSec * 6_000.0) {
        MusicEntitlement.PREVIEW
    } else {
        MusicEntitlement.FULL
    }

private fun MusicProviderHub.streamTotalBytes(url: String): Long = runCatching {
    val req = Request.Builder().url(url)
        .header("Range", "bytes=0-1023")
        .header("User-Agent", UA)
        .build()
    directClient.newCall(req).execute().use { resp ->
        val range = resp.header("Content-Range").orEmpty()
        range.substringAfter('/', "").toLongOrNull()
            ?: resp.header("Content-Length")?.toLongOrNull()
            ?: -1L
    }
}.getOrDefault(-1L)

internal fun MusicProviderHub.resolveKuwoByRid(rid: String, durationSec: Double): ResolvedAudio? {
    val json = getJson(
        "https://antiserver.kuwo.cn/anti.s?type=convert_url3&rid=${enc(rid)}&format=mp3&response=url",
        mapOf("User-Agent" to UA),
    ) ?: return null
    val url = secureHttps(json.optString("url").trim())
    if (url.isBlank()) return null
    val total = streamTotalBytes(url)
    val ent = kuwoEntitlement(total, durationSec)
    val kbps = if (total > 0 && durationSec > 10.0) (total * 8.0 / durationSec / 1000.0).toInt() else 0
    return ResolvedAudio(
        url = url,
        headers = emptyMap(),
        actualSource = MusicSourceKind.PLUGIN,
        qualityLabel = when {
            ent == MusicEntitlement.PREVIEW -> "酷我直连 · 试听"
            kbps >= 300 -> "酷我直连 · MP3 ${kbps}k"
            kbps > 0 -> "酷我直连 · MP3 ${kbps}k"
            else -> "酷我直连 · MP3"
        },
        entitlement = ent,
        isCached = false,
    )
}

/** Cross-platform: search Kuwo by title+artist, first full version wins. */
internal fun MusicProviderHub.resolvePublicKuwo(track: MusicTrack): ResolvedAudio? {
    val q = "${track.title} ${track.primaryArtistName}"
    val url = "https://search.kuwo.cn/r.s?client=kt&all=${enc(q)}&pn=0&rn=8" +
        "&uid=794762570&ver=kwplayer_ar_9.2.2.1&vipver=1&show_copyright_off=1&newver=1" +
        "&ft=music&cluster=0&strategy=2012&encoding=utf8&rformat=json&vermerge=1&mobi=1"
    val json = getJson(url, mapOf("User-Agent" to UA)) ?: return null
    val list = json.optJSONArray("abslist") ?: return null
    val candidates = ArrayList<MusicTrack>()
    for (i in 0 until list.length()) {
        val it = list.optJSONObject(i) ?: continue
        val rid = it.optString("MUSICRID").removePrefix("MUSIC_").trim()
        val name = it.optString("NAME").trim()
        if (rid.isEmpty() || name.isEmpty()) continue
        candidates += MusicTrack(
            id = "kuwo:$rid",
            title = name,
            artist = it.optString("ARTIST").ifBlank { "未知艺人" },
            duration = it.optDouble("DURATION", 0.0),
            sourceId = MusicSourceKind.PLUGIN.id,
            sourceTrackId = rid,
        )
    }
    // Try matches in search order; a preview candidate does not stop the
    // scan -- another upload of the same song may be full.
    var preview: ResolvedAudio? = null
    var tried = 0
    for (cand in candidates) {
        if (bestMatch(track, listOf(cand)) == null) continue
        if (++tried > 3) break
        val res = resolveKuwoByRid(cand.sourceTrackId, track.duration.takeIf { it > 0 } ?: cand.duration)
            ?: continue
        if (res.entitlement == MusicEntitlement.FULL) return res
        if (preview == null) preview = res
    }
    return preview
}

/** Cross-platform: search NetEase, direct-resolve the best match. */
internal fun MusicProviderHub.resolvePublicNetEaseCross(
    track: MusicTrack,
    cookies: Map<MusicSourceKind, String>,
    preferredQuality: MusicAudioQuality,
): ResolvedAudio? {
    if (track.source == MusicSourceKind.NETEASE && track.pluginId == null) return null
    val hits = searchNetEase("${track.title} ${track.primaryArtistName}", cookies[MusicSourceKind.NETEASE])
    val match = bestMatch(track, hits) ?: return null
    return resolvePublicOwn(match, cookies, preferredQuality)
}

/** Cross-platform: search Kugou, direct-resolve the best match. */
internal fun MusicProviderHub.resolvePublicKugouCross(
    track: MusicTrack,
    cookies: Map<MusicSourceKind, String>,
    preferredQuality: MusicAudioQuality,
): ResolvedAudio? {
    if (track.source == MusicSourceKind.KUGOU && track.pluginId == null) return null
    val hits = searchKugou("${track.title} ${track.primaryArtistName}")
    val match = bestMatch(track, hits) ?: return null
    return resolvePublicOwn(match.copy(duration = track.duration.takeIf { it > 0 } ?: match.duration), cookies, preferredQuality)
}

/** All public direct jobs, for the race and the full-track catalog. */
internal fun MusicProviderHub.publicResolveJobs(
    track: MusicTrack,
    cookies: Map<MusicSourceKind, String>,
    preferredQuality: MusicAudioQuality,
): List<Triple<Long, String, () -> ResolvedAudio?>> {
    if (track.source.isNAS || track.source == MusicSourceKind.ITUNES) return emptyList()
    return listOf(
        Triple(0L, "本平台直解") { resolvePublicOwn(track, cookies, preferredQuality) },
        Triple(300L, "酷我直连") { resolvePublicKuwo(track) },
        Triple(400L, "咪咕直连") { resolvePublicMigu(track) },
        Triple(500L, "网易云直连") { resolvePublicNetEaseCross(track, cookies, preferredQuality) },
        Triple(600L, "酷狗直连") { resolvePublicKugouCross(track, cookies, preferredQuality) },
        Triple(700L, "QQ直连") { resolvePublicQQCross(track, cookies, preferredQuality) },
    )
}


/** Cross-platform: Migu search + listenSong (best effort, CN network). */
internal fun MusicProviderHub.resolvePublicMigu(track: MusicTrack): ResolvedAudio? {
    val hdrs = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; U; Android 11.0.0; zh-cn; MI 11 Build/OPR1.170623.032) AppleWebKit/534.30 (KHTML, like Gecko) Version/4.0 Mobile Safari/534.30",
        "channel" to "0146921",
        "appVersion" to "6.5.2",
        "version" to "6.5.2",
        "deviceId" to "12345678901234567890123456789012",
        "Referer" to "https://m.music.migu.cn/",
    )
    val q = enc("${track.title} ${track.primaryArtistName}")
    val json = getJson(
        "https://app.c.nf.migu.cn/MIGUM2.0/v1.0/content/search_all.do?text=$q&pageNo=1&pageSize=8&sort=0&searchSwitch=%7B%22song%22%3A1%7D",
        hdrs,
    ) ?: return null
    val list = json.optJSONObject("songResultData")?.optJSONArray("resultList") ?: return null
    val candidates = ArrayList<Pair<MusicTrack, Pair<String, String>>>()
    for (i in 0 until list.length()) {
        val it = list.optJSONObject(i) ?: continue
        val name = it.optString("name").trim()
        val copyrightId = it.optString("copyrightId").trim()
        val contentId = it.optString("contentId").trim()
        if (name.isEmpty() || copyrightId.isEmpty() || contentId.isEmpty()) continue
        val artists = it.optJSONArray("artists")
        val artist = if (artists != null && artists.length() > 0) {
            artists.optJSONObject(0)?.optString("name").orEmpty()
        } else ""
        val durParts = it.optString("duration").split(":").mapNotNull { p -> p.toDoubleOrNull() }
        val dur = if (durParts.size == 2) durParts[0] * 60 + durParts[1] else 0.0
        candidates += MusicTrack(
            id = "migu:$contentId", title = name, artist = artist.ifBlank { "未知艺人" },
            duration = dur, sourceId = MusicSourceKind.PLUGIN.id, sourceTrackId = contentId,
        ) to (copyrightId to contentId)
    }
    val match = bestMatch(track, candidates.map { it.first }) ?: return null
    val (copyrightId, contentId) = candidates.first { it.first == match }.second
    for (tone in listOf("HQ", "PQ")) {
        val play = getJson(
            "https://app.pd.nf.migu.cn/MIGUM2.0/v1.0/content/sub/listenSong.do?toneFlag=$tone&netType=00&copyrightId=${enc(copyrightId)}&contentId=${enc(contentId)}&resourceType=2&channel=0",
            hdrs,
        ) ?: continue
        val url = secureHttps(play.optJSONObject("data")?.optString("url").orEmpty().trim())
        if (url.isBlank()) continue
        val total = streamTotalBytes(url)
        val ent = kuwoEntitlement(total, track.duration.takeIf { it > 0 } ?: match.duration)
        return ResolvedAudio(
            url = url,
            headers = mapOf("Referer" to "https://m.music.migu.cn/"),
            actualSource = MusicSourceKind.PLUGIN,
            qualityLabel = if (ent == MusicEntitlement.PREVIEW) "咪咕直连 · 试听" else "咪咕直连 · $tone",
            entitlement = ent,
            isCached = false,
        )
    }
    return null
}

/** Cross-platform: QQ search + anonymous/logged-in vkey. */
internal fun MusicProviderHub.resolvePublicQQCross(
    track: MusicTrack,
    cookies: Map<MusicSourceKind, String>,
    preferredQuality: MusicAudioQuality,
): ResolvedAudio? {
    if (track.source == MusicSourceKind.QQ && track.pluginId == null) return null
    val body = org.json.JSONObject().apply {
        put("req_1", org.json.JSONObject().apply {
            put("method", "DoSearchForQQMusicDesktop")
            put("module", "music.search.SearchCgiService")
            put("param", org.json.JSONObject().apply {
                put("num_per_page", 8)
                put("page_num", 1)
                put("query", "${track.title} ${track.primaryArtistName}")
                put("search_type", 0)
            })
        })
    }
    val resp = postJson("https://u.y.qq.com/cgi-bin/musicu.fcg", body.toString(), mapOf(
        "User-Agent" to UA, "Referer" to "https://y.qq.com/",
    )) ?: return null
    val list = resp.optJSONObject("req_1")?.optJSONObject("data")
        ?.optJSONObject("body")?.optJSONObject("song")?.optJSONArray("list") ?: return null
    val hits = ArrayList<MusicTrack>()
    for (i in 0 until list.length()) {
        val it = list.optJSONObject(i) ?: continue
        val mid = it.optString("mid").trim()
        val name = it.optString("name").trim()
        if (mid.isEmpty() || name.isEmpty()) continue
        val singer = it.optJSONArray("singer")?.optJSONObject(0)?.optString("name").orEmpty()
        hits += MusicTrack(
            id = "qq:$mid", title = name, artist = singer.ifBlank { "未知艺人" },
            duration = it.optDouble("interval", 0.0),
            sourceId = MusicSourceKind.QQ.id, sourceTrackId = mid,
        )
    }
    val match = bestMatch(track, hits) ?: return null
    val cookie = cookies[MusicSourceKind.QQ].orEmpty()
    resolveQQStream(match.sourceTrackId, cookie, preferredQuality = preferredQuality)?.let { return it }
    // Anonymous vkey: free tracks often return a purl with uin=0.
    for ((prefix, ext, label) in listOf(
        Triple("M800", ".mp3", "QQ直连 · MP3 320k"),
        Triple("M500", ".mp3", "QQ直连 · MP3 128k"),
        Triple("C400", ".m4a", "QQ直连 · AAC 96k"),
    )) {
        val filename = "$prefix${match.sourceTrackId}${match.sourceTrackId}$ext"
        val res = postQQMusicCGI(
            module = "music.vkey.GetVkey",
            method = "UrlGetVkey",
            param = org.json.JSONObject().apply {
                put("uin", "0")
                put("filename", org.json.JSONArray().put(filename))
                put("guid", stableDeviceId)
                put("songmid", org.json.JSONArray().put(match.sourceTrackId))
                put("songtype", org.json.JSONArray().put(0))
                put("ctx", 0)
            },
            cookie = cookie.ifBlank { null },
        ) ?: continue
        if (res.first != 0) continue
        val info = res.second.optJSONArray("midurlinfo")?.optJSONObject(0) ?: continue
        val purl = info.optString("purl").trim()
        if (purl.isBlank()) continue
        val sip = res.second.optJSONArray("sip")?.optString(0).orEmpty()
        val hostBase = secureHttps(sip.ifBlank { "https://ws.stream.qqmusic.qq.com/" })
        val url = if (purl.startsWith("http")) secureHttps(purl)
            else if (hostBase.endsWith("/")) "$hostBase$purl" else "$hostBase/$purl"
        val total = streamTotalBytes(url)
        val ent = kuwoEntitlement(total, track.duration.takeIf { it > 0 } ?: match.duration)
        return ResolvedAudio(
            url = url,
            headers = mapOf("Referer" to "https://y.qq.com/"),
            actualSource = MusicSourceKind.QQ,
            qualityLabel = if (ent == MusicEntitlement.PREVIEW) "QQ直连 · 试听" else label,
            entitlement = ent,
            isCached = false,
        )
    }
    return null
}

// ── 青听式搜索页：线路真搜对应平台 + 专辑/歌手/歌词/MV ──

data class QingSearchItem(
    val id: String, val title: String, val subtitle: String,
    val coverURL: String = "", val extra: String = "", val playCount: String = "",
)

internal fun MusicProviderHub.searchKuwoTracks(query: String): List<MusicTrack> {
    val url = "https://search.kuwo.cn/r.s?client=kt&all=${enc(query)}&pn=0&rn=30" +
        "&uid=794762570&ver=kwplayer_ar_9.2.2.1&vipver=1&show_copyright_off=1&newver=1" +
        "&ft=music&cluster=0&strategy=2012&encoding=utf8&rformat=json&vermerge=1&mobi=1"
    var json = getJson(url, mapOf("User-Agent" to UA, "Referer" to "https://www.kuwo.cn/"))
    if (json?.optJSONArray("abslist") == null) {
        // 备接口：web_2013 参数组（返回单引号伪 JSON，统一转双引号再解析）。
        val alt = "https://search.kuwo.cn/r.s?all=${enc(query)}&ft=music&itemset=web_2013" +
            "&client=kt&pn=0&rn=30&rformat=json&encoding=utf8"
        json = runCatching {
            val req = Request.Builder().url(alt).header("User-Agent", UA)
                .header("Referer", "https://www.kuwo.cn/").build()
            directClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) { lastHttpDiag = "search.kuwo.cn HTTP ${resp.code}"; null }
                else org.json.JSONObject(resp.body?.string().orEmpty().replace('\'', '"'))
            }
        }.onFailure { lastHttpDiag = "search.kuwo.cn ${it.javaClass.simpleName}" }.getOrNull()
    }
    val list = json?.optJSONArray("abslist") ?: return emptyList()
    return buildList {
        for (i in 0 until list.length()) {
            val it = list.optJSONObject(i) ?: continue
            val rid = it.optString("MUSICRID").removePrefix("MUSIC_").trim()
            val name = it.optString("NAME").trim()
            if (rid.isEmpty() || name.isEmpty()) continue
            add(MusicTrack(
                id = "kuwo:$rid", title = name,
                artist = it.optString("ARTIST").ifBlank { "未知艺人" },
                album = it.optString("ALBUM"),
                coverURL = secureHttps(it.optString("hts_MVPIC").ifBlank { it.optString("web_albumpic_short").let { p -> if (p.isBlank()) "" else "https://img1.kuwo.cn/star/albumcover/$p" } }),
                duration = it.optDouble("DURATION", 0.0),
                sourceId = MusicSourceKind.PLUGIN.id, sourceTrackId = rid,
                qualityLabel = "酷我", entitlementName = MusicEntitlement.UNKNOWN.name,
            ))
        }
    }
}

internal fun MusicProviderHub.searchMiguTracks(query: String): List<MusicTrack> {
    val hdrs = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; U; Android 11.0.0; zh-cn; MI 11 Build/OPR1.170623.032) AppleWebKit/534.30 (KHTML, like Gecko) Version/4.0 Mobile Safari/534.30",
        "channel" to "0146921", "appVersion" to "6.5.2", "version" to "6.5.2",
        "deviceId" to "12345678901234567890123456789012", "Referer" to "https://m.music.migu.cn/",
    )
    val json = getJson(
        "https://app.c.nf.migu.cn/MIGUM2.0/v1.0/content/search_all.do?text=${enc(query)}&pageNo=1&pageSize=30&sort=0&searchSwitch=%7B%22song%22%3A1%7D",
        hdrs,
    ) ?: return emptyList()
    val list = json.optJSONObject("songResultData")?.optJSONArray("resultList") ?: return emptyList()
    return buildList {
        for (i in 0 until list.length()) {
            val it = list.optJSONObject(i) ?: continue
            val name = it.optString("name").trim()
            val contentId = it.optString("contentId").trim()
            if (name.isEmpty() || contentId.isEmpty()) continue
            val artist = it.optJSONArray("artists")?.optJSONObject(0)?.optString("name").orEmpty()
            val parts = it.optString("duration").split(":").mapNotNull { p -> p.toDoubleOrNull() }
            add(MusicTrack(
                id = "migu:$contentId", title = name,
                artist = artist.ifBlank { "未知艺人" },
                album = it.optString("albumName"),
                coverURL = secureHttps(it.optString("img3").ifBlank { it.optString("img2") }),
                duration = if (parts.size == 2) parts[0] * 60 + parts[1] else 0.0,
                sourceId = MusicSourceKind.PLUGIN.id, sourceTrackId = contentId,
                qualityLabel = "咪咕", entitlementName = MusicEntitlement.UNKNOWN.name,
            ))
        }
    }
}

internal fun MusicProviderHub.searchQQTracks(query: String): List<MusicTrack> {
    val body = org.json.JSONObject().apply {
        put("req_1", org.json.JSONObject().apply {
            put("method", "DoSearchForQQMusicDesktop")
            put("module", "music.search.SearchCgiService")
            put("param", org.json.JSONObject().apply {
                put("num_per_page", 30); put("page_num", 1)
                put("query", query); put("search_type", 0)
            })
        })
    }
    val resp = postJson("https://u.y.qq.com/cgi-bin/musicu.fcg", body.toString(), mapOf(
        "User-Agent" to UA, "Referer" to "https://y.qq.com/",
    )) ?: return emptyList()
    val list = resp.optJSONObject("req_1")?.optJSONObject("data")
        ?.optJSONObject("body")?.optJSONObject("song")?.optJSONArray("list") ?: return emptyList()
    return buildList {
        for (i in 0 until list.length()) {
            val it = list.optJSONObject(i) ?: continue
            val mid = it.optString("mid").trim()
            val name = it.optString("name").trim()
            if (mid.isEmpty() || name.isEmpty()) continue
            val singer = it.optJSONArray("singer")?.optJSONObject(0)?.optString("name").orEmpty()
            val albumMid = it.optJSONObject("album")?.optString("mid").orEmpty()
            add(MusicTrack(
                id = "qq:$mid", title = name, artist = singer.ifBlank { "未知艺人" },
                album = it.optJSONObject("album")?.optString("name").orEmpty(),
                coverURL = if (albumMid.isBlank()) "" else "https://y.qq.com/music/photo_new/T002R300x300M000$albumMid.jpg",
                duration = it.optDouble("interval", 0.0),
                sourceId = MusicSourceKind.QQ.id, sourceTrackId = mid,
                qualityLabel = "QQ音乐", entitlementName = MusicEntitlement.UNKNOWN.name,
            ))
        }
    }
}

internal fun MusicProviderHub.searchBiliTracks(query: String): List<MusicTrack> {
    val json = getJson(
        "https://api.bilibili.com/x/web-interface/search/type?search_type=video&keyword=${enc(query)}",
        mapOf("User-Agent" to UA, "Referer" to "https://www.bilibili.com/"),
    ) ?: return emptyList()
    val list = json.optJSONObject("data")?.optJSONArray("result") ?: return emptyList()
    return buildList {
        for (i in 0 until list.length()) {
            val it = list.optJSONObject(i) ?: continue
            val bvid = it.optString("bvid").trim()
            val title = it.optString("title").replace(Regex("<[^>]+>"), "").trim()
            if (bvid.isEmpty() || title.isEmpty()) continue
            val parts = it.optString("duration").split(":").mapNotNull { p -> p.toDoubleOrNull() }
            val dur = when (parts.size) {
                2 -> parts[0] * 60 + parts[1]
                3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
                else -> 0.0
            }
            add(MusicTrack(
                id = "bili:$bvid", title = title,
                artist = it.optString("author").ifBlank { "哔哩哔哩" },
                coverURL = secureHttps(it.optString("pic").let { p -> if (p.startsWith("//")) "https:$p" else p }),
                duration = dur,
                sourceId = MusicSourceKind.PLUGIN.id, sourceTrackId = bvid,
                qualityLabel = "哔哩哔哩", entitlementName = MusicEntitlement.UNKNOWN.name,
            ))
        }
    }
}

/** 线路平台真搜：公开平台搜索优先，空时同平台插件兜底。 */
internal fun MusicProviderHub.searchByPlatform(
    platform: String, query: String, cookies: Map<MusicSourceKind, String>,
): List<MusicTrack> {
    val public = runCatching {
        when (platform) {
            "kw" -> searchKuwoTracks(query)
            "kg" -> searchKugou(query)
            "wy" -> searchNetEase(query, cookies[MusicSourceKind.NETEASE])
            "tx" -> searchQQTracks(query)
            "qs" -> searchQishui(query, cookies[MusicSourceKind.QISHUI])
            "mg" -> searchMiguTracks(query)
            "bili" -> searchBiliTracks(query)
            else -> emptyList()
        }
    }.getOrDefault(emptyList())
    if (public.isNotEmpty()) return public
    val kind = when (platform) {
        "wy" -> MusicSourceKind.NETEASE; "tx" -> MusicSourceKind.QQ
        "kg" -> MusicSourceKind.KUGOU; "qs" -> MusicSourceKind.QISHUI; else -> null
    } ?: return public
    val rec = app.iduanju.IdjApp.instance.plugins.musicPluginsAll("search")
        .firstOrNull { MusicSourceKind.fromPluginId(it.id) == kind } ?: return public
    return runCatching { PluginMusic(rec.id).search(query, 30) }.getOrDefault(emptyList())
}

private fun MusicProviderHub.netEaseCloudSearch(query: String, type: Int): org.json.JSONObject? =
    getJson(
        "https://music.163.com/api/cloudsearch/pc?s=${enc(query)}&type=$type&limit=30&offset=0",
        mapOf("Referer" to "https://music.163.com/", "User-Agent" to UA),
    )?.optJSONObject("result")

internal fun MusicProviderHub.searchAlbums(query: String): List<QingSearchItem> {
    val arr = netEaseCloudSearch(query, 10)?.optJSONArray("albums") ?: return emptyList()
    return buildList {
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            val name = a.optString("name").trim(); if (name.isEmpty()) continue
            val artist = a.optJSONObject("artist")?.optString("name").orEmpty()
            add(QingSearchItem(
                id = "album:${a.optLong("id")}", title = name,
                subtitle = artist, coverURL = secureHttps(a.optString("picUrl")),
                extra = "${a.optInt("size", 0)} 首",
            ))
        }
    }
}

internal fun MusicProviderHub.searchArtists(query: String): List<QingSearchItem> {
    val arr = netEaseCloudSearch(query, 100)?.optJSONArray("artists") ?: return emptyList()
    return buildList {
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            val name = a.optString("name").trim(); if (name.isEmpty()) continue
            add(QingSearchItem(
                id = "artist:${a.optLong("id")}", title = name,
                subtitle = "专辑 ${a.optInt("albumSize", 0)} · 歌曲 ${a.optInt("musicSize", 0)}",
                coverURL = secureHttps(a.optString("picUrl")),
            ))
        }
    }
}

internal fun MusicProviderHub.searchLyricTracks(query: String): List<Pair<MusicTrack, String>> {
    val arr = netEaseCloudSearch(query, 1006)?.optJSONArray("songs") ?: return emptyList()
    return buildList {
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            val id = s.optLong("id", 0L).takeIf { it > 0 }?.toString() ?: continue
            val name = s.optString("name").trim(); if (name.isEmpty()) continue
            val artist = parseJoinedNames(s.optJSONArray("ar"), "name").ifEmpty { "未知艺人" }
            val lyric = s.optJSONObject("lyrics")?.optString("txt").orEmpty()
                .replace(Regex("<[^>]+>"), "").trim()
            add(MusicTrack(
                id = "netease:$id", title = name, artist = artist,
                album = s.optJSONObject("al")?.optString("name").orEmpty(),
                coverURL = secureHttps(s.optJSONObject("al")?.optString("picUrl").orEmpty()),
                duration = s.optDouble("dt", 0.0) / 1000.0,
                sourceId = MusicSourceKind.NETEASE.id, sourceTrackId = id,
                qualityLabel = "网易云", entitlementName = MusicEntitlement.UNKNOWN.name,
            ) to lyric)
        }
    }
}

internal fun formatMvPlayCount(count: Long): String = when {
    count >= 100_000_000L -> "%.1f亿".format(count / 100_000_000.0)
    count >= 10_000L -> "${count / 10_000L}万"
    count > 0L -> "$count"
    else -> ""
}

internal fun MusicProviderHub.searchMvs(query: String): List<QingSearchItem> {
    val arr = netEaseCloudSearch(query, 1004)?.optJSONArray("mvs") ?: return emptyList()
    return buildList {
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val name = m.optString("name").trim(); if (name.isEmpty()) continue
            val dur = m.optDouble("duration", 0.0) / 1000.0
            add(QingSearchItem(
                id = "mv:${m.optLong("id")}", title = name,
                subtitle = m.optString("artistName"),
                coverURL = secureHttps(m.optString("cover")),
                extra = if (dur > 0) "%d:%02d".format((dur / 60).toInt(), (dur % 60).toInt()) else "",
                playCount = formatMvPlayCount(m.optLong("playCount", 0L)),
            ))
        }
    }
}

/** 网易云 MV 直链解析：返回 清晰度->mp4 直链（高到低），失败抛带阶段异常。 */
internal fun MusicProviderHub.resolveMvUrls(mvId: String): List<Pair<String, String>> {
    val id = mvId.removePrefix("mv:").trim()
    if (id.isEmpty() || !id.all { it.isDigit() }) error("MV 编号异常，无法解析")
    val req = Request.Builder()
        .url("https://music.163.com/api/mv/detail?id=$id&type=mp4")
        .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36")
        .header("Referer", "https://music.163.com/")
        .build()
    val text = runCatching {
        directClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("MV 解析 HTTP ${resp.code}")
            resp.body?.string().orEmpty()
        }
    }.getOrElse { e -> error("MV 解析失败：${e.message ?: e.javaClass.simpleName}") }
    val brs = runCatching {
        org.json.JSONObject(text).optJSONObject("data")?.optJSONObject("brs")
    }.getOrNull() ?: error("MV 解析无直链（可能已下架）")
    val urls = brs.keys().asSequence()
        .mapNotNull { k -> brs.optString(k).takeIf { it.startsWith("http") }?.let { k to it } }
        .sortedByDescending { it.first.toIntOrNull() ?: 0 }
        .toList()
    if (urls.isEmpty()) error("MV 解析无直链（可能已下架）")
    return urls
}

/** 外部平台歌单导入：解析分享链接/ID -> 平台+歌单ID。纯函数可测。 */
internal fun parseExternalPlaylistLink(input: String): Pair<String, String>? {
    val s = input.trim()
    if (s.isEmpty()) return null
    fun find(p: String) = Regex(p).find(s)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
    return when {
        s.contains("163.com") || s.contains("163cn") ->
            (find("""playlist[/?#&]id=(\d+)""") ?: find("""playlist/(\d+)""") ?: find("""[?&]id=(\d+)"""))
                ?.let { "netease" to it }
        s.contains("y.qq.com") || s.contains("qq.com") ->
            (find("""playlist/(\d+)""") ?: find("""dissid=(\d+)""") ?: find("""taoge\?id=(\d+)""") ?: find("""[?&]id=(\d+)"""))
                ?.let { "qq" to it }
        s.contains("kugou.com") ->
            (find("""global_collection_id=([A-Za-z0-9_]+)""") ?: find("""special/single/(\d+)""")
                ?: find("""list/(\d+)""") ?: find("""[?&]id=([A-Za-z0-9_]+)"""))
                ?.let { "kugou" to it }
        s.contains("kuwo.cn") ->
            (find("""playlist_detail/(\d+)""") ?: find("""[?&]pid=(\d+)""") ?: find("""[?&]id=(\d+)"""))
                ?.let { "kuwo" to it }
        s.contains("qishui.douyin.com") || s.contains("music.douyin.com") ||
            s.contains("luna.douyin.com") || s.contains("汽水") -> {
            val url = Regex("""https?://[^\s，。；;、）)】》"'<>]+""").find(s)?.value?.trimEnd('.', ',')
            val pid = find("""playlist_id=(\d{5,})""") ?: find("""playlist/(\d{5,})""")
            when {
                pid != null -> "qishui" to pid
                url != null && (url.contains("douyin.com")) -> "qishui" to url
                else -> null
            }
        }
        s.all { it.isDigit() } && s.length >= 5 -> "netease" to s
        else -> null
    }
}

internal data class ImportedPlaylist(val name: String, val platform: String, val tracks: List<MusicTrack>)

/** 按平台拉外部歌单全部歌曲；platformHint: auto/netease/qq/kugou/kuwo/qishui。失败抛带阶段异常。 */
internal fun MusicProviderHub.importExternalPlaylist(input: String, platformHint: String = "auto"): ImportedPlaylist {
    val parsed = parseExternalPlaylistLink(input)
    val platform: String
    val id: String
    if (platformHint != "auto") {
        platform = platformHint
        id = parsed?.second ?: input.trim().takeIf { it.isNotEmpty() }
            ?: error("请粘贴歌单链接或 ID")
    } else if (parsed != null) {
        platform = parsed.first; id = parsed.second
    } else error("无法识别歌单链接，请粘贴网易云/QQ/酷狗/酷我/汽水歌单分享链接")
    val (label, tracks, name) = when (platform) {
        "netease" -> {
            val t = runCatching { fetchNetEasePlaylistTracks(id, null) }.getOrDefault(emptyList())
            var n = "网易云导入歌单"
            runCatching {
                val req = okhttp3.Request.Builder()
                    .url("https://music.163.com/api/v6/playlist/detail?id=$id&n=1&s=0")
                    .header("User-Agent", UA).header("Referer", "https://music.163.com/").build()
                directClient.newCall(req).execute().use { r ->
                    org.json.JSONObject(r.body?.string().orEmpty())
                        .optJSONObject("playlist")?.optString("name")?.takeIf { it.isNotBlank() }?.let { n = it }
                }
            }
            Triple("网易云", t, n)
        }
        "qq" -> Triple("QQ音乐", runCatching { fetchQQPlaylistTracks(id, null) }.getOrDefault(emptyList()), "QQ音乐导入歌单")
        "kugou" -> Triple("酷狗", runCatching { fetchKugouPlaylistTracks(id, null) }.getOrDefault(emptyList()), "酷狗导入歌单")
        "kuwo" -> Triple("酷我", runCatching { fetchKuwoPlaylistTracks(id) }.getOrDefault(emptyList()), "酷我导入歌单")
        "qishui" -> fetchQishuiPlaylistImport(id)
        else -> error("不支持的平台：$platform")
    }
    if (tracks.isEmpty()) error("$label 歌单拉取为空（链接可能失效或歌单不公开）")
    return ImportedPlaylist(name, label, tracks)
}

/** 汽水分享短链解析：跟随跳转/落地页找 playlist_id，再拉歌单详情。失败抛带阶段异常。 */
internal fun MusicProviderHub.resolveQishuiPlaylistId(input: String): String {
    val raw = input.trim()
    if (raw.all { it.isDigit() } && raw.length >= 5) return raw
    fun findId(text: String): String? =
        Regex("""playlist_id[=:"'\s]+(\d{5,})""").find(text)?.groupValues?.getOrNull(1)
            ?: Regex("""playlist/(\d{5,})""").find(text)?.groupValues?.getOrNull(1)
            ?: Regex("""[?&]id=(\d{5,})""").find(text)?.groupValues?.getOrNull(1)
    findId(raw)?.let { return it }
    var url = Regex("""https?://[^\s，。；;、）)】》"'<>]+""").find(raw)?.value
        ?: error("汽水导入：分享文本里没找到链接，请粘贴完整分享内容")
    repeat(8) {
        val req = okhttp3.Request.Builder().url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36")
            .build()
        val (code, location, body) = runCatching {
            noRedirectClient.newCall(req).execute().use { resp ->
                Triple(resp.code, resp.header("Location"), resp.body?.string().orEmpty())
            }
        }.getOrElse { e -> error("汽水短链解析失败（${e.javaClass.simpleName}），检查网络后重试") }
        findId(url)?.let { return it }
        if (code in 300..399 && !location.isNullOrBlank()) {
            findId(location)?.let { return it }
            url = java.net.URI(url).resolve(location).toString()
            return@repeat
        }
        if (code !in 200..299) error("汽水短链解析失败（HTTP $code），链接可能已失效")
        findId(body)?.let { return it }
        // 落地页 JSON 里 playlist 对象 id
        Regex(""""playlist"\s*:\s*\{[^}]{0,400}?"id"\s*:\s*"?(\d{5,})""")
            .find(body)?.groupValues?.getOrNull(1)?.let { return it }
        error("汽水短链已打开但没找到歌单编号，可能不是歌单分享或需登录查看")
    }
    error("汽水短链跳转次数过多，链接可能已失效")
}

internal fun MusicProviderHub.fetchQishuiPlaylistImport(input: String): Triple<String, List<MusicTrack>, String> {
    val pid = resolveQishuiPlaylistId(input)
    val detail = postJson(
        "https://beta-luna.douyin.com/luna/playlist/detail",
        org.json.JSONObject().apply { put("playlist_id", pid); put("count", 200) }.toString(),
        mapOf("User-Agent" to "Luna/19.1.0 Android"),
    ) ?: error("汽水歌单拉取失败（${lastHttpDiag ?: "接口无响应"}），歌单可能不公开")
    val mres = detail.optJSONArray("media_resources")
        ?: detail.optJSONObject("playlist")?.optJSONArray("media_resources")
    val tracks = buildList {
        if (mres != null) for (k in 0 until mres.length()) {
            val item = mres.optJSONObject(k) ?: continue
            val ent = item.optJSONObject("entity")
            val tr = ent?.optJSONObject("track_wrapper")?.optJSONObject("track")
                ?: ent?.optJSONObject("track") ?: item.optJSONObject("track") ?: continue
            parseQishuiTrack(tr)?.let(::add)
        }
    }
    val name = detail.optJSONObject("playlist")?.optString("title")?.takeIf { it.isNotBlank() }
        ?: detail.optString("title").takeIf { it.isNotBlank() }
        ?: "汽水导入歌单"
    return Triple("汽水", tracks, name)
}

internal fun MusicProviderHub.fetchKuwoPlaylistTracks(pid: String): List<MusicTrack> {
    val url = "http://nplserver.kuwo.cn/pl.svc?op=getlistinfo&pid=$pid&pn=0&rn=200&encode=utf8&keyset=pl2012&identity=kuwo&pcmp4=1&vipver=MUSIC_9.0.5.0_W1&newver=1"
    val req = okhttp3.Request.Builder().url(url).header("User-Agent", UA).build()
    val text = directClient.newCall(req).execute().use { it.body?.string().orEmpty() }
    val arr = org.json.JSONObject(text).optJSONArray("musiclist") ?: return emptyList()
    return buildList {
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            val rid = s.optString("id").ifBlank { s.optString("rid") }.trim()
            val name = s.optString("name").trim(); if (name.isEmpty()) continue
            add(MusicTrack(
                id = "kuwo:$rid", title = name,
                artist = s.optString("artist").ifBlank { "未知歌手" },
                album = s.optString("album"), coverURL = MusicProviderHub.secureHttps(s.optString("pic")),
                duration = s.optDouble("duration", 0.0),
                sourceId = "kuwo", sourceTrackId = rid,
                qualityLabel = "酷我", entitlementName = MusicEntitlement.UNKNOWN.name,
            ))
        }
    }
}

/** 备份/分享码通用解析：递归找歌单数组（青听/LX/MusicFree 备份结构兼容），返回歌单列表。 */
internal fun parseBackupPlaylists(text: String): List<ImportedPlaylist> {
    var raw = text.trim()
    if (raw.isEmpty()) error("请粘贴备份内容")
    if (!raw.startsWith("{") && !raw.startsWith("[")) {
        // 分享码可能是 base64
        runCatching {
            val dec = String(android.util.Base64.decode(raw, android.util.Base64.DEFAULT), Charsets.UTF_8)
            if (dec.trim().startsWith("{") || dec.trim().startsWith("[")) raw = dec.trim()
        }
    }
    val root: Any = runCatching {
        if (raw.startsWith("[")) org.json.JSONArray(raw) else org.json.JSONObject(raw)
    }.getOrElse { error("备份内容不是有效 JSON") }
    val out = mutableListOf<ImportedPlaylist>()
    fun trackOf(o: org.json.JSONObject): MusicTrack? {
        val title = o.optString("name").ifBlank { o.optString("title") }.ifBlank { o.optString("songName") }.trim()
        if (title.isEmpty()) return null
        val artist = o.optString("singer").ifBlank { o.optString("artist") }
            .ifBlank { o.optString("artists") }.ifBlank { "未知歌手" }
        val sid = o.optString("songmid").ifBlank { o.optString("id") }
            .ifBlank { o.optString("mid") }.ifBlank { o.optString("rid") }
        val src = o.optString("source").ifBlank { o.optString("platform") }.ifBlank { "import" }
        return MusicTrack(
            id = "$src:${sid.ifBlank { title + "|" + artist }}", title = title, artist = artist,
            album = o.optString("album").ifBlank { o.optString("albumName") },
            coverURL = MusicProviderHub.secureHttps(o.optString("img").ifBlank { o.optString("cover") }
                .ifBlank { o.optString("artwork") }.ifBlank { o.optString("picUrl") }),
            duration = o.optDouble("duration", o.optDouble("interval", 0.0)),
            sourceId = src, sourceTrackId = sid,
            qualityLabel = "导入", entitlementName = MusicEntitlement.UNKNOWN.name,
        )
    }
    fun walk(node: Any, depth: Int) {
        if (depth > 6 || out.size > 50) return
        when (node) {
            is org.json.JSONObject -> {
                val listArr = listOf("list", "musicList", "tracks", "songs", "musiclist")
                    .firstNotNullOfOrNull { k -> node.optJSONArray(k)?.takeIf { it.length() > 0 && it.optJSONObject(0) != null } }
                val name = node.optString("name").ifBlank { node.optString("title") }.trim()
                if (listArr != null && name.isNotEmpty()) {
                    val tracks = buildList {
                        for (i in 0 until listArr.length()) listArr.optJSONObject(i)?.let { trackOf(it) }?.let { add(it) }
                    }
                    if (tracks.isNotEmpty()) { out += ImportedPlaylist(name, "备份", tracks); return }
                }
                val keys = node.keys()
                while (keys.hasNext()) walk(node.opt(keys.next()) ?: continue, depth + 1)
            }
            is org.json.JSONArray -> for (i in 0 until node.length()) walk(node.opt(i) ?: continue, depth + 1)
        }
    }
    walk(root, 0)
    if (out.isEmpty()) error("备份里没找到歌单（请确认是青听/LX/MusicFree 备份内容）")
    return out
}
