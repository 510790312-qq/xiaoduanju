package app.iduanju.music

import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.material.icons.rounded.EmojiEvents
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.QueueMusic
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shuffle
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.iduanju.IdjApp
import app.iduanju.ui.LocalNavigate
import app.iduanju.ui.components.LocalLayoutMetrics
import app.iduanju.ui.components.gradientBorderBrush
import app.iduanju.ui.components.gradientFieldBorder
import app.iduanju.ui.components.gradientTextFieldColors
import app.iduanju.ui.home.rootBottomInset
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * 青听式音乐模块（旧推荐/探索/典藏/音乐库界面已全去掉）：
 * 首页（搜索/每日推荐/推荐歌单/排行榜）· 歌单（我的喜欢/我的歌单/最近播放）·
 * 本地（本地歌曲/我的下载/网盘）· 我的（导入音源配置/账号/设置）。
 * 引擎不变：全部音源全选中并行解析、完整目录、流探测、自动切下一条。
 */
private enum class QingTab(val label: String, val icon: ImageVector) {
    HOME("首页", Icons.Rounded.Home),
    PLAYLISTS("歌单", Icons.Rounded.LibraryMusic),
    LOCAL("本地", Icons.Rounded.FolderOpen),
    MINE("我的", Icons.Rounded.Person),
}

@Composable
fun MusicHomePage(isRootTab: Boolean = true, onBack: () -> Unit = {}) {
    val store = IdjApp.instance.musicStore
    val player = IdjApp.instance.musicPlayer
    val go = LocalNavigate.current
    val metrics = LocalLayoutMetrics.current
    val pad = if (metrics.useRail) 24.dp else 18.dp
    // 音乐模块无自己的底栏：右下悬浮按钮竖向展开四页，悬浮在主底栏+
    // 迷你播放条上方；内容底部留白避开主栏/迷你条/悬浮按钮。
    val chromeInset = if (isRootTab) rootBottomInset() +
        (if (player.hasActiveSession) 66.dp else 0.dp) else 16.dp
    val bottomPad = chromeInset + 16.dp
    var tab by remember { mutableStateOf(QingTab.HOME) }
    var playlistSegment by remember { mutableIntStateOf(0) }

    Column(Modifier.fillMaxSize().background(CodaTheme.canvas).statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = pad, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (!isRootTab) {
                Box(
                    Modifier.size(36.dp).clip(CircleShape).background(CodaTheme.fill)
                        .clickable(onClick = onBack),
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Rounded.ChevronLeft, "返回", tint = CodaTheme.accent, modifier = Modifier.size(22.dp)) }
            }
            Text(tab.label, fontSize = 26.sp, fontWeight = FontWeight.Bold, color = CodaTheme.fg)
            Spacer(Modifier.weight(1f))
            Box(
                Modifier.size(36.dp).clip(CircleShape).background(CodaTheme.fill)
                    .clickable { tab = QingTab.MINE },
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Rounded.Settings, "我的", tint = CodaTheme.accent, modifier = Modifier.size(18.dp)) }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = pad, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            QingTab.entries.forEach { t ->
                val selected = tab == t
                Row(
                    Modifier.clip(CircleShape)
                        .background(if (selected) CodaTheme.accent else CodaTheme.fill)
                        .border(0.5.dp, gradientBorderBrush(CodaTheme.divider), CircleShape)
                        .clickable { tab = t }
                        .padding(horizontal = 13.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(t.icon, t.label,
                        tint = if (selected) androidx.compose.ui.graphics.Color.White else CodaTheme.accent,
                        modifier = Modifier.size(16.dp))
                    Text(t.label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        color = if (selected) androidx.compose.ui.graphics.Color.White else CodaTheme.fg)
                }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (tab) {
                QingTab.HOME -> QingHomeTab(pad, bottomPad,
                    onPlay = { t, l -> player.play(t, l, openFull = false) },
                    onOpenPlaylist = { go(MusicRoutes.playlist(it.id)) },
                    onOpenChart = { go(MusicRoutes.chart(it.id)) },
                    onGoMine = { tab = QingTab.MINE }, onGoLocal = { tab = QingTab.LOCAL }, onGoPlaylists = { tab = QingTab.PLAYLISTS })
                QingTab.PLAYLISTS -> QingPlaylistsTab(pad, bottomPad, playlistSegment,
                    onSegment = { playlistSegment = it },
                    onPlay = { t, l -> player.play(t, l, openFull = false) },
                    onOpenPlaylist = { go(MusicRoutes.playlist(it.id)) })
                QingTab.LOCAL -> QingLocalTab(pad, 6.dp, bottomPad,
                    onPlayTrack = { t, l -> player.play(t, l, openFull = false) },
                    onOpenSettings = { go("music/settings") })
                QingTab.MINE -> QingMineTab(pad, bottomPad,
                    onOpenSettings = { go("music/settings") },
                    onGoLocal = { tab = QingTab.LOCAL },
                    onGoPlaylists = { seg -> playlistSegment = seg; tab = QingTab.PLAYLISTS })
            }
        }
    }
}

@Composable
private fun QingSearchField(value: String, onChange: (String) -> Unit, onSubmit: () -> Unit, searching: Boolean) {
    val focus = LocalFocusManager.current
    Row(
        Modifier.fillMaxWidth().height(42.dp).clip(CircleShape).background(CodaTheme.fill)
            .border(0.5.dp, gradientBorderBrush(CodaTheme.divider), CircleShape)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Icons.Rounded.Search, null, tint = CodaTheme.secondary, modifier = Modifier.size(18.dp))
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (value.isEmpty()) Text("搜索想听的音乐~", fontSize = 14.sp, color = CodaTheme.tertiary)
            BasicTextField(
                value, onChange, singleLine = true,
                textStyle = TextStyle(color = CodaTheme.fg, fontSize = 14.5.sp),
                cursorBrush = SolidColor(CodaTheme.accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focus.clearFocus(); onSubmit() }),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (searching) CircularProgressIndicator(Modifier.size(16.dp), color = CodaTheme.accent, strokeWidth = 2.dp)
        else if (value.isNotEmpty()) {
            Icon(Icons.Rounded.Cancel, "清除", tint = CodaTheme.tertiary,
                modifier = Modifier.size(18.dp).clickable { onChange("") })
            Text("搜索", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = androidx.compose.ui.graphics.Color.White,
                modifier = Modifier.clip(CircleShape).background(CodaTheme.accent)
                    .clickable { focus.clearFocus(); onSubmit() }
                    .padding(horizontal = 12.dp, vertical = 5.dp))
        }
    }
}

@Composable
private fun QingHomeTab(
    pad: androidx.compose.ui.unit.Dp, bottomPad: androidx.compose.ui.unit.Dp,
    onPlay: (MusicTrack, List<MusicTrack>) -> Unit,
    onOpenPlaylist: (MusicPlaylist) -> Unit,
    onOpenChart: (MusicChart) -> Unit,
    onGoMine: () -> Unit,
    onGoLocal: () -> Unit = {},
    onGoPlaylists: () -> Unit = {},
) {
    val store = IdjApp.instance.musicStore
    val scope = rememberCoroutineScope()
    var daily by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var recPlaylists by remember { mutableStateOf<List<MusicPlaylist>>(emptyList()) }
    var charts by remember { mutableStateOf<List<MusicChart>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var resultPlaylists by remember { mutableStateOf<List<MusicPlaylist>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var searched by remember { mutableStateOf(false) }
    var retryTick by remember { mutableIntStateOf(0) }
    // 音源构成签名：导入青听/洛雪/MusicFree/插件或启停后变化，首页立即刷新，
    // 不再只在首次进入加载一次（导入后回首页曾仍是空壳提示）。
    val lxStore = IdjApp.instance.lxMusicStore
    val mfStore = IdjApp.instance.musicFreeStore
    val qingStore = QingSourceStore.get(androidx.compose.ui.platform.LocalContext.current)
    val sourceSig = remember(
        qingStore.cardEnabled, qingStore.lines, lxStore.sources, mfStore.plugins, store.nasConfigs,
    ) { MusicProviderHub.sourceSignature() }
    val hasSource = remember(sourceSig) { MusicProviderHub.hasAnyImportedSource() }

    LaunchedEffect(sourceSig, retryTick) {
        loading = true
        val src = store.enabledOnlineSources
        val cookies = store.cookieMap()
        // 三路并行聚合全部已启用音源（插件/MusicFree/青听线路/洛雪公开榜单兜底），不等齐串行。
        coroutineScope {
            val d = async {
                runCatching { MusicProviderHub.fetchDailyRecommendations(src, cookies).tracks }.getOrDefault(emptyList())
            }
            val p = async {
                runCatching { MusicProviderHub.fetchRecommendedPlaylists(src, cookies).playlists }.getOrDefault(emptyList())
            }
            val c = async {
                runCatching { MusicProviderHub.fetchCharts(src, cookies) }.getOrDefault(emptyList())
            }
            daily = d.await(); recPlaylists = p.await(); charts = c.await()
        }
        loading = false
    }
    var playingPlaylistId by remember { mutableStateOf<String?>(null) }
    // 卡片点击进歌单；右上播放钮直接播放该歌单（拉曲目后播首曲，
    // 拉不到才退回进歌单页，不假装播放）。
    fun playPlaylist(pl: MusicPlaylist) {
        if (playingPlaylistId != null) return
        scope.launch {
            playingPlaylistId = pl.id
            val tracks = pl.tracks.ifEmpty {
                val src = pl.source ?: MusicSourceKind.NETEASE
                runCatching {
                    MusicProviderHub.fetchRemotePlaylistTracks(
                        src, pl.remoteId.orEmpty(), store.cookieMap()[src], pl.pluginId,
                    )
                }.getOrDefault(emptyList())
            }
            playingPlaylistId = null
            if (tracks.isNotEmpty()) onPlay(tracks.first(), tracks) else onOpenPlaylist(pl)
        }
    }
    fun search() {
        val q = query.trim(); if (q.isEmpty()) return
        scope.launch {
            searching = true; searched = true
            val page = runCatching {
                MusicProviderHub.searchPage(q, 1, 50, store.enabledOnlineSources, store.nasTracks, store.cookieMap())
            }.getOrNull()
            results = page?.tracks ?: emptyList()
            resultPlaylists = runCatching { MusicProviderHub.searchPlaylists(q, 24) }.getOrDefault(emptyList())
            searching = false
        }
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = pad, end = pad, top = 12.dp, bottom = bottomPad),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item("search") {
            QingSearchField(query, { query = it; if (it.isBlank()) { searched = false; results = emptyList() } },
                ::search, searching)
        }
        if (searched) {
            item("sr_hdr") { QingSection("搜索结果", "${results.size} 首 · 全部音源聚合") }
            if (resultPlaylists.isNotEmpty()) {
                item("sr_pl") {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(resultPlaylists, key = { it.id }) { pl ->
                            CodaPlaylistCoverCard(pl, 132.dp, onClick = { onOpenPlaylist(pl) })
                        }
                    }
                }
            }
            if (results.isEmpty() && !searching) item("sr_empty") {
                Text("未找到结果。未导入音源时请先到「我的」导入音源配置。",
                    fontSize = 13.5.sp, color = CodaTheme.secondary)
            }
            itemsIndexed(results, key = { _, t -> t.id }) { i, t ->
                CodaTrackRow(rank = i + 1, track = t, onClick = { onPlay(t, results) })
            }
        } else {
            if (loading) item("loading") {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.size(16.dp), color = CodaTheme.accent, strokeWidth = 2.dp)
                    Text("正在加载推荐…", fontSize = 13.sp, color = CodaTheme.secondary)
                }
            }
            if (!loading && daily.isEmpty() && recPlaylists.isEmpty() && charts.isEmpty()) {
                item("empty") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 20.dp)) {
                        if (!hasSource) {
                            Text("还没有音源", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = CodaTheme.fg)
                            Text("青听式空壳播放器：导入洛雪/青听音源配置或音乐插件后，这里显示每日推荐、歌单与排行榜；本地歌曲在「本地」页。",
                                fontSize = 13.sp, color = CodaTheme.secondary)
                            Text("去导入音源配置 ›", fontSize = 14.sp, fontWeight = FontWeight.Bold,
                                color = CodaTheme.accent, modifier = Modifier.clickable(onClick = onGoMine).padding(vertical = 6.dp))
                        } else {
                            // 已导入音源但内容没拉到：明示失败可重试，不再误报「还没有音源」。
                            Text("内容加载失败", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = CodaTheme.fg)
                            Text("音源已导入，榜单/歌单暂时没拉到，请检查网络后重试；搜索仍可聚合全部音源。",
                                fontSize = 13.sp, color = CodaTheme.secondary)
                            Text("重新加载 ›", fontSize = 14.sp, fontWeight = FontWeight.Bold,
                                color = CodaTheme.accent,
                                modifier = Modifier.clickable { retryTick++ }.padding(vertical = 6.dp))
                        }
                    }
                }
            }
            // 热门歌单上移到海报（横幅）位置：专属精选推荐大卡横滑，
            // 左上标签、右上圆形播放钮、底部说明+标题+首曲（样式图）。
            if (recPlaylists.isNotEmpty()) {
                item("rec_hdr") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        QingSection("热门歌单", null)
                        Spacer(Modifier.weight(1f))
                        Text("歌单广场 ›", fontSize = 12.5.sp, color = CodaTheme.secondary,
                            modifier = Modifier.clickable(onClick = onGoPlaylists))
                    }
                }
                item("rec_row") {
                    val grads = listOf(
                        listOf(Color(0xFF29B6F6), Color(0xFF1565C0)),
                        listOf(Color(0xFFFF7BAC), Color(0xFFEC407A)),
                        listOf(Color(0xFF7B5CFF), Color(0xFF4527A0)),
                        listOf(Color(0xFF26A69A), Color(0xFF00695C)),
                    )
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        itemsIndexed(recPlaylists, key = { _, pl -> pl.id }) { i, pl ->
                            Box(
                                Modifier.width(300.dp).height(360.dp)
                                    .clip(RoundedCornerShape(24.dp))
                                    .background(Brush.linearGradient(grads[i % grads.size]))
                                    .clickable { onOpenPlaylist(pl) },
                            ) {
                                if (pl.displayCoverURL.isNotBlank()) {
                                    YMCoverImage(pl.displayCoverURL, Modifier.fillMaxSize(), corner = 24.dp)
                                    Box(Modifier.fillMaxSize().background(
                                        Brush.verticalGradient(
                                            listOf(Color.Transparent, Color.Black.copy(alpha = 0.72f)),
                                            startY = 140f,
                                        )))
                                }
                                Row(
                                    Modifier.align(Alignment.TopStart).padding(18.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(Icons.Rounded.QueueMusic, null, tint = Color.White, modifier = Modifier.size(20.dp))
                                    Text("热门歌单", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color.White)
                                }
                                Box(
                                    Modifier.align(Alignment.TopEnd).padding(16.dp).size(46.dp)
                                        .clip(CircleShape).background(Color.White)
                                        .clickable { playPlaylist(pl) },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (playingPlaylistId == pl.id) {
                                        CircularProgressIndicator(
                                            Modifier.size(20.dp),
                                            color = Color(0xFF1B7A2E), strokeWidth = 2.dp,
                                        )
                                    } else {
                                        Icon(Icons.Rounded.PlayArrow, "直接播放歌单",
                                            tint = Color(0xFF1B7A2E), modifier = Modifier.size(26.dp))
                                    }
                                }
                                Column(
                                    Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(20.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        pl.subtitle.ifBlank { "多源精选混排" },
                                        fontSize = 15.sp, color = Color.White.copy(alpha = 0.88f),
                                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        pl.name, fontSize = 24.sp, fontWeight = FontWeight.Black,
                                        color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        pl.tracks.firstOrNull()?.let { "${it.title} · ${it.artist}" }
                                            ?: if (pl.displayTrackCount > 0) "共 ${pl.displayTrackCount} 首 · 点开完整版" else "点开完整版",
                                        fontSize = 15.sp, color = Color.White.copy(alpha = 0.88f),
                                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            // 五入口：下载 / MV / 排行榜 / 歌单广场 / 实验室
            item("entries") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    QingHomeEntry(Icons.Rounded.Download, "下载", Color(0xFF35C759)) { onGoLocal() }
                    QingHomeEntry(Icons.Rounded.Videocam, "MV", Color(0xFFFF4D6D)) {
                        charts.firstOrNull()?.let(onOpenChart)
                    }
                    QingHomeEntry(Icons.Rounded.EmojiEvents, "排行榜", Color(0xFFFF9500)) {
                        charts.firstOrNull()?.let(onOpenChart)
                    }
                    QingHomeEntry(Icons.Rounded.QueueMusic, "歌单广场", Color(0xFF2E7CF6)) { onGoPlaylists() }
                    QingHomeEntry(Icons.Rounded.Science, "实验室", Color(0xFFAF52DE)) { onGoMine() }
                }
            }
            // 热门 MV（音源无 MV 数据时以榜单歌曲卡呈现，点播完整版）
            val mvTracks = charts.flatMap { it.tracks }.distinctBy { it.id }.take(10)
                .ifEmpty { daily.take(10) }
            if (mvTracks.isNotEmpty()) {
                item("mv_hdr") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        QingSection("热门 MV", "音源暂无 MV 数据 · 点播完整版歌曲")
                        Spacer(Modifier.weight(1f))
                        Text("更多 ›", fontSize = 12.5.sp, color = CodaTheme.secondary,
                            modifier = Modifier.clickable { charts.firstOrNull()?.let(onOpenChart) })
                    }
                }
                item("mv_row") {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(mvTracks, key = { "mv-" + it.id }) { t ->
                            Column(Modifier.width(168.dp).clickable { onPlay(t, mvTracks) },
                                verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                                    .clip(RoundedCornerShape(10.dp)).background(CodaTheme.fill)) {
                                    YMCoverImage(t.coverURL, Modifier.fillMaxSize(), corner = 10.dp)
                                    Text("HOT", fontSize = 9.sp, fontWeight = FontWeight.Black, color = Color.White,
                                        modifier = Modifier.align(Alignment.TopStart).padding(6.dp)
                                            .clip(CircleShape).background(Color(0xFFFF4D6D))
                                            .padding(horizontal = 6.dp, vertical = 2.dp))
                                    Box(Modifier.align(Alignment.Center).size(34.dp).clip(CircleShape)
                                        .background(Color.Black.copy(alpha = 0.45f)),
                                        contentAlignment = Alignment.Center) {
                                        Icon(Icons.Rounded.PlayArrow, null, tint = Color.White, modifier = Modifier.size(20.dp))
                                    }
                                    if (t.duration > 0) Text(t.formattedDuration, fontSize = 10.sp, color = Color.White,
                                        modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp)
                                            .clip(RoundedCornerShape(5.dp)).background(Color.Black.copy(alpha = 0.55f))
                                            .padding(horizontal = 5.dp, vertical = 1.dp))
                                }
                                Text(t.title, fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = CodaTheme.fg,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(t.artist, fontSize = 11.5.sp, color = CodaTheme.secondary,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
            // 热门榜单：飙升/热歌/原创/新歌式渐变卡
            if (charts.isNotEmpty()) {
                item("chart_hdr") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        QingSection("热门榜单", null)
                        Spacer(Modifier.weight(1f))
                        Text("每日同步更新", fontSize = 12.sp, color = CodaTheme.secondary)
                    }
                }
                item("chart_row") {
                    val grads = listOf(
                        listOf(Color(0xFF7B5CFF), Color(0xFFB388FF)),
                        listOf(Color(0xFFFF5C7A), Color(0xFFFF8A5C)),
                        listOf(Color(0xFF29B6F6), Color(0xFF4DD0E1)),
                        listOf(Color(0xFF2ECC71), Color(0xFFA8E063)),
                    )
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        itemsIndexed(charts, key = { _, c -> c.id }) { i, chart ->
                            Column(Modifier.width(128.dp).clickable { onOpenChart(chart) },
                                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Box(Modifier.fillMaxWidth().height(96.dp).clip(RoundedCornerShape(12.dp))
                                    .background(Brush.linearGradient(grads[i % grads.size]))) {
                                    Text(chart.name, fontSize = 16.sp, fontWeight = FontWeight.Black,
                                        color = Color.White, maxLines = 2,
                                        modifier = Modifier.align(Alignment.Center).padding(8.dp))
                                    Icon(Icons.Rounded.PlayArrow, null, tint = Color.White,
                                        modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp).size(18.dp))
                                }
                                Text(chart.tracks.take(3).joinToString("、") { it.title }
                                    .ifBlank { chart.subtitle },
                                    fontSize = 11.5.sp, color = CodaTheme.secondary, maxLines = 2,
                                    overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
            // 新歌速递
            val fresh = daily.ifEmpty { charts.flatMap { it.tracks }.distinctBy { it.id } }
            if (fresh.isNotEmpty()) {
                item("fresh_hdr") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        QingSection("新歌速递", "${fresh.size} 首 · 点开完整版")
                        Spacer(Modifier.weight(1f))
                        QingPlayAll("播放全部") { onPlay(fresh.first(), fresh) }
                    }
                }
                itemsIndexed(fresh.take(30), key = { _, t -> t.id }) { i, t ->
                    CodaTrackRow(rank = i + 1, track = t, onClick = { onPlay(t, fresh) })
                }
            }
        }
    }
}

@Composable
private fun QingHomeEntry(icon: ImageVector, label: String, tint: Color, onClick: () -> Unit) {
    Column(
        Modifier.clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(icon, label, tint = tint, modifier = Modifier.size(26.dp))
        Text(label, fontSize = 12.5.sp, color = CodaTheme.fg)
    }
}

@Composable
private fun QingSection(title: String, subtitle: String?) {
    Column {
        Text(title, fontSize = 17.sp, fontWeight = FontWeight.Bold, color = CodaTheme.fg)
        subtitle?.let { Text(it, fontSize = 12.sp, color = CodaTheme.secondary) }
    }
}

@Composable
private fun QingPlayAll(label: String, onClick: () -> Unit) {
    Row(
        Modifier.clip(CircleShape).background(CodaTheme.accent).clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(Icons.Rounded.PlayArrow, null, tint = androidx.compose.ui.graphics.Color.White, modifier = Modifier.size(15.dp))
        Text(label, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = androidx.compose.ui.graphics.Color.White)
    }
}

@Composable
private fun QingPlaylistsTab(
    pad: androidx.compose.ui.unit.Dp, bottomPad: androidx.compose.ui.unit.Dp,
    segment: Int, onSegment: (Int) -> Unit,
    onPlay: (MusicTrack, List<MusicTrack>) -> Unit,
    onOpenPlaylist: (MusicPlaylist) -> Unit,
) {
    val store = IdjApp.instance.musicStore
    var sort by remember { mutableIntStateOf(0) } // 0添加时间 1歌名 2歌手
    var showNew by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }
    val favorites = remember(store.favorites, sort) {
        when (sort) {
            1 -> store.favorites.sortedBy { it.title.lowercase() }
            2 -> store.favorites.sortedBy { it.artist.lowercase() }
            else -> store.favorites
        }
    }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = pad, end = pad, top = 12.dp, bottom = bottomPad),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item("seg") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("我的喜欢", "我的歌单", "最近播放").forEachIndexed { i, label ->
                    val selected = segment == i
                    Text(label, fontSize = 13.5.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        color = if (selected) androidx.compose.ui.graphics.Color.White else CodaTheme.fg,
                        modifier = Modifier.clip(CircleShape)
                            .background(if (selected) CodaTheme.accent else CodaTheme.fill)
                            .border(0.5.dp, gradientBorderBrush(CodaTheme.divider), CircleShape)
                            .clickable { onSegment(i) }.padding(horizontal = 14.dp, vertical = 7.dp))
                }
            }
        }
        when (segment) {
            0 -> {
                item("fav_hdr") {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.Favorite, null, tint = CodaTheme.heart, modifier = Modifier.size(20.dp))
                        Column(Modifier.weight(1f)) {
                            Text("我的喜欢", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = CodaTheme.fg)
                            Text("${favorites.size} 首", fontSize = 12.sp, color = CodaTheme.secondary)
                        }
                        if (favorites.isNotEmpty()) QingPlayAll("播放全部") { onPlay(favorites.first(), favorites) }
                    }
                }
                if (favorites.isNotEmpty()) item("fav_sort") {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("排序", fontSize = 12.5.sp, color = CodaTheme.secondary)
                        listOf("添加时间", "歌名", "歌手").forEachIndexed { i, label ->
                            Text(label, fontSize = 12.5.sp,
                                fontWeight = if (sort == i) FontWeight.Bold else FontWeight.Medium,
                                color = if (sort == i) CodaTheme.accent else CodaTheme.secondary,
                                modifier = Modifier.clip(CircleShape).background(CodaTheme.fill)
                                    .clickable { sort = i }.padding(horizontal = 10.dp, vertical = 5.dp))
                        }
                        Spacer(Modifier.weight(1f))
                        Row(Modifier.clip(CircleShape).background(CodaTheme.fill)
                            .clickable { val s = favorites.shuffled(); onPlay(s.first(), s) }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(Icons.Rounded.Shuffle, null, tint = CodaTheme.accent, modifier = Modifier.size(13.dp))
                            Text("随机播放", fontSize = 12.5.sp, color = CodaTheme.fg)
                        }
                    }
                }
                if (favorites.isEmpty()) item("fav_empty") {
                    Text("暂无喜欢的歌曲，播放页点红心收藏。", fontSize = 13.5.sp, color = CodaTheme.secondary,
                        modifier = Modifier.padding(vertical = 20.dp))
                }
                itemsIndexed(favorites, key = { _, t -> t.id }) { i, t ->
                    CodaTrackRow(rank = i + 1, track = t, onClick = { onPlay(t, favorites) })
                }
            }
            1 -> {
                item("pl_hdr") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        QingSection("我的歌单", "${store.playlists.size + store.cloudPlaylists.size} 个")
                        Spacer(Modifier.weight(1f))
                        Row(Modifier.clip(CircleShape).background(CodaTheme.fill)
                            .clickable { newName = ""; showNew = true }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(Icons.Rounded.Add, null, tint = CodaTheme.accent, modifier = Modifier.size(15.dp))
                            Text("新建歌单", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = CodaTheme.fg)
                        }
                    }
                }
                val all = store.playlists + store.cloudPlaylists
                if (all.isEmpty()) item("pl_empty") {
                    Text("暂无歌单，点「新建歌单」创建。", fontSize = 13.5.sp, color = CodaTheme.secondary,
                        modifier = Modifier.padding(vertical = 20.dp))
                }
                items(all, key = { it.id }) { pl ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(CodaTheme.surface)
                            .border(0.5.dp, gradientBorderBrush(CodaTheme.divider), RoundedCornerShape(14.dp))
                            .clickable { onOpenPlaylist(pl) }.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(Modifier.size(48.dp).clip(RoundedCornerShape(9.dp))) {
                            YMCoverImage(pl.displayCoverURL, Modifier.fillMaxSize(), corner = 9.dp)
                        }
                        Column(Modifier.weight(1f)) {
                            Text(pl.name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = CodaTheme.fg,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${pl.displayTrackCount} 首", fontSize = 12.sp, color = CodaTheme.secondary)
                        }
                        Icon(Icons.Rounded.ChevronRight, null, tint = CodaTheme.tertiary)
                    }
                }
            }
            else -> {
                item("recent_hdr") { QingSection("最近播放", "${store.recents.size} 首") }
                if (store.recents.isEmpty()) item("recent_empty") {
                    Text("暂无播放记录。", fontSize = 13.5.sp, color = CodaTheme.secondary,
                        modifier = Modifier.padding(vertical = 20.dp))
                }
                itemsIndexed(store.recents, key = { _, t -> t.id }) { i, t ->
                    CodaTrackRow(rank = i + 1, track = t, onClick = { onPlay(t, store.recents) })
                }
            }
        }
    }
    if (showNew) {
        AlertDialog(
            onDismissRequest = { showNew = false }, containerColor = CodaTheme.surface,
            title = { Text("新建歌单", color = CodaTheme.fg, fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(newName, { newName = it }, placeholder = { Text("歌单名称") },
                    singleLine = true, modifier = Modifier.fillMaxWidth().gradientFieldBorder(),
                    colors = gradientTextFieldColors())
            },
            confirmButton = {
                TextButton(onClick = { store.createPlaylist(newName); showNew = false }) {
                    Text("创建", color = CodaTheme.accent, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = { TextButton(onClick = { showNew = false }) { Text("取消", color = CodaTheme.secondary) } },
        )
    }
}

@Composable
private fun QingMineTab(
    pad: androidx.compose.ui.unit.Dp, bottomPad: androidx.compose.ui.unit.Dp,
    onOpenSettings: () -> Unit, onGoLocal: () -> Unit, onGoPlaylists: (Int) -> Unit,
) {
    val store = IdjApp.instance.musicStore
    val lx = IdjApp.instance.lxMusicStore
    val mf = IdjApp.instance.musicFreeStore
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = pad, end = pad, top = 12.dp, bottom = bottomPad),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item("mine_hdr") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("我的音乐", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = CodaTheme.fg)
                Text("本地播放器 · 音源自备 · 全部音源一起解析完整版",
                    fontSize = 12.5.sp, color = CodaTheme.secondary)
            }
        }
        item("mine_entries") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                QingEntry(Icons.Rounded.Favorite, "我的喜欢", "${store.favorites.size} 首") { onGoPlaylists(0) }
                QingEntry(Icons.Rounded.LibraryMusic, "我的歌单", "${store.playlists.size + store.cloudPlaylists.size} 个") { onGoPlaylists(1) }
                QingEntry(Icons.Rounded.History, "最近播放", "${store.recents.size} 首") { onGoPlaylists(2) }
                QingEntry(Icons.Rounded.FolderOpen, "本地歌曲", "扫描本机音乐") { onGoLocal() }
                QingEntry(Icons.Rounded.Download, "我的下载", "下载的完整版") { onGoLocal() }
                QingEntry(Icons.Rounded.Cloud, "网盘", "WebDAV 在线播放") { onGoLocal() }
            }
        }
        item("mine_source") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                QingSection("音源", "全部音源默认全选中，一起解析")
                QingEntry(Icons.Rounded.Add, "音源管理",
                    "青听音源优先 · 洛雪 ${lx.sources.size} 个 · MusicFree ${mf.enabledPlugins().size} 个 · NAS ${store.nasConfigs.size} 个",
                    onOpenSettings)
                QingEntry(Icons.Rounded.Person, "账号与设置", "登录、音质、歌词、备份", onOpenSettings)
            }
        }
    }
}

@Composable
private fun QingEntry(icon: ImageVector, title: String, subtitle: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(CodaTheme.surface)
            .border(0.5.dp, gradientBorderBrush(CodaTheme.divider), RoundedCornerShape(14.dp))
            .clickable(onClick = onClick).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(38.dp).clip(CircleShape).background(CodaTheme.fill), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = CodaTheme.accent, modifier = Modifier.size(19.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = CodaTheme.fg)
            Text(subtitle, fontSize = 12.sp, color = CodaTheme.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(Icons.Rounded.ChevronRight, null, tint = CodaTheme.tertiary)
    }
}
