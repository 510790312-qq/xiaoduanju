/* U20：脚本触发的交互式浏览器（java.startBrowserAwait）。
 * iOS 参照：STV/Novel/Legado/LegadoLogin.swift 的 LegadoBrowser.openBlocking——主线程弹出全屏
 * WKWebView，工作线程用信号量阻塞等用户点「完成」；关闭前把 WebView Cookie 同步进共享 Cookie 存储，
 * 并把该书源记为 web 已登录；随后脚本重新请求目标 URL（登录态已带上）。
 *
 * Android 不能照搬阻塞式 openBlocking：脚本跑在 IO 线程，浏览器是主线程的 Compose Dialog。
 * 桥接方式与 AndroidBackstageWebView 相同：IO 线程 CountDownLatch 等待 + Handler 发到主线程弹 Dialog，
 * Dialog 的 onDone/onCancel 回调唤醒 latch。复用 NovelSourceTools.kt 的 NovelWebLoginDialog，不另造浏览器。
 * iOS 的 modal 只能点「完成」关闭、没有取消/超时；Android 的 Dialog 有返回键/关闭按钮且用户可能一直不关，
 * 因此取消与超时在脚本侧一律抛错（BrowserCancelledException / BrowserTimeoutException），永不无限挂起。
 * Cookie 回传：Dialog 与脚本请求共享同一个 WebView CookieManager，「完成」时先 flush 再把 live Cookie
 * 写进 LegadoCookies 持久存储（对标 iOS syncFromWebKit），后续请求经 LegadoCookies.cookieHeader 带上。
 */
package app.iduanju.novel

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import app.iduanju.core.novel.BrowserCancelledException
import app.iduanju.core.novel.BrowserTimeoutException
import app.iduanju.core.novel.LegadoCookies
import app.iduanju.core.novel.LegadoInteractiveBrowser
import app.iduanju.core.novel.NovelSources
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** 一次交互式浏览器会话的结果，由主线程 Dialog exactly-once 地交付给等待中的脚本线程。 */
sealed interface BrowserResult {
    data object Done : BrowserResult
    data class Cancelled(val reason: String) : BrowserResult
}

/** 一次待弹出的浏览器请求：要展示的内容 + 唤醒脚本线程的回调。 */
class BrowserRequest(
    val url: String,
    val html: String?,
    val title: String,
    val userAgent: String?,
    val onResult: (BrowserResult) -> Unit,
)

/**
 * 脚本浏览器 Dialog 的单槽位宿主。同一时间只允许一个浏览器窗口（登录页脚本是单 action 串行的；
 * 搜书/阅读的并发脚本 interactive=false，根本打不开浏览器）。show/clear 只能在主线程调用。
 */
object InteractiveBrowserHost {
    private val _current = MutableStateFlow<BrowserRequest?>(null)
    val current: StateFlow<BrowserRequest?> = _current.asStateFlow()

    /** 无窗口打开时入队并返回 true；已有窗口时返回 false，调用方必须让脚本明确失败。 */
    fun show(request: BrowserRequest): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper()) { "InteractiveBrowserHost.show 只能在主线程调用" }
        if (_current.value != null) return false
        _current.value = request
        return true
    }

    /** 仅当仍是当前请求时才清除——超时/中断的清理不能误删随后弹出的新窗口。 */
    fun clear(request: BrowserRequest) {
        check(Looper.myLooper() == Looper.getMainLooper()) { "InteractiveBrowserHost.clear 只能在主线程调用" }
        if (_current.value === request) _current.value = null
    }
}

/**
 * 挂在小说页（NovelScreen，登录 sheet 的同一层）的宿主：只要有待处理的浏览器请求就弹出复用的
 * NovelWebLoginDialog。放在这里是因为 interactive 脚本只在登录页触发，而登录 sheet 就挂在小说页。
 */
@Composable
fun InteractiveBrowserDialogHost() {
    val request by InteractiveBrowserHost.current.collectAsState()
    val req = request ?: return
    // 一次关闭可能同时触发 onDone 与 onDismissRequest，只交付一次结果。
    val delivered = remember(req) { AtomicBoolean(false) }
    fun deliver(result: BrowserResult, liveCookies: String? = null) {
        if (!delivered.compareAndSet(false, true)) return
        if (result is BrowserResult.Done && !liveCookies.isNullOrBlank()) {
            // 对标 iOS 关闭前 syncFromWebKit：把 WebView 里的登录 Cookie 写进 core 持久存储，
            // 后续脚本请求（与重启后）都能带上；CookieManager 里本身也已有一份。
            LegadoCookies.setManual(req.url, liveCookies)
        }
        InteractiveBrowserHost.clear(req)
        req.onResult(result)
    }
    NovelWebLoginDialog(
        url = req.url,
        title = req.title,
        userAgent = req.userAgent?.ifBlank { null } ?: NovelSources.userAgent,
        onDone = { liveCookies -> deliver(BrowserResult.Done, liveCookies) },
        onCancel = { deliver(BrowserResult.Cancelled("用户取消了浏览器操作")) },
        html = req.html,
    )
}

/**
 * [LegadoInteractiveBrowser] 的 Android 实现：IO 线程阻塞等主线程 Dialog（CountDownLatch 桥接，
 * 与 AndroidBackstageWebView 同款模式）。`open` 返回 "" 表示用户点了「完成」，
 * body 由 NovelScript 随后 refetch 得到（与 iOS openBlocking 后 LegadoHTTP.fetch 一致）。
 */
class AndroidInteractiveBrowser : LegadoInteractiveBrowser {
    private val main = Handler(Looper.getMainLooper())

    override fun open(url: String, html: String?, title: String, userAgent: String?, waitForClose: Boolean): String {
        check(Looper.myLooper() != Looper.getMainLooper()) { "交互式浏览器不能阻塞主线程" }
        if (!waitForClose) {
            // iOS 对标：startBrowser 是 `Task { await open(...) }` 的 fire-and-forget，立即返回。
            main.post { InteractiveBrowserHost.show(BrowserRequest(url, html, title, userAgent) {}) }
            return ""
        }
        if (InteractiveBrowserHost.current.value != null) {
            throw IllegalStateException("已有内置浏览器窗口打开，请先关闭当前窗口")
        }
        val latch = CountDownLatch(1)
        val result = AtomicReference<BrowserResult?>(null)
        fun finish(r: BrowserResult) {
            if (result.compareAndSet(null, r)) latch.countDown()
        }
        val request = BrowserRequest(url, html, title, userAgent, ::finish)
        main.post {
            if (!InteractiveBrowserHost.show(request)) {
                finish(BrowserResult.Cancelled("已有内置浏览器窗口打开，请先关闭当前窗口"))
            }
        }
        val completed = try {
            latch.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            main.post { InteractiveBrowserHost.clear(request) }
            throw BrowserCancelledException("浏览器等待被中断")
        }
        if (!completed && result.get() == null) {
            // iOS openBlocking 没有超时；Android 加上限，超时即关窗并向脚本抛错，永不无限挂起。
            main.post { InteractiveBrowserHost.clear(request) }
            throw BrowserTimeoutException("内置浏览器等待超时（${TIMEOUT_MS / 60_000} 分钟），请重试")
        }
        return when (val r = result.get()) {
            BrowserResult.Done -> ""
            is BrowserResult.Cancelled -> throw BrowserCancelledException(r.reason)
            null -> throw BrowserTimeoutException("内置浏览器等待超时（${TIMEOUT_MS / 60_000} 分钟），请重试")
        }
    }

    companion object {
        /** iOS openBlocking 无超时；Android 加 10 分钟上限——足够完成登录/验证，又保证脚本永不无限挂起。 */
        const val TIMEOUT_MS = 10 * 60_000L
    }
}
