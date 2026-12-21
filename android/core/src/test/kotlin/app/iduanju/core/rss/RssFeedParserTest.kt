package app.iduanju.core.rss

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RssFeedParserTest {
    @Test
    fun parsesRssFeedWithMetadataAndAbsoluteMediaUrls() {
        val feed = RssFeedParser.parse(fixture("mixed-feed.xml"), "https://example.com/feed")

        assertEquals("示例频道", feed.title)
        assertEquals("https://example.com/", feed.siteUrl)
        assertEquals(2, feed.articles.size)
        val first = feed.articles[0]
        assertEquals("第一篇文章", first.title)
        assertEquals("guide-1", first.id)
        assertEquals("https://example.com/articles/1", first.link)
        assertEquals(1700000000000L, first.publishedAtMs)
        assertEquals("https://example.com/cover.jpg", first.cover)
        assertEquals("作者甲", first.author)
        assertTrue(first.content.contains("<strong>完整正文</strong>"))
    }

    @Test
    fun parsesAtomLinksDatesAndContent() {
        val xml = """
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>Atom 示例</title>
              <link href="https://example.com/home" rel="alternate" />
              <entry>
                <id>tag:example.com,2026:entry-1</id>
                <title>Atom 文章</title>
                <link href="/articles/atom-1" />
                <published>2026-01-02T03:04:05Z</published>
                <author><name>作者乙</name></author>
                <summary>摘要</summary>
                <content type="html">&lt;p&gt;正文&lt;/p&gt;</content>
              </entry>
            </feed>
        """.trimIndent()

        val article = RssFeedParser.parse(xml, "https://example.com/feed").articles.single()
        assertEquals("tag:example.com,2026:entry-1", article.id)
        assertEquals("https://example.com/articles/atom-1", article.link)
        assertEquals(1767323045000L, article.publishedAtMs)
        assertEquals("作者乙", article.author)
        assertEquals("<p>正文</p>", article.content)
    }

    @Test
    fun acceptsEmptyFeedAndFallsBackToLinkForIdentity() {
        val empty = RssFeedParser.parse("<rss><channel><title>空频道</title></channel></rss>", "https://example.com/feed")
        assertEquals("空频道", empty.title)
        assertTrue(empty.articles.isEmpty())

        val feed = RssFeedParser.parse(
            """<rss><channel><item><title>无 GUID</title><link>/a</link><pubDate>bad</pubDate></item></channel></rss>""",
            "https://example.com/feeds/main.xml",
        )
        assertEquals("https://example.com/a", feed.articles.single().id)
        assertEquals(0L, feed.articles.single().publishedAtMs)
    }

    @Test
    fun rejectsUnsafeArticleAndMediaUrls() {
        val feed = RssFeedParser.parse(
            """<rss><channel><item><title>安全限制</title><link>http://127.0.0.1/a</link><enclosure url="file:///secret" type="image/png" /></item></channel></rss>""",
            "https://example.com/feed",
        )
        assertEquals("", feed.articles.single().link)
        assertEquals("", feed.articles.single().cover)
        assertEquals("http://127.0.0.1/a", feed.articles.single().id)
    }

    @Test
    fun enforcesDocumentSizeLimit() {
        val xml = "<rss><channel><title>${"x".repeat((8 shl 20) + 1)}</title></channel></rss>"
        val error = runCatching { RssFeedParser.parse(xml, "https://example.com/feed") }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsDoctypeAndExternalEntities() {
        RssFeedParser.parse(
            "<!DOCTYPE x [<!ENTITY xxe SYSTEM 'file:///x'>]><rss/>",
            "https://example.com/feed",
        )
    }

    @Test
    fun parsesIfanrCoverAuthorCategoriesAndRichContent() {
        val xml = requireNotNull(RssFeedParserTest::class.java.getResourceAsStream("/ifanr-feed.xml"))
            .bufferedReader().readText()
        val feed = RssFeedParser.parse(xml, "https://www.ifanr.com/feed")
        assertEquals("爱范儿", feed.title)
        assertTrue(feed.articles.size >= 10)
        val first = feed.articles.first()
        assertEquals("英伟达芯片一年被偷两次，13 亿大劫案比《GTA》还魔幻", first.title)
        assertEquals("郑廷旭", first.author)
        assertTrue(first.publishedAtMs > 0L)
        assertEquals("https://s3.ifanr.com/wp-content/uploads/2026/12/25bRfDU5e6H8NkWvY8D2v4.jpg", first.cover)
        assertTrue(first.tags.contains("AI 硬件"))
        assertTrue(first.content.contains("editor-image-source"))
    }

    @Test
    fun rejectsBlankDocument() {
        val error = runCatching { RssFeedParser.parse("", "https://example.com/feed") }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    private fun fixture(name: String): String = requireNotNull(
        RssFeedParserTest::class.java.getResourceAsStream("/rss/$name"),
    ).bufferedReader().readText()
}
