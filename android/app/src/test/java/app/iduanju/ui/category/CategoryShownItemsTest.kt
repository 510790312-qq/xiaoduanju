package app.iduanju.ui.category

import app.iduanju.core.hongguo.HGSeries
import org.junit.Assert.assertEquals
import org.junit.Test

class CategoryShownItemsTest {
    @Test fun duplicateSeriesIdsCannotCollideLazyKeys() {
        val shown = categoryShownItems(listOf(
            HGSeries(seriesId = "a", title = "甲"),
            HGSeries(seriesId = "b", title = "乙"),
            HGSeries(seriesId = "a", title = "甲重复"),
            HGSeries(seriesId = "", title = "无 id"),
            HGSeries(seriesId = "", title = "无 id 2"),
        ))
        assertEquals(listOf("a", "b", ""), shown.map { it.seriesId })
        assertEquals("甲", shown[0].title)
    }

    @Test fun snapshotIsIndependentOfLaterMutation() {
        val items = mutableListOf(HGSeries(seriesId = "a"), HGSeries(seriesId = "b"))
        val shown = categoryShownItems(items)
        items.clear()
        // count/key/内容同源：结果被清空重加载时旧快照仍自洽，不会越界。
        assertEquals(2, shown.size)
    }
}
