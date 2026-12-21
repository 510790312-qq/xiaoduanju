package app.iduanju.core.rss

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RssOpmlTest {
    @Test
    fun importsNestedGroupsAndRoundTrips() {
        val input = """<opml version="2.0"><body><outline text="技术"><outline text="示例 &amp; 测试" xmlUrl="https://EXAMPLE.com:443/rss"/></outline><outline text="未分组" xmlUrl="https://example.org/feed"/></body></opml>"""
        val feeds = RssOpml.parse(input)

        assertEquals(listOf("技术"), feeds.first().groups)
        assertEquals("示例 & 测试", feeds.first().name)
        assertEquals("https://example.com/rss", feeds.first().url)
        assertEquals(emptyList<String>(), feeds.last().groups)
        assertEquals(feeds, RssOpml.parse(RssOpml.export(feeds)))
    }

    @Test
    fun deduplicatesNormalizedUrlsAndRejectsUnsafeInputs() {
        val feeds = RssOpml.parse(
            """<opml><body>
                <outline text="一" xmlUrl="https://example.com/rss"/>
                <outline text="重复" xmlUrl="https://EXAMPLE.com:443/rss"/>
                <outline text="本机" xmlUrl="http://127.0.0.1/rss"/>
                <outline text="文件" xmlUrl="file:///tmp/feed.xml"/>
                <outline text="无地址"/>
            </body></opml>""",
        )

        assertEquals(1, feeds.size)
        assertEquals("一", feeds.single().name)
    }

    @Test
    fun identitiesAreStableAndUrlSafe() {
        val feed = RssIds.feed("https://example.com/中文?a=1&b=2")
        val article = RssIds.pluginArticle("demo.source", "文章/1")

        assertEquals(feed, RssIds.feed("https://example.com/中文?a=1&b=2"))
        assertTrue(feed.startsWith("rss:"))
        assertTrue(article.startsWith("plugin:demo.source:"))
        assertFalse(article.substringAfterLast(':').contains('/'))
        assertFalse(article.endsWith("="))
    }
}
