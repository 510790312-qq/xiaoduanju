package app.iduanju.tool

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.iduanju.core.plugin.PluginManifest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WebToolSessionTest {
    @Test
    fun rejectsUnauthorizedNavigationAndSubresource() {
        val session = session()
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { session.open("https://allowed.example/tool") }
            assertTrue(session.canNavigate("https://allowed.example/next"))
            assertFalse(session.canNavigate("https://evil.example"))
            assertFalse(session.allowResource("http://127.0.0.1/private"))
            assertFalse(session.allowResource("file:///data/local/tmp/a"))
        } finally { session.close() }
    }

    @Test
    fun localPageCanFillClickAndExtract() {
        val session = session()
        session.fixtureHtml = """<input id="q"><button id="go" onclick="document.getElementById('out').textContent=document.getElementById('q').value">Go</button><div id="out"></div>"""
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { session.open("https://allowed.example/tool") }
            val loaded = session.waitFor("#q", 2_000L)
            assertTrue("DOM=" + session.evaluate("document.documentElement.outerHTML"), loaded)
            assertTrue(session.fill("#q", "hello"))
            assertTrue(session.click("#go"))
            assertEquals("hello", session.query("#out"))
            assertTrue(session.queryAll("*").isNotEmpty())
        } finally { session.close() }
    }

    private fun session(): WebToolSession {
        val manifest = PluginManifest.decode(JSONObject()
            .put("schema", 1).put("id", "com.example.webtool").put("name", "Web")
            .put("version", "1.0.0").put("author", JSONObject().put("name", "QA"))
            .put("type", "tool").put("toolApiVersion", 1).put("adult", false)
            .put("minAppVersion", "1.6.50").put("entry", "main.js")
            .put("capabilities", JSONArray(listOf("catalog")))
            .put("permissions", JSONObject().put("http", JSONArray(listOf("allowed.example")))
                .put("web", true).put("webNetwork", true)).toString())
        return WebToolSession(InstrumentationRegistry.getInstrumentation().targetContext, manifest)
    }
}
