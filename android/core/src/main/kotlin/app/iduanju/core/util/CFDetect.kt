package app.iduanju.core.util

/**
 * A request hit a Cloudflare challenge. The user has to pass it themselves in a visible WebView at [url]
 * (no automated solving); the UI shows 「需要验证」 with 去验证 / 重试 instead of a plain failure.
 */
class VerificationRequiredException(val url: String, val host: String) :
    Exception("需要验证：$host 开启了 Cloudflare 人机验证，请点「去验证」完成后重试")

/** Mirrors iOS CFDetect: interstitial / managed-challenge detection that ignores real pages embedding CF scripts. */
object CFDetect {
    val challengeTitles = listOf("just a moment", "请稍候", "請稍候", "attention required", "please wait",
        "un instant", "einen moment", "しばらくお待ちください", "잠시만 기다리")

    fun title(html: String): String =
        Regex("<title[^>]*>([^<]*)</title>", RegexOption.IGNORE_CASE).find(html.take(20_000))?.groupValues?.get(1)?.trim() ?: ""

    fun isChallengeTitle(t: String): Boolean { val l = t.lowercase(); return challengeTitles.any { l.contains(it) } }

    /**
     * Mirrors iOS `CFDetect.verdict` (STV/Providers/Sites/SiteCF.swift:88): whether the (hidden) verify
     * WebView has really cleared the check for [host]. `domChallenge` = the page still has challenge DOM
     * (`_cf_chl_opt`, `#challenge-form`, Turnstile widget). `hasClearance` = a `cf_clearance` cookie
     * applicable to [host] is present. Some mirrors never challenge the WebView (only the app HTTP
     * stack); once the challenge DOM is gone, give cookies a moment to land, then accept.
     */
    enum class Verdict { WAITING, PASSED, PASSED_WITHOUT_CLEARANCE }

    fun verdict(title: String, domChallenge: Boolean, hasClearance: Boolean, elapsedMs: Long): Verdict {
        if (title.isBlank() || isChallengeTitle(title) || domChallenge) return Verdict.WAITING
        if (hasClearance) return Verdict.PASSED
        return if (elapsedMs >= 4_000L) Verdict.PASSED_WITHOUT_CLEARANCE else Verdict.WAITING
    }

    /** [header] looks a response header up case-insensitively. */
    fun isChallenge(status: Int, header: (String) -> String?, body: String): Boolean {
        if (header("cf-mitigated")?.lowercase()?.contains("challenge") == true) return true
        val head = body.take(8000).lowercase()
        if (isChallengeTitle(title(body))) return true
        if (head.contains("window._cf_chl_opt") || head.contains("cf_chl_opt") || head.contains("id=\"challenge-form\"")
            || head.contains("cf-browser-verification") || head.contains("id=\"challenge-stage\"")) return true
        val cfServer = header("server")?.lowercase()?.contains("cloudflare") == true
        if ((status == 403 || status == 503 || status == 429) && (cfServer || head.contains("cloudflare"))) {
            // 403 with real cards is a soft block we can still parse; otherwise it needs the browser.
            return body.length < 30_000 || head.contains("challenge-platform")
        }
        return false
    }

    /** RFC 6265 domain match: ".huangguo.video" / "huangguo.video" matches "huangguo.video" and "www.huangguo.video". */
    fun domainMatches(cookieDomain: String, host: String): Boolean {
        val d = cookieDomain.lowercase().trim('.'); val h = host.lowercase()
        return d.isNotEmpty() && (h == d || h.endsWith(".$d"))
    }
}
