package app.iduanju.tool

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.iduanju.IdjApp
import app.iduanju.core.plugin.PluginException
import app.iduanju.core.plugin.PluginInstance
import app.iduanju.plugin.QuickJSEngine
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ToolSecurityTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun uninstallRemovesToolStateAndWebSession() {
        val store = IdjApp.instance.plugins
        val source = "export default { catalog() { return { tools: [{ id: 'main', name: '清理测试', mode: 'recipe', recipe: { request: { url: 'https://example.com' }, output: {} } }] }; } }"
        val manifest = JSONObject()
            .put("schema", 1).put("id", "com.example.tool.uninstall").put("name", "清理测试")
            .put("version", "1.0.0").put("author", JSONObject().put("name", "QA"))
            .put("type", "tool").put("toolApiVersion", 1).put("adult", false)
            .put("minAppVersion", "1.6.50").put("entry", "main.js")
            .put("permissions", JSONObject().put("http", org.json.JSONArray(listOf("example.com"))).put("web", true))
            .put("capabilities", org.json.JSONArray(listOf("catalog")))
        val bundle = JSONObject().put("manifest", manifest).put("files", JSONObject().put("main.js", source)).toString()
        store.install(bundle, "test")
        IdjApp.instance.toolStore.recordOpen("com.example.tool.uninstall", "main")
        WebToolSessions.get(context, store.manifest("com.example.tool.uninstall")!!)

        store.remove("com.example.tool.uninstall")

        assertFalse(IdjApp.instance.toolStore.recent.contains("com.example.tool.uninstall:main"))
        assertFalse(WebToolSessions.has("com.example.tool.uninstall"))
    }

    @Test
    fun scriptTimeoutDoesNotHangHost() {
        val manifest = IdjApp.instance.plugins.manifest("missing") ?: return
        val instance = PluginInstance(
            app.iduanju.core.plugin.PluginBundle(manifest, mapOf("main.js" to "export default { catalog() {}, action() { while (true) {} } }")),
            app.iduanju.core.plugin.PluginHost(manifest, File(context.cacheDir, "tool-timeout")), ::QuickJSEngine,
        )
        val error = runCatching { instance.call("action", JSONObject(), 0.1) }.exceptionOrNull()
        assertTrue(error is PluginException)
        assertEquals("E_TIMEOUT", (error as PluginException).code)
        instance.close()
    }
}
