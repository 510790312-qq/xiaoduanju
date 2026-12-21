package app.iduanju.core.manga

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MangaZoomTest {

    @Test fun `clamp keeps scale within 1 to 3`() {
        assertEquals(1f, MangaZoom.clamp(0.5f))
        assertEquals(1f, MangaZoom.clamp(1f))
        assertEquals(2f, MangaZoom.clamp(2f))
        assertEquals(3f, MangaZoom.clamp(3f))
        assertEquals(3f, MangaZoom.clamp(5f))
    }

    @Test fun `pinch multiplies then clamps`() {
        assertEquals(2f, MangaZoom.applyPinch(1f, 2f))
        assertEquals(1.5f, MangaZoom.applyPinch(1.5f, 1f))
        // 1 × 0.5 would go below 1 → clamped to 1.
        assertEquals(1f, MangaZoom.applyPinch(1f, 0.5f))
        // 2 × 2 would go above 3 → clamped to 3.
        assertEquals(3f, MangaZoom.applyPinch(2f, 2f))
        assertEquals(1f, MangaZoom.applyPinch(3f, 0.2f))
    }

    @Test fun `double tap toggles between 1 and 2`() {
        assertEquals(2f, MangaZoom.doubleTapToggle(1f))
        assertEquals(1f, MangaZoom.doubleTapToggle(2f))
        // Any zoomed scale (even 3x) goes back to 1x, like iOS `scale > 1 ? 1 : 2`.
        assertEquals(1f, MangaZoom.doubleTapToggle(3f))
        assertEquals(1f, MangaZoom.doubleTapToggle(1.5f))
    }

    @Test fun `isZoomed uses the 1 01 threshold like iOS`() {
        assertFalse(MangaZoom.isZoomed(1f))
        assertFalse(MangaZoom.isZoomed(1.01f))
        assertTrue(MangaZoom.isZoomed(1.02f))
        assertTrue(MangaZoom.isZoomed(2f))
    }

    @Test fun `focal point stays put when zooming in`() {
        // Finger at screen x=200, scroll 100 → content x=300; 1x → 2x → content x=600,
        // so the new scroll must be 600 - 200 = 400.
        assertEquals(400, MangaZoom.keepFocalScroll(100, 200f, 1f, 2f, 1000))
        // Same scale → no movement.
        assertEquals(100, MangaZoom.keepFocalScroll(100, 200f, 2f, 2f, 1000))
    }

    @Test fun `focal scroll clamps to content bounds`() {
        // Target 400 but max scroll is only 250 → clamped to 250.
        assertEquals(250, MangaZoom.keepFocalScroll(100, 200f, 1f, 2f, 250))
        // Zooming out past the left edge → clamped to 0.
        assertEquals(0, MangaZoom.keepFocalScroll(0, 500f, 2f, 1f, 1000))
        // Negative max scroll (content narrower than viewport) → 0.
        assertEquals(0, MangaZoom.keepFocalScroll(50, 100f, 1f, 2f, -10))
    }

    @Test fun `focal scroll with invalid scales returns clamped current value`() {
        assertEquals(100, MangaZoom.keepFocalScroll(100, 200f, 0f, 2f, 1000))
        assertEquals(100, MangaZoom.keepFocalScroll(100, 200f, 1f, 0f, 1000))
    }
}
