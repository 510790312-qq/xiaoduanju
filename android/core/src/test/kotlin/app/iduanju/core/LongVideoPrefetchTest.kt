package app.iduanju.core

import app.iduanju.core.playback.HlsMedia
import app.iduanju.core.playback.LongVideoPrefetcher
import app.iduanju.core.playback.Mp4Chunks
import app.iduanju.core.playback.PrefetchPlanner
import app.iduanju.core.playback.PrefetchSettings
import app.iduanju.core.playback.PrefetchUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Port of the pure parts of iOS `STVTests/PrefetchTests.swift` (planner, start/status, HLS parse,
 * MP4 chunks) plus engine tests for [LongVideoPrefetcher] with a fake fetch. Live-network tests are
 * intentionally not ported: this machine cannot reach the upstream CDNs from a JVM test.
 */
class LongVideoPrefetchTest {

    private fun units(n: Int, dur: Double = 6.0) = (0 until n).map {
        PrefetchUnit(key = "k$it", url = "https://x/$it.ts", range = null, start = it * dur, duration = dur)
    }

    // ── PrefetchSettings ──────────────────────────────────────────────────────────────

    @Test fun settingsBudgetIsZeroForShortDrama() {
        assertEquals(0L, PrefetchSettings.budgetBytes(isLongVideo = false, megabytes = 128))
        assertEquals(128L * 1_048_576L, PrefetchSettings.budgetBytes(isLongVideo = true, megabytes = 128))
        assertEquals(0L, PrefetchSettings.budgetBytes(isLongVideo = true, megabytes = 0))
        assertEquals("关", PrefetchSettings.label(0))
        assertEquals("256MB", PrefetchSettings.label(256))
        assertEquals(128, PrefetchSettings.sanitize(999))
        assertEquals(256, PrefetchSettings.sanitize(256))
    }

    // ── PrefetchPlanner.next ──────────────────────────────────────────────────────────

    @Test fun plannerStopsAtBudgetAndRespectsConcurrency() {
        // 10 MB budget, 2 MB estimate → at most 5 units, but only 3 slots.
        assertEquals(
            listOf(0, 1, 2),
            PrefetchPlanner.next(start = 0, count = 100, sizes = emptyMap(), inFlight = emptySet(), budget = 10_000_000L, concurrency = 3, estimate = 2_000_000),
        )
        // 4 cached (8 MB ahead) + nothing in flight → one more unit fills the budget.
        val sizes = mapOf(0 to 2_000_000, 1 to 2_000_000, 2 to 2_000_000, 3 to 2_000_000)
        assertEquals(
            listOf(4),
            PrefetchPlanner.next(start = 0, count = 100, sizes = sizes, inFlight = emptySet(), budget = 10_000_000L, concurrency = 3, estimate = 2_000_000),
        )
        // Budget reached → nothing.
        assertEquals(
            emptyList<Int>(),
            PrefetchPlanner.next(start = 0, count = 100, sizes = sizes + (4 to 2_000_000), inFlight = emptySet(), budget = 10_000_000L, concurrency = 3, estimate = 2_000_000),
        )
        // In-flight downloads count toward the budget and the concurrency.
        assertEquals(
            listOf(2),
            PrefetchPlanner.next(start = 0, count = 100, sizes = emptyMap(), inFlight = setOf(0, 1), budget = 10_000_000L, concurrency = 3, estimate = 2_000_000),
        )
    }

    @Test fun plannerOnlyCountsBytesAheadOfPlayheadAndSkipsFailures() {
        val sizes = (0 until 10).associateWith { 1_000_000 }
        // After a seek to unit 50, the 10 MB behind the playhead do not count.
        assertEquals(
            listOf(50, 51, 52),
            PrefetchPlanner.next(start = 50, count = 100, sizes = sizes, inFlight = emptySet(), budget = 3_000_000L, concurrency = 3, estimate = 1_000_000),
        )
        assertEquals(
            listOf(50, 52, 53),
            PrefetchPlanner.next(start = 50, count = 100, sizes = emptyMap(), inFlight = emptySet(), budget = 3_000_000L, concurrency = 3, estimate = 1_000_000, skip = setOf(51)),
        )
        assertEquals(
            listOf(98, 99),
            PrefetchPlanner.next(start = 98, count = 100, sizes = emptyMap(), inFlight = emptySet(), budget = 50_000_000L, concurrency = 3, estimate = 1),
        )
        assertEquals(
            emptyList<Int>(),
            PrefetchPlanner.next(start = 0, count = 100, sizes = emptyMap(), inFlight = emptySet(), budget = 0L, concurrency = 3, estimate = 1),
        )
    }

    @Test fun startIndexAndStatus() {
        val u = units(10)
        assertEquals(0, PrefetchPlanner.startIndex(u, 0.0))
        assertEquals(2, PrefetchPlanner.startIndex(u, 13.0))
        assertEquals(9, PrefetchPlanner.startIndex(u, 999.0))
        val (bytes, until) = PrefetchPlanner.status(u, start = 2, sizes = mapOf(2 to 5, 3 to 5, 5 to 5, 0 to 100))
        assertEquals(15L, bytes)
        assertEquals(24.0, until, 0.0) // contiguous 2,3 → 4*6
    }

    // ── HlsMedia.parse ────────────────────────────────────────────────────────────────

    @Test fun hlsMediaParse() {
        val pl = """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXTINF:6.0,
            seg0.ts
            #EXTINF:5.5,
            https://cdn.example/seg1.ts?a=1
            #EXT-X-ENDLIST
        """.trimIndent()
        val u = HlsMedia.parse(pl, "https://h.example/v/index.m3u8")!!
        assertEquals(2, u.size)
        assertEquals("https://h.example/v/seg0.ts", u[0].url)
        assertEquals(6.0, u[1].start, 0.0)
        assertEquals("https://h.example/v/seg0.ts", u[0].key)
        assertNull(HlsMedia.parse("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nv.m3u8\n", "https://h/"))
    }

    @Test fun hlsMediaParseByteRange() {
        val pl = """
            #EXTM3U
            #EXTINF:6.0,
            #EXT-X-BYTERANGE:100@0
            seg.ts
            #EXTINF:6.0,
            #EXT-X-BYTERANGE:100
            seg.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val u = HlsMedia.parse(pl, "https://h.example/v/index.m3u8")!!
        assertEquals(0L..99L, u[0].range)
        assertEquals(100L..199L, u[1].range)
        assertTrue(u[0].key != u[1].key)
    }

    // ── Mp4Chunks ─────────────────────────────────────────────────────────────────────

    @Test fun mp4ChunksCovering() {
        // Same vector as iOS PrefetchTests.testRangeParsingAndChunks.
        assertEquals(1..2, Mp4Chunks.chunks(3_000_000L..5_000_000L, 2_097_152L))
        assertEquals(0..0, Mp4Chunks.chunks(0L..100L, 2_097_152L))
        assertEquals(0..1, Mp4Chunks.chunks(0L..2_097_152L, 2_097_152L))
    }

    @Test fun mp4UnitsCoverWholeFile() {
        val us = Mp4Chunks.units("https://h.example/f.mp4", totalBytes = 5_000_000L)
        assertEquals(3, us.size)
        assertEquals(0L..2_097_151L, us[0].range)
        assertEquals(2_097_152L..4_194_303L, us[1].range)
        assertEquals(4_194_304L..4_999_999L, us[2].range)
        assertEquals(0.0, us[0].start, 0.0)
        assertEquals(4_194_304.0, us[2].start, 0.0)
        assertTrue(Mp4Chunks.units("https://h.example/f.mp4", totalBytes = 0L).isEmpty())
    }

    // ── LongVideoPrefetcher engine (fake fetch) ───────────────────────────────────────

    private fun engine(
        budget: Long = 10_000_000L,
        fetch: suspend (PrefetchUnit, Map<String, String>) -> Int = { _, _ -> 2_000_000 },
        scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
        isLowStorage: () -> Boolean = { false },
        onLowStorage: () -> Unit = {},
    ) = LongVideoPrefetcher(
        budgetBytes = budget, headers = emptyMap(), scope = scope, fetch = fetch,
        isLowStorage = isLowStorage, onLowStorage = onLowStorage,
    )

    private fun waitUntil(timeoutMs: Long = 3_000L, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            if (System.currentTimeMillis() > end) throw AssertionError("condition not met in ${timeoutMs}ms")
            Thread.sleep(20)
        }
    }

    @Test fun engineFillsBudgetThenStops() = runBlocking {
        val p = engine()
        p.setUnits(units(100))
        // Budget 10 MB, each unit really 2 MB. The estimate is dynamic (iOS: average of known
        // sizes, 1.5 MB only before anything is known), so once units land the estimate becomes
        // 2 MB and exactly 5 units = 10 MB fill the budget — no overshoot. The budget is a
        // fill-until floor, same as the iOS live test asserting bytes >= budget.
        waitUntil { p.fetchedBytes >= 10_000_000 }
        assertEquals(10_000_000, p.fetchedBytes)
        val (bytes, until, total) = p.status()
        assertEquals(10_000_000L, bytes)
        assertEquals(30.0, until, 0.0) // 5 contiguous 6s units
        assertEquals(10_000_000, total)
        p.stop()
    }

    @Test fun engineSeekCancelsBehindPlayheadAndRefills() = runBlocking {
        val fetched = ArrayList<Int>()
        val p = engine(fetch = { u, _ ->
            delay(50)
            fetched.add(u.url.substringAfterLast("/").removeSuffix(".ts").toInt())
            1_000_000
        })
        p.setUnits(units(100))
        delay(120) // a few units in flight / done
        p.setPosition(300.0) // seek to unit 50
        waitUntil { p.status().first >= 3_000_000L }
        val (bytes, until, _) = p.status()
        assertTrue("bytes ahead after seek: $bytes", bytes >= 3_000_000L)
        assertTrue("contiguous until after seek: $until", until >= 318.0)
        assertTrue("no unit behind the seek was fetched after it: ${fetched.filter { it < 50 }}",
            fetched.none { it < 50 && it >= 10 })
        p.stop()
    }

    @Test fun engineSkipsUnitsFailingTwice() = runBlocking {
        val attempts = java.util.concurrent.ConcurrentHashMap<Int, Int>()
        val p = engine(fetch = { u, _ ->
            val i = u.url.substringAfterLast("/").removeSuffix(".ts").toInt()
            attempts.merge(i, 1, Int::plus)
            if (i == 0) throw java.io.IOException("dead CDN node")
            1_000_000
        })
        p.setUnits(units(10))
        // Wait for both the fill and the second failure: unit 3 can land while unit 0's
        // retry is still in flight, so only waiting on fetchedBytes would be racy.
        waitUntil { p.fetchedBytes >= 3_000_000 && attempts[0] == 2 }
        // Unit 0 failed twice and is skipped; units 1..3 filled the budget instead.
        assertEquals(2, attempts[0])
        assertTrue(p.fetchedBytes >= 3_000_000)
        p.stop()
    }

    @Test fun enginePauseCancelsAndResumeRefills() = runBlocking {
        var started = 0
        val p = engine(fetch = { _, _ ->
            started++
            delay(200)
            1_000_000
        })
        p.setUnits(units(100))
        delay(50)
        p.setPaused(true)
        delay(300)
        val atPause = p.fetchedBytes
        p.setPaused(false)
        waitUntil { p.fetchedBytes > atPause }
        assertTrue(started > 0)
        p.stop()
    }

    @Test fun engineLowStorageStopsPrefetch() = runBlocking {
        var purged = false
        val p = engine(isLowStorage = { true }, onLowStorage = { purged = true })
        p.setUnits(units(100))
        delay(200)
        assertEquals(0, p.fetchedBytes)
        assertTrue(p.lowStorage)
        assertTrue(purged)
        p.stop()
    }

    @Test fun engineZeroBudgetFetchesNothing() = runBlocking {
        var calls = 0
        val p = engine(budget = 0L, fetch = { _, _ -> calls++; 1_000_000 })
        p.setUnits(units(100))
        delay(200)
        assertEquals(0, calls)
        assertEquals(0, p.fetchedBytes)
        p.stop()
    }
}
