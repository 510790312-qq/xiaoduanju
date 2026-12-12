package app.iduanju.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class SlidingChipRowTest {
    @Test fun visibleOptionDoesNotFightManualScroll() {
        assertEquals(120, slidingChipScrollTarget(120, 400, 180, 80, 16, 600))
    }

    @Test fun optionPastRightEdgeScrollsJustEnough() {
        // Right edge 560, viewport 400, keep 16px clear of the fade.
        assertEquals(176, slidingChipScrollTarget(0, 400, 480, 80, 16, 600))
    }

    @Test fun optionBeforeLeftEdgeScrollsBack() {
        assertEquals(84, slidingChipScrollTarget(300, 400, 100, 80, 16, 600))
    }

    @Test fun partiallyVisibleOptionBecomesFullyVisible() {
        assertEquals(96, slidingChipScrollTarget(0, 400, 400, 80, 16, 600))
    }

    @Test fun targetsAreClampedToScrollableRange() {
        assertEquals(0, slidingChipScrollTarget(50, 400, 0, 80, 16, 600))
        assertEquals(200, slidingChipScrollTarget(0, 400, 700, 80, 16, 200))
        assertEquals(0, slidingChipScrollTarget(50, 400, 700, 80, 16, -1))
    }

    @Test fun optionWiderThanViewportAlignsItsStart() {
        assertEquals(184, slidingChipScrollTarget(0, 300, 200, 420, 16, 600))
    }

    @Test fun unmeasuredLayoutKeepsClampedCurrentOffset() {
        assertEquals(40, slidingChipScrollTarget(40, 0, 100, 80, 16, 600))
        assertEquals(600, slidingChipScrollTarget(900, 400, 100, 0, 16, 600))
    }
}
