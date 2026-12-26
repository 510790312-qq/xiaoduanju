package app.iduanju.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class CollapsibleChipRowTest {
    // widths 60 each, spacing 8: 60+8+60+8+60 = 196 fits 200, a fourth (264) does not.
    private val widths = listOf(60, 60, 60, 60, 60, 60)

    @Test fun firstRowIsLongestFittingPrefix() {
        assertEquals(listOf(0, 1, 2), collapsibleChipFirstRow(widths, 200, 8, 0))
    }

    @Test fun everythingFitsShowsAll() {
        assertEquals(listOf(0, 1, 2, 3, 4, 5), collapsibleChipFirstRow(widths, 400, 8, 4))
    }

    @Test fun selectedPastFoldIsPromotedIntoLastSlot() {
        assertEquals(listOf(0, 1, 5), collapsibleChipFirstRow(widths, 200, 8, 5))
    }

    @Test fun wideSelectedDropsTrailingPrefixUntilItFits() {
        // Selected 140 wide: 60+8+140 = 208 > 200, so no prefix chip can stay beside it.
        assertEquals(listOf(3), collapsibleChipFirstRow(listOf(60, 60, 60, 140), 200, 8, 3))
        // A 100-wide selected keeps the first chip: 60+8+100 = 168 fits.
        assertEquals(listOf(0, 3), collapsibleChipFirstRow(listOf(60, 60, 60, 100), 200, 8, 3))
    }

    @Test fun emptyAndSingleChip() {
        assertEquals(emptyList<Int>(), collapsibleChipFirstRow(emptyList(), 200, 8, 0))
        assertEquals(listOf(0), collapsibleChipFirstRow(listOf(300), 200, 8, 0))
    }
}
