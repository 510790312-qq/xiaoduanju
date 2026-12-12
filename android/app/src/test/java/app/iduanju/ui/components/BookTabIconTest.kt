package app.iduanju.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BookTabIconTest {

    @Test
    fun `page edge flips from the right page to the left around the spine`() {
        assertEquals(0.86f, bookFlipEdgeX(0f), 0.0001f)
        assertEquals(0.50f, bookFlipEdgeX(0.5f), 0.0001f)
        assertEquals(0.14f, bookFlipEdgeX(1f), 0.0001f)
        var prev = Float.MAX_VALUE
        for (i in 0..100) {
            val edge = bookFlipEdgeX(i / 100f)
            assertTrue("monotonic at $i", edge <= prev + 0.0001f)
            assertTrue("inside the book at $i", edge in 0.139f..0.861f)
            prev = edge
        }
        // 进度越界钳制，不把页翻出图标。
        assertEquals(bookFlipEdgeX(0f), bookFlipEdgeX(-2f), 0f)
        assertEquals(bookFlipEdgeX(1f), bookFlipEdgeX(5f), 0f)
    }

    @Test
    fun `lift peaks mid flip and rests at both ends`() {
        assertEquals(0f, bookFlipLift(0f), 0.0001f)
        assertEquals(1f, bookFlipLift(0.5f), 0.0001f)
        assertEquals(0f, bookFlipLift(1f), 0.0001f)
    }
}
