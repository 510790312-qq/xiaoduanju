package app.iduanju.core

import app.iduanju.core.novel.LocalNovelLibrary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LocalNovelLibraryTest {
    @Test
    fun `importing multiple txt books preserves all books without overwriting`() {
        val root = Files.createTempDirectory("local-novel-multi").toFile()
        val lib = LocalNovelLibrary(root)

        val first = lib.import("第一章 初入江湖\n内容一\n第二章 风起\n内容二".toByteArray(), "江湖行.txt", nowMs = 1000L)
        val second = lib.import("第一章 星海\n宇宙正文\n第二章 远航\n远航正文".toByteArray(), "星海漫游.txt", nowMs = 2000L)

        val books = lib.list()
        assertEquals(2, books.size)
        assertEquals(listOf("星海漫游", "江湖行"), books.map { it.title })
        assertNotEquals(first.entry.id, second.entry.id)

        val reloadedFirst = lib.load(first.entry.id)
        val reloadedSecond = lib.load(second.entry.id)
        assertNotNull(reloadedFirst)
        assertNotNull(reloadedSecond)
        assertTrue(reloadedFirst!!.text.contains("内容一"))
        assertTrue(reloadedSecond!!.text.contains("宇宙正文"))
    }

    @Test
    fun `reimporting same txt book preserves id and addedAt without duplication`() {
        val root = Files.createTempDirectory("local-novel-dedup").toFile()
        val lib = LocalNovelLibrary(root)
        val bytes = "第一章 开始\n正文内容".toByteArray()

        val first = lib.import(bytes, "测试.txt", nowMs = 1000L)
        val second = lib.import(bytes, "测试.txt", nowMs = 5000L)

        assertEquals(first.entry.id, second.entry.id)
        assertEquals(1000L, second.entry.addedAt)
        assertEquals(1, lib.list().size)
    }

    @Test
    fun `migrates legacy single novel-local txt and deletes legacy file`() {
        val dir = Files.createTempDirectory("local-novel-migrate").toFile()
        val legacy = File(dir, "novel-local.txt")
        legacy.writeText("第一章 旧书\n旧书内容\n第二章 续章\n续章内容")
        val lib = LocalNovelLibrary(File(dir, "local-novels"))

        val migrated = lib.migrateLegacy(legacy, "旧书名", "作者甲", nowMs = 3000L)

        assertNotNull(migrated)
        assertEquals("旧书名", migrated!!.title)
        assertEquals("作者甲", migrated.author)
        assertEquals(2, migrated.chapters.size)
        assertFalse(legacy.exists())
        assertEquals(1, lib.list().size)
    }

    @Test
    fun `removing one local book leaves others intact`() {
        val root = Files.createTempDirectory("local-novel-remove").toFile()
        val lib = LocalNovelLibrary(root)
        val a = lib.import("第一章 A\nAAA".toByteArray(), "书A.txt", nowMs = 1000L)
        val b = lib.import("第一章 B\nBBB".toByteArray(), "书B.txt", nowMs = 2000L)

        assertTrue(lib.remove(a.entry.id))
        assertNull(lib.load(a.entry.id))
        val remaining = lib.list()
        assertEquals(1, remaining.size)
        assertEquals(b.entry.id, remaining.single().id)
    }

    @Test
    fun `importing an epub stores author chapters format and cover on disk`() {
        val root = Files.createTempDirectory("local-novel-epub").toFile()
        val lib = LocalNovelLibrary(root)

        val loaded = lib.import(buildEpub(), "雾港夜航.epub", nowMs = 1000L)

        assertEquals("雾港夜航", loaded.entry.title)
        assertEquals("林晚", loaded.entry.author)
        assertEquals("EPUB", loaded.entry.format)
        assertEquals(listOf("第一章 雨夜", "第二章 渡口"), loaded.entry.chapters.map { it.title })
        assertTrue(loaded.text.contains("雨落雾港，灯火未熄。"))
        assertTrue(loaded.entry.coverPath.isNotBlank())
        assertTrue(File(loaded.entry.coverPath).isFile)
        assertEquals("cover.jpg", File(loaded.entry.coverPath).name)

        // Survives a fresh library instance reading the same root (meta.json round-trip).
        val reloaded = LocalNovelLibrary(root).list()
        assertEquals(1, reloaded.size)
        assertEquals("EPUB", reloaded.single().format)
        assertEquals(loaded.entry.coverPath, reloaded.single().coverPath)
        assertTrue(LocalNovelLibrary(root).load(loaded.entry.id)!!.text.contains("渡口的雾比雨更重。"))
    }

    private fun buildEpub(): ByteArray {
        val container = """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
</container>"""
        val opf = """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" unique-identifier="bookid" version="2.0">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:title>雾港夜航</dc:title>
    <dc:creator>林晚</dc:creator>
    <meta name="cover" content="cover-img"/>
  </metadata>
  <manifest>
    <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
    <item id="ch2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
    <item id="cover-img" href="cover.jpg" media-type="image/jpeg"/>
  </manifest>
  <spine><itemref idref="ch1"/><itemref idref="ch2"/></spine>
</package>"""
        val out = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(out).use { zip ->
            for ((name, bytes) in listOf(
                "mimetype" to "application/epub+zip".toByteArray(Charsets.UTF_8),
                "META-INF/container.xml" to container.toByteArray(Charsets.UTF_8),
                "OEBPS/content.opf" to opf.toByteArray(Charsets.UTF_8),
                "OEBPS/ch1.xhtml" to "<html><body><h1>第一章 雨夜</h1><p>雨落雾港，灯火未熄。</p></body></html>".toByteArray(Charsets.UTF_8),
                "OEBPS/ch2.xhtml" to "<html><body><h1>第二章 渡口</h1><p>渡口的雾比雨更重。</p></body></html>".toByteArray(Charsets.UTF_8),
                "OEBPS/cover.jpg" to byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3),
            )) {
                zip.putNextEntry(java.util.zip.ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun `resolveProgress restores per-book chapter and offset instead of resetting to chapter zero`() {
        val byBook = LocalNovelLibrary.SavedPos(chapter = 4, offset = 320, updatedAt = 2000L)
        val byTitle = LocalNovelLibrary.SavedPos(chapter = 2, offset = 50, updatedAt = 3000L)

        // Per-book record wins over title fallback even if another homonym book was read later.
        assertEquals(
            4 to 320,
            LocalNovelLibrary.resolveProgress(
                byBookId = byBook,
                byTitle = byTitle,
                byLegacy = null,
                lastChapter = 0,
                chapterCount = 10,
                bookAddedAt = 1000L,
            ),
        )

        // Newly imported homonym book does not inherit an older book's title progress.
        assertNull(
            LocalNovelLibrary.resolveProgress(
                byBookId = null,
                byTitle = LocalNovelLibrary.SavedPos(chapter = 5, offset = 100, updatedAt = 1500L),
                byLegacy = null,
                lastChapter = -1,
                chapterCount = 10,
                bookAddedAt = 5000L,
            ),
        )

        // Migrated or synced title progress newer than addedAt is restored and clamped cleanly.
        assertEquals(
            9 to 0,
            LocalNovelLibrary.resolveProgress(
                byBookId = null,
                byTitle = LocalNovelLibrary.SavedPos(chapter = 20, offset = 180, updatedAt = 6000L),
                byLegacy = null,
                lastChapter = -1,
                chapterCount = 10,
                bookAddedAt = 5000L,
            ),
        )
    }
}
