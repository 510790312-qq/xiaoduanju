package app.iduanju.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import app.iduanju.MainActivity
import app.iduanju.R
import app.iduanju.core.cms.MacCMS
import app.iduanju.ui.player.CENC_SCHEME
import app.iduanju.ui.player.CencStore
import app.iduanju.ui.player.MediaKind
import app.iduanju.ui.player.Playable
import app.iduanju.ui.player.PlayerHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Player video download: current episode → MP4 in the public Downloads/X短剧 folder.
 *
 * - Direct MP4 links download as-is (Range resume after pause).
 * - HLS: segments download (AES-128 decrypted, image disguise stripped, request headers/cookies
 *   carried over), then TS segments are remuxed to MP4 with MediaMuxer (no re-encode), or
 *   fMP4/CMAF segments are concatenated behind their init segment.
 * - Local decrypted files (CENC cache) are copied; a still-decrypting episode is awaited.
 * - Anything that cannot become an honest MP4 (DASH/RTSP/live/SAMPLE-AES/MKV/FLV, unsupported
 *   codecs) fails with a stage message instead of pretending to succeed.
 *
 * Playback is untouched: the download only reads the already-resolved [Playable].
 */

enum class VideoDownloadState { QUEUED, DOWNLOADING, PAUSED, REMUXING, SUCCESS, FAILED }

enum class VideoSourceType { HTTP, LOCAL_FILE, LOCAL_PLAYLIST, CENC }

data class VideoDownloadTask(
    val id: String,
    val title: String,
    val episodeLabel: String,
    val fileName: String,
    val state: VideoDownloadState = VideoDownloadState.QUEUED,
    val progress: Float = 0f,
    val downloadedBytes: Long = 0,
    val totalBytes: Long = 0,
    /** Current stage text while running ("下载分片 12/80", "转封装 MP4…"). */
    val stage: String = "",
    val error: String = "",
    val note: String = "",
    val savedUri: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    // Source (persisted so pause/resume and process restarts can continue).
    internal val sourceType: VideoSourceType = VideoSourceType.HTTP,
    internal val source: String = "",
    internal val formatHint: String = "",
    internal val headers: Map<String, String> = emptyMap(),
    internal val lan: Boolean = true,
    internal val widthHint: Int = 0,
    internal val heightHint: Int = 0,
)

private class DownloadPaused : Exception()
private class DownloadCancelled : Exception()
private class DownloadFailed(message: String) : Exception(message)

object VideoDownloadManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var appCtx: Context? = null
    private var worker: Job? = null
    private val cancelled = java.util.Collections.synchronizedSet(HashSet<String>())
    private val _tasks = MutableStateFlow<List<VideoDownloadTask>>(emptyList())
    val tasks: StateFlow<List<VideoDownloadTask>> = _tasks
    @Volatile private var lastPersistMs = 0L
    @Volatile private var lastNotifyMs = 0L

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("video_downloads", Context.MODE_PRIVATE)

    fun init(ctx: Context) {
        if (appCtx != null) { pump(); return }
        appCtx = ctx.applicationContext
        val raw = prefs(ctx).getString("tasks", "[]").orEmpty()
        _tasks.value = runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val state = runCatching { VideoDownloadState.valueOf(o.optString("state")) }
                        .getOrDefault(VideoDownloadState.FAILED)
                    val headers = runCatching {
                        val h = JSONObject(o.optString("headers", "{}"))
                        h.keys().asSequence().associateWith { h.optString(it) }
                    }.getOrDefault(emptyMap())
                    add(
                        VideoDownloadTask(
                            id = o.optString("id"), title = o.optString("title"),
                            episodeLabel = o.optString("episode"), fileName = o.optString("file"),
                            // Interrupted work waits for an explicit resume; queued work continues.
                            state = if (state == VideoDownloadState.DOWNLOADING || state == VideoDownloadState.REMUXING)
                                VideoDownloadState.PAUSED else state,
                            progress = o.optDouble("progress", 0.0).toFloat(),
                            downloadedBytes = o.optLong("done"), totalBytes = o.optLong("total"),
                            stage = o.optString("stage"), error = o.optString("error"),
                            note = o.optString("note"), savedUri = o.optString("saved"),
                            createdAt = o.optLong("created"),
                            sourceType = runCatching { VideoSourceType.valueOf(o.optString("sourceType")) }
                                .getOrDefault(VideoSourceType.HTTP),
                            source = o.optString("source"), formatHint = o.optString("format"),
                            headers = headers, lan = o.optBoolean("lan", true),
                            widthHint = o.optInt("width"), heightHint = o.optInt("height"),
                        ),
                    )
                }
            }.sortedByDescending { it.createdAt }
        }.getOrDefault(emptyList())
        pump()
    }

    private fun persist(force: Boolean = false) {
        val ctx = appCtx ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastPersistMs < 2_000) return
        lastPersistMs = now
        val arr = JSONArray()
        _tasks.value.forEach { t ->
            arr.put(
                JSONObject()
                    .put("id", t.id).put("title", t.title).put("episode", t.episodeLabel)
                    .put("file", t.fileName).put("state", t.state.name)
                    .put("progress", t.progress.toDouble()).put("done", t.downloadedBytes)
                    .put("total", t.totalBytes).put("stage", t.stage).put("error", t.error)
                    .put("note", t.note).put("saved", t.savedUri).put("created", t.createdAt)
                    .put("sourceType", t.sourceType.name).put("source", t.source)
                    .put("format", t.formatHint)
                    .put("headers", JSONObject(t.headers).toString()).put("lan", t.lan)
                    .put("width", t.widthHint).put("height", t.heightHint),
            )
        }
        prefs(ctx).edit().putString("tasks", arr.toString()).apply()
    }

    private fun update(id: String, forcePersist: Boolean = false, f: (VideoDownloadTask) -> VideoDownloadTask) {
        _tasks.value = _tasks.value.map { if (it.id == id) f(it) else it }
        persist(forcePersist)
    }

    private fun task(id: String): VideoDownloadTask? = _tasks.value.firstOrNull { it.id == id }

    /**
     * Queues the episode currently resolved by the player. Returns the message to show the user;
     * unsupported sources are rejected here with the reason, never queued to fail silently.
     */
    fun enqueue(
        ctx: Context,
        title: String,
        episodeLabel: String,
        playable: Playable?,
        live: Boolean,
        widthHint: Int = 0,
        heightHint: Int = 0,
    ): String {
        init(ctx)
        if (live) return "直播不支持下载"
        val p = playable ?: return "视频还在加载，稍后再下载"
        val uri = p.uri
        val (sourceType, formatHint) = when {
            uri.startsWith("$CENC_SCHEME://") -> VideoSourceType.CENC to "MP4"
            uri.startsWith("/") && p.hls -> VideoSourceType.LOCAL_PLAYLIST to "HLS"
            uri.startsWith("/") -> {
                val ext = uri.substringAfterLast('.', "").lowercase()
                if (ext !in setOf("mp4", "m4v", "mov")) return "本地缓存是 ${ext.uppercase()} 格式，暂不支持转 MP4 下载"
                VideoSourceType.LOCAL_FILE to "MP4"
            }
            uri.startsWith("http://") || uri.startsWith("https://") -> {
                when (p.kind) {
                    MediaKind.Hls -> VideoSourceType.HTTP to "HLS"
                    MediaKind.Dash -> return "该源是 DASH 流，暂不支持下载为 MP4"
                    MediaKind.Ss -> return "该源是 SmoothStreaming 流，暂不支持下载为 MP4"
                    MediaKind.Rtsp -> return "该源是 RTSP 流，暂不支持下载为 MP4"
                    else -> {
                        val classified = classifyByUrl(uri)
                        when (classified?.first) {
                            DownloadFormat.UNSUPPORTED ->
                                return "该源是 ${classified.second.uppercase()} 格式，暂不支持转 MP4 下载"
                            DownloadFormat.HLS -> VideoSourceType.HTTP to "HLS"
                            DownloadFormat.TS -> VideoSourceType.HTTP to "TS"
                            DownloadFormat.MP4 -> VideoSourceType.HTTP to "MP4"
                            null -> VideoSourceType.HTTP to ""
                        }
                    }
                }
            }
            else -> return "该播放地址暂不支持下载"
        }
        val existing = _tasks.value.firstOrNull {
            it.title == title && it.episodeLabel == episodeLabel && it.state != VideoDownloadState.FAILED
        }
        if (existing != null) return when (existing.state) {
            VideoDownloadState.SUCCESS -> "这一集已下载，在 Downloads/X短剧 里"
            VideoDownloadState.PAUSED -> "这一集已在下载列表中（已暂停，可继续）"
            else -> "这一集已在下载队列中"
        }
        val task = VideoDownloadTask(
            id = "vd${System.currentTimeMillis()}",
            title = title, episodeLabel = episodeLabel,
            fileName = downloadFileStem(title, episodeLabel) + ".mp4",
            sourceType = sourceType, source = uri, formatHint = formatHint,
            headers = p.headers, lan = p.lan,
            widthHint = widthHint, heightHint = heightHint,
        )
        _tasks.value = listOf(task) + _tasks.value
        persist(force = true)
        pump()
        return "已加入下载队列，保存到 Downloads/X短剧"
    }

    fun pause(id: String) {
        val t = task(id) ?: return
        if (t.state == VideoDownloadState.DOWNLOADING || t.state == VideoDownloadState.QUEUED ||
            t.state == VideoDownloadState.REMUXING
        ) {
            update(id, forcePersist = true) { it.copy(state = VideoDownloadState.PAUSED, stage = "已暂停") }
            notifyProgress(force = true)
        }
    }

    fun resume(id: String) {
        val t = task(id) ?: return
        if (t.state == VideoDownloadState.PAUSED || t.state == VideoDownloadState.FAILED) {
            update(id, forcePersist = true) { it.copy(state = VideoDownloadState.QUEUED, error = "", stage = "排队中") }
            pump()
        }
    }

    fun cancel(id: String) {
        val t = task(id) ?: return
        cancelled += id
        _tasks.value = _tasks.value.filterNot { it.id == id }
        persist(force = true)
        scope.launch { runCatching { workDir(id).deleteRecursively() } }
        if (t.savedUri.isNotEmpty()) scope.launch { deleteSaved(t.savedUri) }
        notifyProgress(force = true)
    }

    /** Deletes the record; a finished file in Downloads/X短剧 is deleted too. */
    fun delete(id: String) = cancel(id)

    private fun workDir(id: String): File =
        File(File(appCtx!!.filesDir, "video-downloads"), id).apply { mkdirs() }

    private fun pump() {
        if (worker?.isActive == true) return
        worker = scope.launch {
            while (true) {
                val next = _tasks.value.filter { it.state == VideoDownloadState.QUEUED }
                    .minByOrNull { it.createdAt } ?: break
                runTask(next.id)
            }
            stopService()
        }
    }

    private fun checkPoint(id: String) {
        if (id in cancelled) throw DownloadCancelled()
        val t = task(id) ?: throw DownloadCancelled()
        if (t.state == VideoDownloadState.PAUSED) throw DownloadPaused()
    }

    private fun progress(id: String, stage: String, done: Long, total: Long, fraction: Float? = null) {
        update(id) {
            it.copy(
                stage = stage, downloadedBytes = done, totalBytes = total,
                progress = (fraction ?: if (total > 0) done.toFloat() / total else it.progress)
                    .coerceIn(0f, 1f),
            )
        }
        notifyProgress()
    }

    private suspend fun runTask(id: String) {
        val start = task(id) ?: return
        startService()
        update(id, forcePersist = true) {
            it.copy(state = VideoDownloadState.DOWNLOADING, error = "", stage = "准备下载…")
        }
        notifyProgress(force = true)
        try {
            val out = execute(start)
            checkPoint(id)
            val saved = publish(start, out)
            update(id, forcePersist = true) {
                it.copy(
                    state = VideoDownloadState.SUCCESS, progress = 1f, stage = "已保存到 Downloads/X短剧",
                    fileName = saved.first, savedUri = saved.second,
                    downloadedBytes = out.length(), totalBytes = out.length(), error = "",
                )
            }
            runCatching { workDir(id).deleteRecursively() }
            notifyFinished(task(id)!!, success = true)
        } catch (e: DownloadPaused) {
            // State already PAUSED; temp files stay for resume.
            notifyProgress(force = true)
        } catch (e: DownloadCancelled) {
            runCatching { workDir(id).deleteRecursively() }
            cancelled -= id
        } catch (e: Exception) {
            if (id in cancelled) {
                runCatching { workDir(id).deleteRecursively() }
                cancelled -= id
                return
            }
            val message = (e as? DownloadFailed)?.message
                ?: "下载失败：${e.message ?: e.javaClass.simpleName}"
            update(id, forcePersist = true) {
                it.copy(state = VideoDownloadState.FAILED, stage = "下载失败", error = message)
            }
            task(id)?.let { notifyFinished(it, success = false) }
        }
    }

    // ── execution ────────────────────────────────────────────────────────────────────────────────

    /** Runs the download and returns the finished MP4 in the task work dir. */
    private fun execute(task: VideoDownloadTask): File {
        val dir = workDir(task.id)
        return when (task.sourceType) {
            VideoSourceType.LOCAL_FILE -> {
                val src = File(task.source)
                if (!src.isFile || src.length() <= 0) throw DownloadFailed("本地缓存文件不存在，请重新播放后再下载")
                copyWithProgress(task, src, File(dir, "out.mp4"), "复制本地缓存…")
            }
            VideoSourceType.CENC -> {
                val cencId = task.source.removePrefix("$CENC_SCHEME://")
                val file = CencStore.get(cencId)
                    ?: throw DownloadFailed("播放缓存已释放，请重新播放后再下载")
                file.prefetch(Long.MAX_VALUE)
                while (!file.complete) {
                    checkPoint(task.id)
                    if (file.isFailed || file.isClosed)
                        throw DownloadFailed("解密缓存下载失败，请重新播放后再下载")
                    progress(task.id, "下载并解密中…", file.target.length(), 0, fraction = 0f)
                    Thread.sleep(500)
                    file.prefetch(Long.MAX_VALUE) // episode switches relax other files; keep this one going
                }
                if (file.target.length() <= 0) throw DownloadFailed("解密缓存文件为空，请重新播放后再下载")
                copyWithProgress(task, file.target, File(dir, "out.mp4"), "复制已解密文件…")
            }
            VideoSourceType.LOCAL_PLAYLIST -> {
                val playlist = File(task.source)
                if (!playlist.isFile) throw DownloadFailed("播放列表缓存不存在，请重新播放后再下载")
                val base = Uri.fromFile(playlist).toString()
                downloadHls(task, dir, playlist.readText(Charsets.UTF_8), base)
            }
            VideoSourceType.HTTP -> when (task.formatHint) {
                "HLS" -> downloadHls(task, dir, fetchPlaylist(task, task.source), task.source)
                "TS" -> remuxTsFiles(task, dir, listOf(downloadDirect(task, dir, expectTs = true)), null)
                else -> downloadDirectOrDetect(task, dir)
            }
        }
    }

    private fun copyWithProgress(task: VideoDownloadTask, src: File, dest: File, stage: String): File {
        val total = src.length()
        var done = 0L
        src.inputStream().use { input ->
            dest.outputStream().use { output ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    checkPoint(task.id)
                    val read = input.read(buf)
                    if (read < 0) break
                    output.write(buf, 0, read)
                    done += read
                    progress(task.id, stage, done, total)
                }
            }
        }
        return dest
    }

    // ── HTTP ─────────────────────────────────────────────────────────────────────────────────────

    private fun httpClient(task: VideoDownloadTask, url: String) =
        PlayerHttp.client(task.lan, url).newBuilder()
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .build()

    private fun request(task: VideoDownloadTask, url: String, range: String? = null): Request {
        val headers = PlayerHttp.safe(task.headers)
        return Request.Builder().url(url).apply {
            if (headers.keys.none { it.equals("user-agent", true) }) header("User-Agent", MacCMS.UA)
            headers.forEach { (k, v) -> header(k, v) }
            if (range != null) header("Range", range)
        }.build()
    }

    private fun fetchPlaylist(task: VideoDownloadTask, url: String): String {
        checkPoint(task.id)
        if (url.startsWith("file://") || url.startsWith("/")) {
            val path = if (url.startsWith("file://")) Uri.parse(url).path.orEmpty() else url
            val f = File(path)
            if (!f.isFile) throw DownloadFailed("播放列表文件不存在")
            return f.readText(Charsets.UTF_8)
        }
        try {
            httpClient(task, url).newCall(request(task, url)).execute().use { resp ->
                if (!resp.isSuccessful) throw DownloadFailed("播放列表下载失败：HTTP ${resp.code}")
                return PlayerHttp.playlist(resp)
            }
        } catch (e: DownloadFailed) {
            throw e
        } catch (e: IOException) {
            throw DownloadFailed("播放列表下载失败：${e.message ?: "网络错误"}")
        }
    }

    /** Downloads one HLS segment (or key/init) fully into memory; segments are capped at 96 MB. */
    private fun fetchBytes(
        task: VideoDownloadTask,
        url: String,
        byteRange: HlsByteRange?,
        what: String,
    ): ByteArray {
        if (url.startsWith("file://") || url.startsWith("/")) {
            val path = if (url.startsWith("file://")) Uri.parse(url).path.orEmpty() else url
            val f = File(path)
            if (!f.isFile) throw DownloadFailed("$what 不存在（本地文件）")
            val bytes = f.readBytes()
            return sliceRange(bytes, byteRange, what)
        }
        var lastError: Exception? = null
        repeat(3) { attempt ->
            checkPoint(task.id)
            try {
                val range = byteRange?.let { "bytes=${it.offset}-${it.offset + it.length - 1}" }
                httpClient(task, url).newCall(request(task, url, range)).execute().use { resp ->
                    when {
                        resp.isSuccessful -> {
                            val body = resp.body ?: throw DownloadFailed("$what 响应为空")
                            val bytes = readCapped(task, body.byteStream(), 96L shl 20, what)
                            return if (byteRange != null && resp.code == 200 && bytes.size.toLong() > byteRange.length)
                                sliceRange(bytes, byteRange, what) else bytes
                        }
                        resp.code == 403 || resp.code == 404 || resp.code == 410 ->
                            throw DownloadFailed(
                                "$what 下载失败：HTTP ${resp.code}" +
                                    if (resp.code == 403) "（链接可能已过期，重新进入播放后再下载）" else "",
                            )
                        else -> lastError = IOException("HTTP ${resp.code}")
                    }
                }
            } catch (e: DownloadFailed) {
                throw e
            } catch (e: DownloadPaused) {
                throw e
            } catch (e: DownloadCancelled) {
                throw e
            } catch (e: IOException) {
                lastError = e
            }
            if (attempt < 2) Thread.sleep(800L * (attempt + 1))
        }
        throw DownloadFailed("$what 下载失败：${lastError?.message ?: "网络错误"}")
    }

    private fun sliceRange(bytes: ByteArray, range: HlsByteRange?, what: String): ByteArray {
        if (range == null) return bytes
        if (range.offset >= bytes.size) throw DownloadFailed("$what 字节范围超出文件大小")
        val end = minOf(bytes.size.toLong(), range.offset + range.length)
        return bytes.copyOfRange(range.offset.toInt(), end.toInt())
    }

    private fun readCapped(task: VideoDownloadTask, input: java.io.InputStream, cap: Long, what: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(128 * 1024)
        while (true) {
            checkPoint(task.id)
            val read = input.read(buf)
            if (read < 0) break
            out.write(buf, 0, read)
            if (out.size() > cap) throw DownloadFailed("$what 过大（超过 ${cap shr 20} MB），暂不支持")
        }
        return out.toByteArray()
    }

    // ── direct file (MP4 / TS / unknown) ─────────────────────────────────────────────────────────

    /** Unknown progressive address: download, sniffing the first bytes to route HLS/TS/unsupported. */
    private fun downloadDirectOrDetect(task: VideoDownloadTask, dir: File): File {
        val part = File(dir, "direct.part")
        val head = ByteArray(8192)
        var headLen = 0
        downloadDirectTo(task, part) { firstChunk ->
            if (headLen == 0) {
                headLen = minOf(head.size, firstChunk.size)
                firstChunk.copyInto(head, 0, 0, headLen)
                when (val sniffed = sniffFormat(undisguiseSegment(head.copyOf(headLen)))) {
                    else -> when (sniffed?.first) {
                        DownloadFormat.HLS -> throw DetectHls()
                        DownloadFormat.UNSUPPORTED ->
                            throw DownloadFailed("该源是 ${sniffed.second.uppercase()} 格式，暂不支持转 MP4 下载")
                        else -> Unit
                    }
                }
            }
        }.let { file ->
            val bytes = file.inputStream().use { it.readNBytesCompat(8192) }
            return when (sniffFormat(undisguiseSegment(bytes))?.first) {
                DownloadFormat.TS -> remuxTsFiles(task, dir, listOf(file), null)
                DownloadFormat.HLS -> {
                    file.delete()
                    downloadHls(task, dir, fetchPlaylist(task, task.source), task.source)
                }
                DownloadFormat.UNSUPPORTED -> {
                    val label = sniffFormat(undisguiseSegment(bytes))?.second ?: ""
                    throw DownloadFailed("该源是 ${label.uppercase()} 格式，暂不支持转 MP4 下载")
                }
                else -> finishDirectMp4(task, dir, file)
            }
        }
    }

    private class DetectHls : Exception()

    private fun downloadDirect(task: VideoDownloadTask, dir: File, expectTs: Boolean): File {
        val part = File(dir, "direct.part")
        return try {
            downloadDirectTo(task, part) { }
        } catch (e: DetectHls) {
            throw DownloadFailed("该源实际是 HLS 流，请重新进入播放后再下载")
        }
    }

    /**
     * Streams the direct address into [part], resuming with Range when a partial file exists.
     * [onFirstChunk] may throw [DetectHls] to reroute (the partial file is discarded by the caller path).
     */
    private fun downloadDirectTo(task: VideoDownloadTask, part: File, onFirstChunk: (ByteArray) -> Unit): File {
        var existing = if (part.isFile) part.length() else 0L
        var first = true
        try {
            val range = if (existing > 0) "bytes=$existing-" else null
            httpClient(task, task.source).newCall(request(task, task.source, range)).execute().use { resp ->
                if (!resp.isSuccessful) {
                    if (resp.code == 416 && existing > 0) return part // already complete
                    throw DownloadFailed(
                        "视频下载失败：HTTP ${resp.code}" +
                            if (resp.code == 403) "（链接可能已过期，重新进入播放后再下载）" else "",
                    )
                }
                if (existing > 0 && resp.code == 200) existing = 0 // server ignored Range: start over
                val body = resp.body ?: throw DownloadFailed("视频响应为空")
                val total = if (body.contentLength() > 0) existing + body.contentLength() else 0L
                var done = existing
                java.io.FileOutputStream(part, existing > 0).use { output ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            checkPoint(task.id)
                            val read = input.read(buf)
                            if (read < 0) break
                            if (first) { first = false; onFirstChunk(buf.copyOf(read)) }
                            output.write(buf, 0, read)
                            done += read
                            progress(task.id, "下载视频…", done, total)
                        }
                    }
                }
            }
        } catch (e: DetectHls) {
            part.delete()
            // Reroute: the address is really a playlist.
            val dir = part.parentFile!!
            return downloadHls(task, dir, fetchPlaylist(task, task.source), task.source)
        } catch (e: IOException) {
            throw DownloadFailed("视频下载失败：${e.message ?: "网络错误"}（可点继续断点续传）")
        }
        if (!part.isFile || part.length() <= 0) throw DownloadFailed("下载到的文件为空")
        return part
    }

    /** Validates the MP4 box header (stripping an image-disguise prefix if present) and finalises. */
    private fun finishDirectMp4(task: VideoDownloadTask, dir: File, file: File): File {
        val head = file.inputStream().use { it.readNBytesCompat(256 * 1024) }
        val clean = undisguiseSegment(head)
        if (sniffFormat(clean)?.first != DownloadFormat.MP4) {
            throw DownloadFailed("下载到的内容不是 MP4 视频（源站返回了其他内容）")
        }
        val out = File(dir, "out.mp4")
        val skip = (head.size - clean.size).toLong()
        if (skip <= 0) {
            if (file != out) { file.copyTo(out, overwrite = true); file.delete() }
        } else {
            file.inputStream().use { input ->
                input.skip(skip)
                out.outputStream().use { input.copyTo(it) }
            }
            file.delete()
        }
        progress(task.id, "下载完成，正在保存…", out.length(), out.length(), fraction = 1f)
        return out
    }

    // ── HLS ──────────────────────────────────────────────────────────────────────────────────────

    private fun downloadHls(task: VideoDownloadTask, dir: File, playlistText: String, baseUrl: String): File {
        var text = playlistText
        var base = baseUrl
        var audioPlaylist: Pair<String, String>? = null // text to base
        repeat(3) {
            when (val parsed = parseHlsPlaylist(text, base)) {
                is HlsPlaylist.Master -> {
                    val variant = parsed.variants.maxByOrNull { it.bandwidth }
                        ?: throw DownloadFailed("播放列表里没有可下载的清晰度")
                    if (variant.audioGroup != null) {
                        val rendition = parsed.renditions
                            .filter { it.type == "AUDIO" && it.groupId == variant.audioGroup && !it.uri.isNullOrBlank() }
                            .let { list -> list.firstOrNull { it.isDefault } ?: list.firstOrNull() }
                        if (rendition != null) {
                            audioPlaylist = fetchPlaylist(task, rendition.uri!!) to rendition.uri
                        }
                    }
                    text = fetchPlaylist(task, variant.uri)
                    base = variant.uri
                }
                is HlsPlaylist.Media -> {
                    val audioMedia = audioPlaylist?.let { (t, b) ->
                        var at = t; var ab = b
                        repeat(3) {
                            when (val ap = parseHlsPlaylist(at, ab)) {
                                is HlsPlaylist.Master -> {
                                    val v = ap.variants.maxByOrNull { it.bandwidth }
                                        ?: throw DownloadFailed("音频播放列表里没有可下载的流")
                                    at = fetchPlaylist(task, v.uri); ab = v.uri
                                }
                                is HlsPlaylist.Media -> return@let ap
                            }
                        }
                        throw DownloadFailed("音频播放列表解析失败")
                    }
                    return downloadHlsMedia(task, dir, parsed, audioMedia)
                }
            }
        }
        throw DownloadFailed("播放列表嵌套过深，解析失败")
    }

    private fun checkHlsKeys(media: HlsPlaylist.Media) {
        for (segment in media.segments) {
            val key = segment.key ?: continue
            if (key.method != "AES-128") {
                throw DownloadFailed("该源使用 ${key.method} 加密，暂不支持下载为 MP4")
            }
            val format = key.keyFormat
            if (!format.isNullOrBlank() && format != "identity") {
                throw DownloadFailed("该源使用 DRM 密钥（$format），暂不支持下载为 MP4")
            }
            if (key.uri.isNullOrBlank()) throw DownloadFailed("播放列表的加密密钥地址缺失")
        }
    }

    private fun downloadHlsMedia(
        task: VideoDownloadTask,
        dir: File,
        media: HlsPlaylist.Media,
        audioMedia: HlsPlaylist.Media?,
    ): File {
        if (!media.endList) throw DownloadFailed("这是直播流（播放列表未结束），不支持下载")
        if (media.segments.isEmpty()) throw DownloadFailed("播放列表里没有分片")
        if (audioMedia != null && !audioMedia.endList) throw DownloadFailed("音频是直播流，不支持下载")
        checkHlsKeys(media)
        audioMedia?.let { checkHlsKeys(it) }

        val videoDir = File(dir, "v").apply { mkdirs() }
        val audioDir = if (audioMedia != null) File(dir, "a").apply { mkdirs() } else null
        val totalSegments = media.segments.size + (audioMedia?.segments?.size ?: 0)
        var doneSegments = 0
        var doneBytes = 0L

        fun downloadSegments(m: HlsPlaylist.Media, targetDir: File, label: String): List<File> {
            val files = ArrayList<File>(m.segments.size)
            val keyCache = HashMap<String, ByteArray>()
            var lastMapUri: String? = null
            m.segments.forEachIndexed { index, segment ->
                checkPoint(task.id)
                // Init segment (fMP4) is stored alongside the first segment that references it.
                if (segment.mapUri != null && segment.mapUri != lastMapUri) {
                    lastMapUri = segment.mapUri
                    val initFile = File(targetDir, "init-%05d.bin".format(index))
                    if (!initFile.isFile || initFile.length() <= 0) {
                        val initBytes = undisguiseSegment(
                            fetchBytes(task, segment.mapUri, segment.mapByteRange, "初始化分片"),
                        )
                        writeAtomically(initFile, initBytes)
                    }
                }
                val file = File(targetDir, "seg-%05d.bin".format(index))
                if (!file.isFile || file.length() <= 0) {
                    var bytes = fetchBytes(task, segment.uri, segment.byteRange, "${label}分片 ${index + 1}/${m.segments.size}")
                    val key = segment.key
                    if (key != null) {
                        val keyBytes = keyCache.getOrPut(key.uri!!) {
                            val raw = fetchBytes(task, key.uri, null, "解密密钥")
                            // Some CDNs wrap the 16-byte key in an image disguise too.
                            val clean = undisguiseSegment(raw)
                            when {
                                clean.size == 16 -> clean
                                raw.size >= 16 -> raw.copyOfRange(raw.size - 16, raw.size)
                                else -> throw DownloadFailed("解密密钥长度异常（${raw.size} 字节）")
                            }
                        }
                        bytes = try {
                            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                            cipher.init(
                                Cipher.DECRYPT_MODE,
                                SecretKeySpec(keyBytes, "AES"),
                                IvParameterSpec(hlsSegmentIv(key, segment.mediaSequence)),
                            )
                            cipher.doFinal(bytes)
                        } catch (e: Exception) {
                            throw DownloadFailed("${label}分片 ${index + 1} 解密失败（密钥或 IV 不匹配）")
                        }
                    }
                    bytes = undisguiseSegment(bytes)
                    if (bytes.isEmpty()) throw DownloadFailed("${label}分片 ${index + 1} 内容为空")
                    writeAtomically(file, bytes)
                }
                files += file
                doneSegments++
                doneBytes += file.length()
                progress(
                    task.id,
                    "下载${label}分片 $doneSegments/$totalSegments",
                    doneBytes, 0,
                    fraction = doneSegments.toFloat() / totalSegments * 0.9f,
                )
            }
            return files
        }

        val videoFiles = downloadSegments(media, videoDir, "")
        val audioFiles = if (audioMedia != null && audioDir != null)
            downloadSegments(audioMedia, audioDir, "音频") else null

        val firstHead = videoFiles.first().inputStream().use { it.readNBytesCompat(8192) }
        return when {
            isTsSync(firstHead, 0) -> remuxTsFiles(task, dir, videoFiles, audioFiles)
            sniffFormat(firstHead)?.first == DownloadFormat.MP4 -> {
                if (audioFiles != null) throw DownloadFailed("该源音视频分离且为 fMP4 分片，暂不支持合并下载")
                concatFmp4(task, dir, videoDir, media, videoFiles)
            }
            else -> throw DownloadFailed("分片格式无法识别（不是 TS 也不是 fMP4），暂不支持下载")
        }
    }

    private fun writeAtomically(dest: File, bytes: ByteArray) {
        val part = File(dest.parentFile, dest.name + ".part")
        part.writeBytes(bytes)
        if (!part.renameTo(dest)) { part.copyTo(dest, overwrite = true); part.delete() }
    }

    private fun concatFmp4(
        task: VideoDownloadTask,
        dir: File,
        segmentDir: File,
        media: HlsPlaylist.Media,
        segmentFiles: List<File>,
    ): File {
        update(task.id, forcePersist = true) { it.copy(state = VideoDownloadState.REMUXING, stage = "合并 fMP4 分片…") }
        val out = File(dir, "out.mp4")
        var total = 0L
        out.outputStream().use { output ->
            segmentFiles.forEachIndexed { index, file ->
                checkPoint(task.id)
                val init = File(segmentDir, "init-%05d.bin".format(index))
                if (init.isFile) { init.inputStream().use { total += it.copyTo(output) } }
                file.inputStream().use { total += it.copyTo(output) }
                progress(
                    task.id, "合并 fMP4 分片 ${index + 1}/${segmentFiles.size}", total, 0,
                    fraction = 0.9f + 0.1f * (index + 1) / segmentFiles.size,
                )
            }
        }
        if (out.length() <= 0) throw DownloadFailed("合并后的文件为空")
        return out
    }

    // ── TS → MP4 remux ───────────────────────────────────────────────────────────────────────────

    private fun remuxTsFiles(
        task: VideoDownloadTask,
        dir: File,
        videoFiles: List<File>,
        audioFiles: List<File>?,
    ): File {
        // Probe pass: learn tracks/formats from the first segments, fail early on unsupported codecs.
        val probeVideo = TsDemuxer { }
        for (file in videoFiles.take(32)) {
            probeVideo.feed(file.readBytes())
            if (probeVideo.videoFormat != null && (audioFiles != null || probeVideo.audioFormat != null)) break
        }
        probeVideo.flush()
        val videoTrack = probeVideo.videoTrack
            ?: throw DownloadFailed("分片里没有视频轨，无法转封装 MP4")
        if (videoTrack.codec == TsCodec.UNSUPPORTED) {
            throw DownloadFailed("视频编码是 ${videoTrack.label}，暂不支持转 MP4 下载")
        }
        val videoFormat = probeVideo.videoFormat
            ?: throw DownloadFailed("未找到视频参数集（SPS/PPS），无法转封装 MP4")

        var audioFormat: AudioFormatInfo? = null
        if (audioFiles != null) {
            val probeAudio = TsDemuxer { }
            for (file in audioFiles.take(32)) {
                probeAudio.feed(file.readBytes())
                if (probeAudio.audioFormat != null) break
            }
            probeAudio.flush()
            val audioTrack = probeAudio.audioTrack
            if (audioTrack != null && audioTrack.codec == TsCodec.UNSUPPORTED) {
                throw DownloadFailed("音频编码是 ${audioTrack.label}，暂不支持转 MP4 下载")
            }
            audioFormat = probeAudio.audioFormat
                ?: throw DownloadFailed("未找到音频参数，无法转封装 MP4")
        } else {
            val audioTrack = probeVideo.audioTrack
            if (audioTrack != null && audioTrack.codec == TsCodec.UNSUPPORTED) {
                throw DownloadFailed("音频编码是 ${audioTrack.label}，暂不支持转 MP4 下载")
            }
            audioFormat = probeVideo.audioFormat
            if (audioTrack != null && audioFormat == null) {
                throw DownloadFailed("未找到音频参数，无法转封装 MP4")
            }
            if (audioTrack == null) {
                update(task.id) { it.copy(note = "该源没有音频轨，下载为无声 MP4") }
            }
        }

        update(task.id, forcePersist = true) { it.copy(state = VideoDownloadState.REMUXING, stage = "转封装 MP4…") }
        notifyProgress(force = true)
        val out = File(dir, "out.mp4")
        out.delete()
        val width = videoFormat.width.takeIf { it > 0 } ?: task.widthHint
        val height = videoFormat.height.takeIf { it > 0 } ?: task.heightHint
        val muxer = android.media.MediaMuxer(out.absolutePath, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerStarted = false
        try {
            val videoMime = if (videoFormat.codec == TsCodec.H265)
                android.media.MediaFormat.MIMETYPE_VIDEO_HEVC else android.media.MediaFormat.MIMETYPE_VIDEO_AVC
            val vFormat = android.media.MediaFormat.createVideoFormat(videoMime, width, height).apply {
                setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(videoFormat.csd0))
                videoFormat.csd1?.let { setByteBuffer("csd-1", java.nio.ByteBuffer.wrap(it)) }
            }
            val videoIndex = muxer.addTrack(vFormat)
            val audioIndex = audioFormat?.let { af ->
                val mime = if (af.codec == TsCodec.MP3)
                    android.media.MediaFormat.MIMETYPE_AUDIO_MPEG else android.media.MediaFormat.MIMETYPE_AUDIO_AAC
                val aFormat = android.media.MediaFormat.createAudioFormat(mime, af.sampleRate, af.channels).apply {
                    af.csd0?.let { setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(it)) }
                    if (af.codec == TsCodec.AAC) {
                        setInteger(android.media.MediaFormat.KEY_AAC_PROFILE, 2)
                        setInteger(android.media.MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
                    }
                }
                muxer.addTrack(aFormat)
            } ?: -1
            muxer.start()
            muxerStarted = true

            val writer = RemuxWriter(muxer, videoIndex, audioIndex)
            val videoQueue = ArrayDeque<TsSample>()
            val audioQueue = ArrayDeque<TsSample>()
            val videoDemuxer = TsDemuxer { sample ->
                if (sample.isVideo) videoQueue.addLast(sample)
                else if (audioFiles == null) audioQueue.addLast(sample)
            }
            val audioDemuxer = if (audioFiles != null) TsDemuxer { sample ->
                if (!sample.isVideo) audioQueue.addLast(sample)
            } else null

            fun drain(final: Boolean) {
                while (true) {
                    val v = videoQueue.firstOrNull()
                    val a = audioQueue.firstOrNull()
                    when {
                        v != null && (a != null || final || audioIndex < 0) -> {
                            if (a == null || writer.videoTimeUs(v) <= writer.audioTimeUs(a)) {
                                videoQueue.removeFirst(); writer.writeVideo(v)
                            } else {
                                audioQueue.removeFirst(); writer.writeAudio(a)
                            }
                        }
                        a != null && (final || v != null) -> {
                            audioQueue.removeFirst(); writer.writeAudio(a)
                        }
                        else -> return
                    }
                }
            }

            val totalFiles = videoFiles.size + (audioFiles?.size ?: 0)
            var fed = 0
            // Feed video/audio alternately so the queues stay small and samples interleave by time.
            val maxCount = maxOf(videoFiles.size, audioFiles?.size ?: 0)
            for (i in 0 until maxCount) {
                checkPoint(task.id)
                if (i < videoFiles.size) { videoDemuxer.feed(videoFiles[i].readBytes()); fed++ }
                if (audioFiles != null && i < audioFiles.size) { audioDemuxer?.feed(audioFiles[i].readBytes()); fed++ }
                drain(final = false)
                progress(
                    task.id, "转封装 MP4…", out.length(), 0,
                    fraction = 0.9f + 0.1f * fed / totalFiles.coerceAtLeast(1),
                )
            }
            videoDemuxer.flush()
            audioDemuxer?.flush()
            drain(final = true)
            if (writer.videoSamples == 0) throw DownloadFailed("转封装失败：没有写出视频帧")
            muxer.stop()
            muxerStarted = false
        } catch (e: DownloadFailed) {
            throw e
        } catch (e: DownloadPaused) {
            throw e
        } catch (e: DownloadCancelled) {
            throw e
        } catch (e: Exception) {
            throw DownloadFailed("转封装 MP4 失败：${e.message ?: e.javaClass.simpleName}")
        } finally {
            if (muxerStarted) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
        if (!out.isFile || out.length() <= 0) throw DownloadFailed("转封装后的文件为空")
        return out
    }

    /** Writes samples to the muxer with rebased, discontinuity-proof timestamps. */
    private class RemuxWriter(
        private val muxer: android.media.MediaMuxer,
        private val videoIndex: Int,
        private val audioIndex: Int,
    ) {
        var videoSamples = 0
            private set
        private var baseUs: Long? = null
        private var videoOffsetUs = 0L
        private var audioOffsetUs = 0L
        private var lastVideoDtsUs = Long.MIN_VALUE
        private var lastVideoDurationUs = 40_000L
        private var lastAudioPtsUs = Long.MIN_VALUE
        private var lastAudioDurationUs = 23_000L
        private val bufferInfo = android.media.MediaCodec.BufferInfo()

        private fun base(firstUs: Long): Long {
            val b = baseUs ?: firstUs.also { baseUs = it }
            return b
        }

        fun videoTimeUs(sample: TsSample): Long = sample.dtsUs - (baseUs ?: sample.dtsUs) + videoOffsetUs
        fun audioTimeUs(sample: TsSample): Long = sample.ptsUs - (baseUs ?: sample.ptsUs) + audioOffsetUs

        fun writeVideo(sample: TsSample) {
            val b = base(sample.dtsUs)
            var dts = sample.dtsUs - b + videoOffsetUs
            if (lastVideoDtsUs != Long.MIN_VALUE && dts < lastVideoDtsUs - 500_000L) {
                // Discontinuity (ad splice / timestamp reset): continue after the previous frame.
                videoOffsetUs += (lastVideoDtsUs + lastVideoDurationUs) - dts
                dts = sample.dtsUs - b + videoOffsetUs
            }
            if (lastVideoDtsUs != Long.MIN_VALUE && dts > lastVideoDtsUs) {
                lastVideoDurationUs = (dts - lastVideoDtsUs).coerceIn(1_000L, 1_000_000L)
            }
            lastVideoDtsUs = maxOf(lastVideoDtsUs, dts)
            val pts = (sample.ptsUs - b + videoOffsetUs).coerceAtLeast(0L)
            write(videoIndex, sample.data, pts, sample.keyFrame)
            videoSamples++
        }

        fun writeAudio(sample: TsSample) {
            if (audioIndex < 0) return
            val b = base(sample.ptsUs)
            var pts = sample.ptsUs - b + audioOffsetUs
            if (lastAudioPtsUs != Long.MIN_VALUE && pts < lastAudioPtsUs - 500_000L) {
                audioOffsetUs += (lastAudioPtsUs + lastAudioDurationUs) - pts
                pts = sample.ptsUs - b + audioOffsetUs
            }
            if (lastAudioPtsUs != Long.MIN_VALUE && pts > lastAudioPtsUs) {
                lastAudioDurationUs = (pts - lastAudioPtsUs).coerceIn(1_000L, 200_000L)
            }
            // MediaMuxer wants strictly increasing audio timestamps.
            if (lastAudioPtsUs != Long.MIN_VALUE && pts <= lastAudioPtsUs) pts = lastAudioPtsUs + 1_000L
            lastAudioPtsUs = pts
            write(audioIndex, sample.data, pts.coerceAtLeast(0L), true)
        }

        private fun write(trackIndex: Int, data: ByteArray, ptsUs: Long, keyFrame: Boolean) {
            bufferInfo.set(
                0, data.size, ptsUs,
                if (keyFrame) android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
            )
            muxer.writeSampleData(trackIndex, java.nio.ByteBuffer.wrap(data), bufferInfo)
        }
    }

    // ── publish to Downloads/X短剧 ────────────────────────────────────────────────────────────────

    /** Returns (final file name, saved uri/path). */
    private fun publish(task: VideoDownloadTask, out: File): Pair<String, String> {
        val ctx = appCtx!!
        progress(task.id, "保存到 Downloads/X短剧…", out.length(), out.length(), fraction = 1f)
        if (Build.VERSION.SDK_INT >= 29) {
            val resolver = ctx.contentResolver
            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val existing = HashSet<String>()
            runCatching {
                resolver.query(
                    collection,
                    arrayOf(MediaStore.Downloads.DISPLAY_NAME),
                    "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                    arrayOf("Download/X短剧%"),
                    null,
                )?.use { cursor ->
                    while (cursor.moveToNext()) cursor.getString(0)?.let { existing += it }
                }
            }
            val name = dedupeFileName(task.fileName, existing)
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "video/mp4")
                put(MediaStore.Downloads.RELATIVE_PATH, "Download/X短剧")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values)
                ?: throw DownloadFailed("保存失败：无法在 Downloads/X短剧 创建文件")
            try {
                resolver.openOutputStream(uri)?.use { output ->
                    out.inputStream().use { it.copyTo(output) }
                } ?: throw DownloadFailed("保存失败：无法写入文件")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                if (e is DownloadFailed) throw e
                throw DownloadFailed("保存失败：${e.message ?: "写入错误"}")
            }
            return name to uri.toString()
        }
        // Android 9 and below: public Downloads folder + media scan (WRITE_EXTERNAL_STORAGE granted in UI).
        @Suppress("DEPRECATION")
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "X短剧",
        )
        if (!dir.exists() && !dir.mkdirs()) throw DownloadFailed("保存失败：无法创建 Downloads/X短剧 文件夹")
        val existing = dir.list()?.toSet().orEmpty()
        val name = dedupeFileName(task.fileName, existing)
        val dest = File(dir, name)
        out.inputStream().use { input -> dest.outputStream().use { input.copyTo(it) } }
        MediaScannerConnection.scanFile(ctx, arrayOf(dest.absolutePath), arrayOf("video/mp4"), null)
        return name to dest.absolutePath
    }

    private fun deleteSaved(savedUri: String) {
        val ctx = appCtx ?: return
        runCatching {
            if (savedUri.startsWith("content://")) {
                ctx.contentResolver.delete(Uri.parse(savedUri), null, null)
            } else {
                File(savedUri).delete()
            }
        }
    }

    // ── notifications + foreground service ───────────────────────────────────────────────────────

    private const val CHANNEL_ID = "video_downloads"
    private const val PROGRESS_NOTIFICATION_ID = 0x5644 // "VD"

    private fun notificationManager(): NotificationManager =
        appCtx!!.getSystemService(NotificationManager::class.java)

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            notificationManager().createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "视频下载", NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    private fun activeTask(): VideoDownloadTask? = _tasks.value.firstOrNull {
        it.state == VideoDownloadState.DOWNLOADING || it.state == VideoDownloadState.REMUXING ||
            it.state == VideoDownloadState.QUEUED
    }

    internal fun progressNotification(): Notification? {
        val ctx = appCtx ?: return null
        val task = activeTask() ?: _tasks.value.firstOrNull { it.state == VideoDownloadState.PAUSED }
            ?: return null
        ensureChannel()
        val percent = (task.progress * 100).toInt()
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(ctx, CHANNEL_ID)
        else @Suppress("DEPRECATION") Notification.Builder(ctx)
        val openIntent = PendingIntent.getActivity(
            ctx, 0,
            Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        builder.setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("下载 ${task.title} ${task.episodeLabel}")
            .setContentText(
                when (task.state) {
                    VideoDownloadState.PAUSED -> "已暂停 · $percent%"
                    VideoDownloadState.QUEUED -> "排队中"
                    else -> "${task.stage.ifBlank { "下载中" }} · $percent%"
                },
            )
            .setProgress(100, percent, task.state == VideoDownloadState.QUEUED)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
        fun actionIntent(action: String, requestCode: Int): PendingIntent {
            val intent = Intent(ctx, VideoDownloadService::class.java).apply {
                this.action = action
                putExtra("taskId", task.id)
            }
            return if (Build.VERSION.SDK_INT >= 26) {
                PendingIntent.getForegroundService(
                    ctx, requestCode, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            } else {
                PendingIntent.getService(
                    ctx, requestCode, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }
        }
        if (task.state == VideoDownloadState.PAUSED) {
            builder.addAction(0, "继续", actionIntent(ACTION_RESUME, 1))
        } else {
            builder.addAction(0, "暂停", actionIntent(ACTION_PAUSE, 2))
        }
        builder.addAction(0, "取消", actionIntent(ACTION_CANCEL, 3))
        return builder.build()
    }

    private fun notifyProgress(force: Boolean = false) {
        val ctx = appCtx ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastNotifyMs < 1_000) return
        lastNotifyMs = now
        val notification = progressNotification()
        if (notification == null) {
            runCatching { notificationManager().cancel(PROGRESS_NOTIFICATION_ID) }
        } else {
            runCatching { notificationManager().notify(PROGRESS_NOTIFICATION_ID, notification) }
        }
    }

    private fun notifyFinished(task: VideoDownloadTask, success: Boolean) {
        val ctx = appCtx ?: return
        ensureChannel()
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(ctx, CHANNEL_ID)
        else @Suppress("DEPRECATION") Notification.Builder(ctx)
        builder.setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(if (success) "下载完成" else "下载失败")
            .setContentText(
                if (success) "${task.fileName} 已保存到 Downloads/X短剧"
                else "${task.title} ${task.episodeLabel}：${task.error}",
            )
            .setAutoCancel(true)
        if (success && task.savedUri.isNotEmpty()) {
            val uri = if (task.savedUri.startsWith("content://")) Uri.parse(task.savedUri)
            else Uri.fromFile(File(task.savedUri))
            val view = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/mp4")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION
            }
            builder.setContentIntent(
                PendingIntent.getActivity(
                    ctx, task.id.hashCode(), view,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
        }
        runCatching { notificationManager().notify(task.id.hashCode(), builder.build()) }
        notifyProgress(force = true)
    }

    private fun startService() {
        val ctx = appCtx ?: return
        runCatching {
            val intent = Intent(ctx, VideoDownloadService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(intent)
            else ctx.startService(intent)
        }
    }

    private fun stopService() {
        val ctx = appCtx ?: return
        if (activeTask() != null) return
        runCatching { ctx.stopService(Intent(ctx, VideoDownloadService::class.java)) }
        notifyProgress(force = true)
    }

    internal const val ACTION_PAUSE = "app.iduanju.download.PAUSE"
    internal const val ACTION_RESUME = "app.iduanju.download.RESUME"
    internal const val ACTION_CANCEL = "app.iduanju.download.CANCEL"
    internal const val FOREGROUND_ID = PROGRESS_NOTIFICATION_ID
}

/** Keeps the process (and the download) alive while the user leaves the player. */
class VideoDownloadService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        VideoDownloadManager.init(this)
        when (intent?.action) {
            VideoDownloadManager.ACTION_PAUSE -> intent.getStringExtra("taskId")?.let { VideoDownloadManager.pause(it) }
            VideoDownloadManager.ACTION_RESUME -> intent.getStringExtra("taskId")?.let { VideoDownloadManager.resume(it) }
            VideoDownloadManager.ACTION_CANCEL -> intent.getStringExtra("taskId")?.let { VideoDownloadManager.cancel(it) }
        }
        val notification = VideoDownloadManager.progressNotification()
        if (notification == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    VideoDownloadManager.FOREGROUND_ID, notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
            } else {
                startForeground(VideoDownloadManager.FOREGROUND_ID, notification)
            }
        }.onFailure {
            // Foreground promotion can be refused (background start limits); the download
            // still continues in-process and progress notifications keep updating.
            runCatching { startForeground(VideoDownloadManager.FOREGROUND_ID, notification) }
        }
        return START_NOT_STICKY
    }
}

private fun java.io.InputStream.readNBytesCompat(n: Int): ByteArray {
    val buf = ByteArray(n)
    var done = 0
    while (done < n) {
        val read = read(buf, done, n - done)
        if (read < 0) break
        done += read
    }
    return if (done == n) buf else buf.copyOf(done)
}
