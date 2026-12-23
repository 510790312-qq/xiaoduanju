package app.iduanju.music

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

private fun fmtMs(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(s / 60, s % 60)
}

/** MV 真视频播放页：网易云直链 + ExoPlayer，进度/暂停/清晰度/横屏全屏，失败明示阶段。 */
@Composable
internal fun QingMvPlayerPage(mv: QingSearchItem, localUrl: String? = null, onBack: () -> Unit) {
    val ctx = LocalContext.current
    var current by remember(mv.id) { mutableStateOf(mv) }
    var local by remember(mv.id) { mutableStateOf(localUrl) }
    var recommendations by remember(mv.id) { mutableStateOf<List<QingSearchItem>>(emptyList()) }
    var urls by remember(current.id) { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var qualityIdx by remember(current.id) { mutableStateOf(0) }
    var error by remember(current.id) { mutableStateOf<String?>(null) }
    var loading by remember(current.id) { mutableStateOf(true) }
    var playing by remember(current.id) { mutableStateOf(false) }
    var position by remember(current.id) { mutableLongStateOf(0L) }
    var duration by remember(current.id) { mutableLongStateOf(0L) }
    var buffering by remember(current.id) { mutableStateOf(false) }
    var landscape by remember(current.id) { mutableStateOf(false) }
    var scrubbing by remember(current.id) { mutableStateOf<Float?>(null) }
    var firstFrame by remember(current.id) { mutableStateOf(false) }
    var downloadNotice by remember(current.id) { mutableStateOf<String?>(null) }

    val player = remember(current.id) { ExoPlayer.Builder(ctx).build() }
    DisposableEffect(current.id) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) { playing = isPlaying }
            override fun onPlaybackStateChanged(state: Int) {
                buffering = state == Player.STATE_BUFFERING
                if (state == Player.STATE_READY) duration = player.duration.coerceAtLeast(0)
            }
            override fun onRenderedFirstFrame() { firstFrame = true }
            override fun onPlayerError(e: PlaybackException) {
                error = "MV 播放失败（${e.errorCodeName}）：${e.message ?: "直链不可用"}，可换清晰度重试"
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
            ctx.findActivity()?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    LaunchedEffect(current.id) {
        if (local != null) { urls = listOf("本地" to local!!); loading = false; return@LaunchedEffect }
        loading = true; error = null
        runCatching { withContext(Dispatchers.IO) { MusicProviderHub.resolveMvUrls(current.id) } }
            .onSuccess { urls = it }
            .onFailure { error = it.message ?: "MV 解析失败" }
        loading = false
    }
    LaunchedEffect(urls, qualityIdx) {
        val url = urls.getOrNull(qualityIdx)?.second ?: return@LaunchedEffect
        firstFrame = false
        val pos = player.currentPosition
        player.setMediaItem(MediaItem.fromUri(url))
        player.prepare()
        if (pos > 0) player.seekTo(pos)
        player.playWhenReady = true
    }
    LaunchedEffect(current.id) {
        while (true) {
            if (scrubbing == null) position = player.currentPosition.coerceAtLeast(0)
            if (player.duration > 0) duration = player.duration
            delay(500)
        }
    }

    // 首帧看门狗：有声无画 6 秒自动降一档清晰度重试，全档无画明示阶段。
    LaunchedEffect(urls, qualityIdx, firstFrame) {
        if (urls.isEmpty() || firstFrame) return@LaunchedEffect
        delay(6000)
        if (!firstFrame && player.isPlaying) {
            if (qualityIdx < urls.lastIndex) { error = null; qualityIdx += 1 }
            else error = "MV 有声音无画面（视频轨未渲染），请换清晰度或稍后重试"
        }
    }

    LaunchedEffect(current.id) {
        recommendations = withContext(Dispatchers.IO) {
            val kw = listOf(current.subtitle, "热门").filter { it.isNotBlank() }.distinct()
            kw.flatMap { k -> runCatching { MusicProviderHub.searchMvs(k) }.getOrDefault(emptyList()) }
                .distinctBy { it.id }.filter { it.id != current.id }.take(20)
        }
    }

    Column(Modifier.fillMaxSize().background(Color.Black)) {
        if (!landscape) Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.ArrowBack, "返回", tint = Color.White,
                modifier = Modifier.size(26.dp).clickable(onClick = onBack))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(current.title, color = Color.White, fontSize = 16.sp,
                    fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(current.subtitle, color = Color.White.copy(alpha = 0.6f), fontSize = 12.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (local == null) Icon(
                Icons.Rounded.Download, "下载 MV", tint = Color.White,
                modifier = Modifier.size(26.dp).clickable {
                    val cur = urls.getOrNull(qualityIdx)
                    downloadNotice = if (cur == null) "直链还没解析好，稍后再点下载"
                    else MusicDownloadManager.enqueueMv(ctx, current, cur.first, cur.second) +
                        "，在下载管理看进度"
                },
            )
        }
        Box(
            Modifier.fillMaxWidth()
                .then(if (landscape) Modifier.weight(1f) else Modifier.aspectRatio(16f / 9f))
                .background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            // 必须用 TextureView 版 PlayerView（与主播放器同款布局）：默认 SurfaceView 在 Compose
            // 黑底下被挖洞遮盖，只出声音黑屏（build 163 真机反馈）。
            AndroidView(
                factory = { c ->
                    (android.view.LayoutInflater.from(c)
                        .inflate(app.iduanju.R.layout.player_texture_view, null) as PlayerView).apply {
                        useController = false
                        setBackgroundColor(android.graphics.Color.TRANSPARENT)
                        setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                        setKeepContentOnPlayerReset(true)
                        resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
                        layoutParams = android.widget.FrameLayout.LayoutParams(
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        this.player = player
                        (videoSurfaceView as? android.view.TextureView)?.isOpaque = true
                    }
                },
                update = { view ->
                    if (view.player !== player) view.player = player
                    view.findViewById<android.view.View>(androidx.media3.ui.R.id.exo_content_frame)
                        ?.requestLayout()
                },
                onRelease = { it.player = null },
                modifier = Modifier.fillMaxSize(),
            )
            when {
                loading -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = Color.White, modifier = Modifier.size(34.dp))
                    Spacer(Modifier.height(10.dp))
                    Text("正在解析 MV 直链…", color = Color.White, fontSize = 13.sp)
                }
                error != null -> Column(
                    Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(error!!, color = Color.White, fontSize = 14.sp)
                    Spacer(Modifier.height(12.dp))
                    Text("返回", color = Color(0xFF6FBFB8), fontSize = 14.sp,
                        modifier = Modifier.clip(RoundedCornerShape(50))
                            .background(Color.White.copy(alpha = 0.12f))
                            .clickable(onClick = onBack)
                            .padding(horizontal = 20.dp, vertical = 8.dp))
                }
                buffering -> CircularProgressIndicator(color = Color.White, modifier = Modifier.size(34.dp))
            }
            if (landscape) Icon(
                Icons.Rounded.ArrowBack, "返回", tint = Color.White,
                modifier = Modifier.align(Alignment.TopStart).padding(12.dp).size(26.dp)
                    .clickable(onClick = onBack),
            )
        }
        downloadNotice?.let { n ->
            Text(n, color = Color(0xFF6FBFB8), fontSize = 12.5.sp,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp))
        }
        if (urls.isNotEmpty()) Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(42.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.14f))
                        .clickable { if (player.isPlaying) player.pause() else player.play() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        if (playing) "暂停" else "播放", tint = Color.White, modifier = Modifier.size(26.dp),
                    )
                }
                Spacer(Modifier.width(10.dp))
                Text(fmtMs(scrubbing?.let { (it * duration).toLong() } ?: position),
                    color = Color.White, fontSize = 12.sp)
                Slider(
                    value = scrubbing ?: if (duration > 0) position.toFloat() / duration else 0f,
                    onValueChange = { scrubbing = it },
                    onValueChangeFinished = {
                        scrubbing?.let { player.seekTo((it * duration).toLong()) }
                        scrubbing = null
                    },
                    modifier = Modifier.weight(1f),
                    colors = SliderDefaults.colors(
                        thumbColor = Color(0xFF6FBFB8), activeTrackColor = Color(0xFF6FBFB8),
                        inactiveTrackColor = Color.White.copy(alpha = 0.25f),
                    ),
                )
                Text(fmtMs(duration), color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
                Spacer(Modifier.width(6.dp))
                Icon(
                    if (landscape) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                    if (landscape) "退出全屏" else "横屏全屏", tint = Color.White,
                    modifier = Modifier.size(26.dp).clickable {
                        landscape = !landscape
                        ctx.findActivity()?.requestedOrientation = if (landscape)
                            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    },
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 4.dp),
            ) {
                urls.forEachIndexed { i, (label, _) ->
                    val selected = i == qualityIdx
                    Text(
                        "${label}p", fontSize = 12.5.sp,
                        color = if (selected) Color.Black else Color.White,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                        modifier = Modifier.clip(RoundedCornerShape(50))
                            .background(if (selected) CodaTheme.accent else Color.White.copy(alpha = 0.14f))
                            .clickable { if (i != qualityIdx) { error = null; qualityIdx = i } }
                            .padding(horizontal = 12.dp, vertical = 5.dp),
                    )
                }
            }
        }
        if (!landscape && recommendations.isNotEmpty()) Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("相关推荐", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            QingMvList(recommendations, "") { next ->
                local = null; error = null; qualityIdx = 0; downloadNotice = null
                current = next
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** 青听式 MV 双列瀑布流：两列交错排布，封面 16:9 + 时长 + 标题/歌手，点击进视频播放页。 */
@Composable
internal fun QingMvList(mvs: List<QingSearchItem>, emptyText: String, onOpen: (QingSearchItem) -> Unit) {
    if (mvs.isEmpty()) {
        Text(emptyText, fontSize = 13.5.sp, color = CodaTheme.secondary)
        return
    }
    val ctx = LocalContext.current
    var favorites by remember {
        mutableStateOf(
            ctx.getSharedPreferences("qing_mv", Context.MODE_PRIVATE)
                .getStringSet("favorites", emptySet())?.toSet() ?: emptySet()
        )
    }
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        for (col in 0..1) {
            Column(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                mvs.filterIndexed { i, _ -> i % 2 == col }.forEach { mv ->
                    QingMvCard(mv, mv.id in favorites, onToggleFavorite = {
                        val next = if (mv.id in favorites) favorites - mv.id else favorites + mv.id
                        favorites = next
                        ctx.getSharedPreferences("qing_mv", Context.MODE_PRIVATE)
                            .edit().putStringSet("favorites", next).apply()
                    }) { onOpen(mv) }
                }
            }
        }
    }
}

@Composable
private fun QingMvCard(mv: QingSearchItem, favorite: Boolean, onToggleFavorite: () -> Unit, onClick: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(CodaTheme.surface)
            .clickable(onClick = onClick).padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(8.dp)).background(CodaTheme.fill),
        ) {
            YMCoverImage(mv.coverURL, Modifier.fillMaxSize(), corner = 8.dp)
            Box(
                Modifier.align(Alignment.Center).size(34.dp).clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.45f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.PlayArrow, null, tint = Color.White, modifier = Modifier.size(20.dp))
            }
            if (mv.extra.isNotBlank()) Text(
                mv.extra, fontSize = 10.sp, color = Color.White,
                modifier = Modifier.align(Alignment.BottomEnd).padding(5.dp)
                    .clip(RoundedCornerShape(5.dp)).background(Color.Black.copy(alpha = 0.55f))
                    .padding(horizontal = 5.dp, vertical = 1.dp),
            )
            Text(
                "HOT", fontSize = 9.sp, fontWeight = FontWeight.Bold, color = Color.White,
                modifier = Modifier.align(Alignment.TopStart).padding(5.dp)
                    .clip(RoundedCornerShape(50)).background(Color(0xFFFF4D6D))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
            Box(
                Modifier.align(Alignment.TopEnd).padding(4.dp).size(28.dp).clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.35f)).clickable(onClick = onToggleFavorite),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    if (favorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                    if (favorite) "取消收藏" else "收藏",
                    tint = if (favorite) Color(0xFFFF4D6D) else Color.White,
                    modifier = Modifier.size(16.dp),
                )
            }
            if (mv.playCount.isNotBlank()) Row(
                Modifier.align(Alignment.BottomStart).padding(5.dp)
                    .clip(RoundedCornerShape(5.dp)).background(Color.Black.copy(alpha = 0.55f))
                    .padding(horizontal = 5.dp, vertical = 1.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Icon(Icons.Rounded.PlayArrow, null, tint = Color.White, modifier = Modifier.size(10.dp))
                Text(mv.playCount, fontSize = 10.sp, color = Color.White)
            }
        }
        Text(mv.title, fontSize = 13.5.sp, fontWeight = FontWeight.Medium,
            color = CodaTheme.fg, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (mv.subtitle.isNotBlank()) Text(mv.subtitle, fontSize = 11.5.sp, color = CodaTheme.secondary,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
