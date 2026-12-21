package app.iduanju.core

import app.iduanju.core.novel.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/**
 * U20：脚本触发的交互式浏览器（java.startBrowserAwait）。
 * iOS 参照：STV/Novel/Legado/LegadoLogin.swift LegadoBrowser.openBlocking + LegadoRule.swift:380
 * "browser" case（wait=true 时阻塞等用户点「完成」，随后 refetch 目标 URL；Cookie 由
 * syncFromWebKit 交回共享存储）。Android 侧用注入的假 browser 覆盖同一契约：真机的 Dialog 桥接
 * （AndroidInteractiveBrowser 的 latch/超时/取消）只做代码走查 + 真机验证，见 ANDROID-U20-NOTES.md。
 */
class LegadoInteractiveBrowserTest {
    @After fun tearDown() {
        NovelSources.fixture = null
        NovelSources.fixturePage = null
        LegadoWebView.browser = null
        LegadoCookies.clearForTest()
    }

    private fun src(id: String) = NovelSource(
        JSONObject("""{"bookSourceUrl":"https://browser.test/$id","bookSourceName":"BrowserTest"}""")
    )

    private fun evalInteractive(source: NovelSource, code: String): Any? =
        NovelScript(source, source.id).also { it.interactive = true }.eval(code)

    private fun bodyOf(result: Any?): String {
        val obj = result as? JSONObject ?: error("startBrowserAwait 应返回响应对象，实际：$result")
        return obj.optString("__body")
    }

    @Test fun startBrowserAwaitCallsBrowserAndRefetches() {
        val source = src("await-refetch")
        val calls = ArrayList<Triple<String, String, Boolean>>()
        LegadoWebView.browser = LegadoInteractiveBrowser { url, _, title, _, wait ->
            calls += Triple(url, title, wait)
            "" // iOS openBlocking 同样不直接返回 body，靠随后 refetch
        }
        NovelSources.fixture = { "<h1>logged-in page</h1>" }
        val res = evalInteractive(source, "java.startBrowserAwait('https://browser.test/await-refetch/login','登录')")
        assertEquals("<h1>logged-in page</h1>", bodyOf(res))
        assertEquals(1, calls.size)
        assertEquals("https://browser.test/await-refetch/login", calls[0].first)
        assertEquals("登录", calls[0].second)
        assertTrue(calls[0].third)
        // iOS 对标：openBlocking 关闭时把书源记为 web 已登录。
        assertTrue(LegadoLogin.isLoggedIn(source))
    }

    @Test fun startBrowserAwaitUsesBrowserBodyDirectly() {
        val source = src("await-body")
        LegadoWebView.browser = LegadoInteractiveBrowser { _, _, _, _, _ -> "<p>direct</p>" }
        var fetched = false
        NovelSources.fixture = { fetched = true; "SHOULD-NOT-USE" }
        val res = evalInteractive(source, "java.startBrowserAwait('https://browser.test/await-body/login','登录')")
        assertEquals("<p>direct</p>", bodyOf(res))
        assertFalse("browser 已给 body 时不应再 refetch", fetched)
        assertTrue(LegadoLogin.isLoggedIn(source))
    }

    @Test fun startBrowserAwaitRefetchFalseSkipsFetch() {
        val source = src("await-norefetch")
        LegadoWebView.browser = LegadoInteractiveBrowser { _, _, _, _, _ -> "" }
        var fetched = false
        NovelSources.fixture = { fetched = true; "SHOULD-NOT-USE" }
        val res = evalInteractive(source, "java.startBrowserAwait('https://browser.test/await-norefetch/login','登录',false)")
        assertEquals("", bodyOf(res))
        assertFalse("refetch=false 时不应请求目标 URL", fetched)
        assertTrue(LegadoLogin.isLoggedIn(source))
    }

    @Test fun startBrowserDoesNotWaitAndDoesNotMarkLogin() {
        val source = src("fire-and-forget")
        val calls = ArrayList<Boolean>()
        LegadoWebView.browser = LegadoInteractiveBrowser { _, _, _, _, wait ->
            calls += wait
            "ignored"
        }
        val res = evalInteractive(source, "java.startBrowser('https://browser.test/fire-and-forget/login','看看')")
        assertEquals("", res)
        assertEquals(listOf(false), calls)
        // fire-and-forget 时浏览器还没关，不能记为已登录（iOS 只在 open 的 onDone 里标记）。
        assertFalse(LegadoLogin.isLoggedIn(source))
    }

    @Test fun browserCancelThrowsClearError() {
        val source = src("cancel")
        LegadoWebView.browser = LegadoInteractiveBrowser { _, _, _, _, _ ->
            throw BrowserCancelledException("用户取消了浏览器操作")
        }
        val e = assertThrows(Exception::class.java) {
            evalInteractive(source, "java.startBrowserAwait('https://browser.test/cancel/login','登录')")
        }
        assertTrue("取消时脚本应拿到明确错误，实际：${e.message}", (e.message ?: e.toString()).contains("取消"))
        assertFalse("取消后不应记为已登录", LegadoLogin.isLoggedIn(source))
    }

    @Test fun browserTimeoutThrowsClearError() {
        val source = src("timeout")
        LegadoWebView.browser = LegadoInteractiveBrowser { _, _, _, _, _ ->
            throw BrowserTimeoutException("内置浏览器等待超时（10 分钟），请重试")
        }
        val e = assertThrows(Exception::class.java) {
            evalInteractive(source, "java.startBrowserAwait('https://browser.test/timeout/login','登录')")
        }
        assertTrue("超时时脚本应拿到明确错误，实际：${e.message}", (e.message ?: e.toString()).contains("超时"))
        assertFalse("超时后不应记为已登录", LegadoLogin.isLoggedIn(source))
    }

    @Test fun browserRequiresInteractiveLoginPage() {
        val source = src("not-interactive")
        LegadoWebView.browser = LegadoInteractiveBrowser { _, _, _, _, _ -> "" }
        val e = assertThrows(Exception::class.java) {
            // 不设 interactive：与 iOS guard interactive 一致，搜书/阅读的并发脚本打不开浏览器。
            NovelScript(source, source.id).eval("java.startBrowserAwait('https://browser.test/not-interactive/login','登录')")
        }
        assertTrue("应在登录页外拒绝，实际：${e.message}", (e.message ?: e.toString()).contains("登录"))
    }

    @Test fun noBrowserProvidedErrorsClearly() {
        val source = src("no-browser")
        LegadoWebView.browser = null
        val e = assertThrows(Exception::class.java) {
            evalInteractive(source, "java.startBrowserAwait('https://browser.test/no-browser/login','登录')")
        }
        assertTrue("未注入浏览器时应明确报错，实际：${e.message}", (e.message ?: e.toString()).contains("未提供内置浏览器"))
    }

    @Test fun cookiesFromBrowserAreVisibleToLaterScriptRequests() {
        val source = src("cookie-handoff")
        // 模拟真机 Dialog「完成」时的做法：把 WebView 里的登录 Cookie 写进共享存储。
        LegadoWebView.browser = LegadoInteractiveBrowser { url, _, _, _, _ ->
            LegadoCookies.setManual(url, "sid=abc123; Path=/")
            ""
        }
        NovelSources.fixture = { "<ok/>" }
        evalInteractive(source, "java.startBrowserAwait('https://browser.test/cookie-handoff/login','登录')")
        // 后续脚本请求应能拿到登录态（生产上经 CookieManager bridge + cookieHeader 汇合，此处直接断言存储侧）。
        assertEquals("abc123", LegadoCookies.getKey("https://browser.test/api/book", "sid"))
        val cookie = evalInteractive(source, "java.getCookie('https://browser.test/api/book','sid')")
        assertEquals("abc123", cookie)
    }
}
