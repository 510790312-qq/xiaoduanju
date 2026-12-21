package app.iduanju.core.rss

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import app.iduanju.core.util.NetGuard
import java.net.URI
import kotlin.math.min

object RssReadability {
    fun extract(html: String, url: String): String {
        require(html.toByteArray(Charsets.UTF_8).size <= 8 shl 20) { "正文文档超过 8 MiB" }
        val document = Jsoup.parse(html.take(4 shl 20), url)
        document.select("script,style,noscript,nav,aside,form,iframe,button,svg,canvas").remove()
        val candidates = document.select("article,main,section,div,body")
        val best = candidates.maxByOrNull(::score) ?: document.body()
        clean(best, url)
        return best.outerHtml().take(4 shl 20)
    }

    private fun score(element: Element): Int {
        val text = element.text().trim()
        val linkText = element.select("a").sumOf { it.text().length }
        val paragraphBonus = element.select("p").count() * 50
        val punctuation = text.count { it == ',' || it == '，' || it == '。' } * 12
        val semanticBonus = when (element.tagName().lowercase()) {
            "article" -> 180
            "main" -> 140
            "body" -> -300
            else -> 0
        }
        val linkPenalty = if (text.isEmpty()) 0 else linkText * 100 / text.length
        return min(text.length, 100_000) + paragraphBonus + punctuation + semanticBonus - linkPenalty * 8
    }

    private fun clean(root: Element, base: String) {
        root.select("img").forEach { image ->
            val source = absolute(image.attr("src"), base)
            if (source.isEmpty()) image.remove() else {
                image.attr("src", source)
                image.removeAttr("srcset")
                image.removeAttr("loading")
            }
        }
        root.select("a").forEach { link ->
            val target = absolute(link.attr("href"), base)
            if (target.isEmpty()) link.removeAttr("href") else link.attr("href", target)
        }
        root.select("*").forEach { element ->
            element.removeAttr("onclick")
            element.removeAttr("onload")
            element.removeAttr("style")
        }
    }

    private fun absolute(raw: String, base: String): String {
        if (raw.isBlank()) return ""
        return runCatching {
            val resolved = URI(base).resolve(raw.trim())
            if (!resolved.scheme.equals("http", true) && !resolved.scheme.equals("https", true)) return@runCatching ""
            val host = resolved.host?.lowercase()?.trim('[', ']') ?: return@runCatching ""
            if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return@runCatching ""
            val blocked = if (NetGuard.isIPLiteral(host)) NetGuard.isBlockedIP(host) else NetGuard.resolvesToBlocked(host)
            if (blocked) "" else resolved.toString()
        }.getOrDefault("")
    }
}
