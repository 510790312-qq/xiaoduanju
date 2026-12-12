package app.iduanju.novel

import app.iduanju.core.novel.NovelHit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 书架榜单预览的自动加载护栏。
 *
 * 和用户主动进榜单页不同，这里会在用户没点任何东西时自动运行当前书源的
 * `categories()` + `search()`，而书源可能是 Legado JS、离屏 WebView 或插件
 * QuickJS —— 不可信、可能很慢、可能抛 [Error]（如脚本引擎的 LinkageError /
 * StackOverflowError）而不只是 [Exception]。所以自动路径比手动路径保守得多：
 *
 * - 进程级串行：首页和底部导航各有一个 NovelScreen 实例，所有实例的预览加载
 *   共用一把锁，同一时刻最多一个书源在自动运行；
 * - 进程级缓存：同一书源本次会话只自动跑一次，成功结果直接复用；
 * - 失败熔断：抛错 / 超时 / 无榜单数据的书源本次会话不再自动重试（手动进
 *   榜单页不受影响），避免每次进书架都重跑一个坏书源；
 * - 总超时 + 线程中断：[runInterruptible] 让取消和超时真正中断阻塞线程
 *   （OkHttp / WebView latch / sleep 都吃中断），而不是只取消协程外壳；
 * - 吞掉 [Throwable]（[CancellationException] 除外，仍抛出）：预览是可选
 *   装饰，任何书源错误都不该把书架带崩。注意这挡不住 native 崩溃，OOM 后
 *   也不保证进程还能健康运行 —— 它只是不让可捕获的错误变成闪退。
 *
 * 超时不是硬保证：不响应中断的 JS/native 代码会一直占着线程和这把锁直到它
 * 自己返回；期间预览只是不出现，书架其余功能不受影响。
 */
internal class NovelRankPreviewStore(
    private val timeoutMs: Long = TIMEOUT_MS,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    internal data class Result(val title: String, val hits: List<NovelHit>)

    /** 串行化所有实例的自动书源运行；等待者醒来后先查缓存/熔断，不会重复跑同一书源。 */
    private val gate = Mutex()
    private val lock = Any()
    private val cache = mutableMapOf<String, Result>()
    private val blocked = mutableSetOf<String>()

    fun cached(sourceId: String): Result? = synchronized(lock) { cache[sourceId] }

    fun isBlocked(sourceId: String): Boolean = synchronized(lock) { sourceId in blocked }

    /**
     * 返回缓存，或在串行锁内跑一次阻塞式 [loader]（书源 categories+search）。
     * [loader] 返回 null 表示无榜单数据。失败/超时/无数据都记入熔断并返回 null；
     * 调用方被取消（离开书架、切书源）不记熔断，下次进书架可再试。
     */
    suspend fun load(sourceId: String, loader: () -> Result?): Result? {
        cached(sourceId)?.let { return it }
        if (isBlocked(sourceId)) return null
        return gate.withLock {
            cached(sourceId)?.let { return@withLock it }
            if (isBlocked(sourceId)) return@withLock null
            val result = try {
                withTimeoutOrNull(timeoutMs) { runInterruptible(dispatcher) { loader() } }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            synchronized(lock) {
                if (result == null || result.hits.isEmpty()) {
                    blocked += sourceId
                    null
                } else {
                    cache[sourceId] = result
                    result
                }
            }
        }
    }

    internal companion object {
        /** categories+search 总超时。单次 HTTP 上限 20s、WebView 默认 30s，故取 30s 不误杀慢源。 */
        const val TIMEOUT_MS = 30_000L

        /** 书架真正可见后先等首帧画完再等这么久，避开进页时的书架/云端同步高峰。 */
        const val START_DELAY_MS = 800L
    }
}

/** 所有 NovelScreen 实例共用（首页 + 底部导航），保证串行/缓存/熔断是进程级的。 */
internal val sharedNovelRankPreviewStore = NovelRankPreviewStore()

/**
 * 书源返回的是不可信数据：丢掉空书名/空地址、按地址去重、截断超长文本
 * （防止异常书源把整页 HTML 塞进书名让排版/内存爆掉）、丢掉超长封面地址。
 */
internal fun sanitizeNovelRankPreviewHits(hits: List<NovelHit>, limit: Int = 10): List<NovelHit> =
    hits.asSequence()
        .filter { it.name.isNotBlank() && it.url.isNotBlank() && it.url.length <= 8_192 }
        .distinctBy { it.url }
        .take(limit)
        .map {
            it.copy(
                name = it.name.take(200),
                author = it.author.take(200),
                cover = it.cover.takeIf { cover -> cover.length <= 4_096 }.orEmpty(),
                kind = it.kind.take(200),
                latest = it.latest.take(200),
                intro = it.intro.take(2_000),
            )
        }
        .toList()

/** LazyRow key 带下标：即使上游哪天不再去重，重复 url 也不会因 key 撞车崩溃。 */
internal fun novelRankPreviewItemKey(index: Int, book: NovelHit): String = "$index|${book.url}"
