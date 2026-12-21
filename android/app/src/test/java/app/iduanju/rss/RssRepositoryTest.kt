package app.iduanju.rss

import app.iduanju.core.rss.RssArticle
import app.iduanju.core.rss.RssIds
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RssRepositoryTest {
    @Test
    fun oneBrokenFeedDoesNotRollbackOthers() = runBlocking {
        val store = FakeRssStorage()
        store.upsertFeed(feed("good", "https://example.com/good.xml"))
        store.upsertFeed(feed("bad", "https://example.com/bad.xml"))
        val repository = RssRepository(store, fetch = { url ->
            if (url.contains("bad")) error("offline") else rss("good", "第一篇", "a1")
        })

        val result = repository.refresh()

        assertEquals(1, result.succeeded)
        assertEquals(1, result.failed.size)
        assertEquals("bad", result.failed.single().feedId)
        assertEquals(1, result.newArticles.size)
        assertEquals(1, repository.loadArticles(RssQuery()).size)
        assertFalse(repository.refreshing)
    }

    @Test
    fun refreshUsesStableIdsAndPreservesLocalState() = runBlocking {
        val store = FakeRssStorage()
        val url = "https://example.com/feed.xml"
        val feedId = RssIds.feed(url)
        store.upsertFeed(feed(feedId, url))
        val id = RssIds.localArticle(feedId, "guid-1")
        store.upsertArticles(feedId, listOf(article(id, feedId, "旧标题").copy(read = true, starred = true)))
        val repository = RssRepository(store, fetch = { rss("更新频道", "新标题", "guid-1") })

        val result = repository.refresh()

        assertEquals(0, result.newArticles.size)
        val merged = repository.loadArticles(RssQuery()).single()
        assertEquals(id, merged.id)
        assertEquals("新标题", merged.title)
        assertTrue(merged.read)
        assertTrue(merged.starred)
    }

    @Test
    fun openLocalArticleExtractsFullTextWhenFeedOnlyHasSummary() = runBlocking {
        val store = FakeRssStorage()
        val url = "https://example.com/feed.xml"
        val feedId = RssIds.feed(url)
        store.upsertFeed(feed(feedId, url))
        val id = RssIds.localArticle(feedId, "a1")
        store.upsertArticles(feedId, listOf(article(id, feedId, "摘要文章").copy(summary = "只有摘要", content = "")))
        val repository = RssRepository(store, fetch = {
            "<nav>导航</nav><article><p>网页完整正文</p></article>"
        })

        val opened = repository.openArticle(id)

        assertTrue(opened?.content?.contains("网页完整正文") == true)
        assertFalse(opened?.content?.contains("导航") == true)
        assertTrue(opened?.read == true)
    }

    @Test
    fun updateFeedChangesNameAndGroupsWithoutLosingArticles() = runBlocking {
        val store = FakeRssStorage()
        val repository = RssRepository(store, fetch = { rss("频道", "标题", "a") })
        val id = repository.addFeed("https://example.com/feed.xml")
        val old = store.feeds().single()

        repository.updateFeed(old.copy(name = "新名称", groups = listOf("新分组")))

        assertEquals("新名称", store.feeds().single().name)
        assertEquals(listOf("新分组"), store.feeds().single().groups)
        assertEquals(1, repository.loadArticles(RssQuery(feedId = id)).size)
    }

    @Test
    fun addFeedImportsMetadataAndRejectsDuplicates() = runBlocking {
        val store = FakeRssStorage()
        val url = "https://example.com/feed.xml"
        val repository = RssRepository(store, fetch = { rss("示例频道", "文章", "a") })

        val id = repository.addFeed(url, groups = listOf("技术"))

        assertEquals(RssIds.feed(url), id)
        assertTrue(repository.hasFeed(id))
        assertEquals(listOf("技术"), store.feeds().single().groups)
        assertEquals(1, repository.feeds.size)
        assertTrue(runCatching { repository.addFeed(url) }.isFailure)
    }

    private fun feed(id: String, url: String) = RssFeedRecord(id = id, name = id, url = url)

    private fun article(id: String, feedId: String, title: String) = RssArticle(
        id = id, feedId = feedId, title = title, link = "https://example.com/$id",
    )

    private fun rss(channel: String, title: String, id: String) = """
        <rss><channel><title>$channel</title><link>https://example.com/</link>
        <item><guid>$id</guid><title>$title</title><link>https://example.com/$id</link>
        <pubDate>Tue, 14 Nov 2023 22:13:20 GMT</pubDate><description>摘要</description></item>
        </channel></rss>
    """.trimIndent()
}

internal class FakeRssStorage : RssStorage {
    private val feedRows = LinkedHashMap<String, RssFeedRecord>()
    private val articleRows = LinkedHashMap<String, RssArticle>()
    private val removed = HashMap<String, Long>()

    override fun upsertFeed(feed: RssFeedRecord) { feedRows[feed.id] = feed; removed.remove(feed.id) }
    override fun upsertArticles(feedId: String, articles: List<RssArticle>) {
        articles.forEach { row ->
            val old = articleRows[row.id]
            articleRows[row.id] = row.copy(
                feedId = feedId,
                read = old?.read ?: row.read,
                starred = old?.starred ?: row.starred,
                readLater = old?.readLater ?: row.readLater,
            )
        }
    }
    override fun articles(query: RssQuery): List<RssArticle> = articleRows.values.filter { row ->
        (query.feedId == null || row.feedId == query.feedId) &&
            (query.filter != RssFilter.UNREAD || !row.read) &&
            (query.filter != RssFilter.STARRED || row.starred) &&
            (query.filter != RssFilter.READ_LATER || row.readLater) &&
            (query.query.isBlank() || row.title.contains(query.query, true) || row.summary.contains(query.query, true)) &&
            (query.group == null || feedRows[row.feedId]?.groups?.contains(query.group) == true)
    }.sortedByDescending { it.publishedAtMs }.drop((query.page - 1) * query.pageSize).take(query.pageSize)
    override fun article(id: String): RssArticle? = articleRows[id]
    override fun feeds(): List<RssFeedRecord> = feedRows.values.toList()
    override fun hasFeed(feedId: String): Boolean = feedRows.containsKey(feedId)
    override fun setRead(id: String, read: Boolean) { articleRows[id] = articleRows.getValue(id).copy(read = read, stateUpdatedAtMs = System.currentTimeMillis()) }
    override fun markRead(ids: List<String>, read: Boolean) { ids.forEach { id -> articleRows[id]?.let { articleRows[id] = it.copy(read = read, stateUpdatedAtMs = System.currentTimeMillis()) } } }
    override fun setStarred(id: String, starred: Boolean) { articleRows[id] = articleRows.getValue(id).copy(starred = starred, stateUpdatedAtMs = System.currentTimeMillis()) }
    override fun setReadLater(id: String, readLater: Boolean) { articleRows[id] = articleRows.getValue(id).copy(readLater = readLater, stateUpdatedAtMs = System.currentTimeMillis()) }
    override fun removeFeed(feedId: String, deletedAtMs: Long) {
        feedRows.remove(feedId); articleRows.values.removeAll { it.feedId == feedId }; removed[feedId] = deletedAtMs
    }
    override fun deletedFeedAt(feedId: String): Long = removed[feedId] ?: 0L
    override fun tombstones(): List<RssFeedTombstone> = removed.map { RssFeedTombstone(it.key, it.value) }
}
