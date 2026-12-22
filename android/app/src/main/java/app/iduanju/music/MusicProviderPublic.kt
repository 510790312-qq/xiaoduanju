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
): List<Pair<Long, () -> ResolvedAudio?>> {
    if (track.source.isNAS || track.source == MusicSourceKind.ITUNES) return emptyList()
    return listOf(
        0L to { resolvePublicOwn(track, cookies, preferredQuality) },
        600L to { resolvePublicKuwo(track) },
        700L to { resolvePublicNetEaseCross(track, cookies, preferredQuality) },
        800L to { resolvePublicKugouCross(track, cookies, preferredQuality) },
    )
}

