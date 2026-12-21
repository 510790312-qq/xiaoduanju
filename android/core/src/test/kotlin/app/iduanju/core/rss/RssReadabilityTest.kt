package app.iduanju.core.rss

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RssReadabilityTest {
    @Test
    fun extractsMainArticleInsteadOfNavigation() {
        val html = "<nav>导航</nav><article><h1>标题</h1><p>正文内容，第一段。</p><p>更多正文，用于确认正文容器。</p></article>"
        val text = RssReadability.extract(html, "https://example.com/a")
        assertTrue(text.contains("正文内容"))
        assertFalse(text.contains("导航"))
    }

    @Test
    fun prefersParagraphsOverHighLinkDensityContainers() {
        val html = """<div id="links"><a href="/1">链接一</a><a href="/2">链接二</a><a href="/3">链接三</a></div>
            <main><p>这是文章真正的正文，包含完整段落和足够多的内容。</p><p>第二段正文继续提供有效信息。</p></main>"""
        val text = Jsoup.parse(RssReadability.extract(html, "https://example.com/a")).text()
        assertTrue(text.contains("真正的正文"))
        assertFalse(text.contains("链接一"))
    }

    @Test
    fun resolvesSafeResourcesAndRemovesActiveContent() {
        val html = """<article><script>alert(1)</script><p>正文</p><img src="/cover.jpg"><img src="http://127.0.0.1/private.png"><a href="javascript:alert(1)">坏链接</a></article>"""
        val document = Jsoup.parse(RssReadability.extract(html, "https://example.com/articles/a"))
        assertTrue(document.select("script").isEmpty())
        assertEquals(1, document.select("img").size)
        assertEquals("https://example.com/cover.jpg", document.select("img").attr("src"))
        assertFalse(document.select("a").hasAttr("href"))
    }

    @Test
    fun plainTextIsPreserved() {
        assertTrue(RssReadability.extract("第一行\n第二行", "https://example.com").contains("第一行"))
    }
}
