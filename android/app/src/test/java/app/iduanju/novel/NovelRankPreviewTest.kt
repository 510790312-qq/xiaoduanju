package app.iduanju.novel

import app.iduanju.core.novel.NovelHit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * 书架榜单预览自动加载护栏：书源是不可信的 JS/WebView/插件代码，
 * 自动路径必须吞 Error、超时中断、进程级串行去重、失败后本次会话不再自动重试。
 */
class NovelRankPreviewTest {
    private fun hit(name: String, url: String) = NovelHit(name = name, author = "作者", url = url)
    private fun result(vararg hits: NovelHit) = NovelRankPreviewStore.Result("热榜", hits.toList())

    @Test
    fun errorFromSourceIsSwallowedAndBlockedForSession() = runBlocking {
        val store = NovelRankPreviewStore()
        val runs = AtomicInteger(0)
        // 脚本引擎可能抛 Error 而不是 Exception（LinkageError/StackOverflowError 等）。
        assertNull(store.load("bad") { runs.incrementAndGet(); throw LinkageError("quickjs") })
        assertNull(store.load("bad") { runs.incrementAndGet(); result(hit("书", "u1")) })
        assertEquals("失败的书源本次会话不得再自动运行", 1, runs.get())
        assertTrue(store.isBlocked("bad"))
    }

    @Test
    fun emptyOrMissingRankIsBlockedForSession() = runBlocking {
        val store = NovelRankPreviewStore()
        val runs = AtomicInteger(0)
        assertNull(store.load("none") { runs.incrementAndGet(); null })
        assertNull(store.load("none") { runs.incrementAndGet(); result(hit("书", "u1")) })
        assertEquals(1, runs.get())
    }

    @Test
    fun successIsCachedAndSourceRunsOnce() = runBlocking {
        val store = NovelRankPreviewStore()
        val runs = AtomicInteger(0)
        val first = store.load("ok") { runs.incrementAndGet(); result(hit("书", "u1")) }
        val second = store.load("ok") { runs.incrementAndGet(); result(hit("别的", "u2")) }
        assertEquals(1, runs.get())
        assertEquals(first, second)
        assertEquals(first, store.cached("ok"))
    }

    @Test
    fun concurrentInstancesRunSameSourceOnce() = runBlocking {
        val store = NovelRankPreviewStore()
        val runs = AtomicInteger(0)
        // 首页和底部导航两个 NovelScreen 实例同时要同一书源的预览。
        val results = List(4) {
            async(Dispatchers.Default) {
                store.load("shared") { runs.incrementAndGet(); Thread.sleep(100); result(hit("书", "u1")) }
            }
        }.awaitAll()
        assertEquals("同一书源不得并发/重复自动运行", 1, runs.get())
        assertTrue(results.all { it?.hits?.size == 1 })
    }

    @Test
    fun slowSourceTimesOutInterruptsAndIsBlocked() = runBlocking {
        val store = NovelRankPreviewStore(timeoutMs = 50)
        val runs = AtomicInteger(0)
        val started = System.currentTimeMillis()
        assertNull(store.load("slow") { runs.incrementAndGet(); Thread.sleep(10_000); result(hit("书", "u1")) })
        assertTrue("超时必须中断阻塞线程，不能等书源自己返回", System.currentTimeMillis() - started < 5_000)
        assertNull(store.load("slow") { runs.incrementAndGet(); result(hit("书", "u1")) })
        assertEquals(1, runs.get())
    }

    @Test
    fun cancellationIsRethrownAndNotBlocked() = runBlocking {
        val store = NovelRankPreviewStore()
        val job = async(Dispatchers.Default) {
            store.load("left") { Thread.sleep(10_000); result(hit("书", "u1")) }
        }
        delay(100)
        job.cancel()
        try {
            job.await()
            fail("取消必须以 CancellationException 抛出")
        } catch (_: CancellationException) {
            // 预期：离开书架/切书源的取消不许被当成书源失败吞掉。
        }
        assertTrue("被取消的书源下次进书架应可再试", !store.isBlocked("left"))
        assertEquals(1, store.load("left") { result(hit("书", "u1")) }?.hits?.size)
    }

    @Test
    fun sanitizeDropsBlankDuplicateAndOversizedData() {
        val hits = sanitizeNovelRankPreviewHits(
            listOf(
                hit("", "u0"),
                hit("无地址", " "),
                hit("甲", "u1"),
                hit("甲重复", "u1"),
                hit("乙".repeat(5_000), "u2").copy(cover = "x".repeat(9_000), intro = "y".repeat(9_000)),
                hit("超长地址", "u".repeat(9_000)),
            ) + (3..20).map { hit("书$it", "u$it") },
        )
        assertEquals(10, hits.size)
        assertEquals(hits.map { it.url }.distinct().size, hits.size)
        assertEquals("u1", hits[0].url)
        assertEquals(200, hits[1].name.length)
        assertEquals("", hits[1].cover)
        assertEquals(2_000, hits[1].intro.length)
    }

    @Test
    fun itemKeysAreUniqueEvenWithDuplicateUrls() {
        val books = listOf(hit("甲", "same"), hit("乙", "same"), hit("丙", ""))
        val keys = books.mapIndexed { index, book -> novelRankPreviewItemKey(index, book) }
        assertEquals(keys.size, keys.distinct().size)
    }
}
