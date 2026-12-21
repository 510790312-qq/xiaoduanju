package app.iduanju.tool

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import app.iduanju.R
import app.iduanju.core.plugin.DomainPolicy
import app.iduanju.core.plugin.PluginManifest
import app.iduanju.core.tool.ToolException
import app.iduanju.core.util.Base64Codec
import app.iduanju.core.util.NetGuard
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@SuppressLint("SetJavaScriptEnabled")
class WebToolSession(private val context: Context, val manifest: PluginManifest) {
    private val policy = DomainPolicy(manifest.httpDomains + manifest.mediaDomains)
    private val main = Handler(Looper.getMainLooper())
    private val observerSource by lazy {
        context.resources.openRawResource(R.raw.idj_web_observer).bufferedReader().readText()
    }
    var currentUrl = ""
        private set
    var fixtureHtml: String? = null
    var closed = false
        private set
    val webView: WebView by lazy {
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.allowFileAccessFromFileURLs = false
            settings.allowUniversalAccessFromFileURLs = false
            settings.setSupportMultipleWindows(false)
            settings.mediaPlaybackRequiresUserGesture = true
            addJavascriptInterface(Observer(), "IDJObserver")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = !canNavigate(request.url.toString())
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    if (fixtureHtml != null && request.isForMainFrame && request.url.scheme == "data") return null
                    if (allowResource(request.url.toString())) return null
                    return WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                }
                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                    currentUrl = url ?: currentUrl
                    view.evaluateJavascript(observerSource, null)
                }
            }
            setDownloadListener { _, _, _, _, _ -> }
        }
    }
    val events = kotlinx.coroutines.channels.Channel<JSONObject>(100)

    fun open(url: String) {
        if (!canNavigate(url)) throw ToolException.permission("网页域名未授权：$url")
        currentUrl = url
        val action = Runnable {
            fixtureHtml?.let { html -> webView.loadDataWithBaseURL(url, html, "text/html", "UTF-8", null) } ?: webView.loadUrl(url)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run()
        } else {
            val latch = CountDownLatch(1)
            val error = AtomicReference<Throwable?>()
            main.post { runCatching(action::run).onFailure(error::set).also { latch.countDown() } }
            if (!latch.await(10, TimeUnit.SECONDS)) throw ToolException("E_TIMEOUT", "打开网页超时")
            error.get()?.let { throw ToolException.parse(it.message ?: "打开网页失败") }
        }
    }

    fun navigate(url: String) = open(url)
    fun back() { main.post { if (webView.canGoBack()) webView.goBack() } }
    fun forward() { main.post { if (webView.canGoForward()) webView.goForward() } }
    fun reload() { main.post { webView.reload() } }

    fun canNavigate(url: String): Boolean = allowed(url, manifest.httpDomains)
    fun allowResource(url: String): Boolean = allowed(url, manifest.httpDomains + manifest.mediaDomains)

    fun query(selector: String): String? = evaluate("(()=>{const e=document.querySelector(${JSONObject.quote(selector)});return e?e.textContent:null})()")?.toString()
    fun queryAll(selector: String): List<String> {
        val result = evaluate("Array.from(document.querySelectorAll(${JSONObject.quote(selector)})).map(e=>e.textContent)")
        return (result as? org.json.JSONArray)?.let { array -> (0 until minOf(array.length(), 2000)).map { array.optString(it) } }.orEmpty()
    }

    fun click(selector: String): Boolean = evaluate("(()=>{const e=document.querySelector(${JSONObject.quote(selector)});if(!e)return false;e.click();return true})()") == true
    fun fill(selector: String, value: String): Boolean = evaluate("(()=>{const e=document.querySelector(${JSONObject.quote(selector)});if(!e)return false;e.value=${JSONObject.quote(value.take(1_000_000))};e.dispatchEvent(new Event('input',{bubbles:true}));e.dispatchEvent(new Event('change',{bubbles:true}));return true})()") == true
    fun select(selector: String, value: String): Boolean = evaluate("(()=>{const e=document.querySelector(${JSONObject.quote(selector)});if(!e)return false;e.value=${JSONObject.quote(value)};e.dispatchEvent(new Event('change',{bubbles:true}));return true})()") == true
    fun check(selector: String, checked: Boolean): Boolean = evaluate("(()=>{const e=document.querySelector(${JSONObject.quote(selector)});if(!e)return false;e.checked=$checked;e.dispatchEvent(new Event('change',{bubbles:true}));return true})()") == true
    fun scroll(x: Long, y: Long) { evaluate("window.scrollTo(${x.coerceIn(-100_000, 100_000)},${y.coerceIn(-100_000, 100_000)})") }

    fun waitFor(selector: String, timeoutMs: Long = 10_000L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(1L, 30_000L)
        while (System.currentTimeMillis() < deadline) {
            if (evaluate("!!document.querySelector(${JSONObject.quote(selector)})") == true) return true
            Thread.sleep(100)
        }
        return false
    }

    fun extract(selector: String): List<String> = queryAll(selector)

    fun evaluate(script: String): Any? {
        if (closed) throw ToolException("E_CLOSED", "网页会话已关闭")
        if (script.length > 1 shl 20) throw ToolException.limit("网页脚本超过 1 MiB")
        val result = AtomicReference<Any?>()
        val error = AtomicReference<Throwable?>()
        val latch = CountDownLatch(1)
        main.post {
            runCatching {
                webView.evaluateJavascript(script) { raw ->
                    val parsed = runCatching { JSONTokener(raw ?: "null").nextValue() }.getOrElse { raw }
                    if (parsed.toString().length <= 1 shl 20) result.set(parsed)
                    latch.countDown()
                }
            }.onFailure { error.set(it); latch.countDown() }
        }
        if (!latch.await(10, TimeUnit.SECONDS)) throw ToolException("E_TIMEOUT", "网页操作超时")
        error.get()?.let { throw ToolException.parse(it.message ?: "网页执行失败") }
        return result.get()
    }

    fun screenshot(): String {
        if (closed) throw ToolException("E_CLOSED", "网页会话已关闭")
        val result = AtomicReference<String>()
        val latch = CountDownLatch(1)
        main.post {
            runCatching {
                val bitmap = Bitmap.createBitmap(webView.width.coerceAtLeast(1), webView.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                webView.draw(Canvas(bitmap))
                val out = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                bitmap.recycle()
                if (out.size() <= 8 shl 20) result.set(Base64Codec.encode(out.toByteArray()))
            }
            latch.countDown()
        }
        if (!latch.await(10, TimeUnit.SECONDS)) throw ToolException("E_TIMEOUT", "截图超时")
        return result.get() ?: throw ToolException.limit("截图过大或失败")
    }

    fun close() {
        if (closed) return
        closed = true
        events.close()
        main.post {
            runCatching {
                webView.stopLoading(); webView.onPause(); webView.removeAllViews(); webView.destroy()
            }
        }
    }

    private fun allowed(raw: String, domains: List<String>): Boolean {
        if (closed) return false
        val uri = runCatching { URI(raw) }.getOrNull() ?: return false
        val host = uri.host?.lowercase()?.trim('[', ']') ?: return false
        if (uri.scheme != "http" && uri.scheme != "https") return false
        if (uri.rawUserInfo != null || !DomainPolicy(domains).allows(host)) return false
        return !(if (NetGuard.isIPLiteral(host)) NetGuard.isBlockedIP(host) else NetGuard.resolvesToBlocked(host))
    }

    private inner class Observer {
        @JavascriptInterface fun postMessage(value: String) {
            if (!manifest.webNetwork || value.length > 256 shl 10) return
            runCatching { JSONObject(value) }.getOrNull()?.let { events.trySend(it) }
        }
    }
}
