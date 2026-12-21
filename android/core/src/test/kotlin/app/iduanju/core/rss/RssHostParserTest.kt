package app.iduanju.core.rss

import app.iduanju.core.plugin.PluginHost
import app.iduanju.core.plugin.PluginManifest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RssHostParserTest {
    @Test
    fun pluginHostUsesNativeRssParser() {
        val manifest = PluginManifest.decode("""{"schema":1,"id":"com.example.rss","name":"RSS","version":"1.0.0","author":{"name":"QA"},"type":"rss","adult":false,"minAppVersion":"1.6.50","entry":"main.js","permissions":{"http":["example.com"]},"capabilities":["feeds","articles","article"]}""")
        val host = PluginHost(manifest, File.createTempFile("rss", "host").apply { delete(); mkdirs() })
        val result = JSONObject(host.handle("rss.parse", JSONObject()
            .put("text", "<rss><channel><title>频道</title><item><guid>a</guid><title>文章</title><link>https://example.com/a</link></item></channel></rss>")
            .put("sourceUrl", "https://example.com/feed").toString()))

        assertEquals("频道", result.getString("title"))
        assertEquals("a", result.getJSONArray("articles").getJSONObject(0).getString("id"))
        assertTrue(host.handle("host.has", JSONObject().put("cap", "rss").toString())!!.toBoolean())
    }
}
