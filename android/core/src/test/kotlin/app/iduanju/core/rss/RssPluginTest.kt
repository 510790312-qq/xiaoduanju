package app.iduanju.core.rss

import app.iduanju.core.plugin.PluginManifest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RssPluginTest {
    @Test
    fun rejectsMissingRequiredCapabilities() {
        val json = manifestJson(capabilities = listOf("feeds"))
        val problems = PluginManifest.decode(json).problems()
        assertTrue(problems.any { it.contains("articles") })
        assertTrue(problems.any { it.contains("article") })
    }

    @Test
    fun acceptsCompleteRssCapabilities() {
        val manifest = PluginManifest.decode(manifestJson(listOf("feeds", "articles", "article")))
        assertTrue(manifest.problems().isEmpty())
        assertEquals("rss", manifest.typeRaw)
    }

    @Test
    fun normalizesPluginArticle() {
        val article = RssPlugin.normalizeArticle(
            JSONObject("""{"id":"a1","feedId":"untrusted","title":"标题","link":"https://example.com/a1","publishedAtMs":1700000000000,"unread":true,"starred":true}"""),
            "feed1",
        )!!

        assertEquals("a1", article.id)
        assertEquals("feed1", article.feedId)
        assertEquals(1700000000000L, article.publishedAtMs)
        assertFalse(article.read)
        assertTrue(article.starred)
    }

    @Test
    fun dropsInvalidRowsAndDeduplicatesPages() {
        val page = RssPlugin.normalizePage(
            JSONObject()
                .put("items", JSONArray()
                    .put("not-an-object")
                    .put(JSONObject().put("id", "a").put("title", "有效").put("link", "https://example.com/a"))
                    .put(JSONObject().put("id", "a").put("title", "重复").put("link", "https://example.com/a"))
                    .put(JSONObject().put("id", "").put("title", "无 ID").put("link", "https://example.com/b"))
                    .put(JSONObject().put("id", "c").put("title", "内网").put("link", "http://127.0.0.1/c")))
                .put("hasMore", true)
                .put("nextCursor", "next"),
            "feed1",
        )

        assertEquals(listOf("a"), page.items.map { it.id })
        assertTrue(page.hasMore)
        assertEquals("next", page.nextCursor)
        assertFalse(RssPlugin.normalizePage(JSONObject().put("hasMore", true), "feed1").hasMore)
        assertNull(RssPlugin.normalizeArticle(JSONObject().put("id", "x").put("title", "无链接"), "feed1"))
    }

    private fun manifestJson(capabilities: List<String>): String = JSONObject()
        .put("schema", 1).put("id", "com.example.rss").put("name", "RSS")
        .put("version", "1.0.0").put("author", JSONObject().put("name", "QA"))
        .put("type", "rss").put("adult", false).put("minAppVersion", "1.6.50")
        .put("entry", "main.js")
        .put("permissions", JSONObject().put("http", JSONArray(listOf("example.com"))))
        .put("capabilities", JSONArray(capabilities)).toString()
}
