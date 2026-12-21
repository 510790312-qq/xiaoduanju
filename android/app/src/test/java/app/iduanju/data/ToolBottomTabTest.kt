package app.iduanju.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolBottomTabTest {
    @Test
    fun toolsAppearsAfterInstallAndPreservesForeignOrder() {
        val current = listOf("home", "comic", "profile")
        val saved = BottomTabPrefs.mergeOrderPreservingForeign(current, listOf("home", "tools", "profile"))
        assertEquals(listOf("home", "tools", "profile", "comic"), saved)
        val visible = BottomTabPrefs.orderedKeys(emptyList(), showMusic = false, showNovel = false, showRss = false, showTools = true)
        assertTrue(visible.contains("tools"))
        assertEquals("tools", BottomTabPrefs.routeForKey(BottomTabPrefs.KEY_TOOLS))
        assertFalse(BottomTabPrefs.orderedKeys(emptyList(), false, false).contains("tools"))
    }
}
