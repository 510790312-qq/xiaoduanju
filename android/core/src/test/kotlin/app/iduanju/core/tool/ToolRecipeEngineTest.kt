package app.iduanju.core.tool

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolRecipeEngineTest {
    @Test
    fun executesRequestExtractsJsonAndCreatesOutput() {
        val executor = FakeToolRequestExecutor("""{"data":{"text":"完成"}}""")
        val result = ToolRecipeEngine.execute(recipe, mapOf("text" to "输入"), emptyMap(), executor)
        assertEquals("完成", result.components.single().text)
        assertEquals("https://api.example.com/format", executor.requests.single().url)
        assertTrue(executor.requests.single().bodyString().contains("输入"))
    }

    @Test
    fun rendersStructuredFieldsWithoutRawJson() {
        val structured = JSONObject(recipe.toString())
            .put("extract", JSONObject().put("type", "jsonpath").put("rule", "$"))
            .put("output", JSONObject()
                .put("type", "components")
                .put("empty", JSONObject().put("component", "empty").put("title", "没有查询到相关信息"))
                .put("components", JSONArray(listOf(
                    JSONObject().put("component", "badge").put("path", "$.code").put("equals", 0).put("text", "查询成功"),
                    JSONObject().put("component", "heading").put("text", "查询结果"),
                    JSONObject().put("component", "card").put("id", "qq").put("path", "$.data.qq_numbers").put("title", "QQ 号码").put("data", true),
                    JSONObject().put("component", "card").put("id", "emails").put("path", "$.data.emails").put("title", "邮箱").put("data", true),
                ))))
        val json = """{"code":0,"data":{"qq_numbers":["2308817010"],"emails":[]}}"""
        val result = ToolRecipeEngine.execute(structured, mapOf("text" to "输入"), emptyMap(), FakeToolRequestExecutor(json))
        assertEquals(listOf("badge", "heading", "card"), result.components.map { it.type })
        assertEquals("查询成功", result.components[0].text)
        assertEquals("2308817010", result.components[2].text)
        assertEquals("QQ 号码", result.components[2].title)
        assertFalse(result.toString().contains("qq_numbers"))

        val empty = ToolRecipeEngine.execute(structured, mapOf("text" to "输入"), emptyMap(), FakeToolRequestExecutor("""{"code":0,"data":{"qq_numbers":[],"emails":[]}}"""))
        assertTrue(empty.components.any { it.type == "empty" && it.title == "没有查询到相关信息" })
    }

    @Test
    fun bindsArbitraryPropsAndNestedComponents() {
        val structured = JSONObject(recipe.toString())
            .put("extract", JSONObject().put("type", "jsonpath").put("rule", "$"))
            .put("output", JSONObject().put("type", "components").put("components", JSONArray(listOf(
                JSONObject().put("component", "card").put("path", "$.items").put("data", true)
                    .put("bind", JSONObject().put("title", "$.name"))
                    .put("components", JSONArray(listOf(
                        JSONObject().put("component", "text").put("bind", JSONObject().put("text", "$.name")),
                        JSONObject().put("component", "image").put("alt", "封面").put("bind", JSONObject().put("src", "$.cover")),
                        JSONObject().put("component", "progress").put("bind", JSONObject().put("value", "$.score")),
                        JSONObject().put("component", "link").put("title", "打开").put("bind", JSONObject().put("url", "$.target")),
                    ))),
            ))))
        val body = """{"items":[{"name":"甲","cover":"https://example.com/a.png","score":0.5,"target":"https://example.com/a"}]}"""
        val card = ToolRecipeEngine.execute(structured, emptyMap(), emptyMap(), FakeToolRequestExecutor(body)).components.single()
        assertEquals("card", card.type)
        assertEquals("甲", card.title)
        assertEquals(listOf("text", "image", "progress", "link"), card.children.map { it.type })
        assertEquals("甲", card.children[0].text)
        assertEquals("https://example.com/a.png", card.children[1].props.optString("src"))
        assertEquals(0.5, card.children[2].props.optDouble("value"), 0.0)
        assertEquals("https://example.com/a", card.children[3].props.optString("url"))
    }

    @Test
    fun parseFailureDoesNotPretendEmptyResult() {
        val broken = JSONObject(recipe.toString()).put("extract", JSONObject().put("type", "jsonpath").put("rule", "$.missing"))
        val error = runCatching { ToolRecipeEngine.execute(broken, emptyMap(), emptyMap(), FakeToolRequestExecutor("{}")) }.exceptionOrNull()
        assertTrue(error is ToolException)
        assertEquals("E_PARSE", (error as ToolException).code)
    }

    @Test
    fun supportsCssXPathRegexChainAndEach() {
        val html = "<ul><li><a href=\"/a\">甲</a></li><li><a href=\"/b\">乙</a></li></ul>"
        val css = JSONObject("""{"request":{"url":"https://example.com"},"extract":{"type":"css","rule":"li a","attr":"abs:href","each":true},"output":{"type":"cards"}}""")
        val result = ToolRecipeEngine.execute(css, emptyMap(), emptyMap(), FakeToolRequestExecutor(html))
        assertEquals(listOf("https://example.com/a", "https://example.com/b"), result.components.map { it.text })

        val xpath = JSONObject(recipe.toString()).put("extract", JSONObject().put("type", "xpath").put("rule", "//li/a/text()"))
        assertEquals("甲", ToolRecipeEngine.execute(xpath, emptyMap(), emptyMap(), FakeToolRequestExecutor(html)).components.single().text)

        val regex = JSONObject(recipe.toString()).put("extract", JSONObject().put("type", "regex").put("rule", "甲").put("group", 0))
        assertEquals("甲", ToolRecipeEngine.execute(regex, emptyMap(), emptyMap(), FakeToolRequestExecutor(html)).components.single().text)
    }

    @Test
    fun resolvesReferencesAndCapsPagination() {
        val paged = JSONObject(recipe.toString())
            .put("request", JSONObject().put("url", "https://api.example.com/items/{id}"))
            .put("pagination", JSONObject().put("nextCursor", "$.next").put("hasMore", true))
        val executor = FakeToolRequestExecutor("""{"data":{"text":"一页"},"next":"cursor-2","hasMore":true}""")
        val result = ToolRecipeEngine.execute(paged, mapOf("id" to "a b"), emptyMap(), executor)
        assertEquals("https://api.example.com/items/a%20b", executor.requests.single().url)
        assertEquals("cursor-2", result.nextCursor)
        assertTrue(result.hasMore)
        val empty = ToolRecipeEngine.execute(paged, emptyMap(), emptyMap(), FakeToolRequestExecutor("""{"data":{},"hasMore":true}"""))
        assertFalse(empty.hasMore)
    }

    private val recipe = JSONObject("""{
      "request":{"method":"POST","url":"https://api.example.com/format","body":{"${'$'}json":{"text":{"${'$'}value":"text"}}},"responseType":"json"},
      "extract":{"type":"jsonpath","rule":"$.data.text"},
      "output":{"type":"code"}
    }""")

    private class FakeToolRequestExecutor(private val text: String) : ToolRequestExecutor {
        val requests = mutableListOf<ToolRequest>()
        override fun execute(request: ToolRequest) = ToolResponse(200, request.url, emptyMap(), text).also { requests += request }
    }

    private fun ToolRequest.bodyString() = body?.toString(Charsets.UTF_8).orEmpty()
}
