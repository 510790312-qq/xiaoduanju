package app.iduanju.plugin

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import app.iduanju.core.util.CFDetect
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * U13: hidden-WebView Cloudflare auto-solve for plugins — Android port of iOS `PluginCF`
 * (STV/Plugins/PluginCF.swift) + the site-side `CFSolver` (STV/Views/CFSolver.swift).
 *
 * Chain (see `PluginHost.httpRequest`): a plugin request hits a challenge → [solveBlocking] loads
 * the URL in a per-plugin hidden WebView and polls until the challenge clears (≤ 20 s) → the
 * request is retried with the solved cookies + UA → if it is still blocked and was a GET,
 * [fetchBlocking] fetches the page through the solved WebView → otherwise the existing visible
 * [app.iduanju.ui.components.SiteVerifyHost] hook is the fallback.
 *
 * Android differences from iOS (documented, not hidden):
 * - No `WKWebsiteDataStore(forIdentifier:)` equivalent: Android's [CookieManager] is process-global,
 *   so WebView-level cookie isolation per plugin does not exist. Isolation is enforced at the
 *   copy boundary instead: only cookies for allow-listed hosts ([isAllowedHost]) are returned to
 *   the caller, which imports them into that plugin's own jar (`PluginHost.importCookies`).
 *   Cookies the challenge sets for other hosts stay in the shared WebView jar and never reach the
 *   plugin. Callers must still pass the plugin's allow-list predicate.
 * - The WebView is created with the application context and never attached to a window, following
 *   the app's own `AndroidBackstageWebView` pattern (iOS inserts its view into the key window at
 *   alpha 0.02 for visibility checks). The managed (non-interactive) challenge still completes;
 *   a Turnstile that needs a tap times out here and falls back to the visible verification sheet.
 * - All blocking calls must run on an IO thread (never the main thread); WebView work runs on the
 *   main thread via [Handler], results cross back on a [CountDownLatch].
 */
object PluginCfSolver {
    data class SolveResult(val ok: Boolean, val cookiesByUrl: Map<String, String>, val ua: String)

    const val SOLVE_TIMEOUT_MS = 20_000L
    private const val SOLVE_WAIT_MS = SOLVE_TIMEOUT_MS + 8_000L
    private const val FETCH_TIMEOUT_MS = 25_000L
    private const val REAP_DELAY_MS = 45_000L
    private const val COOLDOWN_MS = 30_000L
    private const val POLL_MS = 600L

    /** Mirrors iOS `CFSolver.probeJS`: title / UA / href / "challenge DOM still present". */
    private const val PROBE_JS = "JSON.stringify({t: document.title || \"\", ua: navigator.userAgent || \"\", " +
        "href: location.href, c: !!(window._cf_chl_opt || " +
        "document.querySelector('#challenge-form,#challenge-stage,#challenge-running," +
        "#cf-challenge-running,.cf-turnstile,[name=\"cf-turnstile-response\"]'))})"

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val webs = HashMap<String, WebView>()
    private val reapTasks = HashMap<String, Runnable>()
    private val failedAt = HashMap<String, Long>()
    private val inflight = HashMap<String, SolveJob>()

    private class SolveJob {
        val latch = CountDownLatch(1)
        @Volatile var result: SolveResult? = null
        fun finish(r: SolveResult) {
            if (result == null) result = r
            latch.countDown()
        }
    }

    private fun isOnMain() = Looper.myLooper() == Looper.getMainLooper()

    /**
     * Blocking hidden-WebView solve. Returns [SolveResult.ok] when the challenge cleared; on success
     * [SolveResult.cookiesByUrl] holds raw `Cookie` headers for allow-listed URLs only, and
     * [SolveResult.ua] is the WebView's UA (cf_clearance is bound to it — the caller must send it
     * on later requests, like iOS `PluginCF.solveBlocking` setting `ctx.learnedUA`).
     */
    fun solveBlocking(
        appContext: Context,
        pluginId: String,
        url: String,
        isAllowedHost: (String) -> Boolean,
    ): SolveResult {
        if (isOnMain()) return SolveResult(false, emptyMap(), "")
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull()
        if (host.isNullOrEmpty()) return SolveResult(false, emptyMap(), "")
        val (job, isOwner) = synchronized(lock) {
            inflight[pluginId]?.let { return@synchronized Pair(it, false) }
            val f = failedAt[pluginId]
            if (f != null && System.currentTimeMillis() - f < COOLDOWN_MS) {
                return SolveResult(false, emptyMap(), "")
            }
            val j = SolveJob()
            inflight[pluginId] = j
            Pair(j, true)
        }
        if (isOwner) main.post { runSolveOnMain(appContext, pluginId, url, isAllowedHost, job) }
        val done = try {
            job.latch.await(SOLVE_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!done) {
            main.post { reapNow(pluginId) }
            synchronized(lock) { inflight.remove(pluginId) }
            return SolveResult(false, emptyMap(), "")
        }
        return job.result ?: SolveResult(false, emptyMap(), "")
    }

    /** GET the page through the already-solved hidden WebView (same TLS/JS fingerprint). */
    fun fetchBlocking(
        appContext: Context,
        pluginId: String,
        url: String,
        isAllowedHost: (String) -> Boolean,
    ): String? {
        if (isOnMain()) return null
        val hasWeb = synchronized(lock) { webs.containsKey(pluginId) }
        if (!hasWeb) {
            // iOS `PluginCF.fetch`: solve first when there is no WebView for the plugin.
            if (!solveBlocking(appContext, pluginId, url, isAllowedHost).ok) return null
        }
        val result = AtomicReference<String?>(null)
        val latch = CountDownLatch(1)
        val finished = AtomicBoolean(false)
        fun finish(v: String?) {
            if (finished.compareAndSet(false, true)) {
                result.set(v)
                latch.countDown()
            }
        }
        main.post { runFetchOnMain(pluginId, url, isAllowedHost, ::finish) }
        try {
            if (!latch.await(FETCH_TIMEOUT_MS, TimeUnit.MILLISECONDS)) finish(null)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            finish(null)
        }
        scheduleReap(pluginId)
        return result.get()
    }

    /** Deletes the plugin's hidden WebView (uninstall / 清除数据) — mirrors iOS `PluginCF.removeStore`. */
    fun removeStore(pluginId: String) {
        synchronized(lock) { failedAt.remove(pluginId) }
        main.post { reapNow(pluginId) }
    }

    /** Clears the 30 s back-off after a failed silent attempt (explicit retry / manual verify). */
    fun resetCooldown(pluginId: String) {
        synchronized(lock) { failedAt.remove(pluginId) }
    }

    // ---- main-thread implementation ----

    @SuppressLint("SetJavaScriptEnabled")
    private fun webViewFor(appContext: Context, pluginId: String, isAllowedHost: (String) -> Boolean): WebView {
        synchronized(lock) { reapTasks.remove(pluginId)?.let { main.removeCallbacks(it) } }
        synchronized(lock) { webs[pluginId]?.let { return it } }
        val web = WebView(appContext.applicationContext).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            webViewClient = object : WebViewClient() {
                // Main frame may only go to allow-listed hosts; the challenge iframe is a sub-frame.
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val u = request.url ?: return true
                    val scheme = u.scheme?.lowercase().orEmpty()
                    if (scheme != "http" && scheme != "https") return true
                    if (!request.isForMainFrame) return false
                    val h = u.host?.lowercase().orEmpty()
                    return h.isEmpty() || !isAllowedHost(h)
                }

                override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: android.net.http.SslError?) {
                    // TLS errors are never ignored (same rule as AndroidBackstageWebView).
                    handler?.cancel()
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    runCatching { CookieManager.getInstance().flush() }
                }
            }
        }
        synchronized(lock) { webs[pluginId] = web }
        return web
    }

    private fun runSolveOnMain(
        appContext: Context,
        pluginId: String,
        url: String,
        isAllowedHost: (String) -> Boolean,
        job: SolveJob,
    ) {
        val start = System.currentTimeMillis()
        val done = AtomicBoolean(false)
        fun finish(ok: Boolean, cookiesByUrl: Map<String, String> = emptyMap(), ua: String = "") {
            if (!done.compareAndSet(false, true)) return
            if (!ok) {
                synchronized(lock) { failedAt[pluginId] = System.currentTimeMillis() }
                main.post { reapNow(pluginId) }
            } else {
                scheduleReap(pluginId)
            }
            synchronized(lock) { inflight.remove(pluginId) }
            job.finish(SolveResult(ok, cookiesByUrl, ua))
        }
        val web: WebView = try {
            webViewFor(appContext, pluginId, isAllowedHost)
        } catch (_: Throwable) {
            finish(false)
            return
        }
        val poll = object : Runnable {
            override fun run() {
                if (done.get()) return
                val elapsed = System.currentTimeMillis() - start
                if (elapsed > SOLVE_TIMEOUT_MS) {
                    finish(false)
                    return
                }
                web.evaluateJavascript(PROBE_JS) { raw ->
                    if (done.get()) return@evaluateJavascript
                    val snap = parseProbe(raw)
                    if (snap == null) {
                        main.postDelayed(this, POLL_MS)
                        return@evaluateJavascript
                    }
                    val currentUrl = web.url ?: url
                    val hasClearance = hasClearance(currentUrl)
                    when (CFDetect.verdict(snap.title, snap.domChallenge, hasClearance, elapsed)) {
                        CFDetect.Verdict.WAITING -> main.postDelayed(this, POLL_MS)
                        else -> finish(true, collectCookies(currentUrl, url, isAllowedHost = isAllowedHost), snap.ua)
                    }
                }
            }
        }
        try {
            web.loadUrl(url)
        } catch (_: Throwable) {
            finish(false)
            return
        }
        main.postDelayed(poll, POLL_MS)
    }

    private data class Probe(val title: String, val ua: String, val domChallenge: Boolean)

    private fun parseProbe(raw: String?): Probe? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return try {
            val jsonText = JSONTokener(raw).nextValue().toString()
            val o = JSONObject(jsonText)
            Probe(o.optString("t"), o.optString("ua"), o.optBoolean("c", true))
        } catch (_: Exception) {
            null
        }
    }

    private fun hasClearance(url: String): Boolean {
        val raw = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull().orEmpty()
        return raw.split(';').any { it.trim().startsWith("cf_clearance=") }
    }

    /** Only cookies for allow-listed hosts are returned — the per-plugin isolation boundary. */
    private fun collectCookies(vararg urls: String, isAllowedHost: (String) -> Boolean): Map<String, String> {
        val cm = CookieManager.getInstance()
        val out = LinkedHashMap<String, String>()
        for (u in urls.distinct()) {
            val h = runCatching { Uri.parse(u).host?.lowercase() }.getOrNull().orEmpty()
            if (h.isEmpty() || !isAllowedHost(h)) continue
            val raw = runCatching { cm.getCookie(u) }.getOrNull().orEmpty()
            if (raw.isNotBlank()) out[u] = raw
        }
        return out
    }

    private fun runFetchOnMain(
        pluginId: String,
        url: String,
        isAllowedHost: (String) -> Boolean,
        finish: (String?) -> Unit,
    ) {
        val web = synchronized(lock) { webs[pluginId] } ?: run { finish(null); return }
        val start = System.currentTimeMillis()
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull().orEmpty()
        if (host.isEmpty() || !isAllowedHost(host)) {
            finish(null)
            return
        }
        val loadAndFetch = object : Runnable {
            var fetchStarted = false
            override fun run() {
                if (System.currentTimeMillis() - start > FETCH_TIMEOUT_MS) {
                    finish(null)
                    return
                }
                if (!fetchStarted) {
                    if (web.url?.let { runCatching { Uri.parse(it).host?.lowercase() }.getOrNull() } != host) {
                        try {
                            web.loadUrl(url)
                        } catch (_: Throwable) {
                            finish(null)
                            return
                        }
                        main.postDelayed(this, 300L)
                        return
                    }
                    if (web.progress < 100) {
                        main.postDelayed(this, 300L)
                        return
                    }
                    fetchStarted = true
                    val escaped = JSONObject.quote(url)
                    web.evaluateJavascript(
                        "(function(){window.__idjCfFetch=null;" +
                            "fetch($escaped,{credentials:'include'}).then(function(r){return r.text();})" +
                            ".then(function(t){window.__idjCfFetch={ok:true,text:t};})" +
                            ".catch(function(e){window.__idjCfFetch={ok:false};});})()",
                        null,
                    )
                    main.postDelayed(this, 300L)
                    return
                }
                web.evaluateJavascript("JSON.stringify(window.__idjCfFetch||null)") { raw ->
                    val parsed = runCatching {
                        val jsonText = JSONTokener(raw ?: "null").nextValue().toString()
                        if (jsonText == "null") null else JSONObject(jsonText)
                    }.getOrNull()
                    if (parsed == null) {
                        main.postDelayed(this, 300L)
                        return@evaluateJavascript
                    }
                    finish(if (parsed.optBoolean("ok", false)) parsed.optString("text") else null)
                }
            }
        }
        main.post(loadAndFetch)
    }

    private fun scheduleReap(pluginId: String) {
        synchronized(lock) { reapTasks.remove(pluginId)?.let { main.removeCallbacks(it) } }
        val task = Runnable {
            synchronized(lock) { reapTasks.remove(pluginId) }
            reapNow(pluginId)
        }
        synchronized(lock) { reapTasks[pluginId] = task }
        main.postDelayed(task, REAP_DELAY_MS)
    }

    private fun reapNow(pluginId: String) {
        synchronized(lock) { reapTasks.remove(pluginId)?.let { main.removeCallbacks(it) } }
        val web = synchronized(lock) { webs.remove(pluginId) } ?: return
        runCatching { web.stopLoading() }
        runCatching { web.loadUrl("about:blank") }
        runCatching { web.destroy() }
    }
}
