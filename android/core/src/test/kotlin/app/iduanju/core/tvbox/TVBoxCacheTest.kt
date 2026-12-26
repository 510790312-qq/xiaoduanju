package app.iduanju.core.tvbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.file.Files

class TVBoxCacheTest {
    private fun cache(): TVBoxCache = TVBoxCache(Files.createTempDirectory("tvbox-cache").toFile())

    @Test fun clearRemovesMemoryAndDisk() {
        val c = cache()
        c.put("site1", "home", "old")
        assertEquals("old", c.get("site1", "home")?.text)
        c.clear("site1")
        assertNull(c.get("site1", "home"))
    }

    @Test fun loadStartedBeforeClearCannotWriteOldTextBack() {
        val c = cache()
        c.put("site1", "home", "old")
        // A load that began before the config refresh captured this generation.
        val generation = c.generation("site1")
        c.clear("site1")
        c.put("site1", "home", "pre-refresh content", generation)
        assertNull(c.get("site1", "home"))
        // Loads after the clear write normally.
        c.put("site1", "home", "new", c.generation("site1"))
        assertEquals("new", c.get("site1", "home")?.text)
    }

    @Test fun clearOnlyAffectsThatOwner() {
        val c = cache()
        c.put("site1", "home", "a")
        c.put("site2", "home", "b")
        c.clear("site1")
        assertNull(c.get("site1", "home"))
        assertEquals("b", c.get("site2", "home")?.text)
    }
}
