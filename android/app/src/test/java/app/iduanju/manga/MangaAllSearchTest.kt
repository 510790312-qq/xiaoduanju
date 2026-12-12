package app.iduanju.manga

import app.iduanju.core.manga.MangaItem
import org.junit.Assert.assertEquals
import org.junit.Test

/** 漫画全部站搜索纯逻辑：匹配排序、跨站去重/防串源、占位与进度口径。 */
class MangaAllSearchTest {
    private fun item(source: String, id: String, title: String) = MangaItem(source, id, title, "")

    @Test fun rankExactPrefixContainsOther() {
        assertEquals(0, mangaSearchRank(" 一拳超人 ", "一拳超人"))
        assertEquals(1, mangaSearchRank("一拳超人 重制版", "一拳超人"))
        assertEquals(2, mangaSearchRank("重制一拳超人", "一拳超人"))
        assertEquals(3, mangaSearchRank("电锯人", "一拳超人"))
        assertEquals(0, mangaSearchRank("One Punch", "one punch"))
        assertEquals(3, mangaSearchRank("一拳超人", "  "))
    }

    @Test fun batchDropsForeignBlankAndDuplicateIds() {
        val seen = HashSet<String>()
        val batch = mangaAllSearchBatch(
            listOf(
                item("p.a", "1", "一拳超人"),
                item("p.a", "1", "一拳超人（重复）"),
                item("p.b", "9", "异源条目"),
                item("p.a", " ", "空 id"),
                item("p.a", "2", "电锯人"),
            ), "p.a", "一拳超人", seen,
        )
        assertEquals(listOf("p.a:1", "p.a:2"), batch.map { it.id })
    }

    @Test fun sameTitleDifferentSitesBothKept() {
        val seen = HashSet<String>()
        val a = mangaAllSearchBatch(listOf(item("p.a", "1", "一拳超人")), "p.a", "一拳超人", seen)
        val b = mangaAllSearchBatch(listOf(item("p.b", "1", "一拳超人")), "p.b", "一拳超人", seen)
        assertEquals(listOf("p.a:1", "p.b:1"), (a + b).map { it.id })
    }

    @Test fun batchSortsByMatchButStableWithinTier() {
        val seen = HashSet<String>()
        val batch = mangaAllSearchBatch(
            listOf(
                item("p.a", "x", "无关"),
                item("p.a", "c1", "前一拳"),
                item("p.a", "p1", "一拳超人 A"),
                item("p.a", "e", "一拳"),
                item("p.a", "p2", "一拳超人 B"),
            ), "p.a", "一拳", seen,
        )
        assertEquals(listOf("e", "p1", "p2", "c1", "x"), batch.map { it.mangaId })
    }

    @Test fun placeholderFollowsScope() {
        assertEquals("搜索 MangaDex", mangaSearchPlaceholder(false, "MangaDex", 2))
        assertEquals("搜索全部 2 个站", mangaSearchPlaceholder(true, "MangaDex", 2))
        assertEquals("搜索全部 1 个站", mangaSearchPlaceholder(true, "MangaDex", 1))
    }

    @Test fun progressReportsRealCounts() {
        assertEquals("已搜 1/2 个站 · 共 30 条", mangaAllSearchProgress(1, 2, 0, 30))
        assertEquals("已搜 2/2 个站 · 1 个失败 · 共 30 条", mangaAllSearchProgress(2, 2, 1, 30))
        assertEquals("已搜 0/3 个站 · 共 0 条", mangaAllSearchProgress(0, 3, 0, 0))
    }
}
