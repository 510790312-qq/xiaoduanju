package app.iduanju.core

import app.iduanju.core.manga.*
import org.junit.Assert.*
import org.junit.Test

/** U10 manga offline download: pure state machine + paths, ported from iOS `MangaStore.swift:200-267`. */
class MangaOfflineTest {
    private val item = MangaItem("baozi", "yirenzhixia-dongmantang", "一人之下", "")
    private val chapter = MangaChapter("0_0", "第1话", 0)
    private val key = "baozi:yirenzhixia-dongmantang#0_0"

    @Test fun keyFormatMatchesIos() {
        assertEquals(key, MangaOffline.key(item, chapter))
    }

    @Test fun safeComponentKeepsLettersAndCjk() {
        assertEquals("abc-1_2", MangaOffline.safeComponent("abc-1_2"))
        assertEquals("a_b_c", MangaOffline.safeComponent("a/b:c"))
        assertEquals("一人之下", MangaOffline.safeComponent("一人之下"))
        assertEquals("a_b", MangaOffline.safeComponent("a b"))
    }

    @Test fun relativeDirMatchesIosLayout() {
        assertEquals(
            "Manga/baozi/yirenzhixia-dongmantang/0_0",
            MangaOffline.relativeDir(item, chapter),
        )
        val weird = MangaItem("p.demo", "a/b", "t", "")
        assertEquals("Manga/p.demo/a_b/c_1", MangaOffline.relativeDir(weird, MangaChapter("c/1", "t", 0)))
    }

    @Test fun fileNameRulesMatchIos() {
        assertEquals("0000.jpg", MangaOffline.fileName(0, "idjimg://demo/eyJ1IjoiaHR0cHM6Ly94In0"))
        assertEquals("0001.png", MangaOffline.fileName(1, "https://cdn.example.com/p/2.png"))
        assertEquals("0002.webp", MangaOffline.fileName(2, "https://cdn.example.com/p/3.webp?token=abc"))
        assertEquals("0003.jpg", MangaOffline.fileName(3, "https://cdn.example.com/p/4.JPG"))
        assertEquals("0004.jpg", MangaOffline.fileName(4, "https://cdn.example.com/img.php?id=5"))
        assertEquals("0005.jpg", MangaOffline.fileName(5, "https://cdn.example.com/p/6"))
        assertEquals("0012.gif", MangaOffline.fileName(12, "https://cdn.example.com/p/13.gif"))
        assertEquals("0100.jpeg", MangaOffline.fileName(100, "https://cdn.example.com/p/101.jpeg"))
    }

    @Test fun startGuardsDoneAndRunning() {
        val (started, launch) = MangaOffline.start(emptyMap(), item, chapter)
        assertTrue(launch)
        assertEquals(MangaOfflineState.RUNNING, started[key]?.state)
        // Second start while running: no new job.
        assertFalse(MangaOffline.start(started, item, chapter).second)
        // Start when done: no new job.
        val done = MangaOffline.complete(started, key)
        assertFalse(MangaOffline.start(done, item, chapter).second)
        // Start after failure: allowed (retry, iOS failed state re-downloads).
        val failed = MangaOffline.fail(started, key, "boom")
        assertTrue(MangaOffline.start(failed, item, chapter).second)
    }

    @Test fun downloadFlowPagesThenDone() {
        var records = MangaOffline.start(emptyMap(), item, chapter).first
        records = MangaOffline.noteTotal(records, key, 3)
        assertEquals(3, records[key]?.total)
        records = MangaOffline.notePage(records, key, "0000.jpg")
        records = MangaOffline.notePage(records, key, "0001.png")
        assertEquals(listOf("0000.jpg", "0001.png"), records[key]?.files)
        assertEquals(MangaOfflineState.RUNNING, records[key]?.state)
        records = MangaOffline.complete(records, key)
        assertEquals(MangaOfflineState.DONE, records[key]?.state)
        assertNull(records[key]?.error)
        assertEquals(listOf("0000.jpg", "0001.png"), MangaOffline.localFiles(records[key]))
    }

    @Test fun localFilesOnlyWhenDone() {
        val running = MangaOffline.start(emptyMap(), item, chapter).first
        assertNull(MangaOffline.localFiles(running[key]))
        val withFiles = MangaOffline.notePage(running, key, "0000.jpg")
        assertNull(MangaOffline.localFiles(withFiles[key]))
        val failed = MangaOffline.fail(withFiles, key, "net")
        assertNull(MangaOffline.localFiles(failed[key]))
        assertNull(MangaOffline.localFiles(null))
    }

    @Test fun failKeepsFilesAndError() {
        var records = MangaOffline.start(emptyMap(), item, chapter).first
        records = MangaOffline.notePage(records, key, "0000.jpg")
        records = MangaOffline.fail(records, key, "HTTP 404")
        assertEquals(MangaOfflineState.FAILED, records[key]?.state)
        assertEquals("HTTP 404", records[key]?.error)
        assertEquals(listOf("0000.jpg"), records[key]?.files)
    }

    @Test fun cancelDropsRecordLikeIosCancellation() {
        val records = MangaOffline.start(emptyMap(), item, chapter).first
        assertTrue(MangaOffline.cancel(records, key).isEmpty())
    }

    @Test fun deleteDropsRecord() {
        val records = MangaOffline.complete(MangaOffline.start(emptyMap(), item, chapter).first, key)
        assertTrue(MangaOffline.delete(records, key).isEmpty())
    }

    @Test fun restartTurnsRunningIntoFailedInterrupted() {
        var records = MangaOffline.start(emptyMap(), item, chapter).first
        val other = MangaChapter("0_1", "第2话", 1)
        records = MangaOffline.start(records, item, other).first
        records = MangaOffline.complete(records, MangaOffline.key(item, other))
        val restored = MangaOffline.restoreAfterRestart(records)
        assertEquals(MangaOfflineState.FAILED, restored[key]?.state)
        assertEquals("已中断", restored[key]?.error)
        assertEquals(MangaOfflineState.DONE, restored[MangaOffline.key(item, other)]?.state)
    }

    @Test fun encodeDecodeRoundTrip() {
        var records = MangaOffline.start(emptyMap(), item, chapter).first
        records = MangaOffline.noteTotal(records, key, 2)
        records = MangaOffline.notePage(records, key, "0000.jpg")
        records = MangaOffline.fail(records, key, "断网了")
        val decoded = MangaOffline.decode(MangaOffline.encode(records))
        assertEquals(records, decoded)
        assertEquals("断网了", decoded[key]?.error)
        assertEquals("一人之下", decoded[key]?.item?.title)
        assertTrue(MangaOffline.decode(null).isEmpty())
        assertTrue(MangaOffline.decode("").isEmpty())
        assertTrue(MangaOffline.decode("not json").isEmpty())
    }

    @Test fun unknownKeysAreNoOps() {
        val records = MangaOffline.start(emptyMap(), item, chapter).first
        assertSame(records, MangaOffline.noteTotal(records, "nope", 5))
        assertSame(records, MangaOffline.complete(records, "nope"))
    }
}
