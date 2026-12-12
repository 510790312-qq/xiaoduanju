package app.iduanju.manga

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.iduanju.core.manga.MangaCategory
import app.iduanju.core.manga.MangaItem
import app.iduanju.core.manga.MangaProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Owned by the manga back-stack entry (saved/restored across tab switches), not the transient MangaHomePage composition. */
class MangaHomeState : ViewModel() {
    val source = mutableStateOf("")
    val category = mutableStateOf<MangaCategory?>(null)
    val query = mutableStateOf("")
    val searching = mutableStateOf<String?>(null)
    /** false = 当前站，true = 全部可见漫画站（同 TVBox SearchPane.all）。 */
    val searchAll = mutableStateOf(false)
    internal val allSearch = MangaAllSearch()

    private data class FeedKey(val source: String, val category: String, val query: String?)
    private val feeds = LinkedHashMap<FeedKey, MangaHomeFeed>()

    fun selectSource(next: String) {
        if (source.value == next) return
        source.value = next
        category.value = null
        query.value = ""
        searching.value = null
        clearAllSearch()
    }

    /** 停掉进行中的全部站搜索（结果保留与否由调用方决定）；代次递增，迟到结果一律丢弃。 */
    internal fun stopAllSearch() {
        allSearch.run++
        allSearch.job?.cancel()
        allSearch.job = null
        allSearch.loading.value = false
    }

    internal fun clearAllSearch() {
        stopAllSearch()
        allSearch.items.clear()
        allSearch.seen.clear()
        allSearch.done.intValue = 0
        allSearch.total.intValue = 0
        allSearch.failed.intValue = 0
        allSearch.submitted.value = null
        allSearch.sources = emptyList()
    }

    /**
     * 全部站搜索（照 TVBox SearchPane 精神）：[providers] 必须是当前可见站的快照
     * （成人过滤已在 MangaStore.providers 做完，这里不绕过）；每站只搜第 1 页、不分页，
     * 最多 [MANGA_ALL_SEARCH_CONCURRENCY] 站并发（插件站跑 QuickJS，不无限并发），
     * 单站 [MANGA_ALL_SEARCH_TIMEOUT_MS] 超时或异常只记一次失败、其它站照常。
     * 结果按站到达顺序流式追加，站内按精确/前缀/包含排序；已显示的条目永不重排，
     * 所以滚动中不会乱跳。去重按 MangaItem.id（source:mangaId），同名不同站不误去重；
     * 站返回的异源/空 id 条目直接丢弃，防串源。同一词、同一组站且已搜完或正在搜时
     * 不重复发请求（切走再切回直接看已有结果）。
     */
    internal fun startAllSearch(q: String, providers: List<MangaProvider>, force: Boolean = false) {
        val st = allSearch
        val sources = providers.map { it.source }
        if (!force && st.submitted.value == q && st.sources == sources &&
            (st.loading.value || (st.total.intValue > 0 && st.done.intValue >= st.total.intValue))
        ) return
        stopAllSearch()
        st.items.clear()
        st.seen.clear()
        st.done.intValue = 0
        st.failed.intValue = 0
        st.total.intValue = providers.size
        st.submitted.value = q
        st.sources = sources
        if (providers.isEmpty()) return
        val mine = st.run
        st.loading.value = true
        val gate = Semaphore(MANGA_ALL_SEARCH_CONCURRENCY)
        st.job = viewModelScope.launch {
            try {
                providers.map { provider ->
                    launch {
                        val page = gate.withPermit {
                            try {
                                withTimeoutOrNull(MANGA_ALL_SEARCH_TIMEOUT_MS) {
                                    // provider.search 是阻塞调用（网络/QuickJS）：runInterruptible 让超时和取消真能打断线程。
                                    runInterruptible(Dispatchers.IO) { provider.search(q, 1) }
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                        }
                        if (mine != st.run) return@launch
                        st.done.intValue++
                        if (page == null) {
                            st.failed.intValue++
                        } else {
                            st.items.addAll(mangaAllSearchBatch(page.items, provider.source, q, st.seen))
                        }
                    }
                }.joinAll()
            } finally {
                if (mine == st.run) st.loading.value = false
            }
        }
    }

    internal fun feed(source: String, category: MangaCategory, query: String?): MangaHomeFeed {
        val key = FeedKey(source, category.id, query)
        feeds.remove(key)?.let { feed ->
            feeds[key] = feed
            return feed
        }
        // Bound retained results when browsing many sources/categories/searches.
        if (feeds.size >= 6) {
            val oldest = feeds.keys.first()
            feeds.remove(oldest)?.job?.cancel()
        }
        return MangaHomeFeed().also { feeds[key] = it }
    }

    internal fun loadMore(feed: MangaHomeFeed, provider: MangaProvider, category: MangaCategory, query: String?) {
        if (feed.loading.value || !feed.hasMore.value) return
        feed.loading.value = true
        // Opening detail disposes the page composition. Let the request finish in the home VM,
        // otherwise returning can leave a cancelled page marked as loading indefinitely.
        feed.job = viewModelScope.launch {
            try {
                val nextPage = feed.page.intValue + 1
                val result = withContext(Dispatchers.IO) {
                    query?.let { provider.search(it, nextPage) } ?: provider.list(category, nextPage)
                }
                val seen = feed.items.mapTo(HashSet()) { it.id }
                feed.items.addAll(result.items.filter { seen.add(it.id) })
                feed.page.intValue = nextPage
                feed.hasMore.value = result.hasMore
                feed.error.value = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                feed.error.value = e.message ?: "加载失败"
                feed.hasMore.value = false
            } finally {
                feed.loading.value = false
            }
        }
    }
}

internal class MangaHomeFeed {
    val items = mutableStateListOf<MangaItem>()
    val page = mutableIntStateOf(0)
    val hasMore = mutableStateOf(true)
    val loading = mutableStateOf(false)
    val error = mutableStateOf<String?>(null)
    val grid = LazyGridState()
    var job: Job? = null
}

/** 全部站搜索状态：计数都是实数（done = 已返回的站，含失败；total = 本次可见站数）。 */
internal class MangaAllSearch {
    val items = mutableStateListOf<MangaItem>()
    val done = mutableIntStateOf(0)
    val total = mutableIntStateOf(0)
    val failed = mutableIntStateOf(0)
    val loading = mutableStateOf(false)
    val submitted = mutableStateOf<String?>(null)
    val grid = LazyGridState()
    var sources: List<String> = emptyList()
    var job: Job? = null
    var run = 0
    val seen = HashSet<String>()
}

internal const val MANGA_ALL_SEARCH_CONCURRENCY = 4
internal const val MANGA_ALL_SEARCH_TIMEOUT_MS = 20_000L

/** 精确 0 / 前缀 1 / 包含 2 / 其它 3（同 TVBox rank；忽略大小写与首尾空白）。 */
internal fun mangaSearchRank(title: String, q: String): Int {
    val t = title.trim().lowercase()
    val k = q.trim().lowercase()
    if (k.isEmpty()) return 3
    return when {
        t == k -> 0
        t.startsWith(k) -> 1
        t.contains(k) -> 2
        else -> 3
    }
}

/**
 * 一个站的返回 → 可追加的批次：只收本源、非空 id 的条目，按 id 去重（[seen] 跨站共享，
 * id 带 source 前缀所以同名不同站都在），站内按匹配度稳定排序（同档保持站内原序）。
 */
internal fun mangaAllSearchBatch(items: List<MangaItem>, source: String, q: String, seen: MutableSet<String>): List<MangaItem> =
    items.filter { it.source == source && it.mangaId.isNotBlank() && seen.add(it.id) }
        .sortedBy { mangaSearchRank(it.title, q) }

/** 搜索占位：当前站带站名，全部站带实时可见站数。 */
internal fun mangaSearchPlaceholder(all: Boolean, siteLabel: String, siteCount: Int): String =
    if (all) "搜索全部 $siteCount 个站" else "搜索 $siteLabel"

/** 全部站进度口径：已搜/总数、失败（为 0 不报）、条数，全部实数。 */
internal fun mangaAllSearchProgress(done: Int, total: Int, failed: Int, count: Int): String = buildString {
    append("已搜 $done/$total 个站")
    if (failed > 0) append(" · $failed 个失败")
    append(" · 共 $count 条")
}
