package app.iduanju.tool

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.iduanju.core.plugin.PluginBundle
import app.iduanju.core.plugin.PluginHost
import app.iduanju.core.plugin.PluginInstance
import app.iduanju.core.tool.ToolResult
import app.iduanju.plugin.QuickJSEngine
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class PrivacyQueryToolInstrumentedTest {
    @Test
    fun privacyRecipeEncodesInputAndDisplaysStructuredResult() = runBlocking {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val bundle = PluginBundle.parse(JSONObject()
            .put("manifest", JSONObject(assets.open("tool-privacy-query/manifest.json").bufferedReader().readText()))
            .put("files", JSONObject().put("main.js", assets.open("tool-privacy-query/main.js").bufferedReader().readText()))
            .toString())
        var requestedUrl = ""
        var response = """{"code":0,"data":{"names":[],"qq_numbers":["2308817010"],"emails":[]}}"""
        val host = PluginHost(bundle.manifest, File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "tool-privacy-query"))
        host.fixture = { _, url ->
            requestedUrl = url
            Triple(200, emptyMap(), response.toByteArray())
        }
        val instance = PluginInstance(bundle, host, ::QuickJSEngine)
        try {
            val runtime = ToolRuntime { instance }
            val catalog = runtime.catalog(instance.bundle.manifest.id)
            assertEquals("隐私信息查询", catalog.tools.single().name)
            val session = runtime.session(instance.bundle.manifest.id, catalog, PluginToolRequestExecutor(host))
            session.open("lookup")
            session.updateValue("value", "8.8.8.8 test")
            session.dispatch("execute").join()
            assertTrue(session.error.orEmpty(), session.error == null)
            val result = session.result as ToolResult
            assertEquals(listOf("badge", "heading", "card"), result.components.map { it.type })
            assertEquals("查询成功", result.components[0].text)
            assertEquals("QQ 号码", result.components[2].title)
            assertEquals("2308817010", result.components[2].text)
            assertTrue(!result.toString().contains("qq_numbers"))
            assertEquals("https://privacy.aiuys.com/api/query?value=8.8.8.8%20test", requestedUrl)

            response = """{"code":0,"data":{"names":[],"qq_numbers":[],"emails":[]}}"""
            session.dispatch("execute").join()
            assertTrue(session.error.orEmpty(), session.error == null)
            val empty = session.result as ToolResult
            assertTrue(empty.components.any { it.type == "empty" && it.title == "没有查询到相关信息" })
        } finally {
            instance.close()
        }
    }
}
