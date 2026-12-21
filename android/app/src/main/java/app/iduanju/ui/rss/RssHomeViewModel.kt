package app.iduanju.ui.rss

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.iduanju.core.rss.RssArticle
import app.iduanju.core.rss.RssOpml
import app.iduanju.rss.RssFilter
import app.iduanju.rss.RssQuery
import app.iduanju.rss.RssRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class RssHomeViewModel(private val repository: RssRepository) : ViewModel() {
    val feeds get() = repository.feeds
    var articles by mutableStateOf<List<RssArticle>>(emptyList())
        private set
    var filter by mutableStateOf(RssFilter.ALL)
        private set
    var selectedFeedId by mutableStateOf<String?>(null)
        private set
    var selectedGroup by mutableStateOf<String?>(null)
        private set
    var query by mutableStateOf("")
        private set
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var hasMore by mutableStateOf(false)
        private set
    private var page = 1

    init { reload() }

    fun reportError(message: String?) { error = message }
    fun selectFeed(id: String?) { selectedFeedId = id; selectedGroup = null; reload() }
    fun selectGroup(group: String?) { selectedGroup = group; selectedFeedId = null; reload() }
    fun updateFilter(value: RssFilter) { filter = value; reload() }
    fun updateQuery(value: String) { query = value; reload() }

    fun reload() {
        page = 1
        viewModelScope.launch {
            val rows = withContext(Dispatchers.IO) { repository.loadArticles(currentQuery()) }
            articles = rows
            hasMore = rows.size == PAGE_SIZE
        }
    }

    fun loadMore() {
        if (busy || !hasMore) return
        val next = page + 1
        viewModelScope.launch {
            val rows = withContext(Dispatchers.IO) { repository.loadArticles(currentQuery().copy(page = next)) }
            if (rows.isNotEmpty()) {
                page = next
                articles = (articles + rows).distinctBy { it.id }
            }
            hasMore = rows.size == PAGE_SIZE
        }
    }

    fun markVisibleRead() = runAsync {
        repository.markRead(articles.filterNot { it.read }.map { it.id })
        reload()
    }

    fun refresh() = runAsync {
        val result = repository.refresh(selectedFeedId)
        error = result.failed.joinToString("\n") { it.message }.ifEmpty { null }
        reload()
    }

    fun addFeed(url: String) = runAsync {
        repository.addFeed(url)
        reload()
    }

    fun importOpml(text: String) = runAsync {
        val feeds = withContext(Dispatchers.IO) { RssOpml.parse(text) }
        val result = repository.importFeeds(feeds)
        error = result.failed.joinToString("\n") { it.message }.ifEmpty { null }
        reload()
    }

    fun addPlugin(pluginId: String) = runAsync {
        repository.addPlugin(pluginId)
        repository.refresh()
        reload()
    }

    fun updateFeed(feed: app.iduanju.rss.RssFeedRecord, name: String, groups: String) = runAsync {
        repository.updateFeed(feed.copy(
            name = name.trim().ifEmpty { feed.name },
            groups = groups.split(',', '，', '/', '\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
        ))
        reload()
    }

    fun removeFeed(id: String) = runAsync {
        repository.removeFeed(id)
        if (selectedFeedId == id) selectedFeedId = null
        reload()
    }

    private fun currentQuery() = RssQuery(
        feedId = selectedFeedId,
        group = selectedGroup,
        filter = filter,
        query = query,
        page = page,
        pageSize = PAGE_SIZE,
    )

    private fun runAsync(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        viewModelScope.launch {
            try { block() } catch (cause: Exception) { error = cause.message ?: cause.toString() }
            finally { busy = false }
        }
    }

    private companion object { const val PAGE_SIZE = 50 }
}
