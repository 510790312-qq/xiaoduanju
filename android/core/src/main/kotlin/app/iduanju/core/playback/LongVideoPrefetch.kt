package app.iduanju.core.playback

import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Byte-budget pre-buffering for long-video sources — Android port of iOS `STV/Playback/Prefetch.swift`.
 *
 * iOS serves prefetched bytes to AVPlayer through its loopback proxy (`LocalHLSProxy`); Android has no
 * proxy, so the equivalent serving path is ExoPlayer's own disk cache: the app-side driver fills a
 * dedicated `SimpleCache` (`LongVideoCache`, 2 GB LRU) with `CacheWriter`, and the player reads long
 * videos through that same cache. The pure scheduling layer below (playlist parsing, budget planning,
 * per-stream pump) is a 1:1 port of the iOS logic and is JVM-testable.
 *
 * Scope decision (U17): long video only, budget kept separate from `playbackCacheMB`. Long video =
 * a single long stream (plugin `type: "video"` and other non-short-drama sources); short dramas
 * (Hongguo / Huangguo / `shortdrama` plugins) get a budget of 0 and keep the existing next-episode
 * warm-up + `MediaHeadCache`. The two budgets must not share one pool: `playbackCacheMB` bounds the
 * player's episode cache (short dramas are tens of MB each), while the long-video budget bounds
 * forward prefetch inside one stream that can itself be gigabytes — sharing one pool would let a
 * long video evict every short-drama head cache, or vice versa.
 *
 * Intentional platform adaptations (not gaps):
 * - iOS `PrefetchStore` (file LRU under `stv-prefetch/`) is replaced by Media3 `SimpleCache` +
 *   `LeastRecentlyUsedCacheEvictor` with the same 2 GB cap and LRU-by-access semantics; the
 *   `PrefetchStore.key` FNV-1a scheme is unnecessary because the cache is keyed by URI.
 * - iOS `SegmentFeed` (streaming a partially-downloaded segment to the proxy) is omitted: units are
 *   only served complete, and ExoPlayer reads a partially cached span by continuing from upstream.
 * - iOS purges the whole prefetch cache when free space drops below 1 GB; Android only stops
 *   prefetching (the LRU evictor already bounds growth) and never deletes cache files under a
 *   running player.
 */
object PrefetchSettings {
    /** Same options as iOS `BufferSettings.options`. 0 = off. */
    val OPTIONS = listOf(0, 128, 256, 500, 1000)
    /** Same key as iOS `BufferSettings.key`, so the setting means the same thing on both ends. */
    const val KEY = "stv.buffer.longVideoMB"
    /** Long-video sources default to 128 MB to keep radio / thermal draw moderate (iOS). */
    const val DEFAULT_MB = 128
    /** Total on-disk cap across streams (LRU), iOS `cacheCap`. */
    const val CACHE_CAP_BYTES = 2L * 1_073_741_824L
    /** Free-space floor below which prefetching stops, iOS `lowStorage`. */
    const val LOW_STORAGE_BYTES = 1_073_741_824L
    /** Max concurrent unit downloads, iOS `concurrency`. */
    const val CONCURRENCY = 2
    /** Fixed byte chunk for MP4 progressive streams, iOS `mp4Chunk`. */
    const val MP4_CHUNK_BYTES = 2L * 1_048_576L
    /** Fallback size estimate for a unit not yet seen, iOS `Prefetcher` default. */
    const val DEFAULT_ESTIMATE_BYTES = 1_500_000

    /** Bytes of forward prefetch for a source; short dramas get 0 (iOS `budget(for:)`). */
    fun budgetBytes(isLongVideo: Boolean, megabytes: Int): Long =
        if (!isLongVideo) 0L else (megabytes.coerceIn(0, 1000)) * 1_048_576L

    fun label(mb: Int): String = if (mb == 0) "关" else "${mb}MB"

    /** Unknown / out-of-range stored values fall back to the default, like iOS's `?? 128`. */
    fun sanitize(megabytes: Int): Int = if (megabytes in OPTIONS) megabytes else DEFAULT_MB
}

/** One prefetchable unit: an HLS media segment, or a fixed-size byte chunk of an MP4. */
data class PrefetchUnit(
    val key: String,
    val url: String,
    /** Byte range for MP4 chunks (inclusive); null for whole HLS segments. */
    val range: LongRange?,
    val start: Double,
    val duration: Double,
)

object HlsMedia {
    /**
     * Media-playlist segments (absolute URLs) with start times; null for a master playlist.
     * Port of iOS `HLSMedia.parse`, including `#EXT-X-BYTERANGE` handling.
     */
    fun parse(text: String, base: String): List<PrefetchUnit>? {
        val baseUri = runCatching { URI(base) }.getOrNull()
        val out = ArrayList<PrefetchUnit>()
        var pending: Double? = null
        var t = 0.0
        var byteRange: Pair<Long, Long?>? = null
        val lastEnd = HashMap<String, Long>()
        for (raw in text.split('\n')) {
            val line = raw.trim()
            when {
                line.uppercase().startsWith("#EXTINF:") -> {
                    val d = line.drop(8).substringBefore(",").trim().toDoubleOrNull() ?: 0.0
                    pending = if (d.isFinite()) d else 0.0
                }
                line.uppercase().startsWith("#EXT-X-BYTERANGE:") -> {
                    val p = line.drop(17).split("@")
                    val len = p.firstOrNull()?.toLongOrNull()
                    if (len != null && len > 0) byteRange = len to (if (p.size > 1) p[1].toLongOrNull() else null)
                }
                line.isNotEmpty() && !line.startsWith("#") && pending != null -> {
                    val d = pending!!
                    val u = runCatching {
                        val uri = URI(line)
                        if (uri.isAbsolute) uri.toString()
                        else baseUri?.resolve(uri)?.toString() ?: line
                    }.getOrNull() ?: line
                    var range: LongRange? = null
                    val br = byteRange
                    if (br != null) {
                        val off = br.second ?: lastEnd[u] ?: 0L
                        if (off >= 0 && br.first <= Long.MAX_VALUE - off) {
                            range = off..(off + br.first - 1)
                            lastEnd[u] = off + br.first
                        }
                    }
                    out.add(PrefetchUnit(key = u + (range?.let { "#${it.first}-${it.last}" } ?: ""), url = u, range = range, start = t, duration = d))
                    t += d
                    pending = null
                    byteRange = null
                }
            }
        }
        return out.ifEmpty { null }
    }
}

/** Chunk indices covering a byte range, port of iOS `LocalHLSProxy.chunks(covering:chunk:)`. */
object Mp4Chunks {
    fun chunks(covering: LongRange, chunk: Long): IntRange {
        require(chunk > 0) { "chunk must be > 0" }
        return (covering.first / chunk).toInt()..(covering.last / chunk).toInt()
    }

    /** Fixed-size chunk units for a progressive MP4 of [totalBytes]; start/duration use a byte axis. */
    fun units(url: String, totalBytes: Long, chunk: Long = PrefetchSettings.MP4_CHUNK_BYTES): List<PrefetchUnit> {
        if (totalBytes <= 0) return emptyList()
        val out = ArrayList<PrefetchUnit>()
        var off = 0L
        while (off < totalBytes) {
            val end = minOf(off + chunk, totalBytes) - 1
            val range = off..end
            out.add(PrefetchUnit(key = "$url#${range.first}-${range.last}", url = url, range = range, start = off.toDouble(), duration = (end - off + 1).toDouble()))
            off = end + 1
        }
        return out
    }
}

/** Pure scheduling: which units to fetch next so the bytes *ahead of the playhead* reach the budget. */
object PrefetchPlanner {
    fun startIndex(units: List<PrefetchUnit>, time: Double): Int {
        if (units.isEmpty()) return 0
        val i = units.indexOfLast { it.start <= time + 0.001 }
        return if (i >= 0) i else 0
    }

    /**
     * - sizes: bytes of units already cached (by index). inFlight: indices being downloaded.
     * - estimate: expected bytes for a unit not yet seen (average of known sizes, or a default).
     * Port of iOS `PrefetchPlanner.next`.
     */
    fun next(
        start: Int, count: Int, sizes: Map<Int, Int>, inFlight: Set<Int>,
        budget: Long, concurrency: Int, estimate: Int, skip: Set<Int> = emptySet(),
    ): List<Int> {
        if (budget <= 0 || start >= count) return emptyList()
        var ahead = sizes.filterKeys { it >= start }.values.sum().toLong()
        ahead += inFlight.count { it >= start } * maxOf(1, estimate).toLong()
        var slots = concurrency - inFlight.size
        val picks = ArrayList<Int>()
        var i = start
        while (i < count && slots > 0 && ahead < budget) {
            if (!sizes.containsKey(i) && !inFlight.contains(i) && !skip.contains(i)) {
                picks.add(i); slots -= 1; ahead += maxOf(1, estimate).toLong()
            }
            i += 1
        }
        return picks
    }

    /** Bytes cached at/after [start], and the playback time reached by the contiguous cached run. */
    fun status(units: List<PrefetchUnit>, start: Int, sizes: Map<Int, Int>): Pair<Long, Double> {
        val bytes = sizes.filterKeys { it >= start }.values.sum().toLong()
        var until = if (start in units.indices) units[start].start else 0.0
        var i = start
        while (i in units.indices && sizes.containsKey(i)) {
            until = units[i].start + units[i].duration
            i += 1
        }
        return bytes to until
    }
}

/**
 * Per-stream prefetcher. Units are set when the player learns the media playlist (HLS) or the MP4
 * length; `position` follows the playhead (seek → restart from the new unit).
 *
 * [fetch] downloads one unit and returns its byte count (or throws); the app-side implementation
 * writes through ExoPlayer's `CacheWriter` into the long-video `SimpleCache`, so the player reads
 * prefetched units from disk. Units that failed twice are skipped (no hot retry loop on a dead CDN
 * node), mirroring iOS `Prefetcher`.
 */
class LongVideoPrefetcher(
    val budgetBytes: Long,
    val headers: Map<String, String>,
    val scope: CoroutineScope,
    val fetch: suspend (unit: PrefetchUnit, headers: Map<String, String>) -> Int,
    val isLowStorage: () -> Boolean = { false },
    val onLowStorage: () -> Unit = {},
    val concurrency: Int = PrefetchSettings.CONCURRENCY,
    val defaultEstimateBytes: Int = PrefetchSettings.DEFAULT_ESTIMATE_BYTES,
) {
    private val lock = Any()
    private var units: List<PrefetchUnit> = emptyList()
    private var index: Map<String, Int> = emptyMap()
    private var sizes: MutableMap<Int, Int> = HashMap()
    private var inFlight: MutableMap<Int, Job> = HashMap()
    private var start = 0
    private var stopped = false
    private var paused = false
    private var failures: MutableMap<Int, Int> = HashMap()
    @Volatile var lowStorage = false
        private set

    val fetchedBytes: Int
        get() = synchronized(lock) { sizes.values.sum() }

    fun setUnits(new: List<PrefetchUnit>) {
        synchronized(lock) {
            if (new.map { it.key } != units.map { it.key }) {
                inFlight.values.forEach { it.cancel() }
                inFlight.clear()
                units = new
                index = new.mapIndexed { i, u -> u.key to i }.toMap()
                sizes = HashMap()
            }
        }
        pump()
    }

    fun setPosition(seconds: Double) {
        val changed: Boolean
        synchronized(lock) {
            val s = PrefetchPlanner.startIndex(units, seconds)
            changed = s != start
            start = s
            if (changed) { // seek: drop downloads that are now behind the playhead
                val it = inFlight.entries.iterator()
                while (it.hasNext()) {
                    val (i, job) = it.next()
                    if (i < s) {
                        job.cancel()
                        it.remove()
                    }
                }
            }
        }
        pump()
    }

    fun setPaused(value: Boolean) {
        synchronized(lock) {
            if (paused == value) return
            paused = value
            if (value) {
                inFlight.values.forEach { it.cancel() }
                inFlight.clear()
                return
            }
        }
        pump()
    }

    fun stop() {
        synchronized(lock) {
            stopped = true
            inFlight.values.forEach { it.cancel() }
            inFlight.clear()
        }
    }

    /** Cached bytes for a unit key (serving path); records size if it was fetched elsewhere. */
    fun noteCached(key: String, bytes: Int) {
        synchronized(lock) {
            val i = index[key] ?: return
            sizes[i] = bytes
        }
    }

    fun status(): Triple<Long, Double, Int> {
        synchronized(lock) {
            val (bytes, until) = PrefetchPlanner.status(units, start, sizes)
            return Triple(bytes, until, sizes.values.sum())
        }
    }

    private fun pump() {
        val picks: List<Int>
        val snapshot: List<PrefetchUnit>
        synchronized(lock) {
            if (stopped || paused || budgetBytes <= 0 || units.isEmpty()) return
            if (isLowStorage()) {
                lowStorage = true
                onLowStorage()
                return
            }
            val known = sizes.values
            val estimate = if (known.isEmpty()) defaultEstimateBytes else known.sum() / known.size
            picks = PrefetchPlanner.next(
                start = start, count = units.size, sizes = sizes, inFlight = inFlight.keys.toSet(),
                budget = budgetBytes, concurrency = concurrency, estimate = estimate,
                skip = failures.filterValues { it >= 2 }.keys,
            )
            snapshot = units
            for (i in picks) {
                val u = snapshot[i]
                inFlight[i] = scope.launch {
                    var ok = false
                    try {
                        val n = fetch(u, headers)
                        synchronized(lock) { sizes[i] = n }
                        ok = true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Failure counted in finish(); no hot retry loop.
                    } finally {
                        finish(i, ok)
                    }
                }
            }
        }
    }

    private fun recordFailure(i: Int, ok: Boolean, cancelled: Boolean) {
        synchronized(lock) {
            inFlight.remove(i)
            if (!ok && !cancelled) failures[i] = (failures[i] ?: 0) + 1
        }
    }

    private fun finish(i: Int, ok: Boolean) {
        val cancelled: Boolean
        synchronized(lock) {
            cancelled = inFlight[i]?.isCancelled ?: true
        }
        recordFailure(i, ok, cancelled)
        pump()
    }
}
