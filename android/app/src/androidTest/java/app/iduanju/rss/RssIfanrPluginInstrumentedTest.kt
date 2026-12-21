package app.iduanju.rss

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.iduanju.core.plugin.PluginBundle
import app.iduanju.core.plugin.PluginHost
import app.iduanju.core.plugin.PluginInstance
import app.iduanju.core.rss.RssPlugin
import app.iduanju.plugin.QuickJSEngine
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class RssIfanrPluginInstrumentedTest {
    @Test
    fun ifanrPluginUsesNativeParserForCatalogPagesSearchAndFullText() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val bundle = PluginBundle.parse(JSONObject()
            .put("manifest", JSONObject(assets.open("rss-ifanr/manifest.json").bufferedReader().readText()))
            .put("files", JSONObject().put("main.js", assets.open("rss-ifanr/main.js").bufferedReader().readText()))
            .toString())
        val host = PluginHost(bundle.manifest, File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "rss-ifanr"))
        host.fixture = { _, _ -> Triple(200, emptyMap(), assets.open("ifanr-feed.xml").readBytes()) }
        val instance = PluginInstance(bundle, host, ::QuickJSEngine)
        try {
            val plugin = RssPlugin(instance)
            assertEquals("ifanr", plugin.feeds().feeds.single().id)
            val first = plugin.articles("ifanr", 1, null)
            assertEquals(5, first.items.size)
            assertTrue(first.hasMore)
            val article = first.items.first()
            assertEquals("英伟达芯片一年被偷两次，13 亿大劫案比《GTA》还魔幻", article.title)
            assertEquals("郑廷旭", article.author)
            assertEquals("https://s3.ifanr.com/wp-content/uploads/2026/12/25bRfDU5e6H8NkWvY8D2v4.jpg", article.cover)
            assertTrue(article.tags.contains("AI 硬件"))
            val second = plugin.articles("ifanr", 2, first.nextCursor)
            assertEquals(5, second.items.size)
            assertTrue(second.items.none { it.id == article.id })
            assertTrue(plugin.search("英伟达", 1, null).items.any { it.id == article.id })
            val full = plugin.article("ifanr", article.id)
            assertTrue(full.content.contains("editor-image-source"))
            assertTrue(full.content.contains("<img"))

            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val store = RssStore(context, "test-ifanr-repository.db")
            val repository = RssRepository(RssStoreStorage(store), pluginLoader = { plugin })
            runBlocking {
                repository.addPlugin("com.ifanr.rss")
                val refreshed = repository.refresh()
                assertTrue("插件刷新应连续读取分页，而不是只有首页", refreshed.newArticles.size > 5)
            }
            store.close()
            context.deleteDatabase("test-ifanr-repository.db")
        } finally {
            instance.close()
        }
    }
}
