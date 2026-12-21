package app.iduanju.core.tool

import app.iduanju.core.plugin.PluginManifest
import app.iduanju.core.plugin.PluginHost
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolManifestSupportTest {
    @Test
    fun acceptsCatalogAndRejectsWebNetworkWithoutWeb() {
        val error = ToolManifestSupport.validate(
            manifest(type = "tool", web = false, webNetwork = true),
            ToolCatalog(listOf(tool("ok"))),
        )
        assertTrue(error.any { it.contains("webNetwork") })
    }

    @Test
    fun duplicateToolIdsAreRejected() {
        val catalog = ToolCatalog(listOf(tool("same"), tool("same")))
        assertTrue(ToolManifestSupport.validate(manifest("tool"), catalog).any { it.contains("重复") })
    }

    @Test
    fun checksVersionAndModeRequirements() {
        assertTrue(ToolManifestSupport.validate(manifest("tool", version = 2), ToolCatalog(listOf(tool("one")))).any { it.contains("toolApiVersion") })
        val native = ToolCatalog(listOf(tool("native").copy(mode = ToolMode.NATIVE)))
        assertTrue(ToolManifestSupport.validate(manifest("tool"), native).any { it.contains("view") })
        val web = ToolCatalog(listOf(tool("web").copy(mode = ToolMode.WEB, homepage = "https://example.com")))
        assertTrue(ToolManifestSupport.validate(manifest("tool", web = false), web).any { it.contains("web") })
        val recipe = ToolCatalog(listOf(tool("bad-recipe").copy(recipe = null)))
        assertTrue(ToolManifestSupport.validate(manifest("tool"), recipe).any { it.contains("recipe") })
    }

    @Test
    fun hostRejectsUndeclaredFileAndStreamPermissions() {
        val host = PluginHost(manifest("tool"), java.io.File.createTempFile("tool", "host").apply { delete(); mkdirs() })
        val fileError = runCatching { host.handle("file.readText", "{}") }.exceptionOrNull()
        val streamError = runCatching { host.handle("stream.next", "{}") }.exceptionOrNull()
        assertEquals("E_PERMISSION", (fileError as app.iduanju.core.plugin.PluginException).code)
        assertEquals("E_PERMISSION", (streamError as app.iduanju.core.plugin.PluginException).code)
    }

    @Test
    fun hostBridgeMayReturnNullForSuccessfulActions() {
        val host = PluginHost(manifest("tool", web = true), java.io.File.createTempFile("tool", "host").apply { delete(); mkdirs() })
        val original = PluginHost.toolCapabilityBridge
        try {
            PluginHost.toolCapabilityBridge = { _, _, _ -> null }
            org.junit.Assert.assertEquals("null", host.handle("web.open", "{}"))
        } finally {
            PluginHost.toolCapabilityBridge = original
        }
    }

    @Test
    fun parsesCatalogAndNormalizesToolFields() {
        val catalog = ToolCatalog.parse(JSONObject().put("tools", JSONArray().put(JSONObject()
            .put("id", "format").put("name", "格式化").put("mode", "recipe")
            .put("description", "说明").put("recipe", JSONObject().put("request", JSONObject()).put("output", JSONObject())))))
        assertEquals("format", catalog.tools.single().id)
        assertEquals(ToolMode.RECIPE, catalog.tools.single().mode)
        assertTrue(manifest("video").problems().none { it.contains("toolApiVersion") })
    }

    private fun manifest(type: String, web: Boolean = false, webNetwork: Boolean = false, version: Int = 1) = PluginManifest.decode(JSONObject()
        .put("schema", 1).put("id", "com.example.tool").put("name", "工具")
        .put("version", "1.0.0").put("author", JSONObject().put("name", "QA"))
        .put("type", type).put("toolApiVersion", version).put("adult", false)
        .put("minAppVersion", "1.6.50").put("entry", "main.js")
        .put("capabilities", JSONArray(listOf("catalog")))
        .put("permissions", JSONObject().put("http", JSONArray(listOf("example.com")))
            .put("web", web).put("webNetwork", webNetwork)).toString())

    private fun tool(id: String) = ToolDescriptor(
        id = id, name = id, mode = ToolMode.RECIPE,
        recipe = JSONObject().put("request", JSONObject().put("url", "https://example.com")).put("output", JSONObject()),
    )
}
