package app.iduanju.rss

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.iduanju.core.plugin.PluginBundle
import app.iduanju.core.plugin.PluginHost
import app.iduanju.core.plugin.PluginInstance
import app.iduanju.core.rss.RssPlugin
import app.iduanju.plugin.QuickJSEngine
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class RssReferencePluginInstrumentedTest {
    @Test
    fun referencePluginFeedsArticlesAndContentWork() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val bundle = PluginBundle.parse(JSONObject()
            .put("manifest", JSONObject(assets.open("manifest.json").bufferedReader().readText()))
            .put("files", JSONObject().put("main.js", assets.open("main.js").bufferedReader().readText()))
            .toString())
        val host = PluginHost(bundle.manifest, File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "rss-reference"))
        host.fixture = { _, _ -> Triple(200, emptyMap(), assets.open("articles.json").readBytes()) }
        val instance = PluginInstance(bundle, host, ::QuickJSEngine)
        try {
            val plugin = RssPlugin(instance)
            assertEquals("demo", plugin.feeds().feeds.single().id)
            val first = plugin.articles("demo", 1, null, "all", "")
            assertEquals(2, first.items.size)
            assertTrue(first.hasMore)
            val second = plugin.articles("demo", 2, first.nextCursor, "all", "")
            assertEquals(1, second.items.size)
            assertTrue(plugin.search("搜索", 1, null).items.isNotEmpty())
            assertTrue(plugin.article("demo", first.items.first().id).content.isNotBlank())
        } finally {
            instance.close()
        }
    }
}
