package app.iduanju.music

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.Inbox
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/** 下载管理（截图样式）：真任务队列 排队/下载中/成功/失败，持久化，失败可重试。 */
enum class MusicDownloadState { QUEUED, DOWNLOADING, SUCCESS, FAILED }

data class MusicDownloadTask(
    val id: String,
    val title: String,
    val artist: String,
    val coverURL: String = "",
    val url: String = "",
    val fileName: String = "",
    val state: MusicDownloadState = MusicDownloadState.QUEUED,
    val progress: Float = 0f,
    val downloadedBytes: Long = 0,
    val totalBytes: Long = 0,
    val error: String = "",
    val createdAt: Long = System.currentTimeMillis(),
) {
    fun toTrack(dir: File): MusicTrack = MusicTrack(
        id = "dl:${File(dir, fileName).absolutePath}", title = title, artist = artist,
        coverURL = coverURL, sourceId = MusicSourceKind.PLUGIN.id,
        streamURL = "file://${File(dir, fileName).absolutePath}",
        qualityLabel = "我的下载", entitlementName = MusicEntitlement.FULL.name,
        extraMeta = mapOf("sourceName" to "我的下载"),
    )
}

internal fun downloadTabCounts(tasks: List<MusicDownloadTask>): List<Int> = listOf(
    tasks.size,
    tasks.count { it.state == MusicDownloadState.QUEUED },
    tasks.count { it.state == MusicDownloadState.DOWNLOADING },
    tasks.count { it.state == MusicDownloadState.SUCCESS },
    tasks.count { it.state == MusicDownloadState.FAILED },
)

internal fun filterDownloadTasks(tasks: List<MusicDownloadTask>, tab: Int): List<MusicDownloadTask> =
    when (tab) {
        1 -> tasks.filter { it.state == MusicDownloadState.QUEUED }
        2 -> tasks.filter { it.state == MusicDownloadState.DOWNLOADING }
        3 -> tasks.filter { it.state == MusicDownloadState.SUCCESS }
        4 -> tasks.filter { it.state == MusicDownloadState.FAILED }
        else -> tasks
    }

object MusicDownloadManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private var appCtx: Context? = null
    private var worker: Job? = null
    private val _tasks = MutableStateFlow<List<MusicDownloadTask>>(emptyList())
    val tasks: StateFlow<List<MusicDownloadTask>> = _tasks

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("music_downloads", Context.MODE_PRIVATE)

    fun init(ctx: Context) {
        if (appCtx != null) { importExistingFiles(); pump(); return }
        appCtx = ctx.applicationContext
        val raw = prefs(ctx).getString("tasks", "[]").orEmpty()
        val loaded = runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val st = runCatching { MusicDownloadState.valueOf(o.optString("state")) }
                        .getOrDefault(MusicDownloadState.FAILED)
                    add(MusicDownloadTask(
                        id = o.optString("id"), title = o.optString("title"),
                        artist = o.optString("artist"), coverURL = o.optString("cover"),
                        url = o.optString("url"), fileName = o.optString("file"),
                        // 上次中断的下载重新排队
                        state = if (st == MusicDownloadState.DOWNLOADING) MusicDownloadState.QUEUED else st,
                        progress = o.optDouble("progress", 0.0).toFloat(),
                        downloadedBytes = o.optLong("done"), totalBytes = o.optLong("total"),
                        error = o.optString("error"), createdAt = o.optLong("created"),
                    ))
                }
            }
        }.getOrDefault(emptyList())
        _tasks.value = loaded.sortedByDescending { it.createdAt }
        importExistingFiles()
        pump()
    }

    /** 旧版已下载文件补成成功任务，避免换界面后消失。 */
    private fun importExistingFiles() {
        val ctx = appCtx ?: return
        val known = _tasks.value.map { it.fileName }.toSet()
        val extra = scanDownloads(ctx).mapNotNull { t ->
            val f = File(t.streamURL!!.removePrefix("file://"))
            if (f.name in known) null else MusicDownloadTask(
                id = "file:${f.name}", title = t.title, artist = t.artist,
                fileName = f.name, state = MusicDownloadState.SUCCESS, progress = 1f,
                downloadedBytes = f.length(), totalBytes = f.length(),
                createdAt = f.lastModified(),
            )
        }
        if (extra.isNotEmpty()) {
            _tasks.value = (_tasks.value + extra).sortedByDescending { it.createdAt }
            persist()
        }
    }

    private fun persist() {
        val ctx = appCtx ?: return
        val arr = JSONArray()
        _tasks.value.forEach { t ->
            arr.put(JSONObject()
                .put("id", t.id).put("title", t.title).put("artist", t.artist)
                .put("cover", t.coverURL).put("url", t.url).put("file", t.fileName)
                .put("state", t.state.name).put("progress", t.progress.toDouble())
                .put("done", t.downloadedBytes).put("total", t.totalBytes)
                .put("error", t.error).put("created", t.createdAt))
        }
        prefs(ctx).edit().putString("tasks", arr.toString()).apply()
    }

    private fun update(id: String, f: (MusicDownloadTask) -> MusicDownloadTask) {
        _tasks.value = _tasks.value.map { if (it.id == id) f(it) else it }
        persist()
    }

    /** 入队；同歌已在队列/已成功则不重复。返回提示文案。 */
    fun enqueue(ctx: Context, track: MusicTrack, url: String): String {
        init(ctx)
        val existing = _tasks.value.firstOrNull {
            it.title == track.title && it.artist == track.artist &&
                it.state != MusicDownloadState.FAILED
        }
        if (existing != null) return if (existing.state == MusicDownloadState.SUCCESS)
            "已下载过，在下载管理「成功」里" else "已在下载队列中"
        val ext = url.substringBefore('?').substringAfterLast('.', "mp3").lowercase()
            .takeIf { it in setOf("mp3", "flac", "m4a", "aac", "ogg", "opus", "wav") } ?: "mp3"
        val safe = "${track.artist} - ${track.title}".replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val task = MusicDownloadTask(
            id = "dl${System.currentTimeMillis()}", title = track.title, artist = track.artist,
            coverURL = track.coverURL, url = url, fileName = "$safe.$ext",
        )
        _tasks.value = listOf(task) + _tasks.value
        persist(); pump()
        return "已加入下载队列"
    }

    /** MV 入队：当前清晰度直链，文件名带清晰度，成功后在下载管理点开本地视频播放。 */
    fun enqueueMv(ctx: Context, mv: QingSearchItem, qualityLabel: String, url: String): String {
        init(ctx)
        val ext = url.substringBefore('?').substringAfterLast('.', "mp4").lowercase()
            .takeIf { it in setOf("mp4", "mkv", "webm", "mov") } ?: "mp4"
        val safe = "${mv.subtitle} - ${mv.title} [${qualityLabel}p MV]"
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val fileName = "$safe.$ext"
        val existing = _tasks.value.firstOrNull {
            it.fileName == fileName && it.state != MusicDownloadState.FAILED
        }
        if (existing != null) return if (existing.state == MusicDownloadState.SUCCESS)
            "该清晰度已下载，在下载管理「成功」里点开播放" else "已在下载队列中"
        val task = MusicDownloadTask(
            id = "mvdl${System.currentTimeMillis()}", title = "${mv.title} (${qualityLabel}p MV)",
            artist = mv.subtitle, coverURL = mv.coverURL, url = url, fileName = fileName,
        )
        _tasks.value = listOf(task) + _tasks.value
        persist(); pump()
        return "已加入下载队列（${qualityLabel}p）"
    }

    fun retry(id: String) {
        update(id) { it.copy(state = MusicDownloadState.QUEUED, progress = 0f, error = "") }
        pump()
    }

    fun delete(id: String) {
        val ctx = appCtx ?: return
        val t = _tasks.value.firstOrNull { it.id == id } ?: return
        _tasks.value = _tasks.value.filterNot { it.id == id }
        persist()
        scope.launch { runCatching { File(musicDownloadDir(ctx), t.fileName).delete() } }
    }

    /** 垃圾桶：清空全部记录与文件。 */
    fun clearAll() {
        val ctx = appCtx ?: return
        val all = _tasks.value
        _tasks.value = emptyList(); persist()
        scope.launch {
            all.forEach { runCatching { File(musicDownloadDir(ctx), it.fileName).delete() } }
        }
    }

    private fun pump() {
        if (worker?.isActive == true) return
        worker = scope.launch {
            mutex.withLock {
                while (true) {
                    val next = _tasks.value.filter { it.state == MusicDownloadState.QUEUED }
                        .minByOrNull { it.createdAt } ?: break
                    download(next)
                }
            }
        }
    }

    private fun download(task: MusicDownloadTask) {
        val ctx = appCtx ?: return
        update(task.id) { it.copy(state = MusicDownloadState.DOWNLOADING, progress = 0f, error = "") }
        val dir = musicDownloadDir(ctx)
        var dest = File(dir, task.fileName)
        var n = 1
        while (dest.exists() && dest.length() > 16_000) {
            val stem = task.fileName.substringBeforeLast('.')
            val ext = task.fileName.substringAfterLast('.', "mp3")
            dest = File(dir, "$stem (${n++}).$ext")
        }
        val part = File(dir, dest.name + ".part")
        runCatching {
            val client = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
            client.newCall(Request.Builder().url(task.url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36")
                .build()).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val body = resp.body ?: error("空响应")
                val total = body.contentLength()
                var done = 0L; var lastUi = 0L
                body.byteStream().use { input ->
                    part.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (_tasks.value.none { it.id == task.id }) error("已取消")
                            val read = input.read(buf); if (read < 0) break
                            out.write(buf, 0, read); done += read
                            val now = System.currentTimeMillis()
                            if (now - lastUi > 400) {
                                lastUi = now
                                update(task.id) {
                                    it.copy(downloadedBytes = done, totalBytes = total,
                                        progress = if (total > 0) done.toFloat() / total else 0f)
                                }
                            }
                        }
                    }
                }
            }
            if (part.length() <= 16_000) error("文件异常（${part.length()} 字节）")
            if (!part.renameTo(dest)) { part.copyTo(dest, overwrite = true); part.delete() }
            update(task.id) {
                it.copy(state = MusicDownloadState.SUCCESS, progress = 1f,
                    fileName = dest.name, downloadedBytes = dest.length(),
                    totalBytes = dest.length(), error = "")
            }
        }.onFailure { e ->
            runCatching { part.delete() }
            if (_tasks.value.any { it.id == task.id }) {
                update(task.id) {
                    it.copy(state = MusicDownloadState.FAILED,
                        error = e.message ?: e.javaClass.simpleName)
                }
            }
        }
    }
}

private data class DownloadTab(val label: String, val icon: ImageVector, val tint: Color)

@Composable
internal fun QingDownloadManagerView(
    pad: androidx.compose.ui.unit.Dp,
    bottomPad: androidx.compose.ui.unit.Dp,
    onBack: (() -> Unit)?,
    onPlay: (MusicTrack, List<MusicTrack>) -> Unit,
) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { MusicDownloadManager.init(ctx) }
    val tasks by MusicDownloadManager.tasks.collectAsState()
    var tab by remember { mutableIntStateOf(0) }
    var playingLocalMv by remember { mutableStateOf<Pair<QingSearchItem, String>?>(null) }
    playingLocalMv?.let { (mv, localUrl) ->
        QingMvPlayerPage(mv, localUrl = localUrl) { playingLocalMv = null }; return
    }
    var confirmClear by remember { mutableStateOf(false) }
    val counts = downloadTabCounts(tasks)
    val shown = filterDownloadTasks(tasks, tab)
    val tabs = listOf(
        DownloadTab("全部", Icons.Rounded.Inbox, Color(0xFF7ED3CF)),
        DownloadTab("排队中", Icons.Rounded.Schedule, Color(0xFF4DB6AC)),
        DownloadTab("下载中", Icons.Rounded.CloudDownload, Color(0xFF64B5F6)),
        DownloadTab("成功", Icons.Rounded.CheckCircle, Color(0xFF81C784)),
        DownloadTab("失败", Icons.Rounded.Error, Color(0xFFE57373)),
    )
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = pad, end = pad, top = 12.dp, bottom = bottomPad),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (onBack != null) item("dl_title") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.ArrowBack, "返回", tint = CodaTheme.fg,
                    modifier = Modifier.size(26.dp).clickable(onClick = onBack))
                Spacer(Modifier.width(14.dp))
                Text("下载管理", fontSize = 21.sp, fontWeight = FontWeight.Bold, color = CodaTheme.fg)
                Spacer(Modifier.weight(1f))
                Icon(Icons.Rounded.Delete, "清空下载", tint = CodaTheme.fg,
                    modifier = Modifier.size(24.dp).clickable { if (tasks.isNotEmpty()) confirmClear = true })
            }
        }
        item("dl_tabs") {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(50))
                    .background(CodaTheme.fill).padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                tabs.forEachIndexed { i, t ->
                    val selected = tab == i
                    Column(
                        Modifier.weight(1f).clip(RoundedCornerShape(50))
                            .background(if (selected) Color(0xFF6FBFB8) else Color.Transparent)
                            .clickable { tab = i }.padding(vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                            Icon(t.icon, null, tint = if (selected) Color.White else t.tint,
                                modifier = Modifier.size(15.dp))
                            Text(t.label, fontSize = 13.sp,
                                color = if (selected) Color.White else CodaTheme.secondary,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
                        }
                        Text("(${counts[i]})", fontSize = 12.sp,
                            color = if (selected) Color.White else CodaTheme.tertiary)
                    }
                }
            }
        }
        if (shown.isEmpty()) item("dl_empty") {
            Box(Modifier.fillMaxWidth().height(300.dp), contentAlignment = Alignment.Center) {
                Text("暂无下载记录", fontSize = 15.sp, color = CodaTheme.secondary)
            }
        }
        items(shown, key = { it.id }) { task ->
            DownloadTaskRow(task,
                onPlay = {
                    val dir = musicDownloadDir(ctx)
                    val ext = task.fileName.substringAfterLast('.', "").lowercase()
                    if (ext in setOf("mp4", "mkv", "webm", "mov")) {
                        playingLocalMv = QingSearchItem(
                            id = "localmv:${task.id}", title = task.title,
                            subtitle = task.artist, coverURL = task.coverURL,
                        ) to "file://${java.io.File(dir, task.fileName).absolutePath}"
                    } else {
                    val ok = tasks.filter { it.state == MusicDownloadState.SUCCESS }
                        .map { it.toTrack(dir) }
                    onPlay(task.toTrack(dir), ok.ifEmpty { listOf(task.toTrack(dir)) })
                    }
                },
                onRetry = { MusicDownloadManager.retry(task.id) },
                onDelete = { MusicDownloadManager.delete(task.id) },
            )
        }
    }
    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text("清空下载") },
        text = { Text("删除全部 ${tasks.size} 条下载记录和已下载文件？") },
        confirmButton = {
            TextButton(onClick = { confirmClear = false; MusicDownloadManager.clearAll() }) {
                Text("清空")
            }
        },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } },
    )
}

@Composable
private fun DownloadTaskRow(
    task: MusicDownloadTask,
    onPlay: () -> Unit,
    onRetry: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(CodaTheme.surface)
            .clickable(enabled = task.state == MusicDownloadState.SUCCESS, onClick = onPlay)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(48.dp).clip(RoundedCornerShape(8.dp)).background(CodaTheme.fill)) {
            YMCoverImage(task.coverURL, Modifier.fillMaxSize(), corner = 8.dp)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(task.title, fontSize = 14.5.sp, color = CodaTheme.fg, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            Text(task.artist, fontSize = 12.sp, color = CodaTheme.secondary, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            when (task.state) {
                MusicDownloadState.QUEUED ->
                    Text("排队中", fontSize = 12.sp, color = Color(0xFF4DB6AC))
                MusicDownloadState.DOWNLOADING -> {
                    LinearProgressIndicator(
                        progress = { task.progress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(4.dp).clip(CircleShape),
                        color = Color(0xFF6FBFB8), trackColor = CodaTheme.fill,
                    )
                    Text(
                        "下载中 ${(task.progress * 100).toInt()}% · " +
                            "${task.downloadedBytes / 1024}KB" +
                            if (task.totalBytes > 0) " / ${task.totalBytes / 1024}KB" else "",
                        fontSize = 12.sp, color = CodaTheme.secondary,
                    )
                }
                MusicDownloadState.SUCCESS -> Text(
                    "成功 · ${task.totalBytes / 1024}KB", fontSize = 12.sp, color = Color(0xFF81C784))
                MusicDownloadState.FAILED -> Text(
                    "失败：${task.error.ifBlank { "未知错误" }}", fontSize = 12.sp,
                    color = Color(0xFFE57373), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        when (task.state) {
            MusicDownloadState.SUCCESS -> Icon(Icons.Rounded.PlayArrow, "播放",
                tint = CodaTheme.fg, modifier = Modifier.size(26.dp).clickable(onClick = onPlay))
            MusicDownloadState.FAILED -> Icon(Icons.Rounded.Refresh, "重试",
                tint = CodaTheme.fg, modifier = Modifier.size(24.dp).clickable(onClick = onRetry))
            else -> Unit
        }
        Icon(Icons.Rounded.Delete, "删除", tint = CodaTheme.tertiary,
            modifier = Modifier.size(22.dp).clickable(onClick = onDelete))
    }
}
