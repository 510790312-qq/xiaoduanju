package app.iduanju.core.rss

import app.iduanju.core.plugin.PluginException
import app.iduanju.core.plugin.PluginInstance
import app.iduanju.core.plugin.PluginOut
import app.iduanju.core.util.NetGuard
import app.iduanju.core.util.ProviderException
import org.json.JSONObject
import java.net.URI
import java.util.Locale

data class RssPluginGroup(val id: String, val name: String)

data class RssPluginFeed(
    val id: String,
    val name: String,
    val url: String,
    val groupId: String = "",
    val icon: String = "",
    val description: String = "",
)

data class RssPluginCatalog(val groups: List<RssPluginGroup>, val feeds: List<RssPluginFeed>)

data class RssArticlePage(
    val items: List<RssArticle>,
    val hasMore: Boolean,
    val nextCursor: String? = null,
)

class RssPlugin(private val instance: PluginInstance) {
    val pluginId: String get() = instance.bundle.manifest.id

    fun feeds(): RssPluginCatalog {
        val raw = call("feeds", JSONObject(), 20.0)
        val groups = PluginOut.objs(raw.opt("groups"), 200).mapNotNull { group ->
            val id = PluginOut.s(group.opt("id"), 300)
            val name = PluginOut.s(group.opt("name"), 200)
            if (id.isEmpty() || name.isEmpty()) null else RssPluginGroup(id, name)
        }.distinctBy { it.id }
        val feeds = PluginOut.objs(raw.opt("feeds"), 500).mapNotNull { feed ->
            val id = PluginOut.s(feed.opt("id"), 2000)
            val name = PluginOut.s(feed.opt("name"), 2000)
            val url = safeUrl(feed.opt("url"))
            if (id.isEmpty() || name.isEmpty() || url.isEmpty()) null else RssPluginFeed(
                id = id,
                name = name,
                url = url,
                groupId = PluginOut.s(feed.opt("groupId"), 300),
                icon = safeUrl(feed.opt("icon")),
                description = PluginOut.s(feed.opt("description"), 12000),
            )
        }.distinctBy { it.id }
        return RssPluginCatalog(groups, feeds)
    }

    fun articles(feedId: String?, page: Int, cursor: String?, filter: String = "all", query: String = ""): RssArticlePage {
        val arg = JSONObject()
            .put("feedId", feedId?.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
            .put("page", page.coerceAtLeast(1))
            .put("cursor", cursor?.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
            .put("filter", filter.takeIf { it in setOf("all", "unread", "starred", "readLater") } ?: "all")
            .put("query", query.trim().take(500))
        return normalizePage(call("articles", arg, 25.0), feedId.orEmpty())
    }

    fun article(feedId: String, id: String): RssArticle {
        require(id.isNotBlank()) { "文章 ID 为空" }
        val raw = call("article", JSONObject().put("feedId", feedId).put("id", id), 30.0)
        if (!raw.has("id")) raw.put("id", id)
        return normalizeArticle(raw, feedId) ?: throw ProviderException.invalid("插件未返回有效的文章正文")
    }

    fun search(query: String, page: Int = 1, cursor: String? = null): RssArticlePage {
        val keyword = query.trim().take(500)
        if (keyword.isEmpty()) return RssArticlePage(emptyList(), false)
        val arg = JSONObject().put("query", keyword).put("page", page.coerceAtLeast(1))
            .put("cursor", cursor?.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
        return normalizePage(call("search", arg, 25.0), "")
    }

    fun setRead(id: String, read: Boolean): Boolean = setState("setRead", id, "read", read)
    fun setStarred(id: String, starred: Boolean): Boolean = setState("setStarred", id, "starred", starred)
    fun setReadLater(id: String, readLater: Boolean): Boolean = setState("setReadLater", id, "readLater", readLater)

    private fun setState(function: String, id: String, key: String, value: Boolean): Boolean =
        call(function, JSONObject().put("id", id).put(key, value), 15.0).optBoolean("ok", false)

    private fun call(function: String, arg: JSONObject, timeout: Double): JSONObject = try {
        instance.call(function, arg, timeout) as? JSONObject
            ?: throw ProviderException.invalid("插件 $function 必须返回对象")
    } catch (error: PluginException) {
        throw ProviderException(error.friendly)
    }

    companion object {
        private const val MAX_CONTENT = 4 shl 20

        fun normalizePage(raw: JSONObject, feedId: String): RssArticlePage {
            val seen = HashSet<String>()
            val items = PluginOut.objs(raw.opt("items"), 500).mapNotNull { row ->
                val resolvedFeedId = feedId.ifBlank { PluginOut.s(row.opt("feedId"), 2000) }
                normalizeArticle(row, resolvedFeedId)?.takeIf { seen.add(it.id) }
            }
            val hasMore = raw.optBoolean("hasMore", false) && items.isNotEmpty()
            return RssArticlePage(
                items = items,
                hasMore = hasMore,
                nextCursor = PluginOut.s(raw.opt("nextCursor"), 4000).takeIf { hasMore && it.isNotEmpty() },
            )
        }

        fun normalizeArticle(raw: JSONObject, feedId: String): RssArticle? {
            val id = PluginOut.s(raw.opt("id"), 2000)
            val title = PluginOut.s(raw.opt("title"), 2000)
            val link = safeUrl(raw.opt("link"))
            if (id.isEmpty() || title.isEmpty() || link.isEmpty()) return null
            val paragraphs = raw.optJSONArray("paragraphs")?.let { array ->
                (0 until minOf(array.length(), 5000)).map { PluginOut.s(array.opt(it), 12000) }.filter { it.isNotEmpty() }
            }.orEmpty()
            val content = PluginOut.s(raw.opt("content"), MAX_CONTENT).ifEmpty { paragraphs.joinToString("\n\n").take(MAX_CONTENT) }
            return RssArticle(
                id = id,
                feedId = PluginOut.s(feedId, 2000),
                title = title,
                link = link,
                author = PluginOut.s(raw.opt("author"), 300),
                publishedAtMs = raw.optLong("publishedAtMs", 0L).coerceAtLeast(0L),
                updatedAtMs = raw.optLong("updatedAtMs", 0L).coerceAtLeast(0L),
                summary = PluginOut.s(raw.opt("summary"), 12000),
                content = content,
                cover = safeUrl(raw.opt("cover")),
                read = if (raw.has("unread")) !raw.optBoolean("unread", false) else raw.optBoolean("read", false),
                starred = raw.optBoolean("starred", false),
                readLater = raw.optBoolean("readLater", false),
                tags = PluginOut.strings(raw.opt("tags"), 30),
            )
        }

        private fun safeUrl(value: Any?): String {
            val raw = PluginOut.s(value, 4000)
            if (raw.isEmpty()) return ""
            return runCatching {
                val uri = URI(raw)
                val scheme = uri.scheme?.lowercase(Locale.ROOT)
                val host = uri.host?.lowercase(Locale.ROOT)?.trim('[', ']') ?: return@runCatching ""
                if ((scheme != "http" && scheme != "https") || uri.rawUserInfo != null) return@runCatching ""
                if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return@runCatching ""
                if (NetGuard.isIPLiteral(host)) {
                    if (NetGuard.isBlockedIP(host)) return@runCatching ""
                } else if (NetGuard.resolvesToBlocked(host)) return@runCatching ""
                uri.toString()
            }.getOrDefault("")
        }
    }
}
