package app.iduanju.core

import app.iduanju.core.novel.NovelImport
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test

class NovelImportTest {
    @Test fun decodesBomAndSplitsHeadings() {
        val raw = "\uFEFF书名\n\n第一章 雨夜\n正文\n\n第二章 渡口\n结尾".toByteArray(Charsets.UTF_8)
        val parsed = NovelImport.parse(raw, "雾港.txt")
        assertEquals("雾港", parsed.title)
        assertEquals(listOf("第一章 雨夜", "第二章 渡口"), parsed.chapters.map { it.title })
        assertEquals(parsed.text.length, parsed.chapters.last().end)
    }

    @Test fun noHeadingTextIsChunked() {
        val parsed = NovelImport.parse("a\n".repeat(5000).toByteArray(), "plain.txt")
        assertTrue(parsed.chapters.size > 1)
        assertEquals(parsed.text.length, parsed.chapters.last().end)
    }

    @Test fun decodesGB18030AndUTF16BOM() {
        val text = "第一章 雾港\n正文"
        val gb = NovelImport.parse(text.toByteArray(Charset.forName("GB18030")), "gb.txt")
        val utf16 = NovelImport.parse(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE), "wide.txt")
        assertEquals(text, gb.text)
        assertEquals(gb.text, utf16.text)
        assertEquals(gb.chapters, utf16.chapters)
    }

    // MARK: EPUB (U8) — minimal EPUB built in-test with java.util.zip.

    @Test fun parsesEpubTitleAuthorAndChaptersInSpineOrder() {
        val parsed = NovelImport.parse(buildEpub(), "雾港夜航.epub")
        assertEquals("雾港夜航", parsed.title)
        assertEquals("林晚", parsed.author)
        // Zip order is ch2-then-ch1; spine order (ch1, ch2) must win.
        assertEquals(listOf("第一章 雨夜", "第二章 渡口"), parsed.chapters.map { it.title })
        assertEquals(parsed.text.length, parsed.chapters.last().end)
        assertEquals(0, parsed.chapters.first().start)
        assertTrue(parsed.text.contains("雨落雾港，灯火未熄。"))
        assertTrue(parsed.text.contains("第二段 带 实体—…"))
        assertTrue(parsed.text.contains("渡口的雾比雨更重。"))
        // Tags are stripped, paragraphs preserved.
        assertFalse(parsed.text.contains("<"))
        assertFalse(parsed.text.contains("h1"))
        // Each chapter slice starts with its title (iOS EPUB.parse chunk rule).
        parsed.chapters.forEach { c ->
            assertTrue(parsed.text.substring(c.start, c.end).startsWith(c.title))
        }
    }

    @Test fun extractsEpubCover() {
        val parsed = NovelImport.parse(buildEpub(), "雾港夜航.epub")
        val cover = parsed.cover
        assertNotNull(cover)
        assertTrue(cover!!.size >= 3 && cover[0] == 0xFF.toByte() && cover[1] == 0xD8.toByte() && cover[2] == 0xFF.toByte())
    }

    @Test fun epubWithoutCoverHasNullCover() {
        val parsed = NovelImport.parse(buildEpub(includeCover = false), "雾港夜航.epub")
        assertEquals("雾港夜航", parsed.title)
        assertNull(parsed.cover)
    }

    @Test fun rejectsEpubOver50MB() {
        try {
            NovelImport.parse(ByteArray(NovelImport.EPUB_MAX_BYTES + 1), "big.epub")
            fail("Expected IllegalArgumentException for oversize EPUB")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("50 MB"))
        }
    }

    @Test fun rejectsEpubWithoutContainerXml() {
        val bytes = zipOf(listOf(
            "mimetype" to "application/epub+zip".toByteArray(Charsets.UTF_8),
            "OEBPS/content.opf" to opfXml().toByteArray(Charsets.UTF_8),
        ))
        try {
            NovelImport.parse(bytes, "nocontainer.epub")
            fail("Expected IllegalArgumentException for missing container.xml")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("缺少 container.xml"))
        }
    }

    @Test fun rejectsCorruptEpub() {
        try {
            NovelImport.parse("this is not a zip file".toByteArray(Charsets.UTF_8), "broken.epub")
            fail("Expected IllegalArgumentException for non-ZIP EPUB")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("不是 ZIP 文件"))
        }
    }

    @Test fun rejectsEpubWithNoBodyText() {
        val bytes = zipOf(listOf(
            "mimetype" to "application/epub+zip".toByteArray(Charsets.UTF_8),
            "META-INF/container.xml" to containerXml().toByteArray(Charsets.UTF_8),
            "OEBPS/content.opf" to opfXml().toByteArray(Charsets.UTF_8),
            "OEBPS/ch1.xhtml" to "<html><body><p>   </p></body></html>".toByteArray(Charsets.UTF_8),
            "OEBPS/ch2.xhtml" to "<html><body></body></html>".toByteArray(Charsets.UTF_8),
        ))
        try {
            NovelImport.parse(bytes, "empty.epub")
            fail("Expected IllegalArgumentException for EPUB with no body text")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("没有正文"))
        }
    }

    private fun containerXml(): String =
        """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
</container>"""

    private fun opfXml(): String =
        """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" unique-identifier="bookid" version="2.0">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:title>雾港夜航</dc:title>
    <dc:creator>林晚</dc:creator>
    <dc:identifier id="bookid">urn:uuid:test-epub</dc:identifier>
    <meta name="cover" content="cover-img"/>
  </metadata>
  <manifest>
    <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
    <item id="ch2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
    <item id="cover-img" href="cover.jpg" media-type="image/jpeg"/>
  </manifest>
  <spine><itemref idref="ch1"/><itemref idref="ch2"/></spine>
</package>"""

    /** Zip entries deliberately in ch2-first order so spine order (not zip order) is asserted. */
    private fun buildEpub(includeCover: Boolean = true): ByteArray {
        val entries = mutableListOf<Pair<String, ByteArray>>(
            "mimetype" to "application/epub+zip".toByteArray(Charsets.UTF_8),
            "META-INF/container.xml" to containerXml().toByteArray(Charsets.UTF_8),
            "OEBPS/content.opf" to opfXml().toByteArray(Charsets.UTF_8),
            "OEBPS/ch2.xhtml" to """<html><head><title>第二章 渡口</title></head><body>
                <h1>第二章 渡口</h1><p>渡口的雾比雨更重。</p></body></html>""".toByteArray(Charsets.UTF_8),
            "OEBPS/ch1.xhtml" to """<html><head><title>第一章 雨夜</title></head><body>
                <h1>第一章 雨夜</h1><p>雨落雾港，灯火未熄。</p><p>第二段&nbsp;带&nbsp;实体&mdash;&hellip;</p></body></html>""".toByteArray(Charsets.UTF_8),
        )
        if (includeCover) {
            entries += "OEBPS/cover.jpg" to byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3)
        }
        return zipOf(entries)
    }

    private fun zipOf(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }
}
