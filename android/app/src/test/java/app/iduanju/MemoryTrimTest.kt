package app.iduanju

import android.content.ComponentCallbacks2
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryTrimTest {
    @Test
    fun clearsWhenUiHiddenOrMemoryTight() {
        assertTrue(MemoryTrim.shouldClearImageMemoryCache(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN))
        assertTrue(MemoryTrim.shouldClearImageMemoryCache(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW))
        assertTrue(MemoryTrim.shouldClearImageMemoryCache(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL))
        assertTrue(MemoryTrim.shouldClearImageMemoryCache(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND))
        assertTrue(MemoryTrim.shouldClearImageMemoryCache(ComponentCallbacks2.TRIM_MEMORY_COMPLETE))
    }

    @Test
    fun keepsCacheWhileVisibleAndComfortable() {
        assertFalse(MemoryTrim.shouldClearImageMemoryCache(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE))
        assertFalse(MemoryTrim.shouldClearImageMemoryCache(0))
    }
}
