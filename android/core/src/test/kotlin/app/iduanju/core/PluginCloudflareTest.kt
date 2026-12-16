package app.iduanju.core

import app.iduanju.core.plugin.PluginException
import app.iduanju.core.plugin.PluginHost
import app.iduanju.core.plugin.PluginManifest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class PluginCloudflareTest {
    private val manifestWithoutCfFlag = """{
        "schema":1,"id":"com.example.cf.test","name":"CFTest","version":"1.0.0","author":{"name":"t"},
        "type":"video","adult":false,"minAppVersion":"1.0","entry":"main.js",
        "permissions":{"http":["*.example.com"],"cloudflare":false},
        "capabilities":["home","detail","play"]
    }"""

    private fun createHost(manifestJson: String = manifestWithoutCfFlag): PluginHost {
        val m = PluginManifest.decode(manifestJson)
        assertFalse(m.cloudflare)
        return PluginHost(m, Files.createTempDirectory("plg-cf").toFile())
    }

    @Test
    fun triggersVerifyOnChineseTitleWithoutManifestFlagAndRetriesWithLearnedUA() {
        val h = createHost()
        var calls = 0
        h.fixture = { _, _ ->
            calls++
            if (calls == 1) {
                Triple(
                    200,
                    mapOf("content-type" to "text/html; charset=utf-8"),
                    "<html><head><title>请稍候…</title></head><body>checking</body></html>".toByteArray(),
                )
            } else {
                Triple(
                    200,
                    mapOf("content-type" to "text/html; charset=utf-8"),
                    "<html><head><title>首页</title></head><body>unlocked-content</body></html>".toByteArray(),
                )
            }
        }
        val verifiedUrls = mutableListOf<String>()
        h.onVerifyRequired = { u ->
            verifiedUrls += u
            h.learnedUA = "WebView-CF-UA/2.0"
            true
        }

        val req = JSONObject()
            .put("url", "https://www.example.com/list")
            .put("headers", JSONObject().put("user-agent", "PluginCustomUA/1.0"))
        val res = JSONObject(h.handle("http.request", req.toString())!!)

        assertEquals(2, calls)
        assertEquals(listOf("https://www.example.com/list"), verifiedUrls)
        assertEquals(200, res.getInt("status"))
        assertTrue(res.getString("body").contains("unlocked-content"))
        assertEquals("WebView-CF-UA/2.0", h.lastRequestHeaders["User-Agent"])
        assertFalse(h.lastRequestHeaders.containsKey("user-agent"))
    }

    @Test
    fun triggersVerifyOn200CfChlOptWithoutManifestFlag() {
        val h = createHost()
        var calls = 0
        h.fixture = { _, _ ->
            calls++
            if (calls == 1) {
                Triple(
                    200,
                    mapOf("content-type" to "text/html"),
                    "<html><head><title>Loading</title><script>window._cf_chl_opt={cvId:'3'};</script></head></html>".toByteArray(),
                )
            } else {
                Triple(200, mapOf("content-type" to "text/plain"), "ok-after-chl-opt".toByteArray())
            }
        }
        var verifyCount = 0
        h.onVerifyRequired = {
            verifyCount++
            h.learnedUA = "VerifiedUA/1.0"
            true
        }

        val res = JSONObject(h.handle("http.request", JSONObject().put("url", "https://www.example.com/a").toString())!!)
        assertEquals(1, verifyCount)
        assertEquals(2, calls)
        assertEquals("ok-after-chl-opt", res.getString("body"))
    }

    @Test
    fun triggersVerifyOn429CloudflareChallenge() {
        val h = createHost()
        var calls = 0
        h.fixture = { _, _ ->
            calls++
            if (calls == 1) {
                Triple(
                    429,
                    mapOf("server" to "cloudflare", "content-type" to "text/html"),
                    "<html><body>Rate limited by Cloudflare</body></html>".toByteArray(),
                )
            } else {
                Triple(200, mapOf("content-type" to "text/plain"), "ok-after-429".toByteArray())
            }
        }
        var verifyCount = 0
        h.onVerifyRequired = {
            verifyCount++
            true
        }

        val res = JSONObject(h.handle("http.request", JSONObject().put("url", "https://www.example.com/rate").toString())!!)
        assertEquals(1, verifyCount)
        assertEquals(2, calls)
        assertEquals("ok-after-429", res.getString("body"))
    }

    @Test
    fun triggersVerifyOnCfMitigatedHeader() {
        val h = createHost()
        var calls = 0
        h.fixture = { _, _ ->
            calls++
            if (calls == 1) {
                Triple(403, mapOf("cf-mitigated" to "challenge"), "<html></html>".toByteArray())
            } else {
                Triple(200, mapOf("content-type" to "text/plain"), "ok-mitigated".toByteArray())
            }
        }
        var verifyCount = 0
        h.onVerifyRequired = {
            verifyCount++
            true
        }

        val res = JSONObject(h.handle("http.request", JSONObject().put("url", "https://www.example.com/mitigated").toString())!!)
        assertEquals(1, verifyCount)
        assertEquals(2, calls)
        assertEquals("ok-mitigated", res.getString("body"))
    }

    @Test
    fun respectsCloudflareOffMode() {
        val h = createHost()
        h.fixture = { _, _ ->
            Triple(
                403,
                mapOf("cf-mitigated" to "challenge", "server" to "cloudflare"),
                "<html><head><title>请稍候…</title></head></html>".toByteArray(),
            )
        }
        var verifyCount = 0
        h.onVerifyRequired = {
            verifyCount++
            true
        }

        val req = JSONObject()
            .put("url", "https://www.example.com/raw")
            .put("cloudflare", "off")
        val res = JSONObject(h.handle("http.request", req.toString())!!)
        assertEquals(0, verifyCount)
        assertEquals(403, res.getInt("status"))
        assertTrue(res.getString("body").contains("请稍候"))
    }

    @Test
    fun cancelledVerifyThrowsECfRequiredWithUrl() {
        val h = createHost()
        val targetUrl = "https://www.example.com/blocked"
        h.fixture = { _, _ ->
            Triple(
                503,
                mapOf("server" to "cloudflare"),
                "<html><head><title>Just a moment...</title></head><body><div id=\"challenge-stage\"></div></body></html>".toByteArray(),
            )
        }
        h.onVerifyRequired = { false }

        try {
            h.handle("http.request", JSONObject().put("url", targetUrl).toString())
            fail("Expected E_CF_REQUIRED when user cancels verification")
        } catch (e: PluginException) {
            assertEquals("E_CF_REQUIRED", e.code)
            assertTrue("message should include url, got: ${e.message}", e.message!!.contains(targetUrl))
            assertTrue(e.friendly.contains("Cloudflare"))
        }
    }

    @Test
    fun normalPageWithEmbeddedCfScriptDoesNotTriggerVerify() {
        val h = createHost()
        val normalHtml = "<html><head><title>视频首页</title></head><body>" +
            "<div class=\"item\">card</div>".repeat(40) +
            "<script src=\"/cdn-cgi/challenge-platform/scripts/jsd/main.js\"></script></body></html>"
        h.fixture = { _, _ ->
            Triple(200, mapOf("server" to "cloudflare", "content-type" to "text/html"), normalHtml.toByteArray())
        }
        var verifyCount = 0
        h.onVerifyRequired = {
            verifyCount++
            true
        }

        val res = JSONObject(h.handle("http.request", JSONObject().put("url", "https://www.example.com/home").toString())!!)
        assertEquals(0, verifyCount)
        assertEquals(200, res.getInt("status"))
        assertTrue(res.getString("body").contains("视频首页"))
    }
}
