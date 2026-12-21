package app.iduanju.ui.components

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.iduanju.core.util.CFDetect
import app.iduanju.ui.theme.IdjThemeColors
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Visible user-interactive WebView verification modal (mirrors iOS `SiteVerifySheet`).
 * When a plugin encounters a Cloudflare/human verification interstitial, this opens a visible WebView
 * so the user can complete the verification directly, then syncs the resulting session cookies & UA.
 */
object SiteVerifyHost {
    data class Pending(
        val title: String,
        val url: String,
        val extraCookieUrls: List<String> = emptyList(),
        val finish: (cookies: String?, ua: String?) -> Unit,
        val finishPerUrl: ((perUrlCookies: Map<String, String>) -> Unit)? = null,
    )

    private const val CANCEL_COOLDOWN_MS = 15_000L

    var pending by mutableStateOf<Pending?>(null)
        private set

    private val lock = Any()
    private val cancelledUntil = ConcurrentHashMap<String, Long>()
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun hostOf(url: String): String? =
        runCatching { URI(url).host?.lowercase()?.takeIf { it.isNotBlank() } }.getOrNull()

    fun clearCooldown(host: String? = null) {
        if (host.isNullOrBlank()) {
            cancelledUntil.clear()
        } else {
            cancelledUntil.remove(host.trim().lowercase())
        }
    }

    internal fun hasClearanceCookie(rawCookie: String?): Boolean {
        if (rawCookie.isNullOrBlank()) return false
        return rawCookie.split(';').any { seg ->
            val t = seg.trim()
            val eq = t.indexOf('=')
            eq > 0 && t.substring(0, eq).trim() == "cf_clearance" && t.substring(eq + 1).trim().isNotEmpty()
        }
    }

    /**
     * Blocks the calling IO thread while the user completes verification in the visible WebView dialog.
     * Returns true if the user completed verification and cookies were synced, false on cancel/timeout.
     */
    fun requestUserVerificationBlocking(
        title: String,
        url: String,
        extraCookieUrls: List<String> = emptyList(),
        onSyncedPerUrl: ((perUrlCookies: Map<String, String>, ua: String) -> Unit)? = null,
        onSynced: (cookies: String, ua: String) -> Unit,
    ): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return false
        val isLoginFlow = title.contains("登录")
        val host = hostOf(url)
        if (!isLoginFlow && host != null) {
            val until = cancelledUntil[host]
            if (until != null && until > System.currentTimeMillis()) return false
        }
        synchronized(lock) {
            if (!isLoginFlow && host != null) {
                val until = cancelledUntil[host]
                if (until != null && until > System.currentTimeMillis()) return false
            }
            val latch = CountDownLatch(1)
            val completed = AtomicBoolean(false)
            val resultOk = AtomicBoolean(false)
            var capturedPerUrl: Map<String, String> = emptyMap()
            var capturedCookies: String? = null
            var capturedUa: String = ""
            val finishFn: (String?, String?) -> Unit = { cookies, ua ->
                if (completed.compareAndSet(false, true)) {
                    if (cookies != null) {
                        capturedCookies = cookies
                        capturedUa = ua.orEmpty()
                        resultOk.set(true)
                    }
                    mainHandler.post { pending = null }
                    latch.countDown()
                }
            }
            mainHandler.post {
                pending = Pending(
                    title = title,
                    url = url,
                    extraCookieUrls = extraCookieUrls,
                    finish = finishFn,
                    finishPerUrl = { capturedPerUrl = it },
                )
            }
            latch.await(180, TimeUnit.SECONDS)
            if (completed.compareAndSet(false, true)) {
                mainHandler.post { pending = null }
            }
            if (resultOk.get()) {
                if (host != null) cancelledUntil.remove(host)
                capturedCookies?.let { onSynced(it, capturedUa) }
                if (capturedPerUrl.isNotEmpty()) {
                    onSyncedPerUrl?.invoke(capturedPerUrl, capturedUa)
                }
            } else if (!isLoginFlow && host != null) {
                cancelledUntil[host] = System.currentTimeMillis() + CANCEL_COOLDOWN_MS
            }
            return resultOk.get()
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun SiteVerifyHostOverlay() {
    val req = SiteVerifyHost.pending ?: return
    val c = IdjThemeColors
    val isLoginFlow = remember(req) { req.title.contains("登录") }
    val mainHandler = remember(req) { Handler(Looper.getMainLooper()) }
    val disposed = remember(req) { AtomicBoolean(false) }
    val pageFinished = remember(req) { AtomicBoolean(false) }
    var autoCompleteTask by remember(req) { mutableStateOf<Runnable?>(null) }
    var webView by remember(req) { mutableStateOf<WebView?>(null) }
    var pageTitle by remember(req) { mutableStateOf("") }
    var loadError by remember(req) { mutableStateOf<String?>(null) }
    var blankPage by remember(req) { mutableStateOf(false) }

    fun cancelAutoComplete() {
        autoCompleteTask?.let { mainHandler.removeCallbacks(it) }
        autoCompleteTask = null
    }

    fun finishCancel() {
        cancelAutoComplete()
        req.finish(null, null)
    }

    fun completeWithCurrentCookies() {
        cancelAutoComplete()
        val cm = CookieManager.getInstance()
        runCatching { cm.flush() }
        val merged = LinkedHashMap<String, String>()
        val perUrl = LinkedHashMap<String, String>()
        fun collect(u: String?) {
            if (u.isNullOrBlank()) return
            val raw = runCatching { cm.getCookie(u) }.getOrNull().orEmpty()
            if (raw.isNotBlank()) perUrl[u] = raw
            for (seg in raw.split(';')) {
                val t = seg.trim()
                val eq = t.indexOf('=')
                if (eq > 0) {
                    val k = t.substring(0, eq).trim()
                    val v = t.substring(eq + 1).trim()
                    if (k.isNotEmpty()) merged[k] = v
                }
            }
        }
        collect(req.url)
        val currentUrl = runCatching { webView?.url }.getOrNull()
        if (!currentUrl.isNullOrBlank() && currentUrl != req.url) collect(currentUrl)
        for (extra in req.extraCookieUrls) {
            collect(extra)
        }
        val cookies = merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
        val ua = runCatching { webView?.settings?.userAgentString }.getOrNull().orEmpty()
        req.finishPerUrl?.invoke(perUrl)
        req.finish(cookies, ua)
    }

    fun hasPassedCf(view: WebView?, finishedUrl: String?): Boolean {
        if (isLoginFlow || disposed.get()) return false
        val currentTitle = runCatching { view?.title }.getOrNull()?.trim().orEmpty().ifEmpty { pageTitle.trim() }
        if (currentTitle.isBlank() || CFDetect.isChallengeTitle(currentTitle)) return false
        val cm = CookieManager.getInstance()
        val candidateUrls = listOfNotNull(finishedUrl, runCatching { view?.url }.getOrNull(), req.url).distinct()
        return candidateUrls.any { u ->
            SiteVerifyHost.hasClearanceCookie(runCatching { cm.getCookie(u) }.getOrNull())
        }
    }

    fun scheduleAutoCompleteIfPassed(view: WebView?, finishedUrl: String?) {
        if (isLoginFlow || disposed.get() || !hasPassedCf(view, finishedUrl)) return
        cancelAutoComplete()
        val task = Runnable {
            if (!disposed.get() && hasPassedCf(view, runCatching { view?.url }.getOrNull() ?: finishedUrl)) {
                completeWithCurrentCookies()
            }
        }
        autoCompleteTask = task
        mainHandler.postDelayed(task, 500L)
    }

    Dialog(
        onDismissRequest = { finishCancel() },
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .background(c.bg)
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GlassTextButton("取消", color = c.secondary, fontSize = 16.sp) { finishCancel() }
                Text(
                    if (isLoginFlow) req.title else "${req.title} · 站点验证",
                    color = c.text,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                GlassTextButton("完成", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) { completeWithCurrentCookies() }
            }
            Hairline()
            Row(
                Modifier.fillMaxWidth().background(c.glass).padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Outlined.Shield, null, Modifier.size(18.dp), tint = c.accentWarm)
                Text(
                    if (isLoginFlow) {
                        if (pageTitle.isNotEmpty()) "请在下方完成账号登录后，点击右上角「完成」同步会话 · $pageTitle"
                        else "请在下方页面完成账号登录，登录成功后点击右上角「完成」返回"
                    } else {
                        if (pageTitle.isNotEmpty()) "请在下方完成人机验证，通过后自动返回或点「完成」 · $pageTitle"
                        else "请在下方页面完成人机验证，验证通过后将自动返回，也可点击右上角「完成」"
                    },
                    color = c.secondary,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (loadError != null || blankPage) {
                Row(
                    Modifier.fillMaxWidth().background(c.glass).padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        loadError ?: "页面已加载但没有内容，可能是站点拦截或网络（VPN）问题，可重新加载或关闭 VPN 后再试",
                        color = c.danger, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.weight(1f),
                    )
                    GlassTextButton("重新加载", fontSize = 14.sp, fontWeight = FontWeight.SemiBold) {
                        loadError = null; blankPage = false; webView?.reload()
                    }
                }
            }
            AndroidView(
                factory = { ctx ->
                    WebView(ctx).apply {
                        val cm = CookieManager.getInstance()
                        cm.setAcceptCookie(true)
                        cm.setAcceptThirdPartyCookies(this, true)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.useWideViewPort = true
                        settings.loadWithOverviewMode = true
                        settings.setSupportMultipleWindows(true)
                        settings.javaScriptCanOpenWindowsAutomatically = true
                        settings.databaseEnabled = true
                        if (isLoginFlow) {
                            // Some H5 login pages render blank for the Android WebView UA
                            // ("; wv" marker); present as a normal mobile browser instead.
                            settings.userAgentString = settings.userAgentString
                                .replace("; wv", "")
                                .replace(Regex(" Version/[0-9.]+"), "")
                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                            settings.mediaPlaybackRequiresUserGesture = false
                        }
                        webChromeClient = object : WebChromeClient() {
                            override fun onReceivedTitle(view: WebView?, title: String?) {
                                if (!title.isNullOrBlank()) {
                                    pageTitle = title
                                    if (!isLoginFlow && pageFinished.get()) {
                                        scheduleAutoCompleteIfPassed(view, runCatching { view?.url }.getOrNull())
                                    }
                                }
                            }
                            override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean {
                                val target = view?.hitTestResult?.extra
                                if (!target.isNullOrBlank() && (target.startsWith("http://") || target.startsWith("https://"))) {
                                    view.loadUrl(target)
                                    return false
                                }
                                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                                val temp = WebView(ctx).apply {
                                    webViewClient = object : WebViewClient() {
                                        override fun shouldOverrideUrlLoading(v: WebView?, r: WebResourceRequest?): Boolean {
                                            val next = r?.url?.toString()
                                            if (!next.isNullOrBlank() && (next.startsWith("http://") || next.startsWith("https://"))) {
                                                view?.loadUrl(next)
                                            }
                                            v?.destroy()
                                            return true
                                        }
                                    }
                                }
                                transport.webView = temp
                                resultMsg.sendToTarget()
                                return true
                            }
                        }
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                val uri = request?.url ?: return false
                                val scheme = uri.scheme?.lowercase().orEmpty()
                                if (scheme == "http" || scheme == "https" || scheme == "about") return false
                                // Launch QQ / WeChat / official app deep-links cleanly instead of ERR_UNKNOWN_URL_SCHEME
                                runCatching {
                                    ctx.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                }
                                return true
                            }
                            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                pageFinished.set(false)
                                loadError = null
                                blankPage = false
                                cancelAutoComplete()
                            }
                            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                                if (request?.isForMainFrame == true) {
                                    loadError = "页面加载失败（${error?.description ?: "网络错误"}），请检查网络/VPN 后重新加载"
                                }
                            }
                            override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, response: WebResourceResponse?) {
                                if (request?.isForMainFrame == true && (response?.statusCode ?: 0) >= 400) {
                                    loadError = "页面加载失败（HTTP ${response?.statusCode}），可重新加载或关闭 VPN 后再试"
                                }
                            }
                            override fun onPageFinished(view: WebView?, url: String?) {
                                runCatching { CookieManager.getInstance().flush() }
                                pageFinished.set(true)
                                if (isLoginFlow && loadError == null) {
                                    // SPA login pages can finish with an empty body when their
                                    // scripts are blocked; surface that instead of a blank sheet.
                                    mainHandler.postDelayed({
                                        if (!disposed.get()) view?.evaluateJavascript(
                                            "(function(){return document.body?document.body.innerText.trim().length:0})()",
                                        ) { v -> blankPage = (v?.toIntOrNull() ?: 0) == 0 }
                                    }, 2_500L)
                                }
                                if (!isLoginFlow) {
                                    scheduleAutoCompleteIfPassed(view, url)
                                }
                            }
                        }
                        webView = this
                        loadUrl(req.url)
                    }
                },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
    }

    DisposableEffect(req) {
        onDispose {
            disposed.set(true)
            cancelAutoComplete()
            webView?.stopLoading()
            webView?.destroy()
            webView = null
        }
    }
}
