package app.iduanju.music

import androidx.activity.compose.PredictiveBackHandler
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
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private data class MusicCatalogSource(val id: String, val name: String, val version: String)

private enum class MusicSubTab(val label: String) {
    DISCOVER("发现"),
    CHARTS("排行"),
    ARCHIVE("典藏"),
    LIBRARY("曲库"),
}

/**
 * Standalone Yimeng-styled Music root tab (`发现 · 排行 · 典藏 · 曲库`), mounted directly in Android `RootScreen`'s
 * bottom dock & tablet rail with 100% direct no-proxy upstream connections.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MusicHomePage(
    isRootTab: Boolean = true,
    onBack: () -> Unit = {},
) {
    val store = IdjApp.instance.musicStore
    val player = IdjApp.instance.musicPlayer
    val go = LocalNavigate.current
    val metrics = LocalLayoutMetrics.current
    val scope = rememberCoroutineScope()
    val bottomInset = if (isRootTab) rootBottomInset() else 24.dp

    var subTab by remember { mutableStateOf(MusicSubTab.DISCOVER) }
    var chartPluginId by remember { mutableStateOf<String?>(null) }
    var charts by remember { mutableStateOf<List<MusicChart>>(emptyList()) }
    var dailyTracks by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var dailyIsPersonalized by remember { mutableStateOf(false) }
    var recommendedPlaylists by remember { mutableStateOf<List<MusicPlaylist>>(emptyList()) }
    var recPlaylistsPersonalized by remember { mutableStateOf(false) }
    var fmTracks by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var fmIsPersonalized by remember { mutableStateOf(false) }
    var fmSourceLabel by remember { mutableStateOf("私人 FM") }
    var loadingFM by remember { mutableStateOf(false) }
    var loadingCharts by remember { mutableStateOf(false) }
    var searchText by remember { mutableStateOf("") }
    var searchResults by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var searchPlaylists by remember { mutableStateOf<List<MusicPlaylist>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var showYueqian by remember { mutableStateOf(false) }
    var yueqianHook by remember { mutableStateOf("谁都只得那双手 靠拥抱亦难任你拥有") }
    var archiveIndex by remember { mutableIntStateOf(0) }
    var librarySegment by remember { mutableIntStateOf(0) }
    var showNewPlaylist by remember { mutableStateOf(false) }
    var newPlaylistName by remember { mutableStateOf("") }
    var toast by remember { mutableStateOf<String?>(null) }

    fun showToast(msg: String) {
        toast = msg
        scope.launch {
            delay(2200)
            if (toast == msg) toast = null
        }
    }

    val installedMusicPlugins = IdjApp.instance.plugins.plugins
        .filter { it.enabled && it.type == "music" }
        .map { MusicCatalogSource(it.id, it.name, it.version) } +
        IdjApp.instance.musicFreeStore.enabledPlugins()
            .map { MusicCatalogSource(it.pluginID, it.name, it.version) }
    val enabledSourcesKey = installedMusicPlugins.joinToString(",") { "${it.id}:${it.version}" }

    suspend fun reloadCharts(force: Boolean) {
        if (installedMusicPlugins.isEmpty()) {
            charts = emptyList()
            dailyTracks = emptyList()
            dailyIsPersonalized = false
            recommendedPlaylists = emptyList()
            recPlaylistsPersonalized = false
            fmTracks = emptyList()
            fmIsPersonalized = false
            return
        }
        loadingCharts = true
        val allowSet = installedMusicPlugins.mapTo(HashSet()) { it.id }
        val res = MusicProviderHub.fetchCharts(listOf(MusicSourceKind.PLUGIN), emptyMap(), force)
        charts = res.filter { it.pluginId in allowSet }
        val dailyRes = MusicProviderHub.fetchDailyRecommendations(listOf(MusicSourceKind.PLUGIN), emptyMap(), force)
        dailyTracks = dailyRes.tracks.filter { it.pluginId in allowSet }
        dailyIsPersonalized = dailyRes.isPersonalized && dailyTracks.isNotEmpty()
        val recRes = MusicProviderHub.fetchRecommendedPlaylists(listOf(MusicSourceKind.PLUGIN), emptyMap(), force)
        recommendedPlaylists = recRes.playlists.filter { it.pluginId in allowSet }
        recPlaylistsPersonalized = recRes.isPersonalized && recommendedPlaylists.isNotEmpty()
        val fmRes = MusicProviderHub.fetchPersonalFM(listOf(MusicSourceKind.PLUGIN), emptyMap())
        fmTracks = fmRes.tracks.filter { it.pluginId in allowSet }
        fmIsPersonalized = fmRes.isPersonalized && fmTracks.isNotEmpty()
        fmSourceLabel = fmRes.sourceLabel
        loadingCharts = false
        if (store.hasAnyLoggedInSource && (force || store.cloudPlaylists.isEmpty())) {
            scope.launch { store.syncCloudPlaylists() }
        }
        val firstTrack = dailyTracks.firstOrNull() ?: charts.firstOrNull()?.tracks?.firstOrNull()
        if (firstTrack != null) {
            val lrc = MusicProviderHub.fetchLyrics(firstTrack, store.settings.lrclibEnabled, emptyMap())
            MusicLyricsParser.pickYueqianHook(lrc)?.let { yueqianHook = it }
        }
    }

    LaunchedEffect(Unit) {
        val ids = installedMusicPlugins.map { it.id }
        if (chartPluginId != null && chartPluginId !in ids) {
            chartPluginId = ids.singleOrNull()
        } else if (chartPluginId == null && ids.size == 1) {
            chartPluginId = ids.first()
        }
        if (charts.isEmpty() || recommendedPlaylists.isEmpty()) reloadCharts(false)
        if (store.hasAnyLoggedInSource && store.cloudPlaylists.isEmpty()) {
            store.syncCloudPlaylists()
        }
    }

    LaunchedEffect(enabledSourcesKey) {
        val ids = installedMusicPlugins.map { it.id }
        if (chartPluginId != null && chartPluginId !in ids) {
            chartPluginId = ids.singleOrNull()
        } else if (chartPluginId == null && ids.size == 1) {
            chartPluginId = ids.first()
        }
        val allowSet = ids.toSet()
        charts = charts.filter { it.pluginId in allowSet }
        recommendedPlaylists = recommendedPlaylists.filter { it.pluginId in allowSet }
        dailyTracks = dailyTracks.filter { it.pluginId in allowSet }
        fmTracks = fmTracks.filter { it.pluginId in allowSet }
        reloadCharts(true)
    }

    LaunchedEffect(store.loginFingerprint) {
        if (installedMusicPlugins.isNotEmpty()) {
            reloadCharts(true)
        }
    }

    val visibleCharts = remember(charts, enabledSourcesKey) {
        val allow = installedMusicPlugins.mapTo(HashSet()) { it.id }
        charts.filter { it.pluginId in allow }
    }
    val visibleRecPlaylists = remember(recommendedPlaylists, enabledSourcesKey) {
        val allow = installedMusicPlugins.mapTo(HashSet()) { it.id }
        recommendedPlaylists.filter { it.pluginId in allow }
    }
    val allChartTracks = remember(visibleCharts) { visibleCharts.flatMap { it.tracks }.distinctBy { it.id } }
    val heroTracks = remember(dailyTracks, allChartTracks, store.recents, enabledSourcesKey) {
        (dailyTracks + allChartTracks + store.recents)
            .distinctBy { it.id }
            .filter { it.coverURL.isNotBlank() }
            .take(5)
    }
    val searchPlaceholder = remember(enabledSourcesKey, store.nasConfigs.size) {
        val names = installedMusicPlugins.map { it.name }.toMutableList()
        if (store.nasConfigs.isNotEmpty()) names += "个人 NAS"
        when {
            names.isEmpty() -> "请先安装音乐插件或导入 MusicFree"
            names.size == 1 -> "搜歌（${names[0]}）"
            else -> "聚合搜歌（${names.joinToString(" / ")}）"
        }
    }
    val yueqianTrack = player.currentTrack ?: dailyTracks.firstOrNull() ?: allChartTracks.firstOrNull()

    Box(Modifier.fillMaxSize().background(YMColors.base)) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            if (!isRootTab) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = metrics.pagePadding, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ChevronLeft, "返回", tint = YMColors.fg)
                    }
                    Text("音乐", fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, color = YMColors.fg)
                }
            }

            // Yimeng signature DoodleTabs directly at top (zero double top bar)
            Row(
                Modifier.fillMaxWidth().padding(horizontal = metrics.pagePadding, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f)) {
                    YMDoodleTabs(
                        items = MusicSubTab.entries,
                        selected = subTab,
                        label = { it.label },
                        onSelect = { subTab = it },
                    )
                }
                IconButton(onClick = { go("music/settings") }, modifier = Modifier.size(34.dp)) {
                    Icon(Icons.Filled.Settings, "音乐与音源设置", tint = YMColors.secondary, modifier = Modifier.size(19.dp))
                }
            }

            val extraBottom = bottomInset + if (player.hasActiveSession) 74.dp else 16.dp
            when (subTab) {
                MusicSubTab.DISCOVER -> DiscoverTab(
                    pad = metrics.pagePadding,
                    bottomPad = extraBottom,
                    searchText = searchText,
                    onSearchTextChange = {
                        searchText = it
                        if (it.isBlank()) {
                            searchResults = emptyList()
                            searchPlaylists = emptyList()
                        }
                    },
                    onSearchSubmit = {
                        scope.launch {
                            searching = true
                            val q = searchText
                            val tracksTask = async {
                                MusicProviderHub.searchAll(
                                    q,
                                    store.enabledOnlineSources,
                                    store.nasTracks,
                                    store.cookieMap(),
                                )
                            }
                            val playlistsTask = async {
                                MusicProviderHub.searchPlaylists(q, 16)
                            }
                            searchResults = tracksTask.await()
                            searchPlaylists = playlistsTask.await()
                            searching = false
                        }
                    },
                    searching = searching,
                    searchResults = searchResults,
                    searchPlaylists = searchPlaylists,
                    searchPlaceholder = searchPlaceholder,
                    heroTracks = heroTracks,
                    charts = visibleCharts,
                    dailyTracks = dailyTracks,
                    dailyIsPersonalized = dailyIsPersonalized,
                    recommendedPlaylists = visibleRecPlaylists,
                    recPlaylistsPersonalized = recPlaylistsPersonalized,
                    fmTracks = fmTracks,
                    fmIsPersonalized = fmIsPersonalized,
                    loadingFM = loadingFM,
                    loadingCharts = loadingCharts,
                    yueqianTrack = yueqianTrack,
                    yueqianHook = yueqianHook,
                    onOpenYueqian = { showYueqian = true },
                    onOpenChart = { go(MusicRoutes.chart(it.id)) },
                    onOpenPlaylist = { go(MusicRoutes.playlist(it.id)) },
                    onPlayTrack = { t, list -> player.play(t, list) },
                    onPlayDaily = { go("music/daily") },
                    hasPlugins = installedMusicPlugins.isNotEmpty(),
                    nasTracks = store.nasTracks,
                    recents = store.recents,
                    onOpenPlugins = { go("plugins") },
                    onOpenSettings = { go("music/settings") },
                    onPlayFM = {
                        scope.launch {
                            if (fmTracks.isNotEmpty()) {
                                val list = fmTracks
                                player.play(list.first(), list)
                                showToast("$fmSourceLabel 已开启（共 ${list.size} 首）")
                                val fresh = MusicProviderHub.fetchPersonalFM(listOf(MusicSourceKind.PLUGIN), emptyMap())
                                if (fresh.tracks.isNotEmpty()) {
                                    fmTracks = fresh.tracks
                                    fmIsPersonalized = fresh.isPersonalized
                                    fmSourceLabel = fresh.sourceLabel
                                }
                            } else {
                                loadingFM = true
                                val res = MusicProviderHub.fetchPersonalFM(listOf(MusicSourceKind.PLUGIN), emptyMap())
                                loadingFM = false
                                val pool = res.tracks.ifEmpty { allChartTracks.shuffled() }
                                if (pool.isNotEmpty()) {
                                    fmTracks = pool
                                    fmIsPersonalized = res.isPersonalized
                                    fmSourceLabel = res.sourceLabel
                                    player.play(pool.first(), pool)
                                    showToast("${res.sourceLabel} 已开启（共 ${pool.size} 首）")
                                }
                            }
                        }
                    },
                    onRefresh = { scope.launch { reloadCharts(true) } },
                )

                MusicSubTab.CHARTS -> ChartsTab(
                    pad = metrics.pagePadding,
                    bottomPad = extraBottom,
                    enabledPlugins = installedMusicPlugins.map { it.id to it.name },
                    selectedPluginId = chartPluginId,
                    onSelectPluginId = { chartPluginId = it },
                    charts = visibleCharts,
                    loading = loadingCharts,
                    onRefresh = { scope.launch { reloadCharts(true) } },
                    onOpenChart = { go(MusicRoutes.chart(it.id)) },
                    onOpenPlugins = { go("plugins") },
                    onCloneChart = { c ->
                        val (added, skipped) = store.cloneChartAsPlaylist(c.name, c.tracks)
                        showToast("已克隆到曲库：导入 $added 首" + if (skipped > 0) "，跳过 $skipped 首重复" else "")
                    },
                )

                MusicSubTab.ARCHIVE -> ArchiveTab(
                    pad = metrics.pagePadding,
                    bottomPad = extraBottom,
                    tracks = (store.favorites + dailyTracks + allChartTracks).distinctBy { it.id }.take(18),
                    currentIndex = archiveIndex,
                    onChangeIndex = { archiveIndex = it },
                    onPlay = { t, list -> player.play(t, list, openFull = true) },
                )

                MusicSubTab.LIBRARY -> LibraryTab(
                    pad = metrics.pagePadding,
                    bottomPad = extraBottom,
                    segment = librarySegment,
                    onSegment = { librarySegment = it },
                    store = store,
                    onSyncCloud = {
                        scope.launch {
                            val cnt = store.syncCloudPlaylists()
                            showToast(if (cnt > 0) "已同步 $cnt 个云端歌单" else "未拉取到云端歌单，请检查账号登录状态")
                        }
                    },
                    onNewPlaylist = { newPlaylistName = ""; showNewPlaylist = true },
                    onOpenPlaylist = { go(MusicRoutes.playlist(it.id)) },
                    onPlayTrack = { t, list -> player.play(t, list) },
                    onOpenSettings = { go("music/settings") },
                )
            }
        }

        AnimatedVisibility(
            visible = toast != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 54.dp),
        ) {
            Text(
                text = toast.orEmpty(),
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (YMColors.dark) Color.Black else Color.White,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(if (YMColors.dark) YMColors.Lime else Color.Black)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }
    }

    // Warm paper Yueqian modal
    if (showYueqian && yueqianTrack != null) {
        AlertDialog(
            onDismissRequest = { showYueqian = false },
            containerColor = YMColors.PaperBg,
            title = {
                Text("今日乐签 · YUEQIAN", fontSize = 11.sp, letterSpacing = 1.6.sp, fontWeight = FontWeight.Bold, color = YMColors.PaperMuted)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        "「$yueqianHook」",
                        fontSize = 20.sp,
                        lineHeight = 29.sp,
                        fontFamily = FontFamily.Serif,
                        fontWeight = FontWeight.SemiBold,
                        color = YMColors.PaperInk,
                    )
                    HorizontalDivider(color = YMColors.PaperInk.copy(alpha = 0.14f))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        YMCoverImage(yueqianTrack.coverURL, Modifier.size(44.dp), corner = 8.dp)
                        Column(Modifier.weight(1f)) {
                            Text(yueqianTrack.title, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = YMColors.PaperInk, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${yueqianTrack.artist} · ${yueqianTrack.sourceDisplayLabel}", fontSize = 11.5.sp, color = YMColors.PaperMuted, maxLines = 1)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    player.play(yueqianTrack, allChartTracks, openFull = true)
                    showYueqian = false
                }) {
                    Text("立即播放", color = YMColors.PaperInk, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showYueqian = false }) {
                    Text("收起", color = YMColors.PaperMuted)
                }
            },
        )
    }

    // Create local playlist dialog
    if (showNewPlaylist) {
        AlertDialog(
            onDismissRequest = { showNewPlaylist = false },
            containerColor = YMColors.card,
            title = { Text("新建本地歌单", color = YMColors.fg) },
            text = {
                OutlinedTextField(
                    value = newPlaylistName,
                    onValueChange = { newPlaylistName = it },
                    placeholder = { Text("例如：深夜通勤 / 粤语精选") },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    store.createPlaylist(newPlaylistName)
                    showNewPlaylist = false
                    showToast("已创建本地歌单")
                }) { Text("创建", color = YMColors.accent, fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { showNewPlaylist = false }) { Text("取消", color = YMColors.secondary) }
            },
        )
    }
}

