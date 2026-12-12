package app.iduanju.music

import android.app.Activity
import android.os.Build
import androidx.activity.compose.PredictiveBackHandler
import androidx.core.view.WindowCompat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.input.pointer.util.VelocityTracker
import app.iduanju.ui.components.BlurredCover
import app.iduanju.ui.components.DoodleCrayonWave
import app.iduanju.ui.components.DoodleSparkle
import app.iduanju.ui.components.LocalAnimatedVisibilityScope
import app.iduanju.ui.components.LocalReduceMotion
import app.iduanju.ui.components.Motion
import app.iduanju.ui.components.continuitySharedBounds
import app.iduanju.ui.components.continuitySharedElement
import app.iduanju.ui.components.ymDashedRim
import app.iduanju.ui.components.ymDockSurface
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import app.iduanju.IdjApp
import app.iduanju.ui.LocalNavigate
import app.iduanju.ui.components.LocalLayoutMetrics
import app.iduanju.ui.home.rootBottomInset
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

// ── Global 54dp Floating Circular-Art Mini Player Bar ───────────────────────────────────────────────

@Composable
fun MusicMiniPlayerBar(modifier: Modifier = Modifier) {
    val player = IdjApp.instance.musicPlayer
    val track = player.currentTrack ?: return
    if (player.miniBarDismissed) return

    var dragX by remember { mutableFloatStateOf(0f) }

    Row(
        modifier = modifier
            .continuitySharedBounds("music-container-${track.id}")
            .graphicsLayer { translationX = dragX }
            .height(54.dp)
            .ymDockSurface(CircleShape, shadowElevation = 14.dp)
            .pointerInput(track.id) {
                detectHorizontalDragGestures(
                    onDragEnd = {
                        if (dragX < -160f) player.dismissMiniBar()
                        dragX = 0f
                    },
                    onDragCancel = { dragX = 0f },
                ) { _, amount ->
                    dragX = (dragX + amount).coerceAtMost(0f)
                }
            }
            .padding(start = 8.dp, end = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            Modifier.weight(1f).clickable { player.showFullPlayer = true },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box {
                YMCoverImage(
                    track.coverURL,
                    Modifier
                        .continuitySharedElement("music-cover-${track.id}")
                        .size(40.dp)
                        .border(1.dp, Color.White.copy(alpha = 0.22f), CircleShape),
                    isCircle = true,
                )
                if (player.isPlaying) {
                    Box(Modifier.align(Alignment.BottomEnd).size(9.dp).clip(CircleShape).background(YMColors.Lime).border(1.5.dp, Color(0xFF0A0A0C), CircleShape))
                }
            }
            Column(Modifier.weight(1f)) {
                Text(
                    track.title,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = YMColors.fg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.continuitySharedElement("music-title-${track.id}"),
                )
                Text("${track.artist} · ${track.sourceDisplayLabel}", fontSize = 11.sp, color = YMColors.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (player.isLoading) {
            CircularProgressIndicator(Modifier.size(18.dp), color = YMColors.accent, strokeWidth = 2.dp)
        } else {
            IconButton(
                onClick = { player.togglePlayPause() },
                modifier = Modifier.size(34.dp).continuitySharedElement("music-play-${track.id}"),
            ) {
                Icon(if (player.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow, "播放/暂停", tint = YMColors.fg)
            }
        }
        IconButton(onClick = { player.nextTrack() }, modifier = Modifier.size(30.dp)) {
            Icon(Icons.Filled.SkipNext, "下一首", tint = YMColors.fg.copy(alpha = 0.85f), modifier = Modifier.size(20.dp))
        }
    }
}

// ── Slim 44dp Reader Menu Music Bar (ONLY shown when Novel/Manga menu/chrome is visible!) ───────────

@Composable
fun ReaderMusicMiniBar(modifier: Modifier = Modifier) {
    val player = IdjApp.instance.musicPlayer
    val track = player.currentTrack ?: return
    if (player.miniBarDismissed) return

    Row(
        modifier = modifier
            .height(44.dp)
            .clip(CircleShape)
            .background(Color(0xE6121218))
            .border(0.8.dp, Color.White.copy(alpha = 0.18f), CircleShape)
            .padding(start = 7.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.weight(1f).clickable { player.showFullPlayer = true },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            YMCoverImage(track.coverURL, Modifier.size(30.dp), isCircle = true)
            Column(Modifier.weight(1f)) {
                Text(
                    track.title,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(track.artist, fontSize = 10.5.sp, color = Color.White.copy(alpha = 0.68f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        IconButton(
            onClick = { player.togglePlayPause() },
            modifier = Modifier.size(32.dp),
        ) {
            Icon(if (player.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow, "播放/暂停", tint = Color.White, modifier = Modifier.size(18.dp))
        }
        IconButton(onClick = { player.nextTrack() }, modifier = Modifier.size(28.dp)) {
            Icon(Icons.Filled.SkipNext, "下一首", tint = Color.White.copy(alpha = 0.85f), modifier = Modifier.size(18.dp))
        }
    }
}

// ── Full-Screen Now Playing Overlay (Phone DreamField + Tablet 33⅓ rpm Vinyl) ───────────────────────

@Composable
fun MusicNowPlayingOverlay(
    onDismissDragProgress: (Float) -> Unit = {},
) {
    val player = IdjApp.instance.musicPlayer
    val store = IdjApp.instance.musicStore
    val track = player.currentTrack
    val metrics = LocalLayoutMetrics.current
    val reduceMotion = LocalReduceMotion.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    var showLyricsOnly by remember { mutableStateOf(false) }
    var showTrans by remember { mutableStateOf(true) }
    var showRoma by remember { mutableStateOf(false) }
    var showSignal by remember { mutableStateOf(false) }
    var showEffects by remember { mutableStateOf(false) }
    var showAlts by remember { mutableStateOf(false) }
    var showQueue by remember { mutableStateOf(false) }
    var showSleep by remember { mutableStateOf(false) }
    var alts by remember { mutableStateOf<List<MusicAlternative>>(emptyList()) }
    var loadingAlts by remember { mutableStateOf(false) }

    val dragOffsetY = remember { Animatable(0f) }
    val predictiveBackProgress = remember { Animatable(0f) }
    val dismissThresholdPx = with(density) { 280.dp.toPx() }.coerceAtLeast(1f)

    val visible = player.showFullPlayer && track != null
    val visibleState = remember { MutableTransitionState(false) }
    visibleState.targetState = visible

    // Keep top status bar & bottom navigation bar fully covered and crisp-white over the dark music canvas,
    // even when the device is in Light Theme or uses 3-button navigation.
    val ctx = androidx.compose.ui.platform.LocalContext.current
    androidx.compose.runtime.DisposableEffect(visible, ctx) {
        val window = (ctx as? Activity)?.window
        val ctrl = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        val prevLightStatus = ctrl?.isAppearanceLightStatusBars
        val prevLightNav = ctrl?.isAppearanceLightNavigationBars
        val prevContrast = if (Build.VERSION.SDK_INT >= 29) window?.isNavigationBarContrastEnforced else null
        if (visible && window != null && ctrl != null) {
            ctrl.isAppearanceLightStatusBars = false
            ctrl.isAppearanceLightNavigationBars = false
            if (Build.VERSION.SDK_INT >= 29) {
                window.isNavigationBarContrastEnforced = false
            }
        }
        onDispose {
            if (visible && window != null && ctrl != null) {
                if (prevLightStatus != null) ctrl.isAppearanceLightStatusBars = prevLightStatus
                if (prevLightNav != null) ctrl.isAppearanceLightNavigationBars = prevLightNav
                if (Build.VERSION.SDK_INT >= 29 && prevContrast != null) {
                    window.isNavigationBarContrastEnforced = prevContrast
                }
            }
        }
    }

    // Continuous combined progress across drag & predictive back; drives RootScreen backdrop smoothly on every frame.
    val currentCombinedProgress by remember {
        derivedStateOf {
            maxOf((dragOffsetY.value / dismissThresholdPx).coerceIn(0f, 1f), predictiveBackProgress.value)
        }
    }
    LaunchedEffect(currentCombinedProgress) {
        onDismissDragProgress(currentCombinedProgress)
    }
    // Reset drag/back state only after the exit transition finishes (or before a fresh open), never before closing.
    LaunchedEffect(visibleState.currentState, visibleState.targetState) {
        if (!visibleState.currentState && !visibleState.targetState) {
            dragOffsetY.snapTo(0f)
            predictiveBackProgress.snapTo(0f)
            onDismissDragProgress(0f)
        }
    }

    // System predictive back drives the exact same 1:1 scale-down (to 0.82f) and underlying page restore.
    PredictiveBackHandler(enabled = visible) { progressFlow ->
        try {
            progressFlow.collect { event ->
                predictiveBackProgress.snapTo(event.progress.coerceIn(0f, 1f))
            }
            // Do NOT snap back to 0 before closing; let exit transition continue from the current frame.
            player.showFullPlayer = false
        } catch (_: kotlinx.coroutines.CancellationException) {
            predictiveBackProgress.animateTo(0f, spring(dampingRatio = 0.82f, stiffness = 420f))
        }
    }

    // The shared bounds own the expand/collapse geometry. The layer below only follows gestures.
    AnimatedVisibility(
        visibleState = visibleState,
        modifier = Modifier.fillMaxSize().zIndex(50f),
        enter = fadeIn(tween(if (reduceMotion) Motion.REDUCED_FADE else Motion.SHORT, easing = Motion.ContinuityEase)),
        exit = Motion.outgoingFade(Motion.EXPAND_FULL, reduceMotion),
    ) {
        if (track == null) return@AnimatedVisibility
        val isWide = metrics.widthDp >= 720
        val fav = store.isFavorite(track)
        val dragProgress = currentCombinedProgress
        val cornerDp = if (reduceMotion) 0.dp else (28.dp * dragProgress)

        CompositionLocalProvider(LocalAnimatedVisibilityScope provides this) {
            Box(
                Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        if (!reduceMotion) {
                            val s = 1f - 0.18f * dragProgress // scales smoothly to 0.82f
                            scaleX = s
                            scaleY = s
                            translationY = dragOffsetY.value + (predictiveBackProgress.value * dismissThresholdPx * 0.28f)
                            shape = RoundedCornerShape(cornerDp)
                            clip = cornerDp > 0.dp
                        }
                    }
                    .continuitySharedBounds("music-container-${track.id}")
                    .background(Color(0xFF0A0A0E)) // Opaque panel: never leaks underlying text
                    .pointerInput(track.id, reduceMotion) {
                        val velocityTracker = VelocityTracker()
                        detectVerticalDragGestures(
                            onDragStart = {
                                velocityTracker.resetTracking()
                            },
                            onVerticalDrag = { change, dragAmount ->
                                val next = (dragOffsetY.value + dragAmount).coerceAtLeast(0f)
                                if (next > 0f || dragOffsetY.value > 0f) {
                                    change.consume()
                                    velocityTracker.addPosition(change.uptimeMillis, change.position)
                                    scope.launch {
                                        dragOffsetY.snapTo(next)
                                    }
                                }
                            },
                            onDragEnd = {
                                val velocityY = velocityTracker.calculateVelocity().y
                                val shouldDismiss = dragOffsetY.value > dismissThresholdPx * 0.42f || velocityY > 950f
                                if (shouldDismiss) {
                                    // Keep dragOffsetY at current frame while exit transition finishes.
                                    player.showFullPlayer = false
                                } else {
                                    scope.launch {
                                        dragOffsetY.animateTo(
                                            targetValue = 0f,
                                            animationSpec = spring(dampingRatio = 0.82f, stiffness = 420f),
                                            initialVelocity = velocityY,
                                        )
                                    }
                                }
                            },
                            onDragCancel = {
                                scope.launch {
                                    dragOffsetY.animateTo(0f, spring(dampingRatio = 0.82f, stiffness = 420f))
                                }
                            },
                        )
                    },
            ) {
                YMDreamField(coverURL = track.coverURL, isPlaying = player.isPlaying, dimForLyrics = !isWide && showLyricsOnly)

            Column(
                Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 10.dp),
            ) {
                // Top Bar
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { player.showFullPlayer = false }) {
                        Icon(Icons.Filled.KeyboardArrowDown, "收起", tint = Color.White, modifier = Modifier.size(28.dp))
                    }
                    Column(
                        Modifier.weight(1f).clickable { showSignal = true },
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(track.sourceDisplayLabel, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = YMColors.Lime)
                        val qBadge = player.activeQualityLabel.ifBlank { track.qualityLabel }
                        Text("$qBadge ▾ · 点击切换音质", fontSize = 11.sp, color = Color.White.copy(alpha = 0.72f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { showEffects = true }) {
                            Icon(
                                Icons.Rounded.Tune,
                                "译梦均衡器",
                                tint = if (player.fxStore.settings.on) YMColors.Lime else Color.White.copy(alpha = 0.78f),
                            )
                        }
                        IconButton(onClick = { showSignal = true }) {
                            Icon(Icons.Filled.GraphicEq, "音质与信号路径", tint = YMColors.Lime)
                        }
                    }
                }

                if (isWide) {
                    // Tablet Landscape: 33⅓ rpm Vinyl Turntable left + Live Lyrics right
                    Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(28.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(0.46f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            YMVinylTurntable(
                                coverURL = track.coverURL,
                                isPlaying = player.isPlaying,
                                size = 270.dp,
                                coverModifier = Modifier.continuitySharedElement("music-cover-${track.id}"),
                            )
                            NowPlayingMetaAndTransport(
                                track = track,
                                fav = fav,
                                store = store,
                                player = player,
                                onOpenAlts = {
                                    showAlts = true
                                    scope.launch {
                                        loadingAlts = true
                                        alts = MusicProviderHub.findAlternatives(track, store.nasTracks, store.cookieMap())
                                        loadingAlts = false
                                    }
                                },
                                onOpenQueue = { showQueue = true },
                                onOpenSleep = { showSleep = true },
                            )
                        }
                        Box(Modifier.weight(0.54f).fillMaxHeight()) {
                            LiveLyricsPanel(
                                trackId = track.id,
                                trackTitle = track.title,
                                trackArtist = track.artist,
                                lyrics = player.lyrics,
                                activeIndex = player.activeLyricIndex,
                                isVisible = true,
                                showTrans = showTrans,
                                showRoma = showRoma,
                                onToggleTrans = { showTrans = !showTrans },
                                onToggleRoma = { showRoma = !showRoma },
                                onCloseToCover = null,
                                onSeek = { player.seekTo(it) },
                            )
                        }
                    }
                } else {
                    // Keep the lyrics panel mounted so scrolling state survives the artwork crossfade.
                    val lyricsAlpha by animateFloatAsState(
                        targetValue = if (showLyricsOnly) 1f else 0f,
                        animationSpec = tween(160),
                        label = "lyricsAlpha",
                    )
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        if (!showLyricsOnly || lyricsAlpha < 0.99f) {
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .zIndex(if (!showLyricsOnly) 1f else 0f)
                                    .graphicsLayer { alpha = 1f - lyricsAlpha }
                                    .clickable(enabled = !showLyricsOnly) { showLyricsOnly = true },
                                contentAlignment = Alignment.Center,
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(18.dp)) {
                                    YMDoodleCoverHalo(
                                        coverURL = track.coverURL,
                                        isPlaying = player.isPlaying && !showLyricsOnly,
                                        size = 248.dp,
                                        // Shared artwork bypasses the crossfade layer while it is in the overlay.
                                        coverModifier = if (showLyricsOnly) Modifier
                                        else Modifier.continuitySharedElement("music-cover-${track.id}"),
                                    )
                                    val activeLine = player.lyrics.getOrNull(player.activeLyricIndex)
                                    if (activeLine != null) {
                                        Text(
                                            activeLine.text,
                                            fontSize = 14.sp,
                                            color = Color.White.copy(alpha = 0.82f),
                                            textAlign = TextAlign.Center,
                                            maxLines = 2,
                                            modifier = Modifier.padding(horizontal = 16.dp),
                                        )
                                    } else {
                                        Text("轻点封面切换逐行歌词", fontSize = 12.sp, color = Color.White.copy(alpha = 0.45f))
                                    }
                                }
                            }
                        }

                        Box(
                            Modifier
                                .fillMaxSize()
                                .zIndex(if (showLyricsOnly) 1f else 0f)
                                .graphicsLayer { alpha = lyricsAlpha },
                        ) {
                            LiveLyricsPanel(
                                trackId = track.id,
                                trackTitle = track.title,
                                trackArtist = track.artist,
                                lyrics = player.lyrics,
                                activeIndex = player.activeLyricIndex,
                                isVisible = showLyricsOnly,
                                showTrans = showTrans,
                                showRoma = showRoma,
                                onToggleTrans = { showTrans = !showTrans },
                                onToggleRoma = { showRoma = !showRoma },
                                onCloseToCover = { showLyricsOnly = false },
                                onSeek = { player.seekTo(it) },
                            )
                        }
                    }
                    NowPlayingMetaAndTransport(
                        track = track,
                        fav = fav,
                        store = store,
                        player = player,
                        isLyricsVisible = showLyricsOnly,
                        onToggleLyrics = { showLyricsOnly = !showLyricsOnly },
                        onOpenAlts = {
                            showAlts = true
                            scope.launch {
                                loadingAlts = true
                                alts = MusicProviderHub.findAlternatives(track, store.nasTracks, store.cookieMap())
                                loadingAlts = false
                            }
                        },
                        onOpenQueue = { showQueue = true },
                        onOpenSleep = { showSleep = true },
                    )
                }
            }
        }
        }

        // Audio Quality Switcher & Signal Path Dialog
        if (showSignal) {
            player.audioRoute.refresh()
            player.refreshSignalPathOutput()
            val sp = player.signalPath
            val routeInfo = player.audioRoute.info
            val currentPref = store.settings.preferredQuality
            val tiers = MusicAudioQuality.supportedQualities(track.source)
            AlertDialog(
                onDismissRequest = { showSignal = false },
                containerColor = Color(0xFF141418),
                title = {
                    Column {
                        Text("音质切换与信号链路", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        Text("${track.source.fullName} · ${routeInfo.deviceName}", color = Color.White.copy(alpha = 0.65f), fontSize = 11.5.sp)
                    }
                },
                text = {
                    Column(
                        Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color.White.copy(alpha = 0.06f)).padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text("输出设备：${routeInfo.deviceName}", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = if (routeInfo.isWiredOrDAC) YMColors.Lime else Color.White)
                            Text(routeInfo.capabilityNote, fontSize = 11.sp, color = Color.White.copy(alpha = 0.68f), lineHeight = 15.sp)
                        }
                        Text("${track.source.fullName} 可选音质（实播：${player.activeQualityLabel.ifBlank { track.qualityLabel }}）", fontSize = 11.5.sp, color = YMColors.Lime, fontWeight = FontWeight.Bold)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            tiers.forEach { q ->
                                val selected = currentPref == q || tiers.size == 1 ||
                                    (q == MusicAudioQuality.LOSSLESS && currentPref == MusicAudioQuality.HIRES && MusicAudioQuality.HIRES !in tiers)
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(if (selected) YMColors.Lime.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.06f))
                                        .clickable {
                                            player.switchQuality(q)
                                            showSignal = false
                                        }
                                        .padding(horizontal = 12.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text(q.platformLabel(track.source), fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = if (selected) YMColors.Lime else Color.White)
                                            if (routeInfo.isBluetooth && (q == MusicAudioQuality.HIRES || q == MusicAudioQuality.LOSSLESS)) {
                                                Text("蓝牙重采样", fontSize = 9.5.sp, color = Color(0xFFFFB74D))
                                            }
                                        }
                                        Text(q.platformDetail(track.source), fontSize = 11.sp, color = Color.White.copy(alpha = 0.65f))
                                    }
                                    if (selected) {
                                        Text("当前", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = YMColors.Lime)
                                    }
                                }
                            }
                        }
                        Text("音频信号链路", fontSize = 11.5.sp, color = Color.White.copy(alpha = 0.6f), fontWeight = FontWeight.Bold)
                        listOf(
                            "1. 音源" to (sp?.sourceStage ?: track.sourceDisplayLabel),
                            "2. 传输" to (sp?.streamStage ?: "客户端直连"),
                            "3. 解码" to (sp?.decodeStage ?: player.activeQualityLabel.ifBlank { track.qualityLabel }),
                            "4. 音效处理" to (sp?.processingStage ?: "无处理 · 原始直通"),
                            "5. 声学输出" to (sp?.outputStage ?: routeInfo.formattedOutputStage),
                        ).forEachIndexed { idx, (k, v) ->
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .then(if (idx == 3) Modifier.clickable { showSignal = false; showEffects = true } else Modifier)
                            ) {
                                Text(k, fontSize = 11.sp, color = YMColors.Lime, fontWeight = FontWeight.Bold)
                                Text(v, fontSize = 12.5.sp, color = Color.White)
                            }
                        }
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showSignal = false; showEffects = true }) { Text("打开均衡器", color = Color.White) }
                },
                confirmButton = { TextButton(onClick = { showSignal = false }) { Text("关闭", color = YMColors.Lime) } },
            )
        }

        if (showEffects) {
            MusicEffectsDialog(
                fxStore = player.fxStore,
                routeInfo = player.audioRoute.info,
                onDismiss = { showEffects = false },
            )
        }

        // Alternatives / Switch Source Dialog
        if (showAlts) {
            val lxStore = IdjApp.instance.lxMusicStore
            val allLxSources = lxStore.sources
            AlertDialog(
                onDismissRequest = { showAlts = false },
                containerColor = Color(0xFF141418),
                title = { Text("换源 · 音源切换", color = Color.White) },
                text = {
                    Column(
                        Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        // In-player quick auto-fallback & LX priority toggles (no need to visit Settings)
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            val autoFb = store.settings.autoFallback
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(if (autoFb) YMColors.Lime.copy(alpha = 0.2f) else Color.White.copy(alpha = 0.08f))
                                    .border(1.dp, if (autoFb) YMColors.Lime else Color.White.copy(alpha = 0.16f), RoundedCornerShape(999.dp))
                                    .clickable { store.updateSettings { it.copy(autoFallback = !it.autoFallback) } }
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                            ) {
                                Text(
                                    if (autoFb) "自动换源：开" else "自动换源：关",
                                    color = if (autoFb) YMColors.Lime else Color.White.copy(alpha = 0.72f),
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                            if (allLxSources.isNotEmpty()) {
                                val prefLx = lxStore.preferLXSource
                                Box(
                                    Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(if (prefLx) YMColors.Lime.copy(alpha = 0.2f) else Color.White.copy(alpha = 0.08f))
                                        .border(1.dp, if (prefLx) YMColors.Lime else Color.White.copy(alpha = 0.16f), RoundedCornerShape(999.dp))
                                        .clickable { lxStore.setPrefer(!prefLx) }
                                        .padding(horizontal = 10.dp, vertical = 5.dp),
                                ) {
                                    Text(
                                        if (prefLx) "优先洛雪：开" else "优先洛雪：关",
                                        color = if (prefLx) YMColors.Lime else Color.White.copy(alpha = 0.72f),
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }
                        }

                        if (allLxSources.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    "快捷切换洛雪音源（点选即启用并置顶重解）",
                                    color = Color.White.copy(alpha = 0.62f),
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                                Row(
                                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    val topEnabledId = allLxSources.firstOrNull { it.enabled }?.id
                                    allLxSources.forEach { cfg ->
                                        val isTop = cfg.id == topEnabledId
                                        Row(
                                            Modifier
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(
                                                    when {
                                                        isTop -> YMColors.Lime.copy(alpha = 0.22f)
                                                        cfg.enabled -> Color.White.copy(alpha = 0.1f)
                                                        else -> Color.White.copy(alpha = 0.04f)
                                                    },
                                                )
                                                .border(
                                                    1.dp,
                                                    if (isTop) YMColors.Lime else Color.White.copy(alpha = 0.14f),
                                                    RoundedCornerShape(10.dp),
                                                )
                                                .clickable {
                                                    player.switchLxSourceAndResolve(cfg)
                                                    showAlts = false
                                                }
                                                .padding(horizontal = 10.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            Text(
                                                if (isTop) "★ ${cfg.name}" else if (cfg.enabled) cfg.name else "${cfg.name}（停用）",
                                                color = if (isTop) YMColors.Lime else if (cfg.enabled) Color.White else Color.White.copy(alpha = 0.55f),
                                                fontSize = 12.sp,
                                                fontWeight = if (isTop) FontWeight.Bold else FontWeight.Medium,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        Text(
                            "本曲可用直连线路",
                            color = Color.White.copy(alpha = 0.62f),
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        if (loadingAlts) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                CircularProgressIndicator(Modifier.size(18.dp), color = YMColors.Lime, strokeWidth = 2.dp)
                                Text("正在并行检索全部已启用音源…", color = Color.White.copy(alpha = 0.75f), fontSize = 13.sp)
                            }
                        } else if (alts.isEmpty()) {
                            Text("暂未匹配到其他可播线路，可点上方快捷切换洛雪音源，或检查音源脚本与网络。", color = Color.White.copy(alpha = 0.75f), fontSize = 13.sp)
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                alts.forEach { alt ->
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(Color.White.copy(alpha = 0.08f))
                                            .clickable {
                                                player.switchToAlternative(alt)
                                                showAlts = false
                                            }
                                            .padding(12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text("${alt.displaySourceName} · ${alt.qualityLabel}", color = Color.White, fontSize = 13.5.sp, fontWeight = FontWeight.Bold)
                                            Text("${alt.track.title} - ${alt.track.artist}", color = Color.White.copy(alpha = 0.65f), fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                        Text(alt.entitlement.badge, color = YMColors.Lime, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { showAlts = false }) { Text("关闭", color = YMColors.Lime) } },
            )
        }

        // Queue Dialog (supports swipe-left to remove any track smoothly)
        if (showQueue) {
            AlertDialog(
                onDismissRequest = { showQueue = false },
                containerColor = Color(0xFF141418),
                title = {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("播放队列 (${player.queue.size})", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        Text("左滑歌曲可移出队列", color = Color.White.copy(alpha = 0.52f), fontSize = 11.5.sp)
                    }
                },
                text = {
                    LazyColumn(Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        itemsIndexed(player.queue, key = { _, t -> t.id }) { idx, qTrack ->
                            val cur = idx == player.currentIndex
                            val dismissState = rememberSwipeToDismissBoxState(
                                confirmValueChange = { value ->
                                    if (value == SwipeToDismissBoxValue.EndToStart) {
                                        player.removeFromQueue(qTrack.id)
                                        if (player.queue.isEmpty()) showQueue = false
                                        true
                                    } else false
                                },
                                positionalThreshold = { it * 0.35f },
                            )
                            SwipeToDismissBox(
                                state = dismissState,
                                modifier = Modifier.animateItem(),
                                enableDismissFromStartToEnd = false,
                                enableDismissFromEndToStart = true,
                                backgroundContent = {
                                    Box(
                                        Modifier
                                            .fillMaxSize()
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(Color(0xFFD93B4A))
                                            .padding(horizontal = 14.dp),
                                        contentAlignment = Alignment.CenterEnd,
                                    ) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Icon(Icons.Filled.DeleteOutline, "移除", tint = Color.White, modifier = Modifier.size(16.dp))
                                            Text("移除", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                        }
                                    }
                                },
                            ) {
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(if (cur) Color(0xFF232919) else Color(0xFF1C1C22))
                                        .clickable {
                                            player.play(qTrack, player.queue)
                                            showQueue = false
                                        }
                                        .padding(horizontal = 10.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(qTrack.title, color = if (cur) YMColors.Lime else Color.White, fontSize = 13.5.sp, fontWeight = if (cur) FontWeight.Bold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                    Text(qTrack.artist, color = Color.White.copy(alpha = 0.6f), fontSize = 11.5.sp, maxLines = 1)
                                }
                            }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { showQueue = false }) { Text("关闭", color = YMColors.Lime) } },
            )
        }

        // Sleep Timer Dialog
        if (showSleep) {
            AlertDialog(
                onDismissRequest = { showSleep = false },
                containerColor = Color(0xFF141418),
                title = { Text("睡眠定时（最后 30 秒平滑淡出）", color = Color.White, fontSize = 15.sp) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(null to "关闭定时", 15 to "15 分钟", 30 to "30 分钟", 45 to "45 分钟", 60 to "60 分钟").forEach { (mins, label) ->
                            Text(
                                text = label,
                                color = Color.White,
                                fontSize = 14.sp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color.White.copy(alpha = 0.07f))
                                    .clickable {
                                        player.setSleepTimer(mins)
                                        showSleep = false
                                    }
                                    .padding(12.dp),
                            )
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { showSleep = false }) { Text("取消", color = YMColors.Lime) } },
            )
        }
    }
}

@Composable
private fun NowPlayingMetaAndTransport(
    track: MusicTrack,
    fav: Boolean,
    store: MusicStore,
    player: MusicPlayerController,
    isLyricsVisible: Boolean = false,
    onToggleLyrics: (() -> Unit)? = null,
    onOpenAlts: () -> Unit,
    onOpenQueue: () -> Unit,
    onOpenSleep: () -> Unit,
) {
    val go = LocalNavigate.current
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    track.title,
                    fontSize = 21.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.continuitySharedElement("music-title-${track.id}"),
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "${track.primaryArtistName} ▸",
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White.copy(alpha = 0.82f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clickable {
                            player.showFullPlayer = false
                            go(MusicRoutes.artist(track.primaryArtistName, track.artistId, track.source.id, track.coverURL))
                        },
                    )
                    if (track.album.isNotBlank()) {
                        Text("·", color = Color.White.copy(alpha = 0.4f), fontSize = 13.sp)
                        Text(
                            "${track.album} ▸",
                            fontSize = 13.sp,
                            color = Color.White.copy(alpha = 0.65f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.clickable {
                                player.showFullPlayer = false
                                go(MusicRoutes.album(track.album, track.albumId, track.primaryArtistName, track.artistId, track.source.id, track.coverURL))
                            },
                        )
                    }
                }
            }
            if (onToggleLyrics != null) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (isLyricsVisible) YMColors.Lime else Color.White.copy(alpha = 0.14f))
                        .clickable { onToggleLyrics() }
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(
                        if (isLyricsVisible) "封面" else "歌词",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (isLyricsVisible) Color.Black else Color.White,
                    )
                }
                Spacer(Modifier.width(4.dp))
            }
            IconButton(onClick = { store.toggleFavorite(track) }) {
                Icon(if (fav) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder, "红心", tint = if (fav) YMColors.Pink else Color.White)
            }
            IconButton(onClick = onOpenAlts) {
                Icon(Icons.Filled.SwapHoriz, "换源", tint = YMColors.Lime)
            }
        }

        player.statusMessage?.let { msg ->
            Text(msg, fontSize = 11.5.sp, color = YMColors.Lime, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }

        NowPlayingScrubber(player = player)

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { player.playMode = player.playMode.next }) {
                val icon = when (player.playMode) {
                    MusicPlayMode.LOOP_ALL -> Icons.Filled.Repeat
                    MusicPlayMode.LOOP_ONE -> Icons.Filled.RepeatOne
                    MusicPlayMode.SHUFFLE -> Icons.Filled.Shuffle
                }
                Icon(icon, player.playMode.label, tint = Color.White.copy(alpha = 0.78f))
            }
            IconButton(onClick = { player.previousTrack() }) {
                Icon(Icons.Filled.SkipPrevious, "上一首", tint = Color.White, modifier = Modifier.size(34.dp))
            }
            Box(
                Modifier
                    .size(64.dp)
                    .continuitySharedElement("music-play-${track.id}")
                    .clip(CircleShape)
                    .background(Color.White)
                    .clickable { player.togglePlayPause() },
                contentAlignment = Alignment.Center,
            ) {
                if (player.isLoading) {
                    CircularProgressIndicator(Modifier.size(22.dp), color = Color.Black, strokeWidth = 2.5.dp)
                } else {
                    Icon(if (player.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow, "播放/暂停", tint = Color.Black, modifier = Modifier.size(32.dp))
                }
            }
            IconButton(onClick = { player.nextTrack() }) {
                Icon(Icons.Filled.SkipNext, "下一首", tint = Color.White, modifier = Modifier.size(34.dp))
            }
            Row {
                IconButton(onClick = onOpenSleep) {
                    Icon(Icons.Filled.Bedtime, "定时", tint = if (player.sleepRemainingSec != null) YMColors.Lime else Color.White.copy(alpha = 0.78f), modifier = Modifier.size(20.dp))
                }
                IconButton(onClick = onOpenQueue) {
                    Icon(Icons.AutoMirrored.Filled.QueueMusic, "队列", tint = Color.White.copy(alpha = 0.78f))
                }
            }
        }
    }
}

/**
 * Isolated synced-lyrics stage:
 * - Receives plain immutable props (never reads `player.currentTime` directly, avoiding 250ms recomposition churn).
 * - Measures real viewport pixel height via `onSizeChanged` so opening lyrics or switching tracks snaps
 *   instantly and accurately to the vertical center on both Android phones & tablets.
 */
@Composable
private fun LiveLyricsPanel(
    trackId: String,
    trackTitle: String,
    trackArtist: String,
    lyrics: List<MusicLyricLine>,
    activeIndex: Int,
    isVisible: Boolean,
    showTrans: Boolean,
    showRoma: Boolean,
    onToggleTrans: () -> Unit,
    onToggleRoma: () -> Unit,
    onCloseToCover: (() -> Unit)?,
    onSeek: (Double) -> Unit,
) {
    val listState = rememberLazyListState()
    var viewportHeightPx by remember { mutableIntStateOf(0) }
    var snappedForVisibility by remember(trackId, lyrics.size) { mutableStateOf(false) }

    fun centerOffsetPx(): Int {
        val h = if (viewportHeightPx > 0) viewportHeightPx else listState.layoutInfo.viewportSize.height
        return -((h * 0.36f).toInt().coerceAtLeast(160))
    }

    // Immediate non-animated centered jump when opened, track switches, lyrics finish loading, or layout height settles.
    LaunchedEffect(isVisible, trackId, lyrics.size, viewportHeightPx > 0) {
        if (isVisible && lyrics.isNotEmpty() && viewportHeightPx > 0) {
            val target = activeIndex.coerceIn(0, lyrics.lastIndex)
            runCatching { listState.scrollToItem(target, centerOffsetPx()) }
            snappedForVisibility = true
        } else if (!isVisible) {
            snappedForVisibility = false
        }
    }

    // Smooth scroll as lyrics advance while visible.
    LaunchedEffect(activeIndex, isVisible) {
        if (isVisible && lyrics.isNotEmpty() && snappedForVisibility && viewportHeightPx > 0) {
            val target = activeIndex.coerceIn(0, lyrics.lastIndex)
            runCatching { listState.animateScrollToItem(target, centerOffsetPx()) }
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onCloseToCover != null) {
                Row(
                    Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color.White.copy(alpha = 0.14f))
                        .clickable(enabled = isVisible) { onCloseToCover() }
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(Icons.Filled.Album, null, tint = Color.White.copy(alpha = 0.85f), modifier = Modifier.size(13.dp))
                    Text("封面", color = Color.White.copy(alpha = 0.85f), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onToggleTrans, enabled = isVisible) {
                Text("译", color = if (showTrans) YMColors.Lime else Color.White.copy(alpha = 0.45f), fontWeight = FontWeight.Bold)
            }
            TextButton(onClick = onToggleRoma, enabled = isVisible) {
                Text("罗", color = if (showRoma) YMColors.Lime else Color.White.copy(alpha = 0.45f), fontWeight = FontWeight.Bold)
            }
        }

        if (lyrics.isEmpty()) {
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clickable(enabled = isVisible && onCloseToCover != null) { onCloseToCover?.invoke() },
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("暂无逐行同步歌词", color = Color.White.copy(alpha = 0.62f), fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    Text("$trackTitle — $trackArtist", color = Color.White.copy(alpha = 0.42f), fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (onCloseToCover != null) {
                        Text("轻点返回封面", color = Color.White.copy(alpha = 0.35f), fontSize = 11.5.sp)
                    }
                }
            }
        } else {
            LazyColumn(
                state = listState,
                userScrollEnabled = isVisible,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .onSizeChanged { sz -> if (sz.height > 0 && sz.height != viewportHeightPx) viewportHeightPx = sz.height },
                contentPadding = PaddingValues(vertical = 120.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                itemsIndexed(lyrics, key = { _, l -> l.id }) { idx, line ->
                    val dist = kotlin.math.abs(idx - activeIndex)
                    val on = dist == 0
                    val alpha = if (on) 1f else if (dist == 1) 0.66f else if (dist == 2) 0.42f else 0.24f
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clickable(enabled = isVisible) { onSeek(line.time) }
                            .padding(horizontal = 8.dp),
                    ) {
                        Text(
                            line.text,
                            fontSize = if (on) 21.sp else 16.5.sp,
                            fontWeight = if (on) FontWeight.ExtraBold else FontWeight.Medium,
                            color = if (on) YMColors.Lime else Color.White.copy(alpha = alpha),
                            lineHeight = if (on) 29.sp else 23.sp,
                        )
                        if (showTrans && !line.translation.isNullOrBlank()) {
                            Text(line.translation, fontSize = 13.sp, color = Color.White.copy(alpha = if (on) 0.82f else alpha * 0.8f))
                        }
                        if (showRoma && !line.romaji.isNullOrBlank()) {
                            Text(line.romaji, fontSize = 11.5.sp, color = Color.White.copy(alpha = if (on) 0.68f else alpha * 0.7f))
                        }
                    }
                }
            }
        }
    }
}

private fun fmtSec(sec: Double): String {
    val s = sec.toInt().coerceAtLeast(0)
    return String.format(Locale.US, "%d:%02d", s / 60, s % 60)
}

/**
 * Isolated scrubber scope: reads `player.currentTime` / `player.duration` inside its own Composable
 * so 4 Hz progress updates never recompose `NowPlayingMetaAndTransport` or `MusicNowPlayingOverlay`.
 */
@Composable
private fun NowPlayingScrubber(player: MusicPlayerController) {
    val dur = player.duration.coerceAtLeast(1.0)
    var dragging by remember { mutableStateOf(false) }
    var dragFrac by remember { mutableFloatStateOf(0f) }
    val shownFrac = if (dragging) dragFrac else (player.currentTime / dur).toFloat().coerceIn(0f, 1f)
    val shownSec = if (dragging) dragFrac.toDouble() * dur else player.currentTime
    Column(Modifier.fillMaxWidth()) {
        Slider(
            value = shownFrac,
            onValueChange = { frac ->
                dragging = true
                dragFrac = frac.coerceIn(0f, 1f)
            },
            onValueChangeFinished = {
                player.seekTo(dragFrac.toDouble() * dur)
                dragging = false
            },
            colors = SliderDefaults.colors(
                thumbColor = Color.White,
                activeTrackColor = YMColors.Lime,
                inactiveTrackColor = Color.White.copy(alpha = 0.22f),
            ),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(fmtSec(shownSec), fontSize = 11.sp, color = Color.White.copy(alpha = 0.6f))
            Text(fmtSec(dur), fontSize = 11.sp, color = Color.White.copy(alpha = 0.6f))
        }
    }
}
