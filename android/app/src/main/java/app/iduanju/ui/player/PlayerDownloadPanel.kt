package app.iduanju.ui.player

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import androidx.core.content.ContextCompat
import app.iduanju.download.VideoDownloadManager
import app.iduanju.download.VideoDownloadState
import app.iduanju.download.VideoDownloadTask
import app.iduanju.ui.components.EpisodeNames
import app.iduanju.ui.components.gradientBorderBrush
import app.iduanju.ui.components.pressClick
import app.iduanju.ui.theme.IdjDarkColors
import java.io.File

/**
 * 下载 panel: download the current episode as MP4 into Downloads/X短剧, and manage the queue
 * (progress, pause/resume, cancel, retry, delete, open the finished file).
 */
@Composable
internal fun DownloadPanel(session: PlayerSession) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { VideoDownloadManager.init(ctx) }
    val tasks by VideoDownloadManager.tasks.collectAsState()
    val pc = IdjDarkColors
    val title = session.detail?.title.orEmpty()
    val episodeLabel = session.episode?.let { EpisodeNames.full(it) }.orEmpty()
    val currentTask = tasks.firstOrNull {
        it.title == title && it.episodeLabel == episodeLabel &&
            it.state != VideoDownloadState.FAILED
    }

    fun startDownload() {
        val message = VideoDownloadManager.enqueue(
            ctx = ctx,
            title = title,
            episodeLabel = episodeLabel,
            playable = session.currentPlayable,
            live = session.live,
            widthHint = session.stream?.width?.takeIf { it > 0 }
                ?: session.player.videoFormat?.width ?: 0,
            heightHint = session.stream?.height?.takeIf { it > 0 }
                ?: session.player.videoFormat?.height ?: 0,
        )
        session.hint = message
    }

    // Android 9 and below need storage permission for the public Downloads folder;
    // Android 13+ needs notification permission for progress/completion notices (optional).
    val storageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) startDownload() else session.hint = "需要存储权限才能保存到 Downloads/X短剧"
    }
    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }
    fun onDownloadClick() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT < 29 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            storageLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            startDownload()
        }
    }

    PanelTitle("下载", "MP4 · Downloads/X短剧")
    Spacer(Modifier.height(10.dp))
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(RoundedCornerShape(12.dp))
            .background(Color.White.copy(0.08f))
            .border(0.8.dp, gradientBorderBrush(Color.White.copy(0.10f)), RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                listOf(title, episodeLabel).filter { it.isNotBlank() }.joinToString(" · ")
                    .ifBlank { "当前集" },
                color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(
                when {
                    session.live -> "直播不支持下载"
                    currentTask?.state == VideoDownloadState.SUCCESS -> "已下载，在 Downloads/X短剧 里"
                    currentTask != null -> "已在下载列表中"
                    else -> "下载当前集为 MP4，不影响播放"
                },
                color = Color.White.copy(0.55f), fontSize = 12.sp, maxLines = 1,
            )
        }
        Spacer(Modifier.width(10.dp))
        val canDownload = !session.live && currentTask == null
        Row(
            Modifier.heightIn(min = 36.dp).clip(CircleShape)
                .background(if (canDownload) pc.accent else Color.White.copy(0.12f))
                .pressClick(0.95f, enabled = canDownload, label = "下载本集") { onDownloadClick() }
                .padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(
                Icons.Filled.Download, null,
                tint = if (canDownload) pc.onAccent else Color.White.copy(0.55f),
                modifier = Modifier.size(16.dp),
            )
            Text(
                "下载本集",
                color = if (canDownload) pc.onAccent else Color.White.copy(0.55f),
                fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
            )
        }
    }

    if (tasks.isEmpty()) {
        Text(
            "暂无下载记录",
            color = Color.White.copy(0.5f), fontSize = 13.sp,
            modifier = Modifier.padding(top = 16.dp, start = 2.dp),
        )
        return
    }
    PanelLabelText("下载列表")
    tasks.forEach { task -> DownloadTaskRow(session, task) }
}

@Composable
private fun PanelLabelText(text: String) =
    Text(text, color = Color.White.copy(0.55f), fontSize = 12.sp, modifier = Modifier.padding(start = 2.dp, top = 14.dp, bottom = 8.dp))

@Composable
private fun DownloadTaskRow(session: PlayerSession, task: VideoDownloadTask) {
    val ctx = LocalContext.current
    val pc = IdjDarkColors
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .background(Color.White.copy(0.06f))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    task.fileName, color = Color.White, fontSize = 14.sp,
                    fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    taskStateText(task),
                    color = when (task.state) {
                        VideoDownloadState.FAILED -> pc.accentWarm
                        VideoDownloadState.SUCCESS -> pc.accent
                        else -> Color.White.copy(0.55f)
                    },
                    fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                if (task.note.isNotEmpty() && task.state == VideoDownloadState.SUCCESS) {
                    Text(task.note, color = Color.White.copy(0.45f), fontSize = 11.sp, maxLines = 1)
                }
            }
            Spacer(Modifier.width(8.dp))
            when (task.state) {
                VideoDownloadState.DOWNLOADING, VideoDownloadState.REMUXING, VideoDownloadState.QUEUED ->
                    RowAction(Icons.Filled.Pause, "暂停") { VideoDownloadManager.pause(task.id) }
                VideoDownloadState.PAUSED ->
                    RowAction(Icons.Filled.PlayArrow, "继续") { VideoDownloadManager.resume(task.id) }
                VideoDownloadState.FAILED ->
                    RowAction(Icons.Filled.Refresh, "重试") { VideoDownloadManager.resume(task.id) }
                VideoDownloadState.SUCCESS ->
                    RowAction(Icons.Filled.PlayArrow, "打开") {
                        val uri = if (task.savedUri.startsWith("content://")) Uri.parse(task.savedUri)
                        else Uri.fromFile(File(task.savedUri))
                        runCatching {
                            ctx.startActivity(
                                Intent(Intent.ACTION_VIEW).apply {
                                    setDataAndType(uri, "video/mp4")
                                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                                },
                            )
                        }.onFailure { session.hint = "没有可打开 MP4 的应用" }
                    }
            }
            RowAction(Icons.Filled.Close, if (task.state == VideoDownloadState.SUCCESS) "删除记录和文件" else "取消下载") {
                VideoDownloadManager.delete(task.id)
            }
        }
        if (task.state == VideoDownloadState.DOWNLOADING || task.state == VideoDownloadState.REMUXING ||
            task.state == VideoDownloadState.PAUSED || task.state == VideoDownloadState.QUEUED
        ) {
            Spacer(Modifier.height(8.dp))
            Box(
                Modifier.fillMaxWidth().height(4.dp).clip(CircleShape)
                    .background(Color.White.copy(0.14f)),
            ) {
                Box(
                    Modifier.fillMaxWidth(task.progress.coerceIn(0f, 1f)).height(4.dp)
                        .clip(CircleShape).background(pc.accent),
                )
            }
        }
    }
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun RowAction(icon: ImageVector, label: String, onClick: () -> Unit) {
    Box(
        Modifier.size(36.dp).clip(CircleShape).background(Color.White.copy(0.10f))
            .pressClick(0.9f, label = label, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null, tint = Color.White, modifier = Modifier.size(18.dp))
    }
    Spacer(Modifier.width(6.dp))
}

private fun taskStateText(task: VideoDownloadTask): String {
    val percent = (task.progress * 100).toInt()
    fun size(bytes: Long): String = when {
        bytes >= 1L shl 30 -> "%.2f GB".format(bytes / (1L shl 30).toDouble())
        bytes >= 1L shl 20 -> "%.1f MB".format(bytes / (1L shl 20).toDouble())
        bytes >= 1L shl 10 -> "${bytes / 1024} KB"
        else -> "$bytes B"
    }
    return when (task.state) {
        VideoDownloadState.QUEUED -> "排队中"
        VideoDownloadState.DOWNLOADING, VideoDownloadState.REMUXING ->
            "${task.stage.ifBlank { "下载中" }} · $percent%" +
                if (task.downloadedBytes > 0) " · ${size(task.downloadedBytes)}" +
                    if (task.totalBytes > 0) " / ${size(task.totalBytes)}" else "" else ""
        VideoDownloadState.PAUSED -> "已暂停 · $percent%（点继续断点续传）"
        VideoDownloadState.SUCCESS -> "已保存到 Downloads/X短剧 · ${size(task.totalBytes)}"
        VideoDownloadState.FAILED -> task.error.ifBlank { "下载失败" }
    }
}
