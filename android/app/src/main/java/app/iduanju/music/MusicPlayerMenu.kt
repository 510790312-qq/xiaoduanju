package app.iduanju.music

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** 播放页菜单与设置（右上三点）：下载/桌面歌词/定时/评论/加入歌单 +
 *  歌词设置/显示方式/播放器主题/自定义封面/屏幕常亮，设置持久化。 */
object MusicPlayerPrefs {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("music_player_prefs", Context.MODE_PRIVATE)
    // 歌词显示方式：word 逐字（默认优先）/ line 逐行 / dual 双行
    fun lyricMode(ctx: Context) = prefs(ctx).getString("lyric_mode", "word") ?: "word"
    fun setLyricMode(ctx: Context, v: String) = prefs(ctx).edit().putString("lyric_mode", v).apply()
    fun lyricFontScale(ctx: Context) = prefs(ctx).getFloat("lyric_font", 1f)
    fun setLyricFontScale(ctx: Context, v: Float) = prefs(ctx).edit().putFloat("lyric_font", v).apply()
    fun showTrans(ctx: Context) = prefs(ctx).getBoolean("lyric_trans", true)
    fun setShowTrans(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("lyric_trans", v).apply()
    fun showRoma(ctx: Context) = prefs(ctx).getBoolean("lyric_roma", false)
    fun setShowRoma(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("lyric_roma", v).apply()
    // 主题：cover 封面渐变 / black 纯黑 / accent 主题色
    fun theme(ctx: Context) = prefs(ctx).getString("player_theme", "cover") ?: "cover"
    fun setTheme(ctx: Context, v: String) = prefs(ctx).edit().putString("player_theme", v).apply()
    fun keepScreenOn(ctx: Context) = prefs(ctx).getBoolean("keep_screen_on", false)
    fun setKeepScreenOn(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("keep_screen_on", v).apply()
    fun customCover(ctx: Context, trackId: String) =
        prefs(ctx).getString("cover_$trackId", null)?.takeIf { it.isNotBlank() }
    fun setCustomCover(ctx: Context, trackId: String, uri: String?) {
        val e = prefs(ctx).edit()
        if (uri.isNullOrBlank()) e.remove("cover_$trackId") else e.putString("cover_$trackId", uri)
        e.apply()
    }
    fun desktopLyrics(ctx: Context) = prefs(ctx).getBoolean("desktop_lyrics", false)
    fun setDesktopLyrics(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("desktop_lyrics", v).apply()
}

/** 桌面歌词悬浮窗（需悬浮窗权限，无权限明示并跳系统设置）。 */
object DesktopLyricsOverlay {
    private var view: TextView? = null
    val showing get() = view != null
    fun show(ctx: Context): Boolean {
        if (view != null) return true
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(ctx)) return false
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val tv = TextView(ctx).apply {
            text = "桌面歌词"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 16f
            setShadowLayer(6f, 0f, 2f, 0xCC000000.toInt())
            setPadding(36, 18, 36, 18)
            setBackgroundColor(0x66000000)
            gravity = Gravity.CENTER
        }
        val type = if (Build.VERSION.SDK_INT >= 26)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = 220 }
        return runCatching { wm.addView(tv, lp); view = tv; true }.getOrDefault(false)
    }
    fun update(text: String) { view?.text = text }
    fun hide(ctx: Context) {
        val v = view ?: return
        runCatching {
            (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(v)
        }
        view = null
    }
}

data class MusicComment(val user: String, val avatar: String, val content: String, val liked: Int)

internal suspend fun fetchMusicComments(track: MusicTrack, store: MusicStore): List<MusicComment> =
    withContext(Dispatchers.IO) {
        // 网易云评论接口；非网易云曲目先按歌名+歌手搜网易云 id 再取评论。
        var id = track.sourceTrackId.filter { it.isDigit() }
        if (track.source != MusicSourceKind.NETEASE || id.isBlank()) {
            val found = runCatching {
                MusicProviderHub.searchPage(
                    "${track.title} ${track.artist}", 1, 10,
                    listOf(MusicSourceKind.NETEASE), emptyList(), store.cookieMap(),
                ).tracks.firstOrNull { it.source == MusicSourceKind.NETEASE }
            }.getOrNull()
            id = found?.sourceTrackId?.filter { it.isDigit() }.orEmpty()
        }
        if (id.isBlank()) return@withContext emptyList()
        val client = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS).build()
        val req = Request.Builder()
            .url("https://music.163.com/api/v1/resource/comments/R_SO_4_$id?limit=30")
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36")
            .header("Referer", "https://music.163.com/")
            .build()
        val body = client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) error("HTTP ${r.code}")
            r.body?.string().orEmpty()
        }
        val root = JSONObject(body)
        val arr = root.optJSONArray("hotComments")?.takeIf { it.length() > 0 }
            ?: root.optJSONArray("comments") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                val content = c.optString("content").trim()
                if (content.isEmpty()) continue
                val u = c.optJSONObject("user")
                add(MusicComment(
                    user = u?.optString("nickname").orEmpty().ifBlank { "听友" },
                    avatar = u?.optString("avatarUrl").orEmpty().replace("http://", "https://"),
                    content = content,
                    liked = c.optInt("likedCount"),
                ))
            }
        }
    }

/** 菜单动作弹层。action: download/desktop/timer/comments/addPlaylist/settings */
@Composable
fun MusicPlayerMenuDialogs(
    action: String?,
    track: MusicTrack,
    player: MusicPlayerController,
    store: MusicStore,
    onDismiss: () -> Unit,
    onPrefsChanged: () -> Unit,
    onOpenSleep: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var notice by remember(action, track.id) { mutableStateOf<String?>(null) }
    var busy by remember(action, track.id) { mutableStateOf(false) }
    when (action) {
        null -> Unit
        "timer" -> LaunchedEffect(Unit) { onDismiss(); onOpenSleep() }
        "download" -> LaunchedEffect(Unit) {
            val url = player.currentStreamUrl
            notice = when {
                url.isBlank() || !url.startsWith("http") -> "当前线路不可下载"
                player.activeEntitlement == MusicEntitlement.PREVIEW -> "当前是试听，不下载试听版"
                else -> {
                    busy = true
                    val r = withContext(Dispatchers.IO) {
                        runCatching {
                            val ext = url.substringBefore('?').substringAfterLast('.', "mp3").lowercase()
                                .takeIf { it in setOf("mp3", "flac", "m4a", "aac", "ogg", "opus", "wav") } ?: "mp3"
                            val safe = "${track.artist} - ${track.title}"
                                .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                            var dest = File(musicDownloadDir(ctx), "$safe.$ext")
                            var n = 1
                            while (dest.exists()) dest = File(musicDownloadDir(ctx), "$safe (${n++}).$ext")
                            val client = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
                            client.newCall(Request.Builder().url(url)
                                .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36")
                                .build()).execute().use { resp ->
                                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                                val body = resp.body ?: error("空响应")
                                dest.outputStream().use { out -> body.byteStream().copyTo(out) }
                            }
                            if (dest.length() <= 16_000) { dest.delete(); error("文件异常") }
                            dest.name
                        }
                    }
                    busy = false
                    r.fold({ "已下载 $it（我的下载）" }, { "下载失败：${it.message}" })
                }
            }
        }
        else -> Unit
    }
    if (action == null || action == "timer") return
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF141418),
        title = {
            Text(
                when (action) {
                    "download" -> "下载"
                    "desktop" -> "桌面歌词"
                    "comments" -> "评论"
                    "addPlaylist" -> "加入歌单"
                    else -> "播放器设置"
                },
                color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold,
            )
        },
        text = {
            Column(
                Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (busy) Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CircularProgressIndicator(Modifier.size(18.dp), color = YMColors.Lime, strokeWidth = 2.dp)
                    Text("处理中…", color = Color.White.copy(alpha = 0.72f), fontSize = 13.sp)
                }
                notice?.let { Text(it, color = Color.White.copy(alpha = 0.85f), fontSize = 13.5.sp) }
                when (action) {
                    "desktop" -> {
                        var on by remember { mutableStateOf(MusicPlayerPrefs.desktopLyrics(ctx) && DesktopLyricsOverlay.showing) }
                        MenuSwitchRow("桌面歌词悬浮窗", "切到其他应用也显示当前歌词", on) { v ->
                            if (v) {
                                if (DesktopLyricsOverlay.show(ctx)) {
                                    on = true; MusicPlayerPrefs.setDesktopLyrics(ctx, true)
                                    notice = "已开启，歌词显示在屏幕下方"
                                } else {
                                    notice = "需要悬浮窗权限，点下面去授权后回来再开"
                                }
                            } else {
                                DesktopLyricsOverlay.hide(ctx)
                                on = false; MusicPlayerPrefs.setDesktopLyrics(ctx, false)
                                notice = "已关闭"
                            }
                        }
                        Text("去授权悬浮窗 ›", color = YMColors.Lime, fontSize = 13.5.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.clickable {
                                runCatching {
                                    ctx.startActivity(
                                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                            Uri.parse("package:${ctx.packageName}"))
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                            }.padding(vertical = 4.dp))
                    }
                    "comments" -> {
                        var comments by remember(track.id) { mutableStateOf<List<MusicComment>?>(null) }
                        var error by remember(track.id) { mutableStateOf<String?>(null) }
                        LaunchedEffect(track.id) {
                            runCatching { fetchMusicComments(track, store) }
                                .onSuccess { comments = it }
                                .onFailure { error = it.message; comments = emptyList() }
                        }
                        when {
                            comments == null -> Text("正在加载评论…", color = Color.White.copy(alpha = 0.7f), fontSize = 13.sp)
                            comments!!.isEmpty() -> Text(
                                error?.let { "评论加载失败：$it" } ?: "暂无评论（该曲目在网易云无评论数据）",
                                color = Color.White.copy(alpha = 0.7f), fontSize = 13.sp)
                            else -> comments!!.forEach { c ->
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    YMCoverImage(c.avatar, Modifier.size(34.dp), corner = 17.dp)
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(c.user, color = Color.White.copy(alpha = 0.62f), fontSize = 12.sp)
                                        Text(c.content, color = Color.White, fontSize = 13.5.sp)
                                        if (c.liked > 0) Text("♥ ${c.liked}", color = Color.White.copy(alpha = 0.5f), fontSize = 11.5.sp)
                                    }
                                }
                            }
                        }
                    }
                    "addPlaylist" -> {
                        var newName by remember { mutableStateOf("") }
                        if (store.playlists.isEmpty()) {
                            Text("还没有歌单，先新建一个。", color = Color.White.copy(alpha = 0.7f), fontSize = 13.sp)
                        }
                        store.playlists.forEach { pl ->
                            val has = pl.tracks.any { it.id == track.id }
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                    .background(Color.White.copy(alpha = 0.07f))
                                    .clickable(enabled = !has) {
                                        store.addTrack(track, pl.id)
                                        notice = "已加入「${pl.name}」"
                                    }.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(pl.name, color = Color.White, fontSize = 14.5.sp,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("${pl.tracks.size} 首", color = Color.White.copy(alpha = 0.55f), fontSize = 12.sp)
                                }
                                Text(if (has) "已在歌单" else "加入",
                                    color = if (has) Color.White.copy(alpha = 0.45f) else YMColors.Lime,
                                    fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            androidx.compose.material3.OutlinedTextField(
                                newName, { newName = it }, placeholder = { Text("新建歌单名称") },
                                singleLine = true, modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = {
                                val pl = store.createPlaylist(newName, listOf(track))
                                newName = ""
                                notice = "已新建「${pl.name}」并加入"
                            }) { Text("新建并加入", color = YMColors.Lime, fontWeight = FontWeight.Bold) }
                        }
                    }
                    "settings" -> {
                        var mode by remember { mutableStateOf(MusicPlayerPrefs.lyricMode(ctx)) }
                        var font by remember { mutableStateOf(MusicPlayerPrefs.lyricFontScale(ctx)) }
                        var trans by remember { mutableStateOf(MusicPlayerPrefs.showTrans(ctx)) }
                        var roma by remember { mutableStateOf(MusicPlayerPrefs.showRoma(ctx)) }
                        var theme by remember { mutableStateOf(MusicPlayerPrefs.theme(ctx)) }
                        var keepOn by remember { mutableStateOf(MusicPlayerPrefs.keepScreenOn(ctx)) }
                        var hasCustomCover by remember(track.id) {
                            mutableStateOf(MusicPlayerPrefs.customCover(ctx, track.id) != null)
                        }
                        val picker = rememberLauncherForActivityResult(
                            ActivityResultContracts.OpenDocument()
                        ) { uri ->
                            if (uri != null) {
                                runCatching {
                                    ctx.contentResolver.takePersistableUriPermission(
                                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                MusicPlayerPrefs.setCustomCover(ctx, track.id, uri.toString())
                                hasCustomCover = true
                                notice = "已设置自定义封面"
                                onPrefsChanged()
                            }
                        }
                        Text("歌词显示方式", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.5.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("word" to "逐字", "line" to "逐行", "dual" to "双行").forEach { (v, label) ->
                                MenuChip(label, mode == v) {
                                    mode = v; MusicPlayerPrefs.setLyricMode(ctx, v); onPrefsChanged()
                                }
                            }
                        }
                        Text("逐字优先：当前行按播放进度逐字点亮（无逐字时间轴时按行时长估算）",
                            color = Color.White.copy(alpha = 0.55f), fontSize = 12.sp)
                        Text("歌词字号", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.5.sp)
                        Slider(value = font, onValueChange = { font = it },
                            onValueChangeFinished = {
                                MusicPlayerPrefs.setLyricFontScale(ctx, font); onPrefsChanged()
                            }, valueRange = 0.8f..1.4f)
                        MenuSwitchRow("显示翻译", "歌词下方显示译文", trans) {
                            trans = it; MusicPlayerPrefs.setShowTrans(ctx, it); onPrefsChanged()
                        }
                        MenuSwitchRow("显示音译", "歌词上方显示罗马音", roma) {
                            roma = it; MusicPlayerPrefs.setShowRoma(ctx, it); onPrefsChanged()
                        }
                        Text("播放器页主题", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.5.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("cover" to "封面渐变", "black" to "纯黑", "accent" to "主题色").forEach { (v, label) ->
                                MenuChip(label, theme == v) {
                                    theme = v; MusicPlayerPrefs.setTheme(ctx, v); onPrefsChanged()
                                }
                            }
                        }
                        MenuSwitchRow("屏幕常亮", "播放页打开时不息屏", keepOn) {
                            keepOn = it; MusicPlayerPrefs.setKeepScreenOn(ctx, it); onPrefsChanged()
                        }
                        Row(verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text("自定义播放器封面", color = Color.White, fontSize = 14.5.sp,
                                    fontWeight = FontWeight.Medium)
                                Text(if (hasCustomCover) "当前歌曲已用自定义封面" else "为当前歌曲选一张图片作封面",
                                    color = Color.White.copy(alpha = 0.55f), fontSize = 12.sp)
                            }
                            TextButton(onClick = { picker.launch(arrayOf("image/*")) }) {
                                Text("选择图片", color = YMColors.Lime, fontWeight = FontWeight.Bold)
                            }
                            if (hasCustomCover) TextButton(onClick = {
                                MusicPlayerPrefs.setCustomCover(ctx, track.id, null)
                                hasCustomCover = false
                                notice = "已恢复原封面"
                                onPrefsChanged()
                            }) { Text("恢复", color = Color.White.copy(alpha = 0.8f)) }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭", color = YMColors.Lime, fontWeight = FontWeight.Bold) }
        },
    )
}

@Composable
private fun MenuChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Text(label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
        color = if (selected) Color(0xFF0A0A0D) else Color.White,
        modifier = Modifier.clip(CircleShape)
            .background(if (selected) YMColors.Lime else Color.White.copy(alpha = 0.12f))
            .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 7.dp))
}

@Composable
private fun MenuSwitchRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, color = Color.White, fontSize = 14.5.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = Color.White.copy(alpha = 0.55f), fontSize = 12.sp)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
