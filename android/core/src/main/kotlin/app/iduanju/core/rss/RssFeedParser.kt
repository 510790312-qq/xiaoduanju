package app.iduanju.core.rss

import app.iduanju.core.util.NetGuard
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.net.URI
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

object RssFeedParser {
    private const val MAX_XML_BYTES = 8 shl 20
    private const val MAX_ARTICLES = 5000
    private const val MAX_TITLE = 2000
    private const val MAX_CONTENT = 4 shl 20

    private data class MutableArticle(
        var id: String = "",
        var title: String = "",
        var link: String = "",
        var alternateLink: String = "",
        var author: String = "",
        var publishedAtMs: Long = 0L,
        var updatedAtMs: Long = 0L,
        var summary: String = "",
        var content: String = "",
        var cover: String = "",
        val tags: MutableList<String> = ArrayList(),
    ) {
        fun build(sourceUrl: String): RssArticle? {
            val cleanTitle = title.trim().take(MAX_TITLE)
            if (cleanTitle.isEmpty()) return null
            val resolvedLink = absolute(link.ifBlank { alternateLink }, sourceUrl)
            val stableId = id.trim().ifBlank { resolvedLink.ifBlank { link.ifBlank { alternateLink }.trim() } }
            return RssArticle(
                id = stableId,
                title = cleanTitle,
                link = resolvedLink,
                author = author.trim().take(300),
                publishedAtMs = publishedAtMs,
                updatedAtMs = updatedAtMs,
                summary = summary.trim().take(MAX_CONTENT),
                content = content.trim().take(MAX_CONTENT),
                cover = absolute(cover, sourceUrl),
                tags = tags.map { it.trim().take(100) }.filter { it.isNotEmpty() }.distinct().take(30),
            )
        }
    }

    fun parse(xml: String, sourceUrl: String): RssFeed {
        require(xml.isNotBlank()) { "订阅响应为空" }
        require(xml.toByteArray(Charsets.UTF_8).size <= MAX_XML_BYTES) { "订阅文档超过 8 MiB" }
        require(!xml.contains("<!DOCTYPE", true) && !xml.contains("<!ENTITY", true)) { "RSS 不允许外部实体/DTD" }

        val parser = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }.newPullParser()
        parser.setInput(StringReader(xml))
        val articles = ArrayList<RssArticle>()
        var current: MutableArticle? = null
        var feedTitle = ""
        var feedSiteUrl = ""
        var feedIcon = ""
        var insideAuthor = false
        var feedAlternateLink = ""
        val textStack = ArrayDeque<StringBuilder>()

        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            val tag = parser.name?.lowercase().orEmpty()
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    textStack.addLast(StringBuilder())
                    when (tag) {
                        "item", "entry" -> current = MutableArticle()
                        "author", "creator" -> insideAuthor = true
                        "link" -> {
                            val href = parser.getAttributeValue(null, "href").orEmpty()
                            val rel = parser.getAttributeValue(null, "rel").orEmpty().lowercase()
                            val alternate = rel.isEmpty() || rel == "alternate"
                            if (current != null) {
                                if (alternate && href.isNotBlank()) current?.alternateLink = href
                            } else if (alternate && href.isNotBlank()) {
                                feedAlternateLink = href
                            }
                        }
                        "thumbnail", "content" -> current?.let { article ->
                            val candidate = parser.getAttributeValue(null, "url").orEmpty()
                            val type = parser.getAttributeValue(null, "type").orEmpty()
                            val medium = parser.getAttributeValue(null, "medium").orEmpty()
                            if (candidate.isNotBlank() && (tag == "thumbnail" || type.startsWith("image/") || medium == "image")) {
                                article.cover = candidate
                            }
                        }
                        "enclosure" -> current?.let { article ->
                            val type = parser.getAttributeValue(null, "type").orEmpty()
                            if (type.startsWith("image/")) article.cover = parser.getAttributeValue(null, "url").orEmpty()
                        }
                        "category" -> current?.let { article ->
                            parser.getAttributeValue(null, "term")?.trim()?.takeIf { it.isNotEmpty() }?.let(article.tags::add)
                        }
                        "logo", "icon" -> if (current == null) {
                            feedIcon = parser.getAttributeValue(null, "href").orEmpty()
                        }
                        "image" -> if (current == null) {
                            feedIcon = parser.getAttributeValue(null, "href").orEmpty()
                        }
                    }
                }
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> textStack.lastOrNull()?.append(parser.text)
                XmlPullParser.END_TAG -> {
                    val elementText = if (textStack.isEmpty()) "" else textStack.removeLast().toString()
                    when (tag) {
                        "title" -> {
                            val value = elementText.take(MAX_TITLE)
                            if (current != null) current?.title = value else if (feedTitle.isBlank()) feedTitle = value
                        }
                        "link" -> {
                            val text = elementText
                            if (current != null) {
                                if (current?.link.isNullOrBlank() && text.isNotBlank()) current?.link = text
                            } else if (feedSiteUrl.isBlank() && text.isNotBlank()) {
                                feedSiteUrl = text
                            }
                        }
                        "guid", "id" -> current?.let { it.id = elementText }
                        "name" -> if (insideAuthor) current?.author = elementText
                        "author", "creator" -> {
                            if (current != null && insideAuthor && current?.author.isNullOrBlank()) {
                                current?.author = elementText
                            }
                            insideAuthor = false
                        }
                        "pubdate", "published" -> current?.publishedAtMs = parseDate(elementText)
                        "updated", "modified", "time" -> current?.updatedAtMs = parseDate(elementText)
                        "category" -> current?.let { article ->
                            elementText.trim().takeIf { it.isNotEmpty() }?.let(article.tags::add)
                        }
                        "image" -> current?.let { article ->
                            if (article.cover.isBlank()) article.cover = elementText.trim()
                        }
                        "description", "summary" -> current?.let { article ->
                            val text = elementText
                            article.summary = text
                            if (article.cover.isBlank()) article.cover = firstImage(text)
                        }
                        "encoded", "content" -> current?.let { article ->
                            val text = elementText
                            if (text.isNotBlank()) article.content = text
                            if (article.cover.isBlank()) article.cover = firstImage(text)
                        }
                        "url" -> if (current == null && feedIcon.isBlank()) feedIcon = elementText
                        "item", "entry" -> {
                            current?.build(sourceUrl)?.let(articles::add)
                            require(articles.size <= MAX_ARTICLES) { "订阅文章超过 5000 条" }
                            current = null
                        }
                    }
                    if (textStack.isNotEmpty()) textStack.last().append(elementText)
                }
            }
            parser.next()
        }

        val site = absolute(feedSiteUrl.ifBlank { feedAlternateLink }, sourceUrl)
        return RssFeed(
            title = feedTitle.trim().take(MAX_TITLE),
            siteUrl = site,
            icon = absolute(feedIcon, sourceUrl),
            articles = articles,
        )
    }

    private fun absolute(raw: String, base: String): String {
        val value = raw.trim()
        if (value.isEmpty()) return ""
        return runCatching {
            val resolved = if (base.isBlank()) URI(value) else URI(base).resolve(value.replace(" ", "%20"))
            val scheme = resolved.scheme?.lowercase()
            val host = resolved.host?.lowercase().orEmpty()
            if (scheme != "http" && scheme != "https") return@runCatching ""
            if (resolved.rawUserInfo != null) return@runCatching ""
            if (host.isEmpty() || host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return@runCatching ""
            if (NetGuard.isIPLiteral(host) && NetGuard.isBlockedIP(host.trim('[', ']'))) return@runCatching ""
            resolved.toString()
        }.getOrDefault("")
    }

    private fun parseDate(raw: String): Long {
        val value = raw.trim()
        if (value.isEmpty()) return 0L
        runCatching { return Instant.parse(value).toEpochMilli() }
        runCatching { return ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }
        runCatching { return ZonedDateTime.parse(value, DateTimeFormatter.ISO_DATE_TIME).toInstant().toEpochMilli() }
        return 0L
    }

    private fun firstImage(html: String): String {
        val image = Regex("<img\\b[^>]*>", RegexOption.IGNORE_CASE).find(html)?.value.orEmpty()
        if (image.isEmpty()) return ""
        return Regex("\\bsrc\\s*=\\s*(['\"])(.*?)\\1", RegexOption.IGNORE_CASE).find(image)?.groupValues?.get(2).orEmpty()
    }
}
