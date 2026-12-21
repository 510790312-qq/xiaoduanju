package app.iduanju.tool

import app.iduanju.core.tool.ToolMode
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class PwaConverterTest {
    @Test
    fun manifestAndHtmlProduceWebDrafts() {
        val manifest = PwaConverter.convert(JSONObject()
            .put("name", "示例工具").put("start_url", "/start"), "https://example.com/app/")
        assertEquals(ToolMode.WEB, manifest.tools.single().mode)
        assertEquals("https://example.com/start", manifest.tools.single().homepage)
        val html = PwaConverter.fromHtml("<title>普通网页</title>", "https://example.com/tool")
        assertEquals("普通网页", html.tools.single().name)
        assertEquals("https://example.com/tool", html.tools.single().homepage)
        val withManifest = PwaConverter.fromHtml("<link rel=\"manifest\" href=\"/manifest.json\"><title>应用</title>", "https://example.com/tool")
        assertEquals("https://example.com/tool", withManifest.tools.single().homepage)
    }
}
