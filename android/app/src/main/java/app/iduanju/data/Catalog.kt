package app.iduanju.data

import app.iduanju.IdjApp
import app.iduanju.core.cms.MacCMS
import app.iduanju.core.hongguo.HGEpisode
import app.iduanju.core.hongguo.HGSeries
import app.iduanju.core.hongguo.HGResolvedVideo
import app.iduanju.core.hongguo.HGSeriesDetail
import app.iduanju.core.hongguo.HGStream
import app.iduanju.core.hongguo.LiveChannelKey
import app.iduanju.core.plugin.PluginException
import app.iduanju.core.plugin.PluginVideo
import app.iduanju.core.util.ProviderException
import app.iduanju.core.tvbox.LiveKey
import app.iduanju.core.tvbox.TVBoxId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/**
 * Routes a namespaced series id to its provider (红果 by default, "plugin:<id>:…" → idj1 plugin,
 * "direct:…" → inline video block). Legacy "tg:…"/"td:…" ids from old history/favorites are
 * rejected with a clear message instead of falling through to 红果.
 */
object Catalog {
    private const val DETAIL_TTL_MS = 5 * 60_000L
    private val coverAlternatives = android.util.LruCache<String, List<String>>(512)
    private val previewHints = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()
    private val channelHints = java.util.concurrent.ConcurrentHashMap<String, LiveChannelKey>()
    private val sameCategoryHints = java.util.concurrent.ConcurrentHashMap<String, List<HGSeries>>()
    private val detailCache = java.util.concurrent.ConcurrentHashMap<String, Pair<HGSeriesDetail, Long>>()
    private val detailLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    fun rememberPreview(sid: String, title: String, cover: String) {
        if (sid.isNotEmpty() && (title.isNotEmpty() || cover.isNotEmpty())) {
            synchronized(previewHints) {
                if (cover.isNotBlank()) coverAlternatives.put(sid, (listOf(cover) + coverAlternatives.get(sid).orEmpty()).distinct().take(3))
                val old = previewHints[sid]
                previewHints[sid] = title.ifBlank { old?.first.orEmpty() } to cover.ifBlank { old?.second.orEmpty() }
            }
        }
    }

    /** The same-category list a TVBox detail was opened from, for its 同分类推荐 shelf. */
    fun rememberSameCategory(sid: String, items: List<HGSeries>) {
        if (sid.isEmpty() || items.size < 2) return
        if (sameCategoryHints.size > 64) sameCategoryHints.keys.take(32).forEach { sameCategoryHints.remove(it) }
        sameCategoryHints[sid] = items.distinctBy { it.seriesId }.take(60)
    }
    fun sameCategory(sid: String): List<HGSeries> = sameCategoryHints[sid].orEmpty()

    /** The live channel a tap means; the route only carries its number. */
    fun rememberChannel(sid: String, key: LiveChannelKey) { channelHints[sid] = key }
    fun rememberChannel(sid: String, key: LiveKey) { channelHints[sid] = LiveChannelKey(key.number, key.group, key.name, key.url) }

    /** [number]'s channel: the one just tapped, else the one last watched under that number. */
    fun channel(sid: String, number: Int): LiveChannelKey = channelHints.remove(sid)?.takeIf { it.number == number }
        ?: IdjApp.instance.library.progress(sid)?.takeIf { it.episodeNumber == number }?.let { LiveChannelKey(number, it.episodeGroup, it.episodeTitle) } ?: LiveChannelKey(number, "", "")

    fun knownCovers(sid: String): List<String> = coverAlternatives.get(sid).orEmpty()

    fun peekCover(sid: String): String {
        previewHints[sid]?.second?.takeIf { it.isNotEmpty() }?.let { return it }
        detailCache[sid]?.first?.cover?.takeIf { it.isNotEmpty() }?.let { return it }
        IdjApp.instance.library.peekCoverSafe(sid).takeIf { it.isNotEmpty() }?.let { return it }
        return ""
    }

    fun peekTitle(sid: String): String {
        previewHints[sid]?.first?.takeIf { it.isNotEmpty() }?.let { return it }
        detailCache[sid]?.first?.title?.takeIf { it.isNotEmpty() }?.let { return it }
        IdjApp.instance.library.peekTitleSafe(sid).takeIf { it.isNotEmpty() }?.let { return it }
        return ""
    }

    fun isDirectVideo(sid: String) = sid.startsWith("direct:")
    fun isCMS(sid: String) = sid.startsWith("cms:")
    fun isTVBox(sid: String) = TVBoxId.isVod(sid)
    fun isLive(sid: String) = TVBoxId.isLive(sid)

    /** The TVBox site behind a series id runs downloaded code (JAR/JS/Python); null when not a TVBox vod id. */
    fun tvboxIsCode(sid: String): Boolean? = TVBoxId.parseVod(sid)?.let { IdjApp.instance.tvbox.engine.site(it.uid)?.site?.kind?.isCode }
    /** 旧版 Telegram 频道帖子 id（历史/收藏/旧备份里可能残留）：模块已移除，只报错不路由。 */
    fun isLegacyTG(sid: String) = sid.startsWith("tg:") || sid.startsWith("td:")

    fun isHongguo(sid: String) = !isDirectVideo(sid) && !TVBoxId.isTVBox(sid) && !isCMS(sid) && !PluginVideo.isPlugin(sid) &&
        !app.iduanju.core.huangguo.HuangguoClient.isHuangguo(sid) && !isLegacyTG(sid)

    /**
     * When the external Hongguo plugin (`com.iduanju.hongguo`) is installed and enabled, route legacy
     * bare-numeric Hongguo history/favorite SIDs through it so plugin updates immediately apply to existing
     * watch history records too.
     */
    private fun activeHongguoPlugin(): PluginVideo? {
        val store = IdjApp.instance.plugins
        val rec = store.plugins.firstOrNull { it.id == "com.iduanju.hongguo" && it.enabled } ?: return null
        return runCatching { store.video(rec.id) }.getOrNull()
    }

    /** Clears cached details for a plugin (and legacy Hongguo keys when the Hongguo plugin changes). */
    fun invalidatePlugin(pluginId: String) {
        val it = detailCache.entries.iterator()
        while (it.hasNext()) {
            val key = it.next().key
            if (PluginVideo.pluginId(key) == pluginId || (pluginId == "com.iduanju.hongguo" && isHongguo(key))) {
                it.remove()
            }
        }
    }


    private val directVideos = java.util.concurrent.ConcurrentHashMap<String, Pair<HGSeriesDetail, HGStream>>()

    fun registerDirectVideo(title: String, cover: String, source: String, stream: HGStream): String {
        if (directVideos.size > 32) {
            directVideos.keys.take(16).forEach { directVideos.remove(it) }
        }
        val sid = "direct:" + java.util.UUID.randomUUID().toString()
        val detail = HGSeriesDetail(
            seriesId = sid,
            title = title,
            cover = cover,
            totalEps = 1,
            episodes = listOf(HGEpisode(1, sid, 0, title)),
            source = source,
        )
        directVideos[sid] = detail to stream
        rememberPreview(sid, title, cover)
        return sid
    }

    private fun cmsSite(sid: String) = MacCMS.parseSid(sid)?.first?.let { IdjApp.instance.cms.site(it) }
        ?: throw ProviderException.invalid("采集站已删除")

    private fun plugin(sid: String): PluginVideo = PluginVideo.pluginId(sid)?.let { IdjApp.instance.plugins.video(it) }
        ?: throw ProviderException.invalid("插件已删除")

    private inline fun <T> friendly(f: () -> T): T = try { f() } catch (e: PluginException) { throw ProviderException(e.friendly) }

    private fun cachedDetail(sid: String): HGSeriesDetail? {
        val hit = detailCache[sid] ?: return null
        if (System.currentTimeMillis() - hit.second < DETAIL_TTL_MS &&
            (hit.first.episodes.isNotEmpty() || hit.first.nestedItems.isNotEmpty() || hit.first.blocks.isNotEmpty())
        ) return hit.first
        detailCache.remove(sid, hit)
        return null
    }

    fun detail(sid: String, web: Boolean = true): HGSeriesDetail {
        cachedDetail(sid)?.let { cached ->
            if (!web || !isHongguo(sid) || cached.cast.isNotEmpty() || cached.tags.isNotEmpty()) return cached
        }
        val lock = detailLocks.computeIfAbsent(sid) { Any() }
        return synchronized(lock) {
            cachedDetail(sid)?.let { cached ->
                if (!web || !isHongguo(sid) || cached.cast.isNotEmpty() || cached.tags.isNotEmpty()) return@synchronized cached
                val enriched = enrich(sid, cached) ?: cached
                return@synchronized enriched
            }
            val loaded = when {
                isDirectVideo(sid) -> directVideos[sid]?.first ?: throw ProviderException.invalid("视频块已过期，请返回重试")
                TVBoxId.isTVBox(sid) -> IdjApp.instance.tvbox.detail(sid).also { if (it.title.isEmpty()) it.title = peekTitle(sid); if (it.cover.isEmpty()) it.cover = peekCover(sid) }
                isCMS(sid) -> MacCMS.detail(cmsSite(sid), sid)
                PluginVideo.isPlugin(sid) -> friendly {
                    plugin(sid).detail(
                        seriesSid = sid,
                        fallbackTitle = peekTitle(sid),
                        fallbackCover = peekCover(sid),
                    )
                }
                app.iduanju.core.huangguo.HuangguoClient.isHuangguo(sid) -> IdjApp.instance.huangguo.detail(sid)
                isLegacyTG(sid) -> throw ProviderException.invalid("Telegram 频道已移除，该条目无法打开")
                else -> {
                    val hgPlugin = activeHongguoPlugin()
                    if (hgPlugin != null) {
                        friendly { hgPlugin.detail(PluginVideo.sid("com.iduanju.hongguo", sid)) }
                    } else {
                        IdjApp.instance.hongguo.detail(sid, web)
                    }
                }
            }
            if ((loaded.episodes.isNotEmpty() || loaded.nestedItems.isNotEmpty() || loaded.blocks.isNotEmpty()) && !loaded.isLive) {
                detailCache[sid] = loaded to System.currentTimeMillis()
            }
            rememberPreview(sid, loaded.title, loaded.cover)
            loaded
        }
    }

    /** Loads the next page of `detail({ mode: "list" })`, deduplicating and updating the detail cache. */
    suspend fun loadNestedNextPage(sid: String, current: HGSeriesDetail): HGSeriesDetail {
        if (!PluginVideo.isPlugin(sid)) return current.copy(nestedHasMore = false)
        val nextPage = maxOf(2, current.nestedNextPage)
        val incoming = withContext(Dispatchers.IO) {
            friendly { plugin(sid).detail(sid, page = nextPage, cursor = current.nestedNextCursor) }
        }
        val seen = HashSet<String>(current.nestedItems.size + incoming.nestedItems.size)
        val mergedItems = ArrayList<app.iduanju.core.hongguo.HGSeries>(current.nestedItems.size + incoming.nestedItems.size)
        for (item in current.nestedItems) {
            if (seen.add(item.seriesId)) mergedItems += item
        }
        var added = 0
        for (item in incoming.nestedItems) {
            if (seen.add(item.seriesId)) {
                mergedItems += item
                added++
            }
        }
        val merged = current.copy(
            nestedItems = mergedItems,
            nestedTotal = maxOf(current.nestedTotal, incoming.nestedTotal, mergedItems.size),
            nestedHasMore = added > 0 && incoming.nestedHasMore,
            nestedNextPage = maxOf(nextPage + 1, incoming.nestedNextPage),
            nestedNextCursor = incoming.nestedNextCursor,
        )
        detailCache[sid] = merged to System.currentTimeMillis()
        return merged
    }

    /** [detail] off the main thread. */
    suspend fun load(sid: String): HGSeriesDetail =
        if (TVBoxId.isTVBox(sid)) runInterruptible(Dispatchers.IO) { detail(sid, web = false) } else withContext(Dispatchers.IO) { detail(sid, web = false) }

    /** Second-pass official web enrichment for Hongguo (cast / tags / rating), mirroring iOS Catalog.enriched. */
    fun enrich(sid: String, base: HGSeriesDetail): HGSeriesDetail? {
        if (!isHongguo(sid) || activeHongguoPlugin() != null || (base.cast.isNotEmpty() && base.tags.isNotEmpty())) return null
        val w = try { app.iduanju.core.hongguo.HGDetailExtras.webDetail(sid) } catch (_: Exception) { return null }
        val cur = cachedDetail(sid) ?: base
        val out = app.iduanju.core.hongguo.HGDetailExtras.enrich(cur, w)
        if (out.episodes.isNotEmpty()) detailCache[sid] = out to System.currentTimeMillis()
        rememberPreview(sid, out.title, out.cover)
        return out
    }

    fun resolve(ep: HGEpisode, force: Boolean = false): HGResolvedVideo = when {
        isDirectVideo(ep.vid) -> {
            val st = directVideos[ep.vid]?.second ?: throw ProviderException.invalid("视频块已过期，请返回重试")
            HGResolvedVideo(vid = ep.vid, url = st.url, streams = listOf(st))
        }
        TVBoxId.isTVBox(ep.vid) -> IdjApp.instance.tvbox.resolve(ep)
        isCMS(ep.vid) -> MacCMS.resolve(cmsSite(ep.vid), ep)
        PluginVideo.isPlugin(ep.vid) -> friendly { plugin(ep.vid).resolve(ep) }
        app.iduanju.core.huangguo.HuangguoClient.isHuangguo(ep.vid) -> IdjApp.instance.huangguo.resolve(ep)
        isLegacyTG(ep.vid) -> throw ProviderException.invalid("Telegram 频道已移除，该条目无法播放")
        else -> {
            val hgPlugin = activeHongguoPlugin()
            if (hgPlugin != null) {
                friendly { hgPlugin.resolve(ep.copy(vid = PluginVideo.epVid("com.iduanju.hongguo", "", ep.vid))) }
            } else {
                IdjApp.instance.hongguo.resolve(ep.vid, force)
            }
        }
    }
}

