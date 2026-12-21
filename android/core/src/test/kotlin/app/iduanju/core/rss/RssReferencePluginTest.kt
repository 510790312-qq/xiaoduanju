package app.iduanju.core.rss

import app.iduanju.core.plugin.PluginBundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RssReferencePluginTest {
    @Test
    fun referenceManifestAndSharedFixtureAreValid() {
        val root = File("../../examples/plugins/rss-demo")
        val bundle = PluginBundle.parse(
            org.json.JSONObject()
                .put("manifest", org.json.JSONObject(File(root, "manifest.json").readText()))
                .put("files", org.json.JSONObject().put("main.js", File(root, "main.js").readText()))
                .toString(),
        )
        assertEquals(emptyList<String>(), bundle.manifest.problems())
        val fixture = org.json.JSONObject(File("../../shared/rss/articles.json").readText())
        val page = RssPlugin.normalizePage(
            org.json.JSONObject().put("items", fixture.getJSONArray("items")).put("hasMore", false),
            "",
        )
        assertTrue(page.items.isNotEmpty())
        assertTrue(page.items.all { it.feedId == "demo" })
        assertTrue(page.items.all { it.publishedAtMs > 0L })
    }
}
