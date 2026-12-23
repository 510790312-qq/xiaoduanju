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
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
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
    // 搜索页只剩青听式搜索顶栏以下：隐藏外层标题/设置/四页入口。
    var homeSearching by remember { mutableStateOf(false) }
    val hideChrome = tab == QingTab.HOME && homeSearching
    var playlistSegment by remember { mutableIntStateOf(0) }

    Column(Modifier.fillMaxSize().background(CodaTheme.canvas).statusBarsPadding()) {
        if (!hideChrome && !isRootTab) Row(
            Modifier.fillMaxWidth().padding(horizontal = pad, vertical = 4.dp),
        ) {
            Box(
                Modifier.size(36.dp).clip(CircleShape).background(CodaTheme.fill)
                    .clickable(onClick = onBack),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Rounded.ChevronLeft, "返回", tint = CodaTheme.accent, modifier = Modifier.size(22.dp)) }
        }
        // 顶部首页/歌单/本地/我的四入口已去掉，模块上移；子页顶部返回行回首页，
        // 歌单/本地经五入口「我的」页内入口可达，功能不丢。
        if (!hideChrome && tab != QingTab.HOME) Row(
            Modifier.fillMaxWidth().padding(horizontal = pad, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                Modifier.size(36.dp).clip(CircleShape).background(CodaTheme.fill)
                    .clickable { tab = QingTab.HOME },
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Rounded.ChevronLeft, "返回首页", tint = CodaTheme.accent, modifier = Modifier.size(22.dp)) }
            Text(tab.label, fontSize = 17.sp, fontWeight = FontWeight.Bold, color = CodaTheme.fg)
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (tab) {
                QingTab.HOME -> QingHomeTab(pad, bottomPad,
                    onPlay = { t, l -> player.play(t, l, openFull = false) },
                    onOpenPlaylist = { go(MusicRoutes.playlist(it.id)) },
                    onOpenChart = { go(MusicRoutes.chart(it.id)) },
                    onGoMine = { tab = QingTab.MINE }, onGoLocal = { tab = QingTab.LOCAL }, onGoPlaylists = { tab = QingTab.PLAYLISTS },
                    onOpenSettings = { go("music/settings") },
                    onSearchingChange = { homeSearching = it })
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
private fun QingSearchField(value: String, onChange: (String) -> Unit, onSubmit: () -> Unit, searching: Boolean, placeholder: String = "搜索想听的音乐~") {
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
            if (value.isEmpty()) Text(placeholder, fontSize = 14.sp, color = CodaTheme.tertiary)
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

/** 搜索线路 chip：青听线路 + 已安装音乐插件 + MusicFree + 洛雪，全部可切换搜索。 */
internal data class QingSearchChip(val id: String, val name: String, val subLabel: String, val bad: Boolean = false)

/** 组装搜索线路 chips：青听线路永远排前，其后插件/MusicFree/洛雪；
 *  自动切线路只改选中项，不重组/移除青听 chips。 */
internal fun buildQingSearchChips(
    qingLines: List<QingLine>,
    statuses: Map<String, Pair<QingLineStatus, String>>,
    plugins: List<Pair<String, String>>,
    musicFree: List<Pair<String, String>>,
    lx: List<Pair<String, String>>,
): List<QingSearchChip> = buildList {
    qingLines.forEach { l ->
        add(QingSearchChip("qing:${l.id}", l.name, l.platformLabel,
            statuses[l.id]?.first == QingLineStatus.BAD))
    }
    plugins.forEach { add(QingSearchChip("plugin:${it.first}", it.second, "插件")) }
    musicFree.forEach { add(QingSearchChip("mf:${it.first}", it.second, "MusicFree")) }
    lx.forEach { add(QingSearchChip("lx:${it.first}", it.second, "洛雪")) }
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
    onOpenSettings: () -> Unit = {},
    onSearchingChange: (Boolean) -> Unit = {},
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
    var subPage by remember { mutableStateOf<QingSubPage?>(null) }
    LaunchedEffect(searched, subPage) { onSearchingChange(searched || subPage != null) }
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
    var searchTab by remember { mutableIntStateOf(0) } // 单曲/专辑/歌手/歌单/歌词/MV
    var selectedLineId by remember { mutableStateOf<String?>(null) }
    var searchAlbums by remember { mutableStateOf<List<QingSearchItem>>(emptyList()) }
    var searchArtists by remember { mutableStateOf<List<QingSearchItem>>(emptyList()) }
    var searchLyrics by remember { mutableStateOf<List<Pair<MusicTrack, String>>>(emptyList()) }
    var searchMvs by remember { mutableStateOf<List<QingSearchItem>>(emptyList()) }
    var playingMv by remember { mutableStateOf<QingSearchItem?>(null) }
    var hotMvs by remember { mutableStateOf<List<QingSearchItem>>(emptyList()) }
    LaunchedEffect(Unit) {
        hotMvs = withContext(Dispatchers.IO) {
            listOf("热门", "新歌").flatMap { kw ->
                runCatching { MusicProviderHub.searchMvs(kw) }.getOrDefault(emptyList())
            }.distinctBy { it.id }.take(12)
        }
    }
    var searchNotice by remember { mutableStateOf<String?>(null) }
    // chips 随青听线路/状态与各音源构成实时重组：青听线路常显排前，
    // 不再只依赖 sourceSig 缓存（曾只剩插件、青听源不见）。
    val searchChips = remember(
        sourceSig, qingStore.lines, qingStore.cardEnabled, qingStore.statuses,
        lxStore.sources, mfStore.plugins,
    ) {
        val ia = IdjApp.instance
        buildQingSearchChips(
            qingLines = qingStore.searchLines(),
            statuses = qingStore.statuses,
            plugins = runCatching { ia.plugins.musicPluginsAll("search") }
                .getOrDefault(emptyList()).map { it.id to it.name },
            musicFree = runCatching { ia.musicFreeStore.allPlugins("search") }
                .getOrDefault(emptyList()).map { it.id to it.name },
            lx = runCatching { ia.lxMusicStore.sources }
                .getOrDefault(emptyList()).map { it.id to it.name },
        )
    }
    suspend fun searchChip(chip: QingSearchChip, q: String, cookies: Map<MusicSourceKind, String>): List<MusicTrack> {
        val ia = IdjApp.instance
        return runCatching {
            when {
                chip.id.startsWith("qing:") -> {
                    val line = qingStore.searchLines().firstOrNull { "qing:${it.id}" == chip.id }
                    if (line == null) emptyList() else MusicProviderHub.searchByPlatform(line.platform, q, cookies)
                }
                chip.id.startsWith("plugin:") -> PluginMusic(chip.id.removePrefix("plugin:")).search(q, 30)
                chip.id.startsWith("mf:") -> {
                    val cfg = ia.musicFreeStore.plugin(chip.id)
                    if (cfg == null) emptyList() else MusicFreeRuntime.search(cfg, q, 1, 30)
                }
                chip.id.startsWith("lx:") -> {
                    // 洛雪脚本只解析不搜索：按其声明平台走公开搜索，播放仍走洛雪解析。
                    val cfg = ia.lxMusicStore.sources.firstOrNull { "lx:${it.id}" == chip.id }
                    val plat = listOf("kw", "wy", "kg", "tx", "mg", "qs")
                        .firstOrNull { cfg?.sources?.containsKey(it) == true }
                    if (plat == null) emptyList() else MusicProviderHub.searchByPlatform(plat, q, cookies)
                }
                else -> emptyList()
            }
        }.getOrDefault(emptyList())
    }
    fun search() {
        val q = query.trim(); if (q.isEmpty()) return
        scope.launch {
            searching = true; searched = true; searchNotice = null
            val chips = searchChips
            val line = chips.firstOrNull { it.id == selectedLineId } ?: chips.firstOrNull()
            // 搜索接口是同步阻塞 HTTP，必须在 IO 线程：此前在主线程执行，
            // NetworkOnMainThreadException 被 runCatching 吞掉，所有线路恒 0 首
            // （首页榜单走 suspend+IO 所以能出内容）。各页签并行拉。
            withContext(Dispatchers.IO) {
                coroutineScope {
                    val cookies = store.cookieMap()
                    val tracksJob = async {
                        if (line != null) {
                            // 选中线路优先；空则其余线路并行兜底，自动切到有结果的线路并明示。
                            val ordered = listOf(line) + chips.filter { it.id != line.id }
                            val perLine = ordered.map { l ->
                                async { l to searchChip(l, q, cookies) }
                            }.map { it.await() }
                            val hit = perLine.firstOrNull { it.second.isNotEmpty() }
                            if (hit != null) {
                                if (hit.first.id != line.id) {
                                    searchNotice = "${line.name}未搜到，已自动切换${hit.first.name}"
                                }
                                selectedLineId = hit.first.id
                                hit.second
                            } else {
                                searchNotice = "全部线路未搜到结果" +
                                    (MusicProviderHub.lastHttpDiag?.let { "（$it）" } ?: "")
                                emptyList()
                            }
                        } else {
                            runCatching {
                                MusicProviderHub.searchPage(q, 1, 50, store.enabledOnlineSources, store.nasTracks, cookies)
                            }.getOrNull()?.tracks ?: emptyList()
                        }
                    }
                    val plJob = async { runCatching { MusicProviderHub.searchPlaylists(q, 24) }.getOrDefault(emptyList()) }
                    val alJob = async { runCatching { MusicProviderHub.searchAlbums(q) }.getOrDefault(emptyList()) }
                    val arJob = async { runCatching { MusicProviderHub.searchArtists(q) }.getOrDefault(emptyList()) }
                    val lyJob = async { runCatching { MusicProviderHub.searchLyricTracks(q) }.getOrDefault(emptyList()) }
                    val mvJob = async { runCatching { MusicProviderHub.searchMvs(q) }.getOrDefault(emptyList()) }
                    results = tracksJob.await()
                    resultPlaylists = plJob.await(); searchAlbums = alJob.await()
                    searchArtists = arJob.await(); searchLyrics = lyJob.await(); searchMvs = mvJob.await()
                }
            }
            searching = false
        }
    }

    playingMv?.let { mv ->
        QingMvPlayerPage(mv) { playingMv = null }
        return
    }
    subPage?.let { sub ->
        QingSubPageView(
            sub = sub, pad = pad, bottomPad = bottomPad,
            charts = charts, playlists = recPlaylists, daily = daily,
            onBack = { subPage = null },
            onPlay = onPlay, onOpenPlaylist = onOpenPlaylist, onOpenChart = onOpenChart,
            onPlayPlaylist = { playPlaylist(it) }, playingPlaylistId = playingPlaylistId,
            onOpenSettings = onOpenSettings, onGoLocal = onGoLocal,
        )
        return
    }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = pad, end = pad, top = 12.dp, bottom = bottomPad),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // 只保留一个搜索栏：未搜索时首页搜索框，搜索后只剩青听式顶栏，不叠加。
        if (!searched) item("search") {
            QingSearchField(query, { query = it; if (it.isBlank()) { searched = false; results = emptyList() } },
                ::search, searching)
        }
        if (searched) {
            item("sr_page") {
                QingSearchPage(
                    query = query,
                    onQueryChange = { query = it },
                    onBack = { searched = false; results = emptyList() },
                    onSearch = ::search,
                    searching = searching,
                    tab = searchTab,
                    onTab = { searchTab = it },
                    chips = searchChips,
                    selectedLineId = selectedLineId,
                    onSelectLine = { selectedLineId = it; search() },
                    tracks = results,
                    playlists = resultPlaylists,
                    albums = searchAlbums,
                    artists = searchArtists,
                    lyrics = searchLyrics,
                    mvs = searchMvs,
                    onPlay = onPlay,
                    onOpenPlaylist = onOpenPlaylist,
                    notice = searchNotice,
                    onSearchKeyword = { kw -> query = kw; searchTab = 0; search() },
                    onOpenMv = { playingMv = it },
                )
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
                            modifier = Modifier.clickable { subPage = QingSubPage.PLAZA })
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
                                Modifier.width(200.dp).height(240.dp)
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
                                    Text("热门歌单", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Color.White)
                                }
                                Box(
                                    Modifier.align(Alignment.TopEnd).padding(12.dp).size(38.dp)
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
                                    Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Text(
                                        pl.subtitle.ifBlank { "多源精选混排" },
                                        fontSize = 15.sp, color = Color.White.copy(alpha = 0.88f),
                                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        pl.name, fontSize = 17.sp, fontWeight = FontWeight.Black,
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
            // 五入口：下载 / MV / 排行榜 / 歌单广场 / 我的（原实验室入口并入我的页）
            item("entries") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    QingHomeEntry(Icons.Rounded.Download, "下载", Color(0xFF35C759)) { subPage = QingSubPage.DOWNLOADS }
                    QingHomeEntry(Icons.Rounded.Videocam, "MV", Color(0xFFFF4D6D)) { subPage = QingSubPage.MV }
                    QingHomeEntry(Icons.Rounded.EmojiEvents, "排行榜", Color(0xFFFF9500)) { subPage = QingSubPage.CHARTS }
                    QingHomeEntry(Icons.Rounded.QueueMusic, "歌单广场", Color(0xFF2E7CF6)) { subPage = QingSubPage.PLAZA }
                    QingHomeEntry(Icons.Rounded.Person, "我的", Color(0xFFAF52DE)) { onGoMine() }
                }
            }
            // 热门 MV：网易云真 MV 数据，点击进视频播放页真播
            if (hotMvs.isNotEmpty()) {
                item("mv_hdr") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        QingSection("热门 MV", null)
                        Spacer(Modifier.weight(1f))
                        Text("更多 ›", fontSize = 12.5.sp, color = CodaTheme.secondary,
                            modifier = Modifier.clickable { subPage = QingSubPage.MV })
                    }
                }
                item("mv_row") {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(hotMvs, key = { "mv-" + it.id }) { t ->
                            Column(Modifier.width(168.dp).clickable { playingMv = t },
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
                                    if (t.extra.isNotBlank()) Text(t.extra, fontSize = 10.sp, color = Color.White,
                                        modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp)
                                            .clip(RoundedCornerShape(5.dp)).background(Color.Black.copy(alpha = 0.55f))
                                            .padding(horizontal = 5.dp, vertical = 1.dp))
                                }
                                Text(t.title, fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = CodaTheme.fg,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(t.subtitle, fontSize = 11.5.sp, color = CodaTheme.secondary,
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
    var plSort by remember { mutableIntStateOf(0) } // 0创建时间 1名称 2歌曲数
    var showNew by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }
    var showImport by remember { mutableStateOf(false) }
    var plFilter by remember { mutableIntStateOf(0) } // 0综合 1自建 2导入 3云端
    var deleteMode by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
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
                        QingCoverCollage(favorites, 56.dp)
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
                val filterLabels = listOf("综合", "自建", "导入", "云端")
                val all = (store.playlists + store.cloudPlaylists)
                    .filter { pl ->
                        when (plFilter) {
                            1 -> store.playlists.any { it.id == pl.id } && !pl.subtitle.startsWith("导入")
                            2 -> pl.subtitle.startsWith("导入")
                            3 -> store.cloudPlaylists.any { it.id == pl.id }
                            else -> true
                        }
                    }
                    .let { list ->
                        when (plSort) {
                            1 -> list.sortedBy { it.name.lowercase() }
                            2 -> list.sortedByDescending { it.displayTrackCount }
                            else -> list.sortedByDescending { it.createdAtMs }
                        }
                    }
                item("pl_hdr") {
                    var filterMenu by remember { mutableStateOf(false) }
                    var sortMenu by remember { mutableStateOf(false) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("我的歌单", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = CodaTheme.fg)
                        Spacer(Modifier.weight(1f))
                        Icon(Icons.Rounded.Delete, "删除歌单",
                            tint = if (deleteMode) Color(0xFFE5484D) else CodaTheme.secondary,
                            modifier = Modifier.size(22.dp).clickable { deleteMode = !deleteMode })
                        Spacer(Modifier.width(16.dp))
                        Box {
                            Icon(Icons.Rounded.QueueMusic, "排序", tint = CodaTheme.secondary,
                                modifier = Modifier.size(22.dp).clickable { sortMenu = true })
                            DropdownMenu(sortMenu, onDismissRequest = { sortMenu = false }) {
                                listOf("创建时间", "名称", "歌曲数").forEachIndexed { i, label ->
                                    DropdownMenuItem(text = { Text(label) },
                                        onClick = { plSort = i; sortMenu = false })
                                }
                            }
                        }
                        Spacer(Modifier.width(16.dp))
                        Box {
                            Row(Modifier.clip(CircleShape).background(CodaTheme.fill)
                                .clickable { filterMenu = true }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text(filterLabels[plFilter], fontSize = 13.sp, color = CodaTheme.fg)
                                Icon(Icons.Rounded.KeyboardArrowDown, null, tint = CodaTheme.secondary,
                                    modifier = Modifier.size(16.dp))
                            }
                            DropdownMenu(filterMenu, onDismissRequest = { filterMenu = false }) {
                                filterLabels.forEachIndexed { i, label ->
                                    DropdownMenuItem(text = { Text(label) },
                                        onClick = { plFilter = i; filterMenu = false })
                                }
                            }
                        }
                    }
                }
                item("pl_btns") {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(CodaTheme.accent)
                            .clickable { newName = ""; showNew = true }.padding(vertical = 12.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Add, null, tint = Color.White, modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("新建歌单", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                        }
                        Row(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(CodaTheme.fill)
                            .border(0.5.dp, gradientBorderBrush(CodaTheme.divider), RoundedCornerShape(12.dp))
                            .clickable { showImport = true }.padding(vertical = 12.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Download, null, tint = CodaTheme.accent, modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("导入歌单", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = CodaTheme.fg)
                        }
                    }
                }
                item("pl_count") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("全部歌单", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = CodaTheme.fg)
                        Spacer(Modifier.width(8.dp))
                        Text("共 ${all.size} 个", fontSize = 12.5.sp, color = CodaTheme.secondary)
                        if (deleteMode && all.isNotEmpty()) {
                            Spacer(Modifier.weight(1f))
                            Text("清空全部", fontSize = 12.5.sp, color = Color(0xFFE5484D),
                                modifier = Modifier.clickable { confirmClear = true })
                        }
                    }
                }
                if (all.isEmpty()) item("pl_empty") {
                    Column(Modifier.fillMaxWidth().padding(vertical = 36.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(Icons.Rounded.LibraryMusic, null, tint = CodaTheme.tertiary,
                            modifier = Modifier.size(56.dp))
                        Text("${filterLabels[plFilter]}暂无歌单", fontSize = 14.sp, color = CodaTheme.secondary)
                        Text("导入歌单", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = Color.White,
                            modifier = Modifier.clip(CircleShape).background(CodaTheme.accent)
                                .clickable { showImport = true }
                                .padding(horizontal = 22.dp, vertical = 9.dp))
                    }
                }
                items(all, key = { it.id }) { pl ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(CodaTheme.surface)
                            .border(0.5.dp, gradientBorderBrush(CodaTheme.divider), RoundedCornerShape(14.dp))
                            .clickable { if (!deleteMode) onOpenPlaylist(pl) }.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (pl.tracks.isNotEmpty()) QingCoverCollage(pl.tracks, 56.dp)
                        else Box(Modifier.size(56.dp).clip(RoundedCornerShape(10.dp))) {
                            YMCoverImage(pl.displayCoverURL, Modifier.fillMaxSize(), corner = 10.dp)
                        }
                        Column(Modifier.weight(1f)) {
                            Text(pl.name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = CodaTheme.fg,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${pl.displayTrackCount} 首" +
                                (if (pl.subtitle.startsWith("导入")) " · " + pl.subtitle.substringBefore(" ·") else "") +
                                (pl.playCountText?.let { " · ▶ $it" } ?: ""),
                                fontSize = 12.sp, color = CodaTheme.secondary)
                        }
                        if (deleteMode) Icon(Icons.Rounded.Delete, "删除", tint = Color(0xFFE5484D),
                            modifier = Modifier.size(22.dp).clickable { store.deletePlaylist(pl.id) })
                        else Icon(Icons.Rounded.ChevronRight, null, tint = CodaTheme.tertiary)
                    }
                }
            }
            else -> {
                item("recent_hdr") {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        QingCoverCollage(store.recents, 56.dp)
                        Column(Modifier.weight(1f)) {
                            Text("最近播放", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = CodaTheme.fg)
                            Text("${store.recents.size} 首", fontSize = 12.sp, color = CodaTheme.secondary)
                        }
                        if (store.recents.isNotEmpty()) {
                            QingPlayAll("播放全部") { onPlay(store.recents.first(), store.recents) }
                            Icon(Icons.Rounded.Delete, "清空最近播放", tint = CodaTheme.secondary,
                                modifier = Modifier.size(22.dp).clickable { store.clearRecents() })
                        }
                    }
                }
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

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false }, containerColor = CodaTheme.surface,
            title = { Text("清空全部歌单？", color = CodaTheme.fg, fontWeight = FontWeight.Bold) },
            text = { Text("自建与导入歌单将被删除，云端歌单不受影响。", color = CodaTheme.secondary) },
            confirmButton = {
                TextButton(onClick = {
                    store.playlists.map { it.id }.forEach { store.deletePlaylist(it) }
                    confirmClear = false; deleteMode = false
                }) { Text("清空", color = Color(0xFFE5484D), fontWeight = FontWeight.Bold) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消", color = CodaTheme.secondary) } },
        )
    }
    if (showImport) QingImportPlaylistDialog(
        onDismiss = { showImport = false },
        onImported = { imported ->
            imported.forEach { store.importPlaylist(it.name, it.platform, it.tracks) }
            showImport = false
        },
    )
}

@Composable
private fun QingImportPlaylistDialog(
    onDismiss: () -> Unit,
    onImported: (List<ImportedPlaylist>) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    var tab by remember { mutableIntStateOf(0) }
    val tabs = listOf("外部平台", "分享码", "青听备份", "LX备份", "MusicFree")
    var platform by remember { mutableStateOf("auto") }
    val platforms = listOf(
        "auto" to "自动识别", "netease" to "小云", "kuwo" to "小窝",
        "qq" to "小Q", "kugou" to "小狗", "qishui" to "汽水",
    )
    var input by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var showGuide by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = CodaTheme.surface,
        title = { Text("导入歌单", color = CodaTheme.fg, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    tabs.forEachIndexed { i, label ->
                        Text(label, fontSize = 12.sp,
                            fontWeight = if (tab == i) FontWeight.Bold else FontWeight.Medium,
                            color = if (tab == i) Color.White else CodaTheme.fg,
                            modifier = Modifier.clip(CircleShape)
                                .background(if (tab == i) CodaTheme.accent else CodaTheme.fill)
                                .clickable { tab = i; error = null }
                                .padding(horizontal = 9.dp, vertical = 6.dp))
                    }
                }
                if (tab == 0) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    platforms.forEach { (key, label) ->
                        Text(label, fontSize = 12.sp,
                            fontWeight = if (platform == key) FontWeight.Bold else FontWeight.Medium,
                            color = if (platform == key) CodaTheme.accent else CodaTheme.secondary,
                            modifier = Modifier.clip(CircleShape).background(CodaTheme.fill)
                                .clickable { platform = key }
                                .padding(horizontal = 9.dp, vertical = 5.dp))
                    }
                }
                if (tab >= 2) Text("留空点开始导入 = 读默认备份地址", fontSize = 11.5.sp,
                    color = CodaTheme.tertiary)
                OutlinedTextField(
                    input, { input = it },
                    placeholder = {
                        Text(when (tab) {
                            0 -> "粘贴歌单分享链接或 ID"
                            1 -> "粘贴分享码"
                            else -> "粘贴备份内容（JSON）"
                        })
                    },
                    minLines = if (tab <= 1) 2 else 4, maxLines = 6,
                    modifier = Modifier.fillMaxWidth().gradientFieldBorder(),
                    colors = gradientTextFieldColors(),
                )
                error?.let { Text(it, fontSize = 12.5.sp, color = Color(0xFFE5484D)) }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("粘贴内容", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold,
                        color = CodaTheme.accent,
                        modifier = Modifier.clip(CircleShape)
                            .border(1.dp, CodaTheme.accent, CircleShape)
                            .clickable {
                                val pasted = clipboard.getText()?.text.orEmpty()
                                if (pasted.isNotBlank()) { input = pasted; error = null }
                                else error = "剪贴板是空的，先复制歌单链接/分享码/备份内容"
                            }
                            .padding(horizontal = 16.dp, vertical = 9.dp))
                    Text(if (busy) "导入中…" else "✦ 开始导入", fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold, color = Color.White,
                        modifier = Modifier.clip(CircleShape).background(CodaTheme.accent)
                            .clickable(enabled = !busy) {
                                busy = true; error = null
                                scope.launch {
                                    runCatching {
                                        withContext(Dispatchers.IO) {
                                            when (tab) {
                                                0 -> listOf(MusicProviderHub.importExternalPlaylist(input, platform))
                                                1 -> {
                                                    val link = Regex("https?://\\S+").find(input)?.value ?: input
                                                    if (parseExternalPlaylistLink(link) != null)
                                                        listOf(MusicProviderHub.importExternalPlaylist(link, "auto"))
                                                    else parseBackupPlaylists(input)
                                                }
                                                else -> parseBackupPlaylists(
                                                    input.ifBlank { readDefaultPlaylistBackup(ctx) })
                                            }
                                        }
                                    }.onSuccess { onImported(it) }
                                        .onFailure { error = it.message ?: "导入失败" }
                                    busy = false
                                }
                            }
                            .padding(horizontal = 20.dp, vertical = 9.dp))
                    if (busy) CircularProgressIndicator(color = CodaTheme.accent, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.weight(1f))
                    Text("导入教程", fontSize = 13.sp, color = CodaTheme.accent,
                        modifier = Modifier.clickable { showGuide = true })
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消", color = CodaTheme.secondary) } },
    )
    if (showGuide) AlertDialog(
        onDismissRequest = { showGuide = false }, containerColor = CodaTheme.surface,
        title = { Text("导入教程", color = CodaTheme.fg, fontWeight = FontWeight.Bold) },
        text = {
            Text(
                "外部平台：在网易云/QQ音乐/酷狗/酷我打开歌单 → 分享 → 复制链接，粘贴到「外部平台」开始导入（小云=网易云、小窝=酷我、小Q=QQ、小狗=酷狗）。\n\n" +
                "分享码：粘贴他人分享的歌单码或含链接的分享文本。\n\n" +
                "备份导入：X短剧默认备份地址是 ${xduanjuPlaylistBackupFile(ctx).absolutePath}，" +
                "把青听/LX/MusicFree 导出的备份文件改名为「歌单备份.json」放进该目录，" +
                "在对应备份页签留空直接点「开始导入」即可读取；也可以粘贴备份内容导入。",
                fontSize = 13.sp, color = CodaTheme.secondary,
            )
        },
        confirmButton = {
            TextButton(onClick = { showGuide = false }) { Text("知道了", color = CodaTheme.accent, fontWeight = FontWeight.Bold) }
        },
    )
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

/** 青听式搜索页：返回+综合下拉+关键词+清除+搜索钮；单曲/专辑/歌手/歌单/歌词/MV
 *  页签；线路 chips（异常红点）切换真搜对应平台；播放全部+已加载N首；
 *  列表序号+封面+歌名+线路标签歌手+时长+右侧菜单。 */
@Composable
private fun QingSearchPage(
    query: String,
    onQueryChange: (String) -> Unit,
    onBack: () -> Unit,
    onSearch: () -> Unit,
    searching: Boolean,
    tab: Int,
    onTab: (Int) -> Unit,
    chips: List<QingSearchChip>,
    selectedLineId: String?,
    onSelectLine: (String) -> Unit,
    tracks: List<MusicTrack>,
    playlists: List<MusicPlaylist>,
    albums: List<QingSearchItem>,
    artists: List<QingSearchItem>,
    lyrics: List<Pair<MusicTrack, String>>,
    mvs: List<QingSearchItem>,
    onPlay: (MusicTrack, List<MusicTrack>) -> Unit,
    onOpenPlaylist: (MusicPlaylist) -> Unit,
    notice: String? = null,
    onSearchKeyword: (String) -> Unit,
    onOpenMv: (QingSearchItem) -> Unit = {},
) {
    val store = IdjApp.instance.musicStore
    val focus = LocalFocusManager.current
    val tabs = listOf("单曲", "专辑", "歌手", "歌单", "歌词", "MV")
    var modeMenu by remember { mutableStateOf(false) }
    val selectedLine = chips.firstOrNull { it.id == selectedLineId } ?: chips.firstOrNull()
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // 顶栏：返回 + 综合下拉 + 关键词 + 清除 + 搜索钮
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Rounded.ChevronLeft, "返回", tint = CodaTheme.fg,
                modifier = Modifier.size(26.dp).clickable(onClick = onBack))
            Box {
                Row(
                    Modifier.clip(CircleShape).background(CodaTheme.fill)
                        .clickable { modeMenu = true }
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(if (tab == 0) "综合" else tabs[tab], fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold, color = CodaTheme.fg)
                    Icon(Icons.Rounded.KeyboardArrowDown, null, tint = CodaTheme.secondary,
                        modifier = Modifier.size(16.dp))
                }
                DropdownMenu(expanded = modeMenu, onDismissRequest = { modeMenu = false }) {
                    DropdownMenuItem(text = { Text("综合") }, onClick = { modeMenu = false; onTab(0) })
                    tabs.forEachIndexed { i, t ->
                        DropdownMenuItem(text = { Text(t) }, onClick = { modeMenu = false; onTab(i) })
                    }
                }
            }
            Row(
                Modifier.weight(1f).height(40.dp).clip(CircleShape).background(CodaTheme.fill)
                    .border(0.5.dp, gradientBorderBrush(CodaTheme.divider), CircleShape)
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) Text("搜索想听的音乐~", fontSize = 13.5.sp, color = CodaTheme.tertiary)
                    BasicTextField(
                        query, onQueryChange, singleLine = true,
                        textStyle = TextStyle(color = CodaTheme.fg, fontSize = 14.sp),
                        cursorBrush = SolidColor(CodaTheme.accent),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus(); onSearch() }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (query.isNotEmpty()) {
                    Icon(Icons.Rounded.Cancel, "清除", tint = CodaTheme.tertiary,
                        modifier = Modifier.size(17.dp).clickable { onQueryChange("") })
                }
            }
            Text("搜索", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = CodaTheme.onAccent,
                modifier = Modifier.clip(CircleShape).background(CodaTheme.accent)
                    .clickable { focus.clearFocus(); onSearch() }
                    .padding(horizontal = 14.dp, vertical = 8.dp))
        }
        // 页签
        Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            tabs.forEachIndexed { i, t ->
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.clickable { onTab(i) }.padding(vertical = 2.dp),
                ) {
                    Text(t, fontSize = 15.sp,
                        fontWeight = if (tab == i) FontWeight.Bold else FontWeight.Normal,
                        color = if (tab == i) CodaTheme.fg else CodaTheme.secondary)
                    Box(
                        Modifier.padding(top = 4.dp).width(22.dp).height(3.dp)
                            .clip(CircleShape)
                            .background(if (tab == i) CodaTheme.accent else Color.Transparent),
                    )
                }
            }
            if (searching) CircularProgressIndicator(
                Modifier.size(16.dp), color = CodaTheme.accent, strokeWidth = 2.dp)
        }
        // 线路 chips：选中高亮，异常红点；切换真搜对应平台
        if (chips.isNotEmpty()) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(chips, key = { it.id }) { line ->
                    val selected = line.id == selectedLine?.id
                    val bad = line.bad
                    Row(
                        Modifier.clip(CircleShape)
                            .background(if (selected) CodaTheme.accent else CodaTheme.fill)
                            .border(0.5.dp, gradientBorderBrush(CodaTheme.divider), CircleShape)
                            .clickable { onSelectLine(line.id) }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Text(line.name, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold,
                            color = if (selected) CodaTheme.onAccent else CodaTheme.fg)
                        if (bad) Box(Modifier.size(7.dp).clip(CircleShape).background(Color(0xFFFF3B30)))
                    }
                }
            }
        }
        when (tab) {
            0 -> {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        Modifier.clip(CircleShape).background(CodaTheme.fill)
                            .clickable(enabled = tracks.isNotEmpty()) { onPlay(tracks.first(), tracks) }
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(Icons.Rounded.PlayArrow, null, tint = CodaTheme.accent, modifier = Modifier.size(17.dp))
                        Text("播放全部", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = CodaTheme.fg)
                    }
                    Text("已加载 ${tracks.size} 首", fontSize = 12.5.sp, color = CodaTheme.secondary)
                    selectedLine?.let {
                        Text(it.subLabel, fontSize = 12.5.sp, color = CodaTheme.tertiary)
                    }
                }
                if (notice != null && !searching) {
                    Text(notice, fontSize = 13.sp, color = CodaTheme.accent)
                }
                if (tracks.isEmpty() && !searching && notice == null) {
                    Text("该线路未搜到结果，换条线路试试。", fontSize = 13.5.sp, color = CodaTheme.secondary)
                }
                tracks.forEachIndexed { i, t ->
                    QingSearchTrackRow(
                        index = i + 1, track = t,
                        lineLabel = selectedLine?.name ?: t.qualityLabel,
                        liked = store.isFavorite(t),
                        onClick = { onPlay(t, tracks) },
                        onToggleLike = { store.toggleFavorite(t) },
                        onSearchArtist = { onSearchKeyword(t.primaryArtistName) },
                    )
                }
            }
            1 -> QingSearchItemList(albums, "未搜到专辑") { onSearchKeyword(it.title) }
            2 -> QingSearchItemList(artists, "未搜到歌手") { onSearchKeyword(it.title) }
            3 -> {
                if (playlists.isEmpty() && !searching) {
                    Text("未搜到歌单。", fontSize = 13.5.sp, color = CodaTheme.secondary)
                }
                playlists.forEach { pl ->
                    Row(
                        Modifier.fillMaxWidth().clickable { onOpenPlaylist(pl) }.padding(vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        YMCoverImage(pl.displayCoverURL, Modifier.size(52.dp), corner = 10.dp)
                        Column(Modifier.weight(1f)) {
                            Text(pl.name, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold,
                                color = CodaTheme.fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(pl.subtitle.ifBlank { "${pl.displayTrackCount} 首" },
                                fontSize = 12.sp, color = CodaTheme.secondary,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Icon(Icons.Rounded.ChevronRight, null, tint = CodaTheme.tertiary,
                            modifier = Modifier.size(18.dp))
                    }
                }
            }
            4 -> {
                if (lyrics.isEmpty() && !searching) {
                    Text("未搜到歌词。", fontSize = 13.5.sp, color = CodaTheme.secondary)
                }
                val lyricTracks = lyrics.map { it.first }
                lyrics.forEachIndexed { i, (t, lyric) ->
                    Column(
                        Modifier.fillMaxWidth().clickable { onPlay(t, lyricTracks) }.padding(vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text("${t.title} · ${t.artist}", fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold, color = CodaTheme.fg,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (lyric.isNotBlank()) Text(lyric, fontSize = 12.5.sp,
                            color = CodaTheme.secondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            else -> {
                QingMvList(mvs, "未搜到 MV", onOpenMv)
            }
        }
    }
}

@Composable
private fun QingSearchItemList(
    items: List<QingSearchItem>, emptyText: String, onClick: (QingSearchItem) -> Unit,
) {
    if (items.isEmpty()) {
        Text(emptyText, fontSize = 13.5.sp, color = CodaTheme.secondary)
        return
    }
    items.forEach { item ->
        Row(
            Modifier.fillMaxWidth().clickable { onClick(item) }.padding(vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            YMCoverImage(item.coverURL, Modifier.size(52.dp), corner = 10.dp)
            Column(Modifier.weight(1f)) {
                Text(item.title, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold,
                    color = CodaTheme.fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(item.subtitle, fontSize = 12.sp, color = CodaTheme.secondary,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (item.extra.isNotBlank()) Text(item.extra, fontSize = 12.sp, color = CodaTheme.tertiary)
        }
    }
}

@Composable
private fun QingSearchTrackRow(
    index: Int, track: MusicTrack, lineLabel: String, liked: Boolean,
    onClick: () -> Unit, onToggleLike: () -> Unit, onSearchArtist: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("$index", fontSize = 13.sp, color = CodaTheme.tertiary,
            modifier = Modifier.width(24.dp))
        YMCoverImage(track.coverURL, Modifier.size(48.dp), corner = 9.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(track.title, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold,
                color = CodaTheme.fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (lineLabel.isNotBlank()) {
                    Text(lineLabel, fontSize = 10.sp, color = CodaTheme.accent,
                        modifier = Modifier.clip(RoundedCornerShape(4.dp))
                            .border(0.5.dp, gradientBorderBrush(CodaTheme.accent), RoundedCornerShape(4.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp))
                }
                Text(track.artist, fontSize = 12.sp, color = CodaTheme.secondary,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (track.duration > 0) {
            Text("%d:%02d".format((track.duration / 60).toInt(), (track.duration % 60).toInt()),
                fontSize = 12.sp, color = CodaTheme.tertiary)
        }
        Box {
            Icon(Icons.Rounded.MoreVert, "更多", tint = CodaTheme.secondary,
                modifier = Modifier.size(20.dp).clickable { menu = true })
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("播放") }, onClick = { menu = false; onClick() })
                DropdownMenuItem(
                    text = { Text(if (liked) "取消喜欢" else "喜欢") },
                    onClick = { menu = false; onToggleLike() },
                )
                DropdownMenuItem(
                    text = { Text("歌手：${track.primaryArtistName}") },
                    onClick = { menu = false; onSearchArtist() },
                )
            }
        }
    }
}

/** 首页五入口对应子页：下载/MV/排行榜/歌单广场/实验室，返回恢复首页。 */
private enum class QingSubPage(val title: String) {
    DOWNLOADS("我的下载"), MV("MV"), CHARTS("排行榜"), PLAZA("歌单广场"), LAB("实验室"),
}

@Composable
private fun QingSubPageView(
    sub: QingSubPage,
    pad: androidx.compose.ui.unit.Dp, bottomPad: androidx.compose.ui.unit.Dp,
    charts: List<MusicChart>, playlists: List<MusicPlaylist>, daily: List<MusicTrack>,
    onBack: () -> Unit,
    onPlay: (MusicTrack, List<MusicTrack>) -> Unit,
    onOpenPlaylist: (MusicPlaylist) -> Unit,
    onOpenChart: (MusicChart) -> Unit,
    onPlayPlaylist: (MusicPlaylist) -> Unit,
    playingPlaylistId: String?,
    onOpenSettings: () -> Unit,
    onGoLocal: () -> Unit,
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val store = IdjApp.instance.musicStore
    val scope = rememberCoroutineScope()
    var downloads by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var mvs by remember { mutableStateOf<List<QingSearchItem>>(emptyList()) }
    var mvLoading by remember { mutableStateOf(false) }
    var mvNotice by remember { mutableStateOf<String?>(null) }
    var mvQuery by remember { mutableStateOf("") }
    var mvSearched by remember { mutableStateOf(false) }
    var mvHot by remember { mutableStateOf<List<QingSearchItem>>(emptyList()) }
    var playingMv by remember { mutableStateOf<QingSearchItem?>(null) }
    playingMv?.let { mv -> QingMvPlayerPage(mv) { playingMv = null }; return }
    if (sub == QingSubPage.DOWNLOADS) {
        QingDownloadManagerView(pad, bottomPad, onBack, onPlay); return
    }
    if (sub == QingSubPage.PLAZA) {
        QingPlazaView(pad, bottomPad, playlists, onBack, onOpenPlaylist, onPlayPlaylist, playingPlaylistId); return
    }
    LaunchedEffect(sub) {
        when (sub) {
            QingSubPage.DOWNLOADS -> downloads = withContext(Dispatchers.IO) { scanDownloads(ctx) }
            QingSubPage.MV -> {
                mvLoading = true
                mvs = withContext(Dispatchers.IO) {
                    listOf("热门", "新歌", "热歌").flatMap { kw ->
                        runCatching { MusicProviderHub.searchMvs(kw) }.getOrDefault(emptyList())
                    }.distinctBy { it.id }
                }
                mvHot = mvs
                mvLoading = false
                if (mvs.isEmpty()) mvNotice = "MV 数据暂时没拉到，检查网络后返回重试"
            }
            else -> Unit
        }
    }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = pad, end = pad, top = 12.dp, bottom = bottomPad),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item("sub_hdr") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Rounded.ChevronLeft, "返回首页", tint = CodaTheme.fg,
                    modifier = Modifier.size(28.dp).clickable(onClick = onBack))
                Text(sub.title, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = CodaTheme.fg)
            }
        }
        when (sub) {
            QingSubPage.DOWNLOADS -> {
                item("dl_hdr") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        QingSection("我的下载", "${downloads.size} 首 · 下载的完整版")
                        Spacer(Modifier.weight(1f))
                        if (downloads.isNotEmpty()) QingPlayAll("播放全部") { onPlay(downloads.first(), downloads) }
                    }
                }
                if (downloads.isEmpty()) item("dl_empty") {
                    Text("暂无下载。播放页点下载，或本地页「下载当前歌曲」，完整版会存到这里。",
                        fontSize = 13.5.sp, color = CodaTheme.secondary, modifier = Modifier.padding(vertical = 16.dp))
                }
                itemsIndexed(downloads, key = { _, t -> t.id }) { i, t ->
                    CodaTrackRow(rank = i + 1, track = t, onClick = { onPlay(t, downloads) })
                }
            }
            QingSubPage.MV -> {
                item("mv_search") {
                    QingSearchField(mvQuery, { q ->
                        mvQuery = q
                        if (q.isEmpty() && mvSearched) { mvSearched = false; mvNotice = null; mvs = mvHot }
                    }, onSubmit = {
                        val q = mvQuery.trim()
                        if (q.isNotEmpty()) {
                            mvLoading = true; mvNotice = null
                            scope.launch {
                                val found = withContext(Dispatchers.IO) {
                                    runCatching { MusicProviderHub.searchMvs(q) }.getOrDefault(emptyList())
                                }
                                mvs = found; mvSearched = true; mvLoading = false
                                if (found.isEmpty()) mvNotice = "未搜到「$q」的 MV，换个关键词试试"
                            }
                        }
                    }, searching = mvLoading, placeholder = "搜索 MV~")
                }
                item("mv_title") {
                    Text(if (mvSearched) "搜索结果" else "热门 MV", fontSize = 18.sp,
                        fontWeight = FontWeight.Bold, color = CodaTheme.fg)
                }
                if (mvLoading) item("mv_loading") {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(Modifier.size(16.dp), color = CodaTheme.accent, strokeWidth = 2.dp)
                        Text("正在加载 MV…", fontSize = 13.sp, color = CodaTheme.secondary)
                    }
                }
                mvNotice?.let { n -> item("mv_notice") {
                    Text(n, fontSize = 12.5.sp, color = CodaTheme.secondary)
                } }
                if (mvs.isNotEmpty()) {
                    item("mv_waterfall") {
                        QingMvList(mvs, "", onOpen = { playingMv = it })
                    }
                }
            }
            QingSubPage.CHARTS -> {
                if (charts.isEmpty()) item("chart_empty") {
                    Text("榜单暂时没拉到，回首页下拉或检查音源后重试。",
                        fontSize = 13.5.sp, color = CodaTheme.secondary, modifier = Modifier.padding(vertical = 16.dp))
                }
                items(charts, key = { it.id }) { chart ->
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(CodaTheme.surface)
                            .border(0.5.dp, gradientBorderBrush(CodaTheme.divider), RoundedCornerShape(14.dp))
                            .clickable { onOpenChart(chart) }.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.EmojiEvents, null, tint = Color(0xFFFF9500), modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(chart.name, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = CodaTheme.fg,
                                modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${chart.tracks.size} 首", fontSize = 12.sp, color = CodaTheme.secondary)
                            Icon(Icons.Rounded.ChevronRight, null, tint = CodaTheme.tertiary)
                        }
                        chart.tracks.take(3).forEachIndexed { i, t ->
                            Text("${i + 1}. ${t.title} · ${t.artist}", fontSize = 12.5.sp,
                                color = CodaTheme.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            QingSubPage.PLAZA -> {
                if (playlists.isEmpty()) item("plaza_empty") {
                    Text("歌单暂时没拉到，检查音源后回首页重试。",
                        fontSize = 13.5.sp, color = CodaTheme.secondary, modifier = Modifier.padding(vertical = 16.dp))
                }
                items(playlists, key = { it.id }) { pl ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(CodaTheme.surface)
                            .border(0.5.dp, gradientBorderBrush(CodaTheme.divider), RoundedCornerShape(14.dp))
                            .clickable { onOpenPlaylist(pl) }.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(Modifier.size(56.dp).clip(RoundedCornerShape(10.dp))) {
                            YMCoverImage(pl.displayCoverURL, Modifier.fillMaxSize(), corner = 10.dp)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(pl.name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = CodaTheme.fg,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(pl.subtitle.ifBlank { "${pl.displayTrackCount} 首" },
                                fontSize = 12.sp, color = CodaTheme.secondary,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Box(
                            Modifier.size(40.dp).clip(CircleShape).background(CodaTheme.accent)
                                .clickable { onPlayPlaylist(pl) },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (playingPlaylistId == pl.id) {
                                CircularProgressIndicator(Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Rounded.PlayArrow, "直接播放歌单", tint = Color.White, modifier = Modifier.size(22.dp))
                            }
                        }
                    }
                }
            }
            QingSubPage.LAB -> {
                item("lab_entries") {
                    val lx = IdjApp.instance.lxMusicStore
                    val mf = IdjApp.instance.musicFreeStore
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        QingSection("实验室", "音源与工具")
                        QingEntry(Icons.Rounded.Add, "音源管理",
                            "青听音源优先 · 洛雪 ${lx.sources.size} 个 · MusicFree ${mf.enabledPlugins().size} 个 · NAS ${store.nasConfigs.size} 个",
                            onOpenSettings)
                        QingEntry(Icons.Rounded.Person, "账号与设置", "登录、音质、歌词、备份", onOpenSettings)
                        QingEntry(Icons.Rounded.FolderOpen, "本地歌曲", "扫描本机音乐") { onBack(); onGoLocal() }
                        QingEntry(Icons.Rounded.Cloud, "网盘", "WebDAV 在线播放") { onBack(); onGoLocal() }
                        QingEntry(Icons.Rounded.Download, "我的下载", "下载的完整版") { onBack(); onGoLocal() }
                    }
                }
            }
        }
    }
}

/** 青听式歌单广场：分类页签 + 歌单卡网格（封面/播放量/标题/作者），真数据。 */
@Composable
private fun QingPlazaView(
    pad: androidx.compose.ui.unit.Dp,
    bottomPad: androidx.compose.ui.unit.Dp,
    fallback: List<MusicPlaylist>,
    onBack: () -> Unit,
    onOpenPlaylist: (MusicPlaylist) -> Unit,
    onPlayPlaylist: (MusicPlaylist) -> Unit,
    playingPlaylistId: String?,
) {
    val cats = listOf("推荐", "华语", "流行", "摇滚", "民谣", "电子", "轻音乐", "影视原声", "ACG", "怀旧", "治愈", "运动")
    var cat by remember { mutableStateOf(cats[0]) }
    var items by remember { mutableStateOf<List<MusicPlaylist>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(cat) {
        loading = true; notice = null
        val fetched = withContext(Dispatchers.IO) {
            runCatching { MusicProviderHub.fetchPlazaPlaylists(cat) }.getOrDefault(emptyList())
        }
        items = fetched.ifEmpty { if (cat == "推荐") fallback else emptyList() }
        if (items.isEmpty()) notice = "「$cat」歌单暂时没拉到，检查网络后换个分类重试"
        loading = false
    }
    Column(Modifier.fillMaxSize().padding(start = pad, end = pad, top = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Rounded.ChevronLeft, "返回首页", tint = CodaTheme.fg,
                modifier = Modifier.size(28.dp).clickable(onClick = onBack))
            Text("歌单广场", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = CodaTheme.fg)
            if (loading) CircularProgressIndicator(
                Modifier.size(16.dp), color = CodaTheme.accent, strokeWidth = 2.dp)
        }
        Spacer(Modifier.height(12.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(cats, key = { it }) { c ->
                val selected = c == cat
                Text(
                    c, fontSize = 13.5.sp,
                    color = if (selected) Color.White else CodaTheme.secondary,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                    modifier = Modifier.clip(RoundedCornerShape(50))
                        .background(if (selected) Color(0xFF6FBFB8) else CodaTheme.fill)
                        .clickable { cat = c }
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                )
            }
        }
        Spacer(Modifier.height(14.dp))
        notice?.let {
            Text(it, fontSize = 13.5.sp, color = CodaTheme.secondary,
                modifier = Modifier.padding(vertical = 16.dp))
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = bottomPad),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            items(items.chunked(3), key = { row -> row.joinToString("|") { it.id } }) { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    row.forEach { pl ->
                        Column(
                            Modifier.weight(1f).clickable { onOpenPlaylist(pl) },
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(
                                Modifier.fillMaxWidth().aspectRatio(1f)
                                    .clip(RoundedCornerShape(12.dp)).background(CodaTheme.fill),
                            ) {
                                YMCoverImage(pl.displayCoverURL, Modifier.fillMaxSize(), corner = 12.dp)
                                pl.playCountText?.let { pc ->
                                    Row(
                                        Modifier.align(Alignment.TopEnd).padding(6.dp)
                                            .clip(RoundedCornerShape(50))
                                            .background(Color.Black.copy(alpha = 0.45f))
                                            .padding(horizontal = 6.dp, vertical = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Icon(Icons.Rounded.PlayArrow, null, tint = Color.White,
                                            modifier = Modifier.size(11.dp))
                                        Text(pc, fontSize = 10.sp, color = Color.White)
                                    }
                                }
                                Box(
                                    Modifier.align(Alignment.BottomEnd).padding(6.dp).size(30.dp)
                                        .clip(CircleShape).background(Color.White.copy(alpha = 0.92f))
                                        .clickable { onPlayPlaylist(pl) },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (playingPlaylistId == pl.id) {
                                        CircularProgressIndicator(Modifier.size(16.dp),
                                            color = Color(0xFF1B7A2E), strokeWidth = 2.dp)
                                    } else {
                                        Icon(Icons.Rounded.PlayArrow, "直接播放歌单",
                                            tint = Color(0xFF1B7A2E), modifier = Modifier.size(19.dp))
                                    }
                                }
                            }
                            Text(pl.name, fontSize = 13.sp, color = CodaTheme.fg,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(
                                listOf(pl.subtitle, if (pl.displayTrackCount > 0) "${pl.displayTrackCount} 首" else "")
                                    .filter { it.isNotBlank() }.joinToString(" · "),
                                fontSize = 11.sp, color = CodaTheme.tertiary,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

/** 青听式封面拼图：前 4 首封面 2×2，不足用单图/占位。 */
@Composable
private fun QingCoverCollage(tracks: List<MusicTrack>, size: androidx.compose.ui.unit.Dp) {
    val covers = tracks.map { it.coverURL }.filter { it.isNotBlank() }.distinct().take(4)
    Box(Modifier.size(size).clip(RoundedCornerShape(10.dp)).background(CodaTheme.fill)) {
        when {
            covers.size >= 4 -> Column(Modifier.fillMaxSize()) {
                Row(Modifier.weight(1f)) {
                    YMCoverImage(covers[0], Modifier.weight(1f).fillMaxSize(), corner = 0.dp)
                    YMCoverImage(covers[1], Modifier.weight(1f).fillMaxSize(), corner = 0.dp)
                }
                Row(Modifier.weight(1f)) {
                    YMCoverImage(covers[2], Modifier.weight(1f).fillMaxSize(), corner = 0.dp)
                    YMCoverImage(covers[3], Modifier.weight(1f).fillMaxSize(), corner = 0.dp)
                }
            }
            covers.isNotEmpty() -> YMCoverImage(covers[0], Modifier.fillMaxSize(), corner = 10.dp)
            else -> Icon(Icons.Rounded.LibraryMusic, null, tint = CodaTheme.tertiary,
                modifier = Modifier.align(Alignment.Center).size(size / 2))
        }
    }
}
