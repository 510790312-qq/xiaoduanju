package app.iduanju.music

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.iduanju.IdjApp
import app.iduanju.ui.components.gradientBorderBrush
import app.iduanju.ui.components.gradientFieldBorder
import app.iduanju.ui.components.gradientTextFieldColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.net.URLDecoder
import java.util.concurrent.TimeUnit

/**
 * 青听式「本地」页：本地歌曲（MediaStore 扫描）· 我的下载 · 网盘（WebDAV）。
 * 播放仍走现有引擎：本地/下载为 file/content 直链完整版，WebDAV 带 Authorization 直链。
 */
internal fun musicDownloadDir(ctx: Context): File =
    File(ctx.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: ctx.filesDir, "Xduanju").apply { mkdirs() }

/** X短剧歌单备份默认地址：应用外部目录 backup/歌单备份.json（免权限可读），兼容公共 Download/X短剧/歌单备份.json。 */
internal fun xduanjuPlaylistBackupFile(ctx: Context): File =
    File(File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "backup").apply { mkdirs() }, "歌单备份.json")

internal fun readDefaultPlaylistBackup(ctx: Context): String {
    val primary = xduanjuPlaylistBackupFile(ctx)
    val candidates = listOf(
        primary,
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "X短剧/歌单备份.json"),
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Xduanju/歌单备份.json"),
    )
    val found = candidates.firstOrNull { it.isFile && it.length() > 0 }
        ?: error("默认备份地址没有文件：${primary.absolutePath}，请把备份文件放这里，或粘贴备份内容导入")
    return runCatching { found.readText(Charsets.UTF_8) }
        .getOrElse { error("读取默认备份失败（${found.name}）：${it.message ?: it.javaClass.simpleName}") }
}

private val AUDIO_EXTS = setOf("mp3", "flac", "m4a", "aac", "ogg", "opus", "wav", "ape", "wma", "aiff")

private fun localTrack(id: String, title: String, artist: String, album: String, durationSec: Double, uri: String, label: String) =
    MusicTrack(
        id = id, title = title.ifBlank { "未知歌曲" }, artist = artist.ifBlank { "未知歌手" },
        album = album, duration = durationSec, sourceId = MusicSourceKind.PLUGIN.id,
        streamURL = uri, qualityLabel = label, entitlementName = MusicEntitlement.FULL.name,
        extraMeta = mapOf("sourceName" to label),
    )

internal data class LocalScanResult(val tracks: List<MusicTrack>, val diag: String)

private suspend fun scanLocalSongs(ctx: Context): LocalScanResult = withContext(Dispatchers.IO) {
    val out = mutableListOf<MusicTrack>()
    var diag = ""
    val collection = if (Build.VERSION.SDK_INT >= 29) {
        MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
    } else MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
    val proj = arrayOf(
        MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST,
        MediaStore.Audio.Media.ALBUM, MediaStore.Audio.Media.DURATION, MediaStore.Audio.Media.SIZE,
        MediaStore.Audio.Media.MIME_TYPE,
    )
    // 不再用 IS_MUSIC 过滤：HyperOS 上很多下载/导入音频 IS_MUSIC=0 会被漏掉。
    runCatching {
        ctx.contentResolver.query(
            collection, proj, null, null,
            "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE ASC",
        )?.use { c ->
            val iId = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val iT = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
            val iA = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
            val iAl = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
            val iD = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            val iS = c.getColumnIndex(MediaStore.Audio.Media.SIZE)
            val iM = c.getColumnIndex(MediaStore.Audio.Media.MIME_TYPE)
            var total = 0
            while (c.moveToNext() && out.size < 3000) {
                total++
                val durMs = c.getLong(iD)
                val size = if (iS >= 0) c.getLong(iS) else 0L
                val mime = if (iM >= 0) c.getString(iM).orEmpty() else ""
                // 只排除明显非歌曲：极短铃声/提示音（<10 秒且小文件）
                if (durMs in 1..9_999 && size in 1..200_000) continue
                if (mime.isNotEmpty() && !mime.startsWith("audio")) continue
                val id = c.getLong(iId)
                val uri = ContentUris.withAppendedId(collection, id).toString()
                out += localTrack(
                    "local:$id", c.getString(iT).orEmpty(), c.getString(iA).orEmpty(),
                    c.getString(iAl).orEmpty(), durMs / 1000.0, uri, "本地歌曲",
                )
            }
            diag = "媒体库共 $total 条音频"
        } ?: run { diag = "媒体库查询返回空（系统未索引或无权限）" }
    }.onFailure { diag = "媒体库查询失败：${it.javaClass.simpleName} ${it.message.orEmpty()}" }
    // 下载目录文件一并计入（未被系统索引时也能扫到）
    val known = out.map { it.title + "|" + it.artist }.toSet()
    val dl = scanDownloads(ctx).filter { (it.title + "|" + it.artist) !in known }
    if (dl.isNotEmpty()) diag += "，下载目录 ${dl.size} 首"
    LocalScanResult(out + dl, diag)
}

internal fun scanDownloads(ctx: Context): List<MusicTrack> =
    musicDownloadDir(ctx).listFiles()
        ?.filter { it.isFile && it.extension.lowercase() in AUDIO_EXTS && it.length() > 16_000 }
        ?.sortedByDescending { it.lastModified() }
        ?.map { f ->
            val name = f.nameWithoutExtension
            val parts = name.split(" - ", limit = 2)
            localTrack(
                "dl:${f.absolutePath}", parts.getOrNull(1) ?: name, parts.getOrNull(0).orEmpty(),
                "", 0.0, "file://${f.absolutePath}", "我的下载",
            )
        } ?: emptyList()

// ── WebDAV ────────────────────────────────────────────────────────────────
internal data class WebDavConfig(val url: String, val user: String, val pass: String)

internal fun loadWebDav(ctx: Context): WebDavConfig? {
    val p = ctx.getSharedPreferences("music_webdav", Context.MODE_PRIVATE)
    val url = p.getString("url", "").orEmpty()
    if (url.isBlank()) return null
    return WebDavConfig(url, p.getString("user", "").orEmpty(), p.getString("pass", "").orEmpty())
}

internal fun saveWebDav(ctx: Context, cfg: WebDavConfig?) {
    val e = ctx.getSharedPreferences("music_webdav", Context.MODE_PRIVATE).edit()
    if (cfg == null) e.clear() else e.putString("url", cfg.url).putString("user", cfg.user).putString("pass", cfg.pass)
    e.apply()
}

private fun webDavAuth(cfg: WebDavConfig): String =
    "Basic " + Base64.encodeToString("${cfg.user}:${cfg.pass}".toByteArray(), Base64.NO_WRAP)

/** PROPFIND depth=1 列目录音频；失败抛异常带 HTTP 码。 */
internal suspend fun listWebDavAudio(cfg: WebDavConfig): List<MusicTrack> = withContext(Dispatchers.IO) {
    val base = cfg.url.trimEnd('/') + "/"
    val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()
    val body = """<?xml version="1.0"?><propfind xmlns="DAV:"><prop><displayname/><getcontentlength/></prop></propfind>"""
        .toRequestBody("application/xml".toMediaType())
    val req = Request.Builder().url(base).method("PROPFIND", body)
        .header("Depth", "1").header("Authorization", webDavAuth(cfg)).build()
    client.newCall(req).execute().use { resp ->
        if (!resp.isSuccessful) error("WebDAV 返回 HTTP ${resp.code}，请检查地址与账号")
        val xml = resp.body?.string().orEmpty()
        val hrefs = Regex("<[^>]*href[^>]*>([^<]+)</[^>]*href>", RegexOption.IGNORE_CASE)
            .findAll(xml).map { it.groupValues[1].trim() }.toList()
        hrefs.mapNotNull { href ->
            val decoded = runCatching { URLDecoder.decode(href, "UTF-8") }.getOrDefault(href)
            val name = decoded.trimEnd('/').substringAfterLast('/')
            val ext = name.substringAfterLast('.', "").lowercase()
            if (ext !in AUDIO_EXTS) return@mapNotNull null
            val full = when {
                href.startsWith("http://") || href.startsWith("https://") -> href
                href.startsWith("/") -> {
                    val u = java.net.URL(base); "${u.protocol}://${u.host}${if (u.port > 0) ":${u.port}" else ""}$href"
                }
                else -> base + href
            }
            val stem = name.removeSuffix(".$ext").removeSuffix(".${ext.uppercase()}")
            val parts = stem.split(" - ", limit = 2)
            MusicTrack(
                id = "webdav:$full", title = parts.getOrNull(1) ?: stem,
                artist = parts.getOrNull(0).orEmpty(), sourceId = MusicSourceKind.PLUGIN.id,
                streamURL = full, qualityLabel = "网盘原声",
                entitlementName = MusicEntitlement.FULL.name,
                extraMeta = mapOf("sourceName" to "WebDAV 网盘", "header:Authorization" to webDavAuth(cfg)),
            )
        }
    }
}

@Composable
internal fun QingLocalTab(
    pad: Dp,
    topPad: Dp,
    bottomPad: Dp,
    onPlayTrack: (MusicTrack, List<MusicTrack>) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val ctx = LocalContext.current
    val player = IdjApp.instance.musicPlayer
    val scope = rememberCoroutineScope()
    var segment by remember { mutableIntStateOf(0) } // 0本地 1下载 2网盘
    var localSongs by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var downloads by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var davTracks by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var davCfg by remember { mutableStateOf(loadWebDav(ctx)) }
    var loading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var showDavDialog by remember { mutableStateOf(false) }
    var downloading by remember { mutableStateOf(false) }

    val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
    else Manifest.permission.READ_EXTERNAL_STORAGE
    var hasPerm by remember {
        mutableStateOf(ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED)
    }
    var pendingRescan by remember { mutableStateOf(false) }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasPerm = granted
        if (granted) pendingRescan = true
        else message = "未授权「音乐和音频」权限：请在系统设置→应用→X短剧→权限里允许后重新扫描"
    }

    fun refreshLocal() {
        // 每次现查权限（用户可能刚在系统设置里改过），授权后自动续扫
        hasPerm = ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) { permLauncher.launch(perm); return }
        scope.launch {
            loading = true
            val r = scanLocalSongs(ctx)
            localSongs = r.tracks
            loading = false
            message = if (localSongs.isEmpty())
                "未扫描到本地歌曲（${r.diag}）。若文件在手机里，可能是系统媒体库未索引，等一会儿或重启后再扫"
            else "已扫描 ${localSongs.size} 首本地歌曲（${r.diag}）"
        }
    }
    fun refreshDownloads() { downloads = scanDownloads(ctx) }
    LaunchedEffect(pendingRescan) {
        if (pendingRescan) { pendingRescan = false; refreshLocal() }
    }
    fun refreshDav() {
        val cfg = davCfg ?: run { showDavDialog = true; return }
        scope.launch {
            loading = true
            runCatching { listWebDavAudio(cfg) }
                .onSuccess { davTracks = it; message = "网盘目录 ${it.size} 首歌曲" }
                .onFailure { message = it.message ?: "WebDAV 连接失败" }
            loading = false
        }
    }

    LaunchedEffect(segment) {
        when (segment) {
            0 -> if (localSongs.isEmpty()) refreshLocal()
            1 -> refreshDownloads()
            2 -> if (davCfg != null && davTracks.isEmpty()) refreshDav()
        }
    }

    val current = player.currentTrack
    fun downloadCurrent() {
        val t = current ?: run { message = "先播放一首歌曲再下载"; return }
        val url = player.currentStreamUrl
        if (url.isBlank() || !(url.startsWith("http"))) { message = "当前线路不可下载"; return }
        if (player.activeEntitlement == MusicEntitlement.PREVIEW) { message = "当前是试听，不下载试听版"; return }
        message = MusicDownloadManager.enqueue(ctx, t, url) + "，在首页「下载」看进度"
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = pad, end = pad, top = topPad + 6.dp, bottom = bottomPad),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item("qing_local_hub") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    QingTile("本地歌曲", if (localSongs.isEmpty()) "扫描本机音乐" else "${localSongs.size} 首",
                        Icons.Rounded.FolderOpen, segment == 0, Modifier.weight(1f)) { segment = 0 }
                    QingTile("我的下载", if (downloads.isEmpty()) "下载的完整版" else "${downloads.size} 首",
                        Icons.Rounded.Download, segment == 1, Modifier.weight(1f)) { segment = 1 }
                    QingTile("网盘", davCfg?.let { "WebDAV 已配置" } ?: "WebDAV",
                        Icons.Rounded.Cloud, segment == 2, Modifier.weight(1f)) { segment = 2 }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    QingChip(if (segment == 2) "刷新网盘" else "重新扫描", Icons.Rounded.Refresh) {
                        when (segment) { 0 -> refreshLocal(); 1 -> refreshDownloads(); else -> refreshDav() }
                    }
                    if (segment == 1) {
                        QingChip(if (downloading) "下载中…" else "下载当前歌曲", Icons.Rounded.Download) {
                            if (!downloading) downloadCurrent()
                        }
                    }
                    if (segment == 2) {
                        QingChip(if (davCfg == null) "添加 WebDAV" else "修改 WebDAV", Icons.Rounded.Cloud) { showDavDialog = true }
                    }
                    if (loading) CircularProgressIndicator(Modifier.size(16.dp), color = CodaTheme.accent, strokeWidth = 2.dp)
                }
                message?.let { Text(it, fontSize = 12.5.sp, color = CodaTheme.secondary) }
                if (segment == 2 && davCfg == null) {
                    Text(
                        "支持 WebDAV 网盘（如坚果云）在线播放目录里的歌曲。夸克/UC 网盘暂未接入。",
                        fontSize = 12.5.sp, color = CodaTheme.tertiary,
                    )
                }
            }
        }
        val list = when (segment) { 0 -> localSongs; 1 -> downloads; else -> davTracks }
        if (list.isEmpty() && !loading) {
            item("qing_local_empty") {
                Text(
                    when (segment) {
                        0 -> "暂无本地歌曲，点「重新扫描」并允许读取音乐权限"
                        1 -> "暂无下载，播放完整版后点「下载当前歌曲」"
                        else -> if (davCfg == null) "先添加 WebDAV 网盘" else "网盘目录暂无歌曲，点「刷新网盘」"
                    },
                    fontSize = 13.5.sp, color = CodaTheme.secondary,
                    modifier = Modifier.padding(vertical = 24.dp),
                )
            }
        }
        itemsIndexed(list, key = { _, t -> t.id }) { idx, t ->
            CodaTrackRow(rank = idx + 1, track = t, onClick = { onPlayTrack(t, list) })
        }
        item("qing_local_import") {
            Spacer(Modifier.height(4.dp))
            Text(
                "导入音源配置 ›", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = CodaTheme.accent,
                modifier = Modifier.clickable(onClick = onOpenSettings).padding(vertical = 8.dp),
            )
        }
    }

    if (showDavDialog) {
        var url by remember { mutableStateOf(davCfg?.url.orEmpty()) }
        var user by remember { mutableStateOf(davCfg?.user.orEmpty()) }
        var pass by remember { mutableStateOf(davCfg?.pass.orEmpty()) }
        AlertDialog(
            onDismissRequest = { showDavDialog = false },
            containerColor = CodaTheme.surface,
            title = { Text("WebDAV 网盘", color = CodaTheme.fg, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(url, { url = it }, label = { Text("目录地址 https://…/dav/音乐") },
                        singleLine = true, modifier = Modifier.fillMaxWidth().gradientFieldBorder(),
                        colors = gradientTextFieldColors())
                    OutlinedTextField(user, { user = it }, label = { Text("账号") },
                        singleLine = true, modifier = Modifier.fillMaxWidth().gradientFieldBorder(),
                        colors = gradientTextFieldColors())
                    OutlinedTextField(pass, { pass = it }, label = { Text("密码 / 应用密码") },
                        singleLine = true, modifier = Modifier.fillMaxWidth().gradientFieldBorder(),
                        colors = gradientTextFieldColors())
                    Text("仅保存在本机。夸克/UC 网盘暂未接入。", fontSize = 11.5.sp, color = CodaTheme.tertiary)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val cfg = WebDavConfig(url.trim(), user.trim(), pass)
                    saveWebDav(ctx, cfg); davCfg = cfg; showDavDialog = false; refreshDav()
                }) { Text("保存并连接", color = CodaTheme.accent, fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                Row {
                    if (davCfg != null) TextButton(onClick = {
                        saveWebDav(ctx, null); davCfg = null; davTracks = emptyList(); showDavDialog = false
                    }) { Text("删除", color = CodaTheme.heart) }
                    TextButton(onClick = { showDavDialog = false }) { Text("取消", color = CodaTheme.secondary) }
                }
            },
        )
    }
}

@Composable
private fun QingTile(
    title: String, subtitle: String, icon: ImageVector, selected: Boolean,
    modifier: Modifier = Modifier, onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = modifier.clip(shape)
            .background(if (selected) CodaTheme.fill else CodaTheme.surface)
            .border(0.5.dp, gradientBorderBrush(if (selected) CodaTheme.accent else CodaTheme.divider), shape)
            .clickable(onClick = onClick).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, null, tint = CodaTheme.accent, modifier = Modifier.size(22.dp))
        Text(title, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = CodaTheme.fg)
        Text(subtitle, fontSize = 11.5.sp, color = CodaTheme.secondary, maxLines = 1)
    }
}

@Composable
private fun QingChip(label: String, icon: ImageVector, onClick: () -> Unit) {
    Row(
        modifier = Modifier.clip(CircleShape).background(CodaTheme.fill)
            .border(0.5.dp, gradientBorderBrush(CodaTheme.divider), CircleShape)
            .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(icon, null, tint = CodaTheme.accent, modifier = Modifier.size(14.dp))
        Text(label, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = CodaTheme.fg)
    }
}
