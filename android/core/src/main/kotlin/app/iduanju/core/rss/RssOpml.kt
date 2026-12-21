package app.iduanju.core.rss

import app.iduanju.core.util.NetGuard
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.net.URI
import java.util.Locale

data class RssSubscriptionDraft(
    val name: String,
    val url: String,
    val groups: List<String> = emptyList(),
)

object RssOpml {
    private const val MAX_XML_BYTES = 8 shl 20
    private const val MAX_FEEDS = 5000

    fun parse(text: String): List<RssSubscriptionDraft> {
        require(text.isNotBlank()) { "OPML 内容为空" }
        require(text.toByteArray(Charsets.UTF_8).size <= MAX_XML_BYTES) { "OPML 文档超过 8 MiB" }
        require(!text.contains("<!DOCTYPE", true) && !text.contains("<!ENTITY", true)) { "OPML 不允许外部实体/DTD" }
        val parser = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }.newPullParser()
        parser.setInput(StringReader(text))
        val groups = ArrayDeque<String?>()
        val result = LinkedHashMap<String, RssSubscriptionDraft>()
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> if (parser.name.equals("outline", true)) {
                    val url = parser.attribute("xmlUrl") ?: parser.attribute("url")
                    val title = parser.attribute("title") ?: parser.attribute("text")
                    val normalized = url?.let(::normalizeUrl)
                    if (normalized != null) {
                        val path = groups.filterNotNull()
                        result.putIfAbsent(
                            normalized,
                            RssSubscriptionDraft(
                                name = title?.trim()?.take(2000)?.ifEmpty { null } ?: normalized,
                                url = normalized,
                                groups = path,
                            ),
                        )
                        require(result.size <= MAX_FEEDS) { "OPML 订阅超过 5000 条" }
                        groups.addLast(null)
                    } else {
                        groups.addLast(title?.trim()?.take(200)?.ifEmpty { null })
                    }
                }
                XmlPullParser.END_TAG -> if (parser.name.equals("outline", true) && groups.isNotEmpty()) {
                    groups.removeLast()
                }
            }
            parser.next()
        }
        return result.values.toList()
    }

    fun export(feeds: List<RssSubscriptionDraft>): String {
        val normalized = feeds.mapNotNull { feed ->
            val url = normalizeUrl(feed.url) ?: return@mapNotNull null
            feed.copy(
                name = feed.name.trim().take(2000).ifEmpty { url },
                url = url,
                groups = feed.groups.map { it.trim().take(200) }.filter { it.isNotEmpty() }.take(50),
            )
        }.distinctBy { it.url }.take(MAX_FEEDS)
        return buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            append("<opml version=\"2.0\"><head><title>i短剧 RSS 订阅</title></head><body>\n")
            appendFeeds(normalized, emptyList(), 1)
            append("</body></opml>\n")
        }
    }

    private fun StringBuilder.appendFeeds(feeds: List<RssSubscriptionDraft>, path: List<String>, depth: Int) {
        val indent = "  ".repeat(depth)
        val entries = feeds.mapNotNull { feed ->
            when {
                feed.groups == path -> true to feed.url
                feed.groups.size > path.size && feed.groups.take(path.size) == path -> false to feed.groups[path.size]
                else -> null
            }
        }.distinct()
        entries.forEach { (isFeed, value) ->
            if (isFeed) {
                val feed = feeds.first { it.url == value }
                append(indent)
                append("<outline text=\"${escape(feed.name)}\" title=\"${escape(feed.name)}\" type=\"rss\" xmlUrl=\"${escape(feed.url)}\"/>\n")
            } else {
                append(indent).append("<outline text=\"${escape(value)}\" title=\"${escape(value)}\">\n")
                appendFeeds(feeds, path + value, depth + 1)
                append(indent).append("</outline>\n")
            }
        }
    }

    private fun normalizeUrl(raw: String): String? = runCatching {
        val uri = URI(raw.trim()).normalize()
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        val host = uri.host?.lowercase(Locale.ROOT)?.trim('[', ']') ?: return@runCatching null
        if (scheme != "http" && scheme != "https") return@runCatching null
        if (uri.rawUserInfo != null || host.isEmpty()) return@runCatching null
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return@runCatching null
        if (NetGuard.isIPLiteral(host)) {
            if (NetGuard.isBlockedIP(host)) return@runCatching null
        } else if (NetGuard.resolvesToBlocked(host)) return@runCatching null
        val port = uri.port.takeUnless { it == -1 || (scheme == "http" && it == 80) || (scheme == "https" && it == 443) }
        buildString {
            append(scheme).append("://")
            if (host.contains(':')) append('[').append(host).append(']') else append(host)
            port?.let { append(':').append(it) }
            append(uri.rawPath?.ifEmpty { "/" } ?: "/")
            uri.rawQuery?.let { append('?').append(it) }
        }
    }.getOrNull()

    private fun XmlPullParser.attribute(name: String): String? =
        (0 until attributeCount).firstOrNull { getAttributeName(it).equals(name, true) }?.let(::getAttributeValue)

    private fun escape(value: String): String = buildString(value.length) {
        value.forEach { char ->
            when (char) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '\"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> if (char == '\n' || char == '\r' || char == '\t' || char >= ' ') append(char)
            }
        }
    }
}
