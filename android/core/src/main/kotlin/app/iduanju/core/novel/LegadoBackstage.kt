/* Port of the request contract in legado-E / LegadoTeam/legado help/http/BackstageWebView.kt
 * and AnalyzeUrl (useWebView/webJs/webViewDelayTime/sourceRegex/overrideUrlRegex/POST).
 * Adapted for iDuanJu: platform WebView & interactive browser are injected; TLS errors are NOT bypassed;
 * private-network navigation blocked; cookie/authorization scoped safely. GPL-3.0. */
package app.iduanju.core.novel

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

data class BackstageRequest(
    val url: String,
    val headers: Map<String, String>,
    val javaScript: String?,
    val sourceRegex: String?,
    val delayMs: Long,
    val timeoutMs: Long = 60_000L,
    val method: String = "GET",
    val body: String? = null,
    val html: String? = null,
    val overrideUrlRegex: String? = null,
    val useCookies: Boolean = false,
)

/** Platform implementation (Android WebView). Blocking; never call on the main thread. Interrupt cancels. */
fun interface LegadoBackstage { fun load(request: BackstageRequest): NovelSources.PageResponse }

/**
 * Optional interactive browser launcher for `java.startBrowser` / `startBrowserAwait` / login pages.
 *
 * iOS parity: `LegadoBrowser.openBlocking` (`STV/Novel/Legado/LegadoLogin.swift`) presents a full-screen
 * WKWebView on the main thread and blocks the calling worker thread on a semaphore until the user taps
 * 完成; on close it syncs the WebView cookies into the shared cookie store and marks the source
 * web-logged-in. The Android implementation must provide the same observable behaviour through the
 * main-thread WebView dialog ([AndroidInteractiveBrowser]):
 * - `waitForClose = false` (`java.startBrowser`): show the browser and return `""` immediately.
 * - `waitForClose = true` (`java.startBrowserAwait`): block the calling (IO/script) thread until the
 *   user taps 完成, then return `""`; the caller ([NovelScript] "browser" case) refetches the URL, which
 *   now carries the login cookies, exactly like iOS refetching after `openBlocking`.
 * - The call must never hang forever: user cancel (back / close button) throws
 *   [BrowserCancelledException], an over-long wait throws [BrowserTimeoutException], and thread
 *   interruption is converted to [BrowserCancelledException]. iOS has no cancel/timeout path (its modal
 *   can only be closed via 完成); these are the Android equivalents so a script always gets a definite
 *   cancel/error instead of hanging.
 * - Cookies: the browser shares the app WebView `CookieManager`, and the dialog flushes it on 完成, so
 *   subsequent script requests pick the login cookies up via `LegadoCookies.cookieHeader` — the Android
 *   equivalent of iOS `LegadoCookies.syncFromWebKit` before dismiss.
 *
 * Blocking; never call on the main thread. Implementations must be safe to call from a script IO thread.
 */
fun interface LegadoInteractiveBrowser {
    fun open(url: String, html: String?, title: String, userAgent: String?, waitForClose: Boolean): String
}

/** The user closed the interactive browser without tapping 完成, or the wait was interrupted. */
open class BrowserCancelledException(message: String) : RuntimeException(message)

/** The interactive browser stayed open past the implementation's wait limit. Never hangs forever. */
class BrowserTimeoutException(message: String) : BrowserCancelledException(message)

object LegadoWebView {
    @Volatile var backstage: LegadoBackstage? = null
    @Volatile var browser: LegadoInteractiveBrowser? = null

    /** Upstream BackstageWebView.JS */
    const val DEFAULT_JS = "document.documentElement.outerHTML"
    /** Upstream EvalJsRunnable: first try after 100+delay ms, then these intervals, give up after 30 retries. */
    val retryIntervals = listOf(200L, 400L, 600L, 800L, 1000L)
    const val MAX_RETRY = 30
    /** Resource names the page loaded plus current media element sources; matched against sourceRegex in native code. */
    const val SNIFF_JS = "(function(){var a=[];try{performance.getEntriesByType('resource').forEach(function(e){a.push(e.name)})}catch(e){}" +
        "document.querySelectorAll('video,audio,source').forEach(function(e){if(e.currentSrc)a.push(e.currentSrc);if(e.src)a.push(e.src)});return JSON.stringify(a)})()"

    /** Upstream Options.useWebView(): null, "", false, "false" are false; any other value (even “true”) is true. */
    fun useWebView(value: Any?): Boolean = when (value) {
        null, JSONObject.NULL -> false
        is Boolean -> value
        else -> value.toString().let { it.isNotEmpty() && it != "false" }
    }

    /** WebView evaluateJavascript result (JSON encoded) -> body, or null meaning "not ready, retry". */
    fun evalResult(raw: String?): String? {
        val t = raw?.trim().orEmpty()
        if (t.isEmpty() || t == "null" || t == "undefined") return null
        val v = if (t.startsWith("\"")) runCatching { JSONTokener(t).nextValue() as? String }.getOrNull() ?: t.trim('"') else t
        return v.takeIf { it.isNotEmpty() && it != "null" }
    }

    /** Upstream SnifferWebClient uses String.matches (whole URL). Invalid regex never matches. */
    fun matches(regex: String, url: String): Boolean = runCatching { Regex(regex).matches(url) }.getOrDefault(false)

    fun firstSniffed(regex: String, sniffJson: String?): String? {
        val text = evalResult(sniffJson) ?: return null
        val arr = runCatching { JSONArray(text) }.getOrNull() ?: return null
        return (0 until arr.length()).map { arr.optString(it) }.firstOrNull { it.startsWith("http") && matches(regex, it) }
    }

    /** Lenient URL options like `{webView:“true”}` written with typographic quotes in real sources. */
    fun options(raw: String): JSONObject = LegadoUrlOptions.parseObject(raw)
}
