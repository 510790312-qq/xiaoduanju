package app.iduanju.rss

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.iduanju.core.rss.RssArticle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RssStoreTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "test-rss.db"
    private val feed = RssFeedRecord(
        id = "feed-1",
        name = "示例频道",
        url = "https://example.com/feed",
        groups = listOf("技术", "每日"),
        updatedAtMs = 1L,
    )
    private val article = RssArticle(
        id = "article-1",
        feedId = feed.id,
        title = "第一篇文章",
        link = "https://example.com/a1",
        publishedAtMs = 100L,
        summary = "摘要",
        content = "正文",
    )

    @Before fun setUp() { context.deleteDatabase(name) }
    @After fun tearDown() { context.deleteDatabase(name) }

    @Test
    fun stateSurvivesReopenAndFeedDeleteCascades() {
        val store = RssStore(context, name)
        store.upsertFeed(feed)
        store.upsertArticles(feed.id, listOf(article.copy(tags = listOf("AI 硬件", "公司"))))
        store.setRead(article.id, true)
        store.setStarred(article.id, true)
        store.setReadLater(article.id, true)
        store.close()

        val reopened = RssStore(context, name)
        val restored = reopened.articles(RssQuery()).single()
        assertTrue(restored.read)
        assertTrue(restored.starred)
        assertTrue(restored.readLater)
        assertEquals(listOf("AI 硬件", "公司"), restored.tags)
        assertEquals(listOf("技术", "每日"), reopened.feeds().single().groups)
        reopened.removeFeed(feed.id)
        assertTrue(reopened.articles(RssQuery()).isEmpty())
        assertTrue(reopened.feeds().isEmpty())
        assertTrue(reopened.deletedFeedAt(feed.id) > 0L)
        reopened.close()
    }

    @Test
    fun duplicateUpsertPreservesStateAndSupportsFiltersAndSearch() {
        val store = RssStore(context, name)
        store.upsertFeed(feed)
        store.upsertArticles(feed.id, listOf(article.copy(tags = listOf("AI 硬件", "公司"))))
        store.setRead(article.id, true)
        store.setStarred(article.id, true)
        store.upsertArticles(feed.id, listOf(article.copy(title = "更新标题", summary = "新摘要")))

        assertEquals(1, store.articles(RssQuery()).size)
        assertEquals("更新标题", store.articles(RssQuery()).single().title)
        assertTrue(store.articles(RssQuery()).single().read)
        assertTrue(store.articles(RssQuery(filter = RssFilter.UNREAD)).isEmpty())
        assertEquals(1, store.articles(RssQuery(filter = RssFilter.STARRED)).size)
        assertEquals(1, store.articles(RssQuery(query = "新摘要")).size)
        store.upsertArticles(feed.id, listOf(article.copy(tags = listOf("AI 硬件", "公司"))))
        assertEquals(1, store.articles(RssQuery(query = "AI 硬件")).size)
        assertTrue(store.articles(RssQuery(query = "不存在")).isEmpty())
        assertEquals(1, store.articles(RssQuery(group = "技术")).size)
        assertTrue(store.articles(RssQuery(group = "不存在")).isEmpty())
        store.close()
    }

    @Test
    fun versionOneUpgradeKeepsArticleState() {
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(name), null).use { db ->
            db.execSQL("CREATE TABLE ${RssTables.ARTICLES} (id TEXT PRIMARY KEY NOT NULL, feedId TEXT NOT NULL, title TEXT NOT NULL, link TEXT NOT NULL, author TEXT NOT NULL DEFAULT '', publishedAtMs INTEGER NOT NULL DEFAULT 0, updatedAtMs INTEGER NOT NULL DEFAULT 0, summary TEXT NOT NULL DEFAULT '', content TEXT NOT NULL DEFAULT '', cover TEXT NOT NULL DEFAULT '')")
            db.execSQL("CREATE TABLE ${RssTables.STATE} (id TEXT PRIMARY KEY NOT NULL, read INTEGER NOT NULL DEFAULT 0, starred INTEGER NOT NULL DEFAULT 0, readLater INTEGER NOT NULL DEFAULT 0, updatedAtMs INTEGER NOT NULL DEFAULT 0)")
            db.execSQL("INSERT INTO ${RssTables.ARTICLES} (id,feedId,title,link) VALUES ('${article.id}','${feed.id}','第一篇文章','${article.link}')")
            db.execSQL("INSERT INTO ${RssTables.STATE} (id,read,starred,readLater) VALUES ('${article.id}',1,1,0)")
            db.version = 1
        }

        val store = RssStore(context, name)
        val migrated = store.article(article.id)!!
        assertTrue(migrated.read)
        assertTrue(migrated.starred)
        assertEquals(emptyList<String>(), migrated.tags)
        store.close()
    }

    @Test
    fun markReadBatchPreservesOtherStates() {
        val store = RssStore(context, name)
        store.upsertFeed(feed)
        store.upsertArticles(feed.id, listOf(article, article.copy(id = "article-2", title = "第二篇")))
        store.setStarred(article.id, true)
        store.markRead(listOf(article.id, "article-2"), true)

        val rows = store.articles(RssQuery(pageSize = 10))
        assertTrue(rows.all { it.read })
        assertTrue(rows.first { it.id == article.id }.starred)
        assertTrue(store.articles(RssQuery(filter = RssFilter.UNREAD)).isEmpty())
        store.close()
    }

    @Test
    fun invalidForeignArticleIsRejectedWithoutPartialBatch() {
        val store = RssStore(context, name)
        store.upsertFeed(feed)
        val error = runCatching {
            store.upsertArticles(feed.id, listOf(article, article.copy(id = "bad", feedId = "missing")))
        }.exceptionOrNull()
        assertTrue(error != null)
        assertTrue(store.articles(RssQuery()).isEmpty())
        store.close()
    }
}
