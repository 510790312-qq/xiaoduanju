package app.iduanju.core.plugin

import app.iduanju.core.util.CFDetect
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

/**
 * U13: plugin Cloudflare auto-solve chain (iOS PluginRuntime.swift:334-356 + PluginCF.swift).
 * All HTTP is faked through [PluginHost.fixture]; the hidden-WebView hooks are injected as lambdas.
 */
class PluginCfTest {
    private val challengeHtml =
        "<html><head><title>Just a moment...</title></head><body>challenge-platform</body></html>"
    private val cleanHtml = "<html><head><title>Real Page</title></head><body>hello</body></html>"

    private fun manifestJSON(cloudflare: Boolean) = """{"schema":1,"id":"com.example.test.video","name":"Test","version":"1.0.0","author":{"name":"t"},
        "type":"video","adult":false,"minAppVersion":"1.0","entry":"main.js","permissions":{"http":["*.example.com"],"media":["cdn.example.net"],"storage":true,"cloudflare":$cloudflare},
        "capabilities":["home","detail","play"],"settings":[]}"""

    private fun host(cloudflare: Boolean = true): PluginHost {
        val m = PluginManifest.decode(manifestJSON(cloudflare))
        return PluginHost(m, Files.createTempDirectory("plg-cf").toFile())
    }

    private fun req(url: String, method: String = "GET", cfMode: String? = null): String {
        val o = JSONObject().put("url", url).put("method", method)
        if (cfMode != null) o.put("cloudflare", cfMode)
        return o.toString()
    }

    private fun challengeTriple() = Triple(403, emptyMap<String, String>(), challengeHtml.toByteArray())
    private fun cleanTriple() = Triple(200, emptyMap<String, String>(), cleanHtml.toByteArray())

    // ---- CFDetect.verdict (iOS SiteCF.swift:88) ----

    @Test fun verdictWaiting() {
        assertEquals(CFDetect.Verdict.WAITING, CFDetect.verdict("", false, true, 10_000L))
        assertEquals(CFDetect.Verdict.WAITING, CFDetect.verdict("Just a moment...", false, true, 10_000L))
        assertEquals(CFDetect.Verdict.WAITING, CFDetect.verdict("Real Page", true, true, 10_000L))
        assertEquals(CFDetect.Verdict.WAITING, CFDetect.verdict("Real Page", false, false, 3_999L))
    }

    @Test fun verdictPassed() {
        assertEquals(CFDetect.Verdict.PASSED, CFDetect.verdict("Real Page", false, true, 500L))
        assertEquals(
            CFDetect.Verdict.PASSED_WITHOUT_CLEARANCE,
            CFDetect.verdict("Real Page", false, false, 4_000L),
        )
    }

    // ---- http.request retry chain ----

    @Test fun autoSolveThenRetryClean() {
        val h = host()
        var calls = 0
        h.fixture = { _, _ -> calls++; if (calls == 1) challengeTriple() else cleanTriple() }
        var solvedUrl: String? = null
        h.onCfAutoSolve = { url -> solvedUrl = url; h.learnedUA = "SolvedUA/1.0"; true }
        val r = JSONObject(h.handle("http.request", req("https://www.example.com/page"))!!)
        assertEquals(200, r.getInt("status"))
        assertEquals(cleanHtml, r.getString("body"))
        assertEquals("https://www.example.com/page", solvedUrl)
        assertEquals(2, calls)
    }

    @Test fun autoSolveThenFetchFallback() {
        val h = host()
        h.fixture = { _, _ -> challengeTriple() }
        h.onCfAutoSolve = { true }
        var fetchedUrl: String? = null
        h.onCfFetch = { url -> fetchedUrl = url; "<html>fetched real page</html>" }
        val r = JSONObject(h.handle("http.request", req("https://www.example.com/page"))!!)
        assertEquals(200, r.getInt("status"))
        assertEquals("<html>fetched real page</html>", r.getString("body"))
        assertEquals(0, r.getJSONObject("headers").length())
        assertEquals("https://www.example.com/page", fetchedUrl)
    }

    @Test fun autoSolveFailsThenInteractive() {
        val h = host()
        var calls = 0
        h.fixture = { _, _ -> calls++; if (calls == 1) challengeTriple() else cleanTriple() }
        var solveCalls = 0; var verifyCalls = 0
        h.onCfAutoSolve = { solveCalls++; false }
        h.onVerifyRequired = { verifyCalls++; true }
        val r = JSONObject(h.handle("http.request", req("https://www.example.com/page"))!!)
        assertEquals(200, r.getInt("status"))
        assertEquals(1, solveCalls)
        assertEquals(1, verifyCalls)
        assertEquals(2, calls)
    }

    @Test fun noHooksThrowsCfRequired() {
        val h = host()
        h.fixture = { _, _ -> challengeTriple() }
        try {
            h.handle("http.request", req("https://www.example.com/page"))
            fail()
        } catch (e: PluginException) {
            assertEquals("E_CF_REQUIRED", e.code)
        }
    }

    @Test fun cfModeOffReturnsChallengePage() {
        val h = host()
        h.fixture = { _, _ -> challengeTriple() }
        var solveCalls = 0
        h.onCfAutoSolve = { solveCalls++; true }
        val r = JSONObject(h.handle("http.request", req("https://www.example.com/page", cfMode = "off"))!!)
        assertEquals(403, r.getInt("status"))
        assertEquals(challengeHtml, r.getString("body"))
        assertEquals(0, solveCalls)
    }

    @Test fun noCloudflarePermissionReturnsChallengePage() {
        val h = host(cloudflare = false)
        h.fixture = { _, _ -> challengeTriple() }
        var solveCalls = 0
        h.onCfAutoSolve = { solveCalls++; true }
        val r = JSONObject(h.handle("http.request", req("https://www.example.com/page"))!!)
        assertEquals(403, r.getInt("status"))
        assertEquals(0, solveCalls)
    }

    @Test fun postNeverUsesFetchFallback() {
        val h = host()
        h.fixture = { _, _ -> challengeTriple() }
        h.onCfAutoSolve = { true }
        var fetchCalls = 0
        h.onCfFetch = { fetchCalls++; "<html>fetched</html>" }
        try {
            h.handle("http.request", req("https://www.example.com/api", method = "POST"))
            fail()
        } catch (e: PluginException) {
            assertEquals("E_CF_REQUIRED", e.code)
        }
        assertEquals(0, fetchCalls)
    }

    @Test fun interactiveCancelledThrows() {
        val h = host()
        h.fixture = { _, _ -> challengeTriple() }
        h.onCfAutoSolve = { false }
        h.onVerifyRequired = { false }
        try {
            h.handle("http.request", req("https://www.example.com/page"))
            fail()
        } catch (e: PluginException) {
            assertEquals("E_CF_REQUIRED", e.code)
            assertEquals("已取消站点验证", e.message)
        }
    }
}
