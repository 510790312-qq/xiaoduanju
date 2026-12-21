package app.iduanju.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RssBottomTabTest {
    @Test
    fun rssTabAppearsOnlyWithFeedsAndPreservesDesktopKeys() {
        val keys = BottomTabPrefs.orderedKeys(
            listOf("home", "comic", "profile"),
            showMusic = false,
            showNovel = false,
            showRss = true,
        )

        assertTrue(keys.contains(BottomTabPrefs.KEY_RSS))
        assertEquals("rss", BottomTabPrefs.routeForKey(BottomTabPrefs.KEY_RSS))
        assertEquals(BottomTabPrefs.KEY_RSS, BottomTabPrefs.keyForRoute("rss"))
        assertEquals("阅读", BottomTabPrefs.DEFAULT_LABELS[BottomTabPrefs.KEY_RSS])
        assertEquals(
            listOf("home", "rss", "profile", "comic"),
            BottomTabPrefs.mergeOrderPreservingForeign(listOf("home", "comic", "profile"), listOf("home", "rss", "profile")),
        )
        assertFalse(BottomTabPrefs.orderedKeys(emptyList(), showMusic = false, showNovel = false, showRss = false).contains("rss"))
    }

    @Test
    fun oldCallsAndSavedOrderRemainCompatible() {
        assertEquals(
            listOf("home", "discover", "profile"),
            BottomTabPrefs.orderedKeys(emptyList(), showMusic = false, showNovel = false),
        )
        assertEquals(
            listOf("profile", "rss", "home"),
            BottomTabPrefs.orderedKeys(
                listOf("profile", "rss", "home"),
                showMusic = false,
                showNovel = false,
                showRss = true,
            ).filter { it != "discover" },
        )
    }
}
