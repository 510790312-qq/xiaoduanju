package app.iduanju.tool

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolStoreTest {
    @Test
    fun clearingOnePluginDoesNotTouchAnother() {
        val store = ToolStore(InMemoryToolPrefs())
        store.recordOpen("plugin.a", "tool.one")
        store.recordOpen("plugin.b", "tool.two")
        store.setFavorite("plugin.a:tool.one", true)
        store.setFavorite("plugin.b:tool.two", true)

        store.clearPlugin("plugin.a")

        assertFalse(store.recent.contains("plugin.a:tool.one"))
        assertTrue(store.recent.contains("plugin.b:tool.two"))
        assertFalse(store.favorites.contains("plugin.a:tool.one"))
        assertTrue(store.favorites.contains("plugin.b:tool.two"))
    }

    @Test
    fun historyAndRecentCanBeClearedIndependently() {
        val backend = InMemoryToolPrefs()
        val store = ToolStore(backend)
        store.setFavorite("plugin.a:tool", true)
        store.recordOpen("plugin.a", "tool")
        store.recordResult("plugin.a", "tool", "结果", emptyMap(), emptySet())

        store.clearHistory()
        assertTrue(store.history.isEmpty())
        assertTrue(store.recent.isNotEmpty())
        assertTrue(store.favorites.isNotEmpty())
        store.clearRecent()
        assertTrue(store.recent.isEmpty())
        assertTrue(store.favorites.isNotEmpty())
        assertTrue(ToolStore(backend).history.isEmpty())
    }

    @Test
    fun persistsBoundedHistoryAndOnlyAllowedState() {
        val backend = InMemoryToolPrefs()
        val store = ToolStore(backend)
        repeat(105) { store.recordResult("plugin.a", "tool", "结果$it", mapOf("safe" to it, "secret" to "no"), setOf("safe")) }

        assertEquals(100, store.history.size)
        assertEquals("结果104", store.history.first().summary)
        assertEquals("104", store.stateFor("plugin.a", "tool")["safe"]?.toString())
        assertFalse(store.stateFor("plugin.a", "tool").containsKey("secret"))
        val reopened = ToolStore(backend)
        assertEquals(100, reopened.history.size)
        assertEquals("104", reopened.stateFor("plugin.a", "tool")["safe"]?.toString())
    }
}

class InMemoryToolPrefs : ToolPrefs {
    private var value = ""
    override fun read(): String = value
    override fun write(value: String) { this.value = value }
}
