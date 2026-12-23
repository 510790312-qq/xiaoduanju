package app.iduanju.music

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.Replay10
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import app.iduanju.ui.player.claimExternalPlayerWindow
import app.iduanju.ui.player.defaultAppOrientation
import app.iduanju.ui.player.keepScreenOn
import app.iduanju.ui.player.releaseExternalPlayerWindow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** MV 横屏全屏时为 true：RootScreen 据此隐藏主底栏与全局迷你播放条，退出即恢复。 */
object MvFullscreenState {
    val active = mutableStateOf(false)
}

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

/** 恢复系统栏与栏图标明暗（生效模式手动浅/深优先，与主播放器退出时一致）。 */
private fun restoreSystemBars(activity: Activity?, ctx: Context) {
    val w = activity?.window ?: return
    val ic = WindowCompat.getInsetsController(w, w.decorView)
    ic.show(WindowInsetsCompat.Type.systemBars())
    val sysDark = (ctx.resources.configuration.uiMode and
        android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
        android.content.res.Configuration.UI_MODE_NIGHT_YES
    val effDark = app.iduanju.ui.theme.resolveDark(app.iduanju.ui.theme.ThemePref.mode, sysDark)
    ic.isAppearanceLightStatusBars = !effDark
    ic.isAppearanceLightNavigationBars = !effDark
}

/** MV 真视频播放页：网易云直链 + ExoPlayer，进度/暂停/清晰度/横屏全屏，失败明示阶段。 */
@Composable
internal fun QingMvPlayerPage(mv: QingSearchItem, localUrl: String? = null, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val activity = remember(ctx) { ctx.findActivity() }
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
    // 全屏态不随推荐切换重置：横屏里点推荐继续横屏播。
    var landscape by remember { mutableStateOf(false) }
    var showControls by remember { mutableStateOf(true) }
    var scrubbing by remember(current.id) { mutableStateOf<Float?>(null) }
    var firstFrame by remember(current.id) { mutableStateOf(false) }
    var downloadNotice by remember(current.id) { mutableStateOf<String?>(null) }
    var favorite by remember(current.id) {
        mutableStateOf(current.id in (ctx.getSharedPreferences("qing_mv", Context.MODE_PRIVATE)
            .getStringSet("favorites", emptySet()) ?: emptySet()))
    }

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
        }
    }

    // 占住窗口所有权：否则 MainActivity.onConfigurationChanged 见方向变化会把非主播放器页
    // 强制拉回竖屏，MV 点全屏刚转横屏就被撤销（build 165 不能全屏根因）。
    // 离开页面统一恢复：方向回默认（手机竖屏）、系统栏显示、外壳底栏恢复、常亮关闭。
    DisposableEffect(Unit) {
        claimExternalPlayerWindow()
        onDispose {
            MvFullscreenState.active.value = false
            keepScreenOn(activity, false)
            activity?.let { act ->
                val restore = defaultAppOrientation(act)
                if (act.requestedOrientation != restore) act.requestedOrientation = restore
            }
            restoreSystemBars(activity, ctx)
            releaseExternalPlayerWindow()
        }
    }

    // 全屏开关：固定横屏（同主播放器，不用 SENSOR_LANDSCAPE 防躺握翻转）+ 沉浸隐藏系统栏
    // （滑动可临时唤出）；退出回默认方向并恢复系统栏。
    LaunchedEffect(landscape) {
        MvFullscreenState.active.value = landscape
        showControls = true
        val act = activity ?: return@LaunchedEffect
        val target = if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else defaultAppOrientation(act)
        if (act.requestedOrientation != target) act.requestedOrientation = target
        val w = act.window
        val ic = WindowCompat.getInsetsController(w, w.decorView)
        if (landscape) {
            ic.isAppearanceLightStatusBars = false
            ic.isAppearanceLightNavigationBars = false
            ic.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            ic.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            restoreSystemBars(act, ctx)
        }
    }
    // 横屏时系统返回先退全屏，不直接离开 MV 页。
    BackHandler(enabled = landscape) { landscape = false }
    // 电视版式控制层：播放中 3.5 秒无操作自动隐藏，点画面唤回。
    LaunchedEffect(landscape, showControls, playing) {
        if (landscape && showControls && playing) { delay(3500); showControls = false }
    }
    LaunchedEffect(playing) { keepScreenOn(activity, playing) }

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

    @Composable
    fun Controls(modifier: Modifier = Modifier) {
        if (urls.isEmpty()) return
        Column(modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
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
                        thumbColor = CodaTheme.accent, activeTrackColor = CodaTheme.accent,
                        inactiveTrackColor = Color.White.copy(alpha = 0.25f),
                    ),
                )
                Text(fmtMs(duration), color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
                Spacer(Modifier.width(2.dp))
                // 全屏按钮 44dp 热区，避免小图标点不中。
                Box(
                    Modifier.size(44.dp).clip(CircleShape)
                        .clickable { landscape = !landscape },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (landscape) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                        if (landscape) "退出全屏" else "横屏全屏",
                        tint = Color.White, modifier = Modifier.size(26.dp),
                    )
                }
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
    }

    @Composable
    fun VideoSurface(modifier: Modifier) {
        Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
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
            // 横屏点画面显隐控制层（竖屏不拦截，推荐列表照常滚动）。
            if (landscape) Box(
                Modifier.fillMaxSize().clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { showControls = !showControls },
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
                    Text("返回", color = CodaTheme.accent, fontSize = 14.sp,
                        modifier = Modifier.clip(RoundedCornerShape(50))
                            .background(Color.White.copy(alpha = 0.12f))
                            .clickable(onClick = onBack)
                            .padding(horizontal = 20.dp, vertical = 8.dp))
                }
                buffering -> CircularProgressIndicator(color = Color.White, modifier = Modifier.size(34.dp))
            }
        }
    }

    if (landscape) {
        // 电视版横屏大屏界面（对齐 TvPlayerChrome）：顶栏品牌 logo+徽标、中央暂停图标、
        // 底栏 meta+大标题+圆钮/胶囊控件+强调色进度条，安全边距，画面铺满整屏。
        // 品牌标用软件 logo（X短剧橙红双三角），不用电视版旧的渐变「i」。
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            VideoSurface(Modifier.fillMaxSize())
            if (!playing && firstFrame && error == null && !loading) Box(
                Modifier.align(Alignment.Center).size(56.dp)
                    .background(Color.Black.copy(alpha = 0.46f), CircleShape)
                    .clickable { player.play() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.PlayArrow, "播放", tint = Color.White, modifier = Modifier.size(32.dp))
            }
            if (showControls) {
                // 顶栏：logo + X短剧 + 画质/MV 徽标，右侧退出全屏
                Row(
                    Modifier.fillMaxWidth().align(Alignment.TopStart).height(84.dp)
                        .background(Brush.verticalGradient(
                            listOf(Color.Black.copy(alpha = 0.72f), Color.Transparent)))
                        .padding(horizontal = 36.dp, vertical = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    androidx.compose.foundation.Image(
                        painter = androidx.compose.ui.res.painterResource(app.iduanju.R.mipmap.ic_launcher),
                        contentDescription = "X短剧",
                        modifier = Modifier.size(30.dp).clip(RoundedCornerShape(8.dp)),
                    )
                    Text("X短剧", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.ExtraBold)
                    Spacer(Modifier.width(6.dp))
                    urls.getOrNull(qualityIdx)?.let { (label, _) ->
                        Text(
                            "${label}P", color = Color.Black, fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.background(CodaTheme.accent, RoundedCornerShape(4.dp))
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                    Text(
                        "MV", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.background(Color.Black.copy(alpha = 0.46f), RoundedCornerShape(4.dp))
                            .border(1.dp, app.iduanju.ui.components.gradientBorderBrush(
                                Color.White.copy(alpha = 0.14f)), RoundedCornerShape(4.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                    Spacer(Modifier.weight(1f))
                    Row(
                        Modifier.height(32.dp)
                            .background(Color.Black.copy(alpha = 0.32f), RoundedCornerShape(50))
                            .border(1.dp, app.iduanju.ui.components.gradientBorderBrush(
                                Color.White.copy(alpha = 0.14f)), RoundedCornerShape(50))
                            .clickable { landscape = false }
                            .padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(Icons.Rounded.FullscreenExit, null, tint = Color.White, modifier = Modifier.size(18.dp))
                        Text("退出全屏", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                // 底栏：meta + 大标题 + 控件行 + 进度条 + 时间（电视版同款排布）
                Column(
                    Modifier.fillMaxWidth().align(Alignment.BottomStart)
                        .background(Brush.verticalGradient(listOf(
                            Color.Transparent, Color.Black.copy(alpha = 0.5f),
                            Color.Black.copy(alpha = 0.82f))))
                        .padding(horizontal = 36.dp).padding(top = 28.dp, bottom = 20.dp),
                ) {
                    Text(
                        listOf(current.subtitle, if (local != null) "本地 MV" else "MV")
                            .filter { it.isNotBlank() }.joinToString(" · "),
                        color = Color.White.copy(alpha = 0.8f), fontSize = 13.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        Modifier.fillMaxWidth().padding(top = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            current.title, color = Color.White, fontSize = 22.sp,
                            fontWeight = FontWeight.Bold, maxLines = 1,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            TvCircleButton(Icons.Rounded.Replay10, "后退 10 秒") {
                                player.seekTo((player.currentPosition - 10_000).coerceAtLeast(0))
                            }
                            TvCircleButton(
                                if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                if (playing) "暂停" else "播放",
                            ) { if (player.isPlaying) player.pause() else player.play() }
                            TvCircleButton(Icons.Rounded.Forward10, "前进 10 秒") {
                                val d = player.duration
                                player.seekTo(
                                    if (d > 0) (player.currentPosition + 10_000).coerceAtMost(d)
                                    else player.currentPosition + 10_000)
                            }
                            Spacer(Modifier.width(8.dp))
                            urls.forEachIndexed { i, (label, _) ->
                                val selected = i == qualityIdx
                                Row(
                                    Modifier.height(32.dp)
                                        .background(
                                            if (selected) CodaTheme.accent
                                            else Color.Black.copy(alpha = 0.32f),
                                            RoundedCornerShape(50))
                                        .then(if (selected) Modifier else Modifier.border(
                                            1.dp, app.iduanju.ui.components.gradientBorderBrush(
                                                Color.White.copy(alpha = 0.14f)),
                                            RoundedCornerShape(50)))
                                        .clickable { if (i != qualityIdx) { error = null; qualityIdx = i } }
                                        .padding(horizontal = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        "${label}p",
                                        color = if (selected) Color.Black else Color.White,
                                        fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                            Row(
                                Modifier.height(32.dp)
                                    .background(Color.Black.copy(alpha = 0.32f), RoundedCornerShape(50))
                                    .border(1.dp, app.iduanju.ui.components.gradientBorderBrush(
                                        Color.White.copy(alpha = 0.14f)), RoundedCornerShape(50))
                                    .clickable {
                                        val prefs = ctx.getSharedPreferences("qing_mv", Context.MODE_PRIVATE)
                                        val set = prefs.getStringSet("favorites", emptySet())?.toMutableSet()
                                            ?: mutableSetOf()
                                        if (current.id in set) set.remove(current.id) else set.add(current.id)
                                        favorite = current.id in set
                                        prefs.edit().putStringSet("favorites", set).apply()
                                    }
                                    .padding(horizontal = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    if (favorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                                    null,
                                    tint = if (favorite) Color(0xFFFF4D6D) else Color.White,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(if (favorite) "已收藏" else "收藏", color = Color.White,
                                    fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            }
                            if (local == null) Row(
                                Modifier.height(32.dp)
                                    .background(Color.Black.copy(alpha = 0.32f), RoundedCornerShape(50))
                                    .border(1.dp, app.iduanju.ui.components.gradientBorderBrush(
                                        Color.White.copy(alpha = 0.14f)), RoundedCornerShape(50))
                                    .clickable {
                                        val cur = urls.getOrNull(qualityIdx)
                                        downloadNotice = if (cur == null) "直链还没解析好，稍后再点下载"
                                        else MusicDownloadManager.enqueueMv(ctx, current, cur.first, cur.second) +
                                            "，在下载管理看进度"
                                    }
                                    .padding(horizontal = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(Icons.Rounded.Download, null, tint = Color.White, modifier = Modifier.size(18.dp))
                                Text("下载", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                    if (urls.isNotEmpty()) {
                        Slider(
                            value = scrubbing ?: if (duration > 0) position.toFloat() / duration else 0f,
                            onValueChange = { scrubbing = it },
                            onValueChangeFinished = {
                                scrubbing?.let { player.seekTo((it * duration).toLong()) }
                                scrubbing = null
                            },
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                            colors = SliderDefaults.colors(
                                thumbColor = Color.White, activeTrackColor = CodaTheme.accent,
                                inactiveTrackColor = Color.White.copy(alpha = 0.22f),
                            ),
                        )
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(fmtMs(scrubbing?.let { (it * duration).toLong() } ?: position),
                                color = Color.White, fontSize = 12.sp)
                            Text("-${fmtMs((duration - position).coerceAtLeast(0))}",
                                color = Color.White, fontSize = 12.sp)
                        }
                    }
                    downloadNotice?.let { n ->
                        Text(n, color = CodaTheme.accent, fontSize = 12.5.sp,
                            modifier = Modifier.padding(top = 4.dp))
                    }
                }
            }
        }
        return
    }

    Column(Modifier.fillMaxSize().background(Color.Black)) {
        Row(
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
        VideoSurface(Modifier.fillMaxWidth().aspectRatio(16f / 9f))
        downloadNotice?.let { n ->
            Text(n, color = CodaTheme.accent, fontSize = 12.5.sp,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp))
        }
        Controls()
        if (recommendations.isNotEmpty()) Column(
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


/** 电视版圆钮（对齐 TvTransportButton）：36dp 半透黑底 + 渐变描边。 */
@Composable
private fun TvCircleButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit,
) {
    Box(
        Modifier.size(36.dp)
            .background(Color.Black.copy(alpha = 0.28f), CircleShape)
            .border(1.dp, app.iduanju.ui.components.gradientBorderBrush(
                Color.White.copy(alpha = 0.14f)), CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, label, tint = Color.White, modifier = Modifier.size(20.dp))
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
