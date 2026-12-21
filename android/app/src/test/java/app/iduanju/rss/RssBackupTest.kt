package app.iduanju.rss

import app.iduanju.core.rss.RssArticle
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RssBackupTest {
    @Test
    fun deletedFeedDoesNotReturnAfterRoundTrip() = runBlocking {
        val store = FakeRssStorage()
        val repository = RssRepository(store, fetch = { RSS })
        val id = repository.addFeed(URL)
        val backup = RssBackup(store)
        val exported = backup.exportJson()

        repository.removeFeed(id)
        backup.importJson(exported, merge = true)

        assertFalse(repository.hasFeed(id))
        assertTrue(store.deletedFeedAt(id) > 0L)
    }

    @Test
    fun roundTripKeepsMetadataAndStateButNotBody() {
        val source = FakeRssStorage()
        source.upsertFeed(RssFeedRecord("feed", "频道", URL, groups = listOf("技术"), updatedAtMs = 10L))
        source.upsertArticles("feed", listOf(RssArticle(
            id = "article", feedId = "feed", title = "标题", link = "https://example.com/a",
            summary = "摘要", content = "正文秘密", tags = listOf("AI 硬件", "公司"), read = true, starred = true,
        )))
        val json = RssBackup(source).exportJson()

        assertFalse(json.toString().contains("正文秘密"))
        val target = FakeRssStorage()
        RssBackup(target).importJson(json, merge = true)
        val restored = target.article("article")!!
        assertTrue(restored.read)
        assertTrue(restored.starred)
        assertEquals("", restored.content)
        assertEquals(listOf("AI 硬件", "公司"), restored.tags)
        assertEquals(listOf("技术"), target.feeds().single().groups)
        assertEquals(setOf("rss/subscriptions.json", "rss/articles.json", "rss/tombstones.json"), RssBackup(source).writeV2Files().keys)
    }

    private companion object {
        const val URL = "https://example.com/feed.xml"
        const val RSS = "<rss><channel><title>频道</title><item><guid>a</guid><title>标题</title><link>https://example.com/a</link></item></channel></rss>"
    }
}
