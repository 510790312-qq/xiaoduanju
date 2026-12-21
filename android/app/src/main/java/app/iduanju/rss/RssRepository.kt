package app.iduanju.rss

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.iduanju.core.rss.RssArticle
import app.iduanju.core.rss.RssFeedParser
import app.iduanju.core.rss.RssIds
import app.iduanju.core.rss.RssPlugin
import app.iduanju.core.rss.RssSubscriptionDraft
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

interface RssStorage {
    fun upsertFeed(feed: RssFeedRecord)
    fun upsertArticles(feedId: String, articles: List<RssArticle>)
    fun articles(query: RssQuery = RssQuery()): List<RssArticle>
    fun article(id: String): RssArticle?
    fun feeds(): List<RssFeedRecord>
    fun hasFeed(feedId: String): Boolean
    fun setRead(id: String, read: Boolean)
    fun setStarred(id: String, starred: Boolean)
    fun setReadLater(id: String, readLater: Boolean)
    fun markRead(ids: List<String>, read: Boolean)
    fun removeFeed(feedId: String, deletedAtMs: Long = System.currentTimeMillis())
    fun deletedFeedAt(feedId: String): Long
    fun tombstones(): List<RssFeedTombstone>
}

class RssStoreStorage(private val store: RssStore) : RssStorage {
    override fun upsertFeed(feed: RssFeedRecord) = store.upsertFeed(feed)
    override fun upsertArticles(feedId: String, articles: List<RssArticle>) = store.upsertArticles(feedId, articles)
    override fun articles(query: RssQuery): List<RssArticle> = store.articles(query)
    override fun article(id: String): RssArticle? = store.article(id)
    override fun feeds(): List<RssFeedRecord> = store.feeds()
    override fun hasFeed(feedId: String): Boolean = store.hasFeed(feedId)
    override fun setRead(id: String, read: Boolean) = store.setRead(id, read)
    override fun setStarred(id: String, starred: Boolean) = store.setStarred(id, starred)
    override fun setReadLater(id: String, readLater: Boolean) = store.setReadLater(id, readLater)
    override fun markRead(ids: List<String>, read: Boolean) = store.markRead(ids, read)
    override fun removeFeed(feedId: String, deletedAtMs: Long) = store.removeFeed(feedId, deletedAtMs)
    override fun deletedFeedAt(feedId: String): Long = store.deletedFeedAt(feedId)
    override fun tombstones(): List<RssFeedTombstone> = store.tombstones()
}

class RssRepository(
    private val store: RssStorage,
    private val fetch: (String) -> String = RssHttp::get,
    private val pluginLoader: (String) -> RssPlugin = { throw IllegalArgumentException("RSS 插件宿主尚未接入：$it") },
) {
    var feeds by mutableStateOf<List<RssFeedRecord>>(emptyList())
        private set
    var articles by mutableStateOf<List<RssArticle>>(emptyList())
        private set
    var refreshing by mutableStateOf(false)
        private set
    var lastError by mutableStateOf<String?>(null)
        private set

    init {
        feeds = store.feeds()
    }

    suspend fun addFeed(url: String, name: String = "", groups: List<String> = emptyList()): String = withContext(Dispatchers.IO) {
        val normalized = url.trim()
        val id = RssIds.feed(normalized)
        require(!store.hasFeed(id)) { "这个订阅已存在" }
        val parsed = RssFeedParser.parse(fetch(normalized), normalized)
        val feed = RssFeedRecord(
            id = id,
            name = name.trim().ifEmpty { parsed.title.ifEmpty { normalized } },
            url = normalized,
            siteUrl = parsed.siteUrl,
            icon = parsed.icon,
            groups = groups,
            updatedAtMs = System.currentTimeMillis(),
        )
        store.upsertFeed(feed)
        persistArticles(feed, localArticles(feed.id, parsed.articles))
        refreshLists()
        id
    }

    suspend fun importFeeds(drafts: List<RssSubscriptionDraft>): RssRefreshResult {
        val failures = ArrayList<RssRefreshError>()
        var succeeded = 0
        val newArticles = ArrayList<RssArticle>()
        drafts.take(5000).distinctBy { it.url }.forEach { draft ->
            try {
                if (!hasFeed(RssIds.feed(draft.url))) {
                    addFeed(draft.url, draft.name, draft.groups)
                    succeeded++
                    newArticles += store.articles(RssQuery(feedId = RssIds.feed(draft.url), pageSize = 500))
                }
            } catch (error: Exception) {
                failures += RssRefreshError(RssIds.feed(draft.url), error.message ?: error.toString())
            }
        }
        return RssRefreshResult(succeeded, failures, newArticles)
    }

    suspend fun addPlugin(pluginId: String): Int = withContext(Dispatchers.IO) {
        val catalog = pluginLoader(pluginId).feeds()
        val groupNames = catalog.groups.associate { it.id to it.name }
        catalog.feeds.forEach { remote ->
            val id = RssIds.pluginFeed(pluginId, remote.id)
            store.upsertFeed(RssFeedRecord(
                id = id,
                name = remote.name,
                url = remote.url,
                icon = remote.icon,
                groups = listOfNotNull(groupNames[remote.groupId]),
                pluginId = pluginId,
                updatedAtMs = System.currentTimeMillis(),
            ))
        }
        refreshLists()
        catalog.feeds.size
    }

    suspend fun refresh(feedId: String? = null): RssRefreshResult {
        if (refreshing) return RssRefreshResult()
        refreshing = true
        lastError = null
        return try {
            withContext(Dispatchers.IO) {
                val selected = store.feeds().filter { feedId == null || it.id == feedId }
                val semaphore = Semaphore(3)
                coroutineScope {
                    selected.map { feed ->
                        async {
                            semaphore.withPermit {
                                runCatching { refreshOne(feed) }.fold(
                                    onSuccess = { it },
                                    onFailure = { RssRefreshResult(failed = listOf(RssRefreshError(feed.id, it.message ?: it.toString()))) },
                                )
                            }
                        }
                    }.awaitAll()
                }.let { results ->
                    RssRefreshResult(
                        succeeded = results.sumOf { it.succeeded },
                        failed = results.flatMap { it.failed },
                        newArticles = results.flatMap { it.newArticles },
                    )
                }
            }.also { result ->
                lastError = result.failed.joinToString("\n") { it.message }.ifEmpty { null }
                refreshLists()
            }
        } finally {
            refreshing = false
        }
    }

    fun loadArticles(query: RssQuery = RssQuery()): List<RssArticle> = store.articles(query).also { articles = it }

    fun hasFeed(feedId: String): Boolean = store.hasFeed(feedId)

    suspend fun openArticle(id: String): RssArticle? = withContext(Dispatchers.IO) {
        val current = store.article(id) ?: return@withContext null
        if (!current.read) store.setRead(id, true)
        val feed = store.feeds().firstOrNull { it.id == current.feedId }
        val loaded = if (current.content.isBlank() && feed != null) {
            if (feed.pluginId.isNotBlank()) {
                val remoteFeed = RssIds.decodePluginId(feed.pluginId, feed.id)
                val remoteArticle = RssIds.decodePluginId(feed.pluginId, current.id)
                if (remoteFeed != null && remoteArticle != null) {
                    runCatching { pluginLoader(feed.pluginId).article(remoteFeed, remoteArticle) }.getOrNull()
                } else null
            } else {
                runCatching {
                    app.iduanju.core.rss.RssReadability.extract(fetch(current.link), current.link)
                }.getOrNull()
            }?.let { raw ->
                val merged = when (raw) {
                    is RssArticle -> raw
                    else -> current.copy(content = raw.toString())
                }.copy(
                    id = current.id,
                    feedId = current.feedId,
                    read = true,
                    starred = current.starred,
                    readLater = current.readLater,
                )
                store.upsertArticles(feed.id, listOf(merged))
                merged
            }
        } else null
        (loaded ?: current.copy(read = true)).also { refreshLists() }
    }

    fun setRead(id: String, read: Boolean) = updateState(id, read = read)
    fun markRead(ids: List<String>, read: Boolean = true) {
        store.markRead(ids, read)
        refreshLists()
    }
    fun setStarred(id: String, starred: Boolean) = updateState(id, starred = starred)
    fun setReadLater(id: String, readLater: Boolean) = updateState(id, readLater = readLater)

    suspend fun updateFeed(feed: RssFeedRecord) = withContext(Dispatchers.IO) {
        require(store.hasFeed(feed.id)) { "订阅不存在" }
        store.upsertFeed(feed.copy(updatedAtMs = System.currentTimeMillis()))
        refreshLists()
    }

    fun removeFeed(feedId: String) {
        store.removeFeed(feedId)
        refreshLists()
    }

    private fun refreshOne(feed: RssFeedRecord): RssRefreshResult {
        if (feed.pluginId.isBlank()) {
            val parsed = RssFeedParser.parse(fetch(feed.url), feed.url)
            store.upsertFeed(feed.copy(
                name = parsed.title.ifBlank { feed.name },
                siteUrl = parsed.siteUrl,
                icon = parsed.icon,
                updatedAtMs = System.currentTimeMillis(),
            ))
            val mapped = localArticles(feed.id, parsed.articles)
            val added = persistArticles(feed, mapped)
            return RssRefreshResult(succeeded = 1, newArticles = added)
        }
        val remoteFeedId = RssIds.decodePluginId(feed.pluginId, feed.id)
            ?: throw IllegalArgumentException("插件订阅 ID 无效")
        val added = ArrayList<RssArticle>()
        val cursors = HashSet<String>()
        var page = 1
        var cursor: String? = null
        while (page <= 20) {
            val result = pluginLoader(feed.pluginId).articles(remoteFeedId, page, cursor)
            val mapped = result.items.map { raw ->
                val id = RssIds.pluginArticle(feed.pluginId, raw.id)
                raw.copy(id = id, feedId = feed.id).withLocalState(store.article(id))
            }.distinctBy { it.id }
            added += persistArticles(feed, mapped)
            if (!result.hasMore || result.items.isEmpty()) break
            val next = result.nextCursor ?: (page + 1).toString()
            if (!cursors.add(next)) break
            cursor = next
            page++
        }
        return RssRefreshResult(succeeded = 1, newArticles = added)
    }

    private fun localArticles(feedId: String, raw: List<RssArticle>): List<RssArticle> = raw.map { article ->
        val id = RssIds.localArticle(feedId, article.id)
        article.copy(id = id, feedId = feedId).withLocalState(store.article(id))
    }.distinctBy { it.id }

    private fun persistArticles(feed: RssFeedRecord, articles: List<RssArticle>): List<RssArticle> {
        val added = articles.filter { store.article(it.id) == null }
        store.upsertArticles(feed.id, articles)
        return added
    }

    private fun RssArticle.withLocalState(local: RssArticle?): RssArticle = if (local == null) this else copy(
        read = local.read,
        starred = local.starred,
        readLater = local.readLater,
    )

    private fun updateState(id: String, read: Boolean? = null, starred: Boolean? = null, readLater: Boolean? = null) {
        read?.let { store.setRead(id, it) }
        starred?.let { store.setStarred(id, it) }
        readLater?.let { store.setReadLater(id, it) }
        refreshLists()
    }

    private fun refreshLists() {
        feeds = store.feeds()
        articles = store.articles(RssQuery(pageSize = 500))
    }
}
