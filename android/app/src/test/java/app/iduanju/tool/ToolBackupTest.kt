package app.iduanju.tool

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolBackupTest {
    @Test
    fun favoritesOrderAndRemovalSurviveRoundTrip() {
        val source = ToolStore(InMemoryToolPrefs())
        source.recordOpen("plugin.a", "one")
        source.recordOpen("plugin.a", "two")
        source.setFavorite("plugin.a:one", true)
        val backup = ToolBackup(source).exportJson()

        val target = ToolStore(InMemoryToolPrefs())
        ToolBackup(target).importJson(backup)
        assertTrue(target.favorites.contains("plugin.a:one"))
        assertEquals("plugin.a:two", target.recent.first())

        val removed = ToolPortableItem("plugin.a:one", favorite = false, rank = 1, updatedAtMs = System.currentTimeMillis() + 1000)
        ToolBackup(target).importJson(backup.put("items", org.json.JSONArray().put(removed.toJson())))
        assertFalse(target.favorites.contains("plugin.a:one"))
    }

    @Test
    fun portableItemsDoNotContainHistoryInputOrSecrets() {
        val store = ToolStore(InMemoryToolPrefs())
        store.recordResult("plugin.a", "one", "敏感结果", mapOf("token" to "secret"), setOf("token"))
        store.recordOpen("plugin.a", "one")
        val text = ToolBackup(store).exportJson().toString()
        assertFalse(text.contains("敏感结果"))
        assertFalse(text.contains("secret"))
    }
}
