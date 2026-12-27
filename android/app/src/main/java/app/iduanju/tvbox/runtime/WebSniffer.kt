package app.iduanju.tvbox.runtime

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import app.iduanju.core.tvbox.SniffRequest
import app.iduanju.core.tvbox.SniffResult
import app.iduanju.core.tvbox.SniffRules
import app.iduanju.core.tvbox.Sniffer
import app.iduanju.core.tvbox.SniffHeaders
import app.iduanju.core.util.NetGuard
import app.iduanju.core.util.ProviderException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream

/**
 * Hidden browser that loads a play page and reports the first media request. The view lives on the main thread, is never
 * attached to a window and is destroyed on success, failure, timeout and cancellation alike. At most two run at once.
 */
class WebSniffer(private val ctx: Context, private val ownPort: () -> Int) : Sniffer {
    private val gate = Semaphore(2)
    @Volatile private var warmed = false

    /** Creating the first WebView loads the provider; do it ahead of the first sniff. Main thread only. */
    fun warm() {
        if (warmed) return
        warmed = true
        runCatching { WebView(ctx).destroy() }
    }

    override suspend fun sniff(r: SniffRequest): SniffResult = gate.withPermit {
        val found = CompletableDeferred<SniffResult>()
        val checks = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var view: WebView? = null
        var client: Client? = null
        try {
            // assigned before anything can fail: a cancellation or a header the browser refuses must still find it
            withContext(Dispatchers.Main) { WebView(ctx).let { view = it; client = open(it, r, found, checks) } }
            var deadline = System.currentTimeMillis() + r.timeoutMs
            while (true) {
                val wait = deadline - System.currentTimeMillis()
                val hit = if (wait > 0) withTimeoutOrNull(wait) { found.await() } else null
                if (hit != null) return@withPermit client?.finish(hit) ?: hit
                // A rejected candidate keeps the page playing for a node switch: the deadline
                // stretches to the recovery window, then the last candidate is handed back so
                // the player's own stack ladder still gets its chance.
                val recovery = client?.recoveryDeadline ?: 0L
                if (recovery > deadline) { deadline = recovery; continue }
                client?.lastCandidate?.let { return@withPermit client.finish(it) }
                throw ProviderException.upstream("解析超时，没有嗅探到播放地址")
            }
            @Suppress("UNREACHABLE_CODE") throw ProviderException.upstream("解析超时，没有嗅探到播放地址")
        } finally {
            checks.cancel()
            withContext(NonCancellable + Dispatchers.Main) { view?.let(::close) }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun open(view: WebView, r: SniffRequest, found: CompletableDeferred<SniffResult>, checks: CoroutineScope): Client {
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            loadsImagesAutomatically = false
            blockNetworkImage = true
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = r.headers.entries.firstOrNull { it.key.equals("user-agent", true) }?.value ?: PHONE_UA
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)
        view.webChromeClient = object : WebChromeClient() {
            override fun onJsAlert(v: WebView?, url: String?, message: String?, result: android.webkit.JsResult?): Boolean { result?.cancel(); return true }
            override fun onJsConfirm(v: WebView?, url: String?, message: String?, result: android.webkit.JsResult?): Boolean { result?.cancel(); return true }
            override fun onJsPrompt(v: WebView?, url: String?, message: String?, default: String?, result: android.webkit.JsPromptResult?): Boolean { result?.cancel(); return true }
            override fun onPermissionRequest(request: android.webkit.PermissionRequest?) { request?.deny() }
            override fun getDefaultVideoPoster(): Bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        }
        val client = Client(r, found, checks)
        view.webViewClient = client
        // Detached views report hidden and throttle timers/media: size and resume it, and
        // the visibility spoof in playMuted keeps site players from pausing as backgrounded.
        view.measure(View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1280, 720)
        view.onResume()
        val cookie = r.headers.entries.firstOrNull { it.key.equals("cookie", true) }?.value
        if (cookie != null) cookie.split(';').forEach { CookieManager.getInstance().setCookie(r.url, it.trim()) }
        view.loadUrl(r.url, r.headers.filterKeys { !it.equals("user-agent", true) && !it.equals("cookie", true) })
        return client
    }

    private fun close(view: WebView) {
        view.webViewClient = WebViewClient()
        view.webChromeClient = null
        view.stopLoading()
        view.loadUrl("about:blank")
        view.onPause()
        (view.parent as? ViewGroup)?.removeView(view)
        view.removeAllViews()
        view.destroy()
    }

    private inner class Client(private val r: SniffRequest, private val found: CompletableDeferred<SniffResult>, private val checks: CoroutineScope) : WebViewClient() {
        private val main = Handler(Looper.getMainLooper())
        @Volatile private var page = r.url
        private val seen = java.util.Collections.synchronizedSet(HashSet<String>())
        private var scriptsDone = false
        private var pendingScripts: Runnable? = null
        /** Set when a candidate was rejected: page keeps playing until this wall-clock deadline. */
        @Volatile var recoveryDeadline = 0L
        @Volatile var lastCandidate: SniffResult? = null
        private val verifyGate = kotlinx.coroutines.sync.Mutex()
        private val muteUntil = System.currentTimeMillis() + r.timeoutMs + r.recoveryMs
        @Volatile private var viewRef: WebView? = null
        private val segHosts = java.util.Collections.synchronizedSet(HashSet<String>())
        @Volatile private var segRequests = 0
        @Volatile private var seg403 = 0
        @Volatile private var candidates = 0
        @Volatile private var rejectedCount = 0

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            viewRef = view
            val url = request.url.toString()
            val host = request.url.host.orEmpty().lowercase()
            // Count in-page segments before any early block: once a candidate completes,
            // later segment requests are blocked here and used to vanish from the diag.
            if (url.startsWith("http") && isSegment(url)) { segRequests++; if (host.isNotEmpty()) segHosts += host }
            if (found.isCompleted || SniffRules.isAd(host, r.ads) || !reachable(host, request.url.port)) return blocked()
            if (!url.startsWith("http")) return null
            val manual = r.isVideo
            // Manual checks queue on the spider's one thread: obvious static assets never enter
            // that queue, so the media request is not stuck behind dozens of image/script checks.
            if (manual != null && !isStaticAsset(url) && seen.add(url)) checks.launch { if (manual(url)) candidate(url, request.requestHeaders) }
            else if (manual == null && SniffRules.isVideo(url, page, r.rules) && seen.add(url)) {
                candidate(url, request.requestHeaders)
                // With a verify step the page must really play (muted): blocking the playlist
                // would stop the site's own player before it can switch CDN node. Without one
                // the first address wins at once and the request is blocked as before.
                return if (r.verify == null) blocked() else null
            }
            return null
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url.toString()
            if (!url.startsWith("http")) return true // app links never leave the sniffer
            if (r.isVideo == null && SniffRules.isVideo(url, page, r.rules) && seen.add(url)) { candidate(url, request.requestHeaders); return r.verify == null }
            return false
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            page = url
            // Some play pages never report finished (long polling/ads): run the click scripts
            // after a grace period anyway, unless finished already ran them.
            if (url != "about:blank" && r.scripts.isNotEmpty() && pendingScripts == null) {
                val run = Runnable { runScripts(view) }
                pendingScripts = run
                main.postDelayed(run, 2_500)
            }
        }

        override fun onPageFinished(view: WebView, url: String) {
            if (url == "about:blank" || found.isCompleted) return
            viewRef = view
            // The playlist is let through for verification, so the hidden page may start
            // playing with sound: keep it muted from the start.
            if (r.verify != null) playMuted()
            runScripts(view)
        }

        private fun runScripts(view: WebView) {
            if (scriptsDone || found.isCompleted) return
            scriptsDone = true
            pendingScripts?.let { main.removeCallbacks(it) }
            pendingScripts = null
            r.scripts.forEachIndexed { i, s -> main.postDelayed({ if (!found.isCompleted) view.evaluateJavascript(s, null) }, 300L * i) }
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
            if (errorResponse.statusCode == 403 && isSegment(request.url.toString())) seg403++
        }

        /** Segment shapes incl. image-disguised ones, which only count once a playlist candidate exists. */
        private fun isSegment(url: String): Boolean {
            val path = url.substringBefore('?').substringBefore('#').lowercase()
            return path.endsWith(".ts") || path.endsWith(".m4s") || path.endsWith(".aac") ||
                (candidates > 0 && (path.endsWith(".jpg") || path.endsWith(".jpeg") || path.endsWith(".png") || path.endsWith(".webp")))
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) = handler.cancel()

        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
            found.completeExceptionally(ProviderException.upstream("解析页面崩溃"))
            return true
        }

        private fun candidate(url: String, sent: Map<String, String>?) {
            candidates++
            // A fresh playlist during recovery gets its own verify window; the serial
            // probe queue must not let the first deadline kill it before it is checked.
            if (recoveryDeadline != 0L) recoveryDeadline = maxOf(recoveryDeadline, System.currentTimeMillis() + r.recoveryMs)
            val cookie = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
            val result = SniffResult(url, SniffHeaders.merge(sent, r.headers, page, cookie, PHONE_UA))
            val verify = r.verify ?: run { found.complete(result); return }
            checks.launch {
                verifyGate.withLock {
                    if (found.isCompleted) return@withLock
                    val accepted = runCatching { verify(result) }.getOrNull()
                    if (accepted != null) found.complete(result) else {
                        // Segments refused under every header shape: keep the page playing
                        // (muted) so the site player measures the bad node and re-requests a
                        // playlist from another host; each new address is probed in turn.
                        rejectedCount++
                        lastCandidate = result
                        if (recoveryDeadline == 0L) {
                            recoveryDeadline = System.currentTimeMillis() + r.recoveryMs
                            main.post { playMuted() }
                        }
                    }
                }
            }
        }

        /** Keep every media element muted and playing while sniffing/recovering; repeats as elements appear. */
        private fun playMuted() {
            if (found.isCompleted) return
            viewRef?.evaluateJavascript(
                "try{Object.defineProperty(document,'hidden',{get:function(){return false}});" +
                    "Object.defineProperty(document,'visibilityState',{get:function(){return 'visible'}});" +
                    "document.dispatchEvent(new Event('visibilitychange'))}catch(e){}" +
                    "document.querySelectorAll('video,audio').forEach(function(v){v.muted=true;v.volume=0;var p=v.play();if(p&&p.catch)p.catch(function(){})})",
                null,
            )
            if (System.currentTimeMillis() < muteUntil) main.postDelayed({ playMuted() }, 1_500)
        }

        /**
         * The candidate captured cookies before the page fetched any segment; CDNs that
         * bind segments to the browser session set theirs during page playback. Re-read
         * the jar for the playlist and every segment host seen, and report what the page
         * itself experienced so a player 403 can be told apart from a page 403.
         */
        fun finish(result: SniffResult): SniffResult {
            val cm = CookieManager.getInstance()
            val cookies = LinkedHashSet<String>()
            result.headers.entries.firstOrNull { it.key.equals("cookie", true) }?.value?.let { cookies += it }
            runCatching { cm.getCookie(result.url) }.getOrNull()?.let { cookies += it }
            // Site-session cookies live on the play page's host, not the CDN's; scripts
            // for such sites send one on every fetch while their player headers omit it.
            runCatching { cm.getCookie(page) }.getOrNull()?.let { cookies += it }
            synchronized(segHosts) { segHosts.toList() }.forEach { h ->
                runCatching { cm.getCookie("https://$h/") }.getOrNull()?.let { cookies += it }
            }
            val headers = if (cookies.isEmpty()) result.headers
                else result.headers.filterKeys { !it.equals("cookie", true) } + ("Cookie" to cookies.joinToString("; "))
            val diag = "清单候选$candidates·拒$rejectedCount·页内分片$segRequests·页内403 $seg403"
            return result.copy(headers = headers, diag = diag)
        }

        /** Same address policy as every other TVBox request; names are resolved on this (non-main) interception thread. */
        private fun reachable(host: String, port: Int): Boolean = when {
            host.isEmpty() -> true
            host == "localhost" || host.startsWith("127.") -> port == ownPort()
            r.allowPrivate -> true
            NetGuard.isIPLiteral(host) -> !NetGuard.isBlockedIP(host)
            else -> !NetGuard.resolvesToBlocked(host)
        }

        private fun blocked() = WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
    }

    private companion object {
        const val PHONE_UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        val STATIC_EXT = setOf("css", "js", "png", "jpg", "jpeg", "gif", "webp", "svg", "ico", "woff", "woff2", "ttf", "otf", "map")
        fun isStaticAsset(url: String): Boolean =
            url.substringBefore('#').substringBefore('?').substringAfterLast('/').substringAfterLast('.', "").lowercase() in STATIC_EXT
    }
}
