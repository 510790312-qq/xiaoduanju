package app.iduanju.tool

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.iduanju.IdjApp
import app.iduanju.core.plugin.PluginBundle
import app.iduanju.core.plugin.PluginHost
import app.iduanju.core.plugin.PluginInstance
import app.iduanju.core.tool.ToolRequest
import app.iduanju.core.tool.ToolResponse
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
class ReferenceToolsTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val assets = InstrumentationRegistry.getInstrumentation().context.assets

    @Test
    fun everyReferenceToolProducesExpectedResult() = runBlocking {
        assertEquals("HELLO", nativeResult("tool-local-text", "uppercase", "run", mapOf("text" to "hello")))
        assertEquals("完成", recipeResult("tool-recipe", "format", mapOf("text" to "输入")))
        assertEquals(listOf("https://example.com/a", "https://example.com/b"), recipeComponents("tool-html", "links"))
        assertEquals("任务完成", nativeResult("tool-native", "steps", "next", emptyMap()))

        val file = File(context.cacheDir, "updates/reference.txt").apply { parentFile?.mkdirs(); writeText("文件内容") }
        val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
        val handle = IdjApp.instance.toolFiles.register("com.example.tool.file", uri, "reference")
        assertEquals("文件内容", nativeResult("tool-file", "read", "read", mapOf("handle" to handle)))

        val originalBridge = PluginHost.toolCapabilityBridge
        val streamEvents = ArrayDeque(listOf(
            JSONObject().put("text", "A"), JSONObject().put("text", "B"),
        ))
        PluginHost.toolCapabilityBridge = { manifest, name, args ->
            when (name) {
                "stream.openHttp" -> "test-stream"
                "stream.next" -> streamEvents.removeFirst()
                "stream.close" -> JSONObject().put("ok", true)
                else -> ToolHostBridge.handle(manifest, name, args)
            }
        }
        try {
            assertEquals("AB", nativeResult("tool-stream", "sse", "start", emptyMap()))
        } finally {
            PluginHost.toolCapabilityBridge = originalBridge
        }

        val web = load("tool-web")
        try {
            WebToolSessions.get(context, web.bundle.manifest).fixtureHtml = """<input id="q"><button id="go" onclick="document.getElementById('out').textContent=document.getElementById('q').value">Go</button><div id="out"></div>"""
            val result = web.call("action", JSONObject()) as JSONObject
            assertEquals("hello", result.getJSONObject("result").getString("text"))
        } finally {
            WebToolSessions.clearPlugin(web.bundle.manifest.id)
            web.close()
        }
        assertEquals("cat", recipeResult("tool-converted", "get-pet", mapOf("petId" to "cat")))
    }

    private fun nativeResult(dir: String, toolId: String, action: String, values: Map<String, Any?>): String {
        val instance = load(dir)
        try {
            val runtime = ToolRuntime { instance }
            val catalog = runtime.catalog(instance.bundle.manifest.id)
            val session = runtime.session(instance.bundle.manifest.id, catalog) { request -> response(request) }
            session.open(toolId)
            values.forEach(session::updateValue)
            runBlocking { session.dispatch(action).join() }
            return (session.result as? JSONObject)?.optString("text").orEmpty().also { assertTrue(session.error.orEmpty(), session.error == null) }
        } finally { instance.close() }
    }

    private fun recipeResult(dir: String, toolId: String, values: Map<String, Any?>): String =
        (recipeResultRaw(dir, toolId, values) as ToolResult).components.single().text

    private fun recipeComponents(dir: String, toolId: String): List<String> =
        (recipeResultRaw(dir, toolId, emptyMap()) as ToolResult).components.map { it.text }

    private fun recipeResultRaw(dir: String, toolId: String, values: Map<String, Any?>): Any? {
        val instance = load(dir)
        try {
            val runtime = ToolRuntime { instance }
            val catalog = runtime.catalog(instance.bundle.manifest.id)
            val session = runtime.session(instance.bundle.manifest.id, catalog) { request -> response(request) }
            session.open(toolId)
            values.forEach(session::updateValue)
            runBlocking { session.dispatch("execute").join() }
            assertTrue(session.error.orEmpty(), session.error == null)
            return session.result
        } finally { instance.close() }
    }

    private fun response(request: ToolRequest): ToolResponse = when {
        request.url.contains("/list") -> ToolResponse(200, request.url, emptyMap(), "<ul><li><a href='/a'>甲</a></li><li><a href='/b'>乙</a></li></ul>")
        request.url.contains("/pets/") -> ToolResponse(200, request.url, emptyMap(), "{\"data\":{\"text\":\"${request.url.substringAfterLast('/')}\"}}")
        else -> ToolResponse(200, request.url, emptyMap(), "{\"data\":{\"text\":\"完成\"}}")
    }

    private fun load(dir: String): PluginInstance {
        val bundle = PluginBundle.parse(JSONObject()
            .put("manifest", JSONObject(assets.open("$dir/manifest.json").bufferedReader().readText()))
            .put("files", JSONObject().put("main.js", assets.open("$dir/main.js").bufferedReader().readText()))
            .toString())
        return PluginInstance(bundle, PluginHost(bundle.manifest, File(context.cacheDir, dir)), ::QuickJSEngine)
    }
}
