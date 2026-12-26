package app.iduanju.core.tvbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ListRepairTest {
    private fun item(title: String, cover: String = "", id: String = "https://site.example/play/abc") =
        VodItem("u", id, title, cover, "")

    @Test fun pathNamesWithoutCoversAreBroken() {
        assertTrue(ListRepair.broken(item("/play/ch51q4u8h")))
        assertTrue(ListRepair.broken(item("https://site.example/play/abc")))
        assertFalse(ListRepair.broken(item("神奇四侠2")))
        assertFalse(ListRepair.broken(item("/play/abc", cover = "https://img.example/a.jpg")))
        assertFalse(ListRepair.broken(item("/play/abc", id = "12345")))
        // only a mostly-broken page is repaired
        assertTrue(ListRepair.needsRepair(listOf(item("/play/a"), item("/play/b"), item("正常"))))
        assertFalse(ListRepair.needsRepair(listOf(item("/play/a"), item("正常"), item("也正常"))))
        assertFalse(ListRepair.needsRepair(emptyList()))
    }

    @Test fun ogTagsGiveTitleAndCover() {
        val html = """<html><head><title>神奇四侠2 - 第1集 -4k影视</title>
            <meta property="og:title" content="神奇四侠2 - 第1集" />
            <meta property="og:image" content="https://img.example/a.jpg?x=1&amp;y=2" /></head></html>"""
        val (title, cover) = ListRepair.fromHtml(html, "https://site.example/play/abc")
        assertEquals("神奇四侠2", title)
        assertEquals("https://img.example/a.jpg?x=1&y=2", cover)
        // reversed attribute order and a relative cover
        val (t2, c2) = ListRepair.fromHtml(
            """<meta content="/poster.jpg" property="og:image"><meta content="片名" name="twitter:title">""",
            "https://site.example/play/abc",
        )
        assertEquals("片名", t2)
        assertEquals("https://site.example/poster.jpg", c2)
        assertEquals("" to "", ListRepair.fromHtml("<html></html>", "https://site.example/"))
    }
}
