package app.iduanju.manga

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBackIos
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.iduanju.IdjApp
import app.iduanju.core.manga.*
import app.iduanju.ui.components.*
import app.iduanju.ui.home.BackToTopDisc
import app.iduanju.ui.home.rootBottomInset
import app.iduanju.ui.theme.IdjDarkColors
import app.iduanju.ui.theme.IdjThemeColors
import coil.compose.AsyncImage
import coil.imageLoader
import coil.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** [size] = the fixed layout size of small thumbnails: they decode at exactly that size. */
@Composable
private fun Cover(url: String, headers: Map<String, String>, mod: Modifier, corner: Int = 10, size: DpSize? = null) {
    val ctx = LocalContext.current
    val density = LocalDensity.current
    val req = remember(url, size, density) {
        ImageRequest.Builder(ctx).data(url).apply {
            headers.forEach { (k, v) -> addHeader(k, v) }
            if (size != null) with(density) { size(size.width.roundToPx(), size.height.roundToPx()) }
        }.crossfade(true).build()
    }
    AsyncImage(req, null, mod.clip(RoundedCornerShape(corner.dp)).background(IdjThemeColors.glass), contentScale = ContentScale.Crop)
}

/** Screen-local source strip: labels never consume the next source's width or grow into the catalog.
 * Keep GlassChip elsewhere unchanged. Full labels remain available to accessibility despite ellipsis. */
@Composable
internal fun MangaSourceStrip(
    sources: List<Pair<String, String>>,
    selected: String,
    onSelected: (String) -> Unit,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 0.dp,
) {
    val c = IdjThemeColors
    Row(
        // 页边距加在可滚动内容内（同首页 ChannelBar 的 contentPadding）：首个来源与搜索胶囊对齐，
        // 横滑时胶囊能滚到屏幕边缘，而不是被外层 padding 裁在边距里。
        modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = horizontalPadding).selectableGroup().testTag("manga.source.strip"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        sources.forEach { (id, label) ->
            val active = id == selected
            val src = remember(id) { MutableInteractionSource() }
            Box(
                // 只比下面分类菜单（OptionChip 36dp / 13sp / 13×5dp）大一点：40dp / 13.5sp / 13×6dp。
                // 原 48dp 太占锁定头部；头部是 Column 自适应高度，这里收 8dp 头部就跟着矮 8dp，不留空洞。
                Modifier.pressScale(src).widthIn(min = 44.dp, max = 220.dp).heightIn(min = 40.dp)
                    .glassPill(CircleShape, selected = active)
                    .selectable(active, src, null, role = Role.Tab, onClick = { onSelected(id) })
                    .testTag("manga.source." + id)
                    .padding(horizontal = 13.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(label, color = if (active) c.accent else c.secondary, fontSize = 13.5.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/**
 * 漫画自己的搜索胶囊：外观照抄首页搜索胶囊（42dp、[ymControlSurface] 浮起表面、左内距 14dp、
 * 18dp Filled.Search + 8dp + 14.5sp），但它是可编辑的；占位文案随搜索范围变
 * （当前站带站名 / 全部站带站数）。「当前站 / 全部站」滑动切换在胶囊内部靠右对齐、
 * 始终可见（TVBox 点播/直播同款 [SegmentedTabs]，与搜索框等高贴边、无间隔），输入区吃剩余宽度。
 * 不改共享 GlassTextField：它的玻璃井 + 发丝边是表单样式，与首页胶囊不是一回事。
 */
@Composable
private fun MangaSearchCapsule(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
    searching: Boolean,
    searchAll: Boolean,
    onScopeChange: (Boolean) -> Unit,
    onSubmit: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = IdjThemeColors
    val focus = LocalFocusManager.current
    // 搜索框与框内滑动按钮共用同一个高度：42dp 按系统字号长（与 SegmentedTabs 内部
    // scaledHeight 同公式，钳 1..1.6），大字体下两者一起长高、永远等高。
    val capsuleHeight = 42.dp * LocalDensity.current.fontScale.coerceIn(1f, 1.6f)
    BasicTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = modifier.testTag("manga.search").semantics { contentDescription = placeholder },
        singleLine = true,
        textStyle = TextStyle(color = c.text, fontSize = 14.5.sp, lineHeight = 20.sp),
        cursorBrush = SolidColor(c.accent),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        // 同 TVBox：提交即收键盘，结果区直接替换网格内容。
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus(); onSubmit() }),
        decorationBox = { inner ->
            Row(
                // 高度与框内滑动按钮同一个 capsuleHeight；上下/右侧不预留间隔（padding 只留
                // 左 14dp），按钮轨上下贴合、靠右贴边，同为 CircleShape 同高，右半圆与
                // 搜索框右半圆重合，像搜索框右端的一部分。
                Modifier.fillMaxWidth().height(capsuleHeight)
                    .ymControlSurface(CircleShape, floating = true)
                    .padding(start = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Filled.Search, null, tint = c.secondary, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                // 输入区只吃剩余宽度：占位过长省略号，永远不会钻到清除/切换按钮底下。
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) {
                        Text(placeholder, color = c.secondary, fontSize = 14.5.sp, lineHeight = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    inner()
                }
                // 胶囊里不再放「取消」文字按钮（会和切换挤成一团）：只留一个清除 X 在切换左侧。
                // 搜索结果中点 X = 取消搜索恢复浏览（同返回键）；只是输入中点 X 清掉文字、保留焦点。
                // 搜索中手动删空文字时 X 也在，取消能力不丢。
                if (searching || query.isNotEmpty()) {
                    MangaSearchClear { if (searching) focus.clearFocus(); onClear() }
                }
                Spacer(Modifier.width(2.dp))
                // 当前站/全部站：胶囊内靠右贴边，height=42dp 经 SegmentedTabs 同公式缩放后
                // 正好等于 capsuleHeight，与搜索框等高、无间隔；轨不画自己的虚线边（搜索框
                // 外边已是边界，避免双线），滑块仍在轨内 3.5dp 内距滑动。128dp 宽随字号
                // 长到 1.35 倍防裁字。已有搜索词时切范围会重搜，同提交一样先收键盘。
                SegmentedTabs(
                    listOf(false, true), searchAll,
                    { if (it) "全部站" else "当前站" },
                    { if (query.isNotBlank()) focus.clearFocus(); onScopeChange(it) },
                    Modifier.width((128f * LocalDensity.current.fontScale.coerceIn(1f, 1.35f)).dp).testTag("manga.search.scope"),
                    height = 42.dp, fontSize = 12.5.sp, trackBorder = false,
                )
            }
        },
    )
}

@Composable
private fun MangaSearchClear(onClick: () -> Unit) {
    Box(Modifier.size(32.dp).pressClick(label = "清除搜索", onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(Icons.Rounded.Cancel, null, tint = IdjThemeColors.secondary, modifier = Modifier.size(18.dp))
    }
}

/**
 * 「漫画」 home page (iOS MangaHomeView): plugin comic sources only, search, categories, 继续阅读, 3-column grid.
 *
 * 作为底部导航根页（[isRootTab]）时自己补上原先首页外层给的那层排版：[DSPage] 的
 * `c.bg` 背景 + [AmbientGlow]（与首页同为暖色），再 [statusBarsPadding] 把内容压到
 * 状态栏以下 —— 头部顶部只有 6dp（正好等于首页头部的 `padding(top = 6.dp)`），
 * 所以搜索胶囊与首页搜索栏齐平；滚动后 [AmbientGlow] 淡出、头部背景淡入，同首页。
 * 平板侧栏（useRail）时 NavHost 同样没有顶距、侧栏自己做 statusBarsPadding，首页也不分叉，故这里不加任何额外顶距。
 *
 * 不加大标题：小说根页 embedded 时隐藏标题、找剧/TVBox 都是状态栏下直接标签行，
 * 只有「我的」有 32sp 标题。搜索栏的外观与锁定方式跟首页一样（42dp 胶囊、头部在
 * 滚动网格外的 Column 里、滚动后 [dsPinned] 淡入），但功能不是首页的片源全局搜索：
 * 参考 TVBox：当前站/全部站两个按钮（SegmentedTabs 滑动切换），全部站只搜当前可见漫画站。锁定范围 = 搜索胶囊 + 来源条
 * （来源条对应首页 ChannelBar）；分类胶囊与继续阅读留在网格内随滚动，否则头部过高。
 * 嵌回首页 pager 时（默认，目前不可达：漫画已移出首页频道）不加这层、也不显示漫画
 * 胶囊 —— 首页头部已有自己的搜索栏，避免双搜索栏与背景/状态栏距叠两遍。
 */
@Composable
fun MangaHomePage(onOpen: (String) -> Unit, isRootTab: Boolean = false) {
    if (!isRootTab) {
        MangaHomeContent(onOpen, showSearch = false) {}
        return
    }
    // 网格滚动状态在内容里，辉光在 DSPage 里：只回传 pinned 布尔，辉光自己做淡入淡出。
    var pinned by remember { mutableStateOf(false) }
    DSPage(glow = !pinned) {
        Box(Modifier.fillMaxSize().statusBarsPadding()) { MangaHomeContent(onOpen, showSearch = true) { pinned = it } }
    }
}

@Composable
private fun MangaHomeContent(onOpen: (String) -> Unit, showSearch: Boolean, onPinnedChanged: (Boolean) -> Unit) {
    val c = IdjThemeColors
    val metrics = LocalLayoutMetrics.current
    val store = IdjApp.instance.manga
    val go = app.iduanju.ui.LocalNavigate.current
    // 成人漫画只看分开关（总开关 AND 漫画分开关，5 连点同步切换）。
    val adult = IdjApp.instance.settings.showAdultManga
    val pluginSig = IdjApp.instance.plugins.plugins.joinToString(",") { "${it.id}:${it.enabled}:${it.type}" }
    val providers = remember(pluginSig, adult) { store.providers }
    val adultSourceIds = remember(pluginSig) {
        IdjApp.instance.plugins.plugins.filter { it.adult }.mapTo(HashSet()) { "p." + it.id }
    }
    val recentAll by remember(adult, adultSourceIds) {
        derivedStateOf { store.recent.filter { adult || it.item.source !in adultSourceIds } }
    }
    val recent by remember(adult, adultSourceIds) { derivedStateOf { recentAll.take(10) } }

    if (providers.isEmpty()) {
        // 无插件 = 无源可搜，保持无搜索框；辉光也不该停在上一个网格的 pinned 态。
        LaunchedEffect(Unit) { onPinnedChanged(false) }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            // 边距与首页一致：pagePadding（手机 16 / 平板竖 24 / 平板横 28），底部按浮动导航实际高度留。
            contentPadding = PaddingValues(start = metrics.pagePadding, end = metrics.pagePadding, top = 6.dp, bottom = rootBottomInset() + 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (recent.isNotEmpty()) {
                item("recent") {
                    MangaContinueSection(recent = recent, totalCount = recentAll.size, allIds = recentAll.map { it.item.id }, store = store, onOpen = onOpen)
                }
            }
            if (store.offlineList.isNotEmpty()) {
                item("offline") {
                    MangaOfflineSection(offline = store.offlineList, store = store, onOpen = onOpen)
                }
            }
            item("empty") {
                Column(
                    Modifier.fillMaxWidth().padding(top = 48.dp, start = 12.dp, end = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    EmptyState(
                        "暂未安装漫画插件",
                        note = "App 保持纯净，不内置第三方漫画源。请前往「我的 → 插件」导入外部漫画插件（.idjplugin）或添加订阅。",
                        icon = Icons.Filled.MenuBook,
                    )
                    GlassButton("前往插件管理") { go("plugins") }
                }
            }
        }
        return
    }

    val vm: MangaHomeState = androidx.lifecycle.viewmodel.compose.viewModel()
    val source = vm.source.value.takeIf { id -> providers.any { it.source == id } } ?: providers[0].source
    LaunchedEffect(source) { vm.selectSource(source) }
    val p = store.providerOrNull(source) ?: providers[0]
    // Only reuse a selected category for its own provider, including during source fallback.
    var cat by vm.category
    val activeCat = cat.takeIf { vm.source.value == source } ?: p.categories.firstOrNull() ?: MangaCategory("home", "首页")
    var query by vm.query
    var searching by vm.searching
    var searchAll by vm.searchAll
    val all = vm.allSearch
    val allSearching = searchAll && searching != null
    // 全部站搜索有自己的状态/网格；普通 feed 此时只保留浏览页，绝不顺手再发一次当前站搜索。
    val feed = vm.feed(source, activeCat, if (searchAll) null else searching)
    val items = if (allSearching) all.items else feed.items
    var hasMore by feed.hasMore
    val loading = if (allSearching) all.loading.value else feed.loading.value
    var error by feed.error
    fun more() = vm.loadMore(feed, p, activeCat, if (searchAll) null else searching)
    // Returning from detail must not fetch page N+1 simply because this composition was recreated.
    LaunchedEffect(feed, allSearching) { if (!allSearching && feed.page.intValue == 0) more() }
    val grid = if (allSearching) all.grid else feed.grid
    val nearEnd by remember(grid) {
        derivedStateOf {
            val layout = grid.layoutInfo
            val lastVisible = layout.visibleItemsInfo.lastOrNull()?.index
            lastVisible != null && layout.totalItemsCount > 0 && lastVisible >= layout.totalItemsCount - 6
        }
    }
    LaunchedEffect(feed, nearEnd, items.size, allSearching) { if (!allSearching && nearEnd && items.isNotEmpty()) more() }
    val scope = rememberCoroutineScope()
    val cols = metrics.posterCols
    val showBackToTop by remember(grid, cols) {
        derivedStateOf {
            grid.firstVisibleItemIndex >= cols * 2 || (grid.firstVisibleItemIndex > 0 && grid.firstVisibleItemScrollOffset > 280)
        }
    }
    // 同首页 ReportScrolled 的阈值；以 grid 为 key，切源/分类/搜索换网格时按新网格的位置算。
    val pinned by remember(grid) {
        derivedStateOf { grid.firstVisibleItemIndex > 0 || grid.firstVisibleItemScrollOffset > 12 }
    }
    LaunchedEffect(pinned) { onPinnedChanged(pinned) }
    val focus = LocalFocusManager.current
    fun clearSearch() {
        query = ""
        searching = null
        vm.clearAllSearch()
    }
    fun submitSearch(q: String = query.trim(), force: Boolean = false) {
        if (q.isEmpty()) { clearSearch(); return }
        searching = q
        // 全部站只喂当前可见 providers 的快照（成人过滤已在 store.providers 做完）。
        if (searchAll) vm.startAllSearch(q, providers, force) else vm.stopAllSearch()
    }
    fun setScope(nextAll: Boolean) {
        if (searchAll == nextAll) return
        searchAll = nextAll
        // 同 TVBox：已有搜索词就按新范围重搜；没词只切范围和占位。当前站 feed 有缓存、
        // 全部站同词同站组已搜完也不重发，所以来回切不会重复打请求。
        val q = query.trim()
        if (q.isNotEmpty()) submitSearch(q) else { searching = null; vm.stopAllSearch() }
    }
    BackHandler(searching != null) { clearSearch() }

    // 同首页：头部是 Column 里的一行、不是覆盖层，网格在它下面自己滚，所以上下滑动时
    // 搜索胶囊与来源条位置锁定，内容也不会钻到头部底下。平板侧栏（useRail）同样保留
    // 胶囊 —— 侧栏顶部的搜索是片源搜索，搜不了漫画站。
    Column(Modifier.fillMaxSize()) {
        // haze 传 null：头部不覆盖网格、底下没有可模糊的内容，给网格加 hazeSource 只是
        // 白付录制开销；dsPinned 无 haze 时走 bg 96% + pin + 发丝线，视觉与首页几乎无差。
        Column(Modifier.dsPinned(pinned).padding(top = 6.dp, bottom = 10.dp)) {
            if (showSearch) {
                MangaSearchCapsule(
                    query = query,
                    onQueryChange = { query = it },
                    placeholder = mangaSearchPlaceholder(searchAll, p.label, providers.size),
                    searching = searching != null,
                    searchAll = searchAll,
                    onScopeChange = { setScope(it) },
                    onSubmit = { submitSearch() },
                    onClear = { clearSearch() },
                    modifier = Modifier.padding(horizontal = metrics.pagePadding).fillMaxWidth(),
                )
                Spacer(Modifier.height(10.dp))
            }
            // 当前站/全部站已进搜索胶囊内部靠右，来源条恢复整行宽度（页边距在可滚动内容内）。
            MangaSourceStrip(
                providers.map { it.source to it.label }, source,
                onSelected = { focus.clearFocus(); vm.selectSource(it) },
                horizontalPadding = metrics.pagePadding,
            )
        }
        Box(Modifier.weight(1f)) {
        LazyVerticalGrid(GridCells.Fixed(cols), state = grid, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(start = metrics.pagePadding, end = metrics.pagePadding, bottom = rootBottomInset() + 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        // 分类与继续阅读随网格滚动（同首页频道下的内容）；搜索中两者都隐藏时不留空 item，
        // 免得结果上方多一段 14dp 的行距。网格 top = 0，间距由头部 bottom 10dp 给。
        if (searching == null && (p.categories.isNotEmpty() || recent.isNotEmpty())) {
            item(key = "header", span = { GridItemSpan(maxLineSpan) }, contentType = "header") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (p.categories.isNotEmpty()) LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(p.categories, contentType = { "category" }) { k -> OptionChip(k.title, k.id == activeCat.id, minHeight = 36.dp) { cat = k } }
                    }
                    if (recent.isNotEmpty()) {
                        MangaContinueSection(recent = recent, totalCount = recentAll.size, allIds = recentAll.map { it.item.id }, store = store, onOpen = onOpen)
                    }
                }
                if (store.offlineList.isNotEmpty() && searching == null) {
                    MangaOfflineSection(offline = store.offlineList, store = store, onOpen = onOpen)
                }
            }
        }
        if (allSearching) {
            item(key = "all-progress", span = { GridItemSpan(maxLineSpan) }, contentType = "all-progress") {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (loading) GlassSpinner(size = 16.dp, color = c.secondary, stroke = 2.dp)
                    Text(
                        mangaAllSearchProgress(all.done.intValue, all.total.intValue, all.failed.intValue, items.size),
                        color = c.secondary, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
        if (items.isEmpty() && if (allSearching) loading else (error == null && hasMore)) items(cols * 3, key = { "skeleton$it" }, contentType = { "skeleton" }) { PosterSkeleton() }
        items(items, key = { it.id }, contentType = { "cell" }) { m ->
            // 全部站按条目自己的 source 取站名/图片头；id = source:mangaId，详情也按 item.source
            // 取 provider，所以点哪站的书就进哪站，不串源。
            val mp = if (allSearching) providers.firstOrNull { it.source == m.source } else p
            Column(Modifier.testTag("manga.cell." + m.id).pressClick(0.97f, label = m.title) { onOpen(store.put(m)) }, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Cover(m.cover, mp?.imageHeaders ?: emptyMap(), Modifier.fillMaxWidth().aspectRatio(3f / 4))
                Text(m.title, color = c.text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (allSearching) {
                    Text(
                        mp?.label ?: m.source, color = c.accent, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clip(CircleShape).background(c.accentSoft).padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }
                Text(remember(m) { m.tags.take(2).joinToString(" · ").ifEmpty { m.author } }, color = c.secondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        item(key = "footer", span = { GridItemSpan(maxLineSpan) }, contentType = "footer") {
            Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (allSearching) {
                    when {
                        loading -> if (items.isNotEmpty()) GlassSpinner(size = 22.dp, color = c.secondary, stroke = 2.dp)
                        items.isEmpty() -> ErrorState(
                            if (all.total.intValue > 0 && all.failed.intValue >= all.total.intValue) "全部站搜索失败"
                            else "全部站都没有搜到「${searching.orEmpty()}」",
                        ) { submitSearch(searching.orEmpty(), force = true) }
                        else -> Text("每站只搜第 1 页 · 切到当前站可继续翻页", color = c.secondary, fontSize = 11.sp)
                    }
                } else {
                    val failure = error
                    when {
                        failure != null && items.isEmpty() -> ErrorState(failure) { error = null; hasMore = true; scope.launch { more() } }
                        failure != null -> Text(failure, color = c.accentWarm, fontSize = 12.sp)
                        loading && items.isNotEmpty() -> GlassSpinner(size = 22.dp, color = c.secondary, stroke = 2.dp)
                    }
                    Text("来源：${p.note}", color = c.secondary, fontSize = 11.sp, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                }
            }
        }
        }
        MangaBackToTop(
            visible = showBackToTop,
            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 18.dp, bottom = rootBottomInset() + 12.dp),
        ) { scope.launch { grid.animateScrollToItem(0) } }
        }
    }
}

/** 独立出来是因为调用点同时在 ColumnScope 与 BoxScope 里，AnimatedVisibility 会被解析成 ColumnScope 扩展而报错。 */
@Composable
private fun MangaBackToTop(visible: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn() + scaleIn(initialScale = 0.85f),
        exit = fadeOut() + scaleOut(targetScale = 0.85f),
        modifier = modifier,
    ) {
        BackToTopDisc(Modifier.testTag("manga.backToTop"), onClick = onClick)
    }
}

private val RecentSize = DpSize(84.dp, 112.dp)

@Composable
private fun MangaContinueSection(
    recent: List<MangaStore.Progress>,
    totalCount: Int,
    allIds: List<String>,
    store: MangaStore,
    onOpen: (String) -> Unit,
) {
    val c = IdjThemeColors
    var managing by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var menuId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(recent.isEmpty()) {
        if (recent.isEmpty()) managing = false
    }

    if (confirmClear) GlassConfirm(
        onDismissRequest = { confirmClear = false },
        title = "清空漫画观看历史？",
        message = "只删除本机的漫画阅读记录，收藏不受影响。",
        confirmText = "清空 $totalCount 条记录",
        destructive = true,
        onConfirm = {
            store.clearProgress(allIds)
            managing = false
            confirmClear = false
            GlassToast.show("已清空漫画观看历史")
        },
    )

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("继续阅读", color = c.text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.weight(1f))
            if (managing) {
                GlassTextButton("清空", color = c.danger) { confirmClear = true }
            }
            GlassTextButton(if (managing) "完成" else "管理", color = if (managing) c.accent else c.secondary) {
                managing = !managing
            }
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            items(recent, key = { it.item.id }, contentType = { "recent" }) { r ->
                val headers = remember(r.item.source) { store.provider(r.item.source).imageHeaders }
                Box(Modifier.width(84.dp)) {
                    Column(
                        Modifier.fillMaxWidth().pressLongClick(
                            scale = 0.97f,
                            label = r.item.title,
                            longLabel = "漫画观看历史操作",
                            onLongClick = { if (!managing) menuId = r.item.id },
                            onClick = { onOpen(store.put(r.item)) },
                        ),
                    ) {
                        Box(Modifier.size(84.dp, 112.dp)) {
                            Cover(r.item.cover, headers, Modifier.fillMaxSize(), 8, RecentSize)
                            if (managing) {
                                Box(
                                    Modifier.align(Alignment.TopEnd).padding(4.dp).size(22.dp)
                                        .clip(CircleShape)
                                        .background(Color.Black.copy(0.68f))
                                        .pressClick(0.90f, label = "删除 ${r.item.title} 观看历史") {
                                            store.removeProgress(r.item.id)
                                            GlassToast.show("已删除观看历史")
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(Icons.Rounded.Close, null, tint = Color.White, modifier = Modifier.size(13.dp))
                                }
                            }
                        }
                        Text(r.item.title, color = c.text, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
                        Text(r.chapterTitle, color = c.secondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    GlassMenu(menuId == r.item.id, { menuId = null }) {
                        GlassMenuItem("删除观看历史", icon = Icons.Outlined.Delete, destructive = true) {
                            menuId = null
                            store.removeProgress(r.item.id)
                            GlassToast.show("已删除观看历史")
                        }
                    }
                }
            }
        }
    }
}

/** iOS MangaHomeView "已下载章节" section: tap opens the title, trash deletes the download. */
@Composable
private fun MangaOfflineSection(
    offline: List<MangaOfflineRecord>,
    store: MangaStore,
    onOpen: (String) -> Unit,
) {
    val c = IdjThemeColors
    var deleting by remember { mutableStateOf<MangaOfflineRecord?>(null) }
    val target = deleting
    if (target != null) GlassConfirm(
        onDismissRequest = { deleting = null },
        title = "删除已下载的章节？",
        message = "${target.item.title} · ${target.chapter.title}",
        confirmText = "删除",
        destructive = true,
        onConfirm = {
            store.deleteOffline(target.item, target.chapter)
            deleting = null
            GlassToast.show("已删除下载")
        },
    )
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("已下载章节（${offline.size}）", color = c.text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        offline.forEach { o ->
            Row(Modifier.fillMaxWidth().pressClick(0.985f, label = "${o.item.title} · ${o.chapter.title}") { onOpen(store.put(o.item)) }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(o.item.title, color = c.text, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        o.chapter.title + " · " + when (o.state) {
                            MangaOfflineState.DONE -> "${o.files.size} 页"
                            MangaOfflineState.RUNNING -> "下载中 ${o.files.size}/${maxOf(o.total, 1)}"
                            MangaOfflineState.FAILED -> o.error ?: "失败"
                        },
                        color = c.secondary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                GlassIconButton(Icons.Outlined.Delete, "删除 ${o.chapter.title}", size = 40.dp, iconSize = 18.dp, tint = c.danger) { deleting = o }
            }
            Hairline()
        }
    }
}

/** iOS MangaDetailView: cover + meta, 收藏 / 开始阅读 (续读), desc, chapter list with 正序/倒序. */
@Composable
fun MangaDetailScreen(id: String, onBack: () -> Unit, onRead: (String, Int, Int) -> Unit) {
    val c = IdjThemeColors
    val store = IdjApp.instance.manga
    val item = store.cache[id] ?: store.progress[id]?.item ?: store.favorites.firstOrNull { it.id == id } ?: run { onBack(); return }
    val p = remember(item.source) { store.provider(item.source) }
    var detail by remember { mutableStateOf<MangaDetail?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var asc by remember { mutableStateOf(true) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(id, attempt) { runCatching { withContext(Dispatchers.IO) { p.detail(item) } }.onSuccess { detail = it; store.cache[id] = it.item; MangaReaderState.detail = it }.onFailure { error = it.message } }
    val shown = detail?.item ?: item
    val prog = store.progress[id]
    val list = rememberLazyListState()
    val pinAt = with(LocalDensity.current) { 60.dp.toPx() }
    val pinned by remember(pinAt) { derivedStateOf { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > pinAt } }
    val chapters = remember(detail, asc) { detail?.chapters.orEmpty().let { if (asc) it else it.reversed() } }
    val maxWidth = LocalLayoutMetrics.current.detailMaxWidth
    Box(Modifier.fillMaxSize().background(c.bg), contentAlignment = Alignment.TopCenter) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            CoverGlow(shown.cover, p.imageHeaders)
            LazyColumn(
                Modifier.then(if (maxWidth != Dp.Unspecified) Modifier.widthIn(max = maxWidth) else Modifier).fillMaxSize(),
                state = list,
                contentPadding = PaddingValues(
                    start = 16.dp, end = 16.dp,
                    top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 58.dp,
                    bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 40.dp,
                ),
            ) {
                item(key = "head", contentType = "head") {
                    Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        Cover(shown.cover, p.imageHeaders, Modifier.size(110.dp, 147.dp), 12, DetailSize)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(shown.title, color = c.text, fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.Bold)
                            if (shown.author.isNotEmpty()) Text(shown.author, color = c.secondary, fontSize = 15.sp)
                            Text((listOf(detail?.status ?: "") + shown.tags).filter { it.isNotEmpty() }.take(5).joinToString(" · "), color = c.secondary, fontSize = 12.sp)
                            Text(p.label, color = c.accent, fontSize = 11.sp)
                        }
                    }
                }
                item(key = "actions", contentType = "actions") {
                    Row(Modifier.padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        val fav = store.isFavorite(shown)
                        detail?.takeIf { it.chapters.isNotEmpty() }?.let { d ->
                            val i = remember(d, prog?.chapterId) { prog?.let { pr -> d.chapters.indexOfFirst { it.chapterId == pr.chapterId } } ?: -1 }
                            GlassButton(if (i >= 0) "续读 " + prog!!.chapterTitle.take(8) else "开始阅读", Modifier.weight(1f), size = ButtonSize.Large, icon = Icons.Filled.PlayArrow) {
                                if (i >= 0) onRead(id, i, prog!!.page) else onRead(id, 0, 0)
                            }
                        }
                        GlassButton(if (fav) "已收藏" else "收藏", tone = ButtonTone.Tinted, size = ButtonSize.Large, icon = if (fav) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder) { store.toggleFavorite(shown) }
                    }
                }
                detail?.desc?.takeIf { it.isNotEmpty() }?.let { item(key = "desc") { Text(it, color = c.secondary, fontSize = 13.sp, lineHeight = 20.sp, maxLines = 6, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 16.dp)) } }
                error?.let { item(key = "error") { ErrorState(it, Modifier.padding(top = 8.dp)) { error = null; attempt++ } } }
                val d = detail
                if (d == null && error == null) items(6, key = { "skeleton$it" }, contentType = { "skeleton" }) { SkeletonBlock(Modifier.padding(top = if (it == 0) 24.dp else 14.dp).fillMaxWidth().height(20.dp), 6.dp) }
                if (d != null) {
                    item(key = "chapters", contentType = "chapters") {
                        Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("章节（${d.chapters.size}）", color = c.text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold); Spacer(Modifier.weight(1f))
                            GlassTextButton(if (asc) "正序" else "倒序") { asc = !asc }
                        }
                    }
                    items(chapters, key = { "${it.index}|${it.chapterId}" }, contentType = { "chapter" }) { ch ->
                        val reading = prog?.chapterId == ch.chapterId
                        val off = store.offlineState(shown, ch)
                        Column {
                            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.weight(1f).pressClick(0.985f, label = ch.title) { onRead(id, ch.index, if (reading) prog!!.page else 0) }.padding(vertical = 11.dp), contentAlignment = Alignment.CenterStart) {
                                    Text(ch.title, color = if (reading) c.accent else c.text, fontSize = 15.sp, fontWeight = if (reading) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                // iOS MangaDetailView chapter row: done → delete, running → x/y, failed → retry, none → download.
                                when {
                                    off == null -> GlassIconButton(Icons.Filled.Download, "下载", size = 44.dp, iconSize = 20.dp, tint = c.tertiary) { store.download(shown, ch) }
                                    off.state == MangaOfflineState.DONE -> GlassIconButton(Icons.Filled.CheckCircle, "删除下载", size = 44.dp, iconSize = 20.dp, tint = c.ok) { store.deleteOffline(shown, ch) }
                                    off.state == MangaOfflineState.RUNNING -> Text("${off.files.size}/${maxOf(off.total, 1)}", color = c.secondary, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 8.dp))
                                    else -> GlassIconButton(Icons.Filled.Refresh, "重新下载", size = 44.dp, iconSize = 20.dp, tint = c.accentWarm) { store.download(shown, ch) }
                                }
                            }
                            Hairline()
                        }
                    }
                }
            }
        }
        MangaNav(shown.title, pinned, onBack)
    }
}

private val DetailSize = DpSize(110.dp, 147.dp)

/** Own scope, so the title fade recomposes the bar only. */
@Composable
private fun MangaNav(title: String, pinned: Boolean, onBack: () -> Unit) {
    val alpha by animateFloatAsState(if (pinned) 1f else 0f, Motion.fade(), label = "mangaNav")
    Box(Modifier.fillMaxWidth().dsPinned(pinned)) {
        DSNavBar(title, Modifier.statusBarsPadding().padding(bottom = 6.dp), titleAlpha = alpha, leading = {
            GlassIconButton(Icons.AutoMirrored.Rounded.ArrowBackIos, "返回", backdrop = null, size = 36.dp, iconSize = 18.dp, onClick = onBack)
        })
    }
}

/** One blurred, downsampled cover behind the detail header. */
@Composable
private fun CoverGlow(url: String, headers: Map<String, String>) {
    val c = IdjThemeColors
    if (url.isBlank()) { AmbientGlow(cool = true); return }
    val ctx = LocalContext.current
    val blur = android.os.Build.VERSION.SDK_INT >= 31
    val req = remember(url) {
        ImageRequest.Builder(ctx).data(url).apply { headers.forEach { (k, v) -> addHeader(k, v) } }
            .size(if (blur) 48 else 16, if (blur) 64 else 22).memoryCacheKey("manga-blur:$blur:$url").build()
    }
    Box(Modifier.fillMaxWidth().height(340.dp).clipToBounds()) {
        AsyncImage(req, null, Modifier.fillMaxSize().then(if (blur) Modifier.scale(1.25f).blur(12.dp) else Modifier), contentScale = ContentScale.Crop, alpha = 0.7f, filterQuality = FilterQuality.High)
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to c.bg.copy(0.42f), 0.5f to c.bg.copy(0.70f), 1f to c.bg)))
    }
}

/** The chapter list travels from detail to reader in memory. */
object MangaReaderState { var detail: MangaDetail? = null }

/** iOS MangaReaderView: vertical webtoon scroll (default) or horizontal paging; chrome toggles on tap; progress recorded. */
@Composable
fun MangaReaderScreen(id: String, startIndex: Int, startPage: Int, onBack: () -> Unit) {
    val store = IdjApp.instance.manga
    DisposableEffect(Unit) {
        IdjApp.instance.musicPlayer.enterImmersive("mangaReader")
        onDispose { IdjApp.instance.musicPlayer.leaveImmersive("mangaReader") }
    }
    val d = MangaReaderState.detail?.takeIf { it.item.id == id } ?: run { onBack(); return }
    val p = remember(d.item.source) { store.provider(d.item.source) }
    val ctx = LocalContext.current
    val sp = remember { ctx.getSharedPreferences("idj", android.content.Context.MODE_PRIVATE) }
    var vertical by remember { mutableStateOf(sp.getBoolean("stv.manga.vertical", true)) }
    var index by remember { mutableIntStateOf(startIndex) }
    var pages by remember(index) { mutableStateOf<List<String>>(emptyList()) }
    var error by remember(index) { mutableStateOf<String?>(null) }
    var attempt by remember(index) { mutableIntStateOf(0) }
    var chrome by remember { mutableStateOf(true) }
    // U16 缩放（对标 iOS MangaReaderView：1–3× 捏合 + 双击 2×；切章重置，见下方 LaunchedEffect(index)）。
    // 纵向模式用“内容宽度 = 基准宽度 × 倍率 + 横向滚动”实现 iOS 的宽内容双向滚动；
    // 横向翻页模式用同样宽度的单页 + 横向/纵向滚动，放大时禁掉翻页手势。
    var scale by remember { mutableFloatStateOf(1f) }
    val zoomed = MangaZoom.isZoomed(scale)
    val hScroll = rememberScrollState()
    val vScroll = rememberScrollState()
    val zoomScope = rememberCoroutineScope()
    LaunchedEffect(index) {
        scale = 1f
        hScroll.scrollTo(0)
        vScroll.scrollTo(0)
    }
    LaunchedEffect(vertical) {
        hScroll.scrollTo(0)
        vScroll.scrollTo(0)
    }
    /** 双击切换 1×↔2×：放大时让点按处尽量留在原位，缩回 1× 时滚动归零。 */
    fun toggleZoom(tapX: Float, viewportPx: Float, basePx: Float) {
        val old = scale
        val next = MangaZoom.doubleTapToggle(old)
        scale = next
        zoomScope.launch {
            if (!MangaZoom.isZoomed(next)) {
                hScroll.scrollTo(0)
                vScroll.scrollTo(0)
            } else {
                val maxH = ((basePx * next) - viewportPx).coerceAtLeast(0f).toInt()
                hScroll.scrollTo(MangaZoom.keepFocalScroll(hScroll.value, tapX, old, next, maxH))
            }
        }
    }
    var current by remember(index) { mutableIntStateOf(0) }
    val ratios = remember(index) { HashMap<String, Float>() }
    val chapterPagesCache = remember(id) { HashMap<String, List<String>>() }
    val prefetchingChapters = remember(id) { HashSet<String>() }
    val chapter = d.chapters[index]
    LaunchedEffect(index, attempt) {
        // Offline first (U10, iOS MangaReaderView reads `localPages` when the chapter is downloaded):
        // a fully downloaded chapter renders from disk with no network at all.
        val local = withContext(Dispatchers.IO) { store.localPages(d.item, chapter) }
        if (local != null && attempt == 0) {
            chapterPagesCache[chapter.chapterId] = local
            pages = local
            return@LaunchedEffect
        }
        val cached = chapterPagesCache[chapter.chapterId]
        if (!cached.isNullOrEmpty() && attempt == 0) {
            pages = cached
        } else {
            runCatching { withContext(Dispatchers.IO) { p.pages(d.item, chapter) } }
                .onSuccess {
                    chapterPagesCache[chapter.chapterId] = it
                    pages = it
                }
                .onFailure { error = it.message }
        }
    }
    LaunchedEffect(current, pages.size, index) {
        if (pages.isEmpty()) return@LaunchedEffect
        store.record(d.item, chapter, current, pages.size)
        // Warm Coil memory/disk cache for next 6 pages (width-bounded to display width to avoid 4K bitmap bloat)
        val pageSize = mangaPageTargetSize(ctx)
        val end = minOf(pages.size, current + 7)
        for (i in (current + 1) until end) {
            ctx.imageLoader.enqueue(
                ImageRequest.Builder(ctx).data(pages[i]).size(pageSize).apply {
                    p.imageHeaders.forEach { (k, v) -> addHeader(k, v) }
                }.build()
            )
        }
        // Silently preload next chapter when nearing the end of current chapter
        if (index + 1 < d.chapters.size && (pages.size - (current + 1) <= 5 || pages.size <= 6)) {
            val nextChapter = d.chapters[index + 1]
            val cachedNext = chapterPagesCache[nextChapter.chapterId]
            if (!cachedNext.isNullOrEmpty()) {
                cachedNext.take(4).forEach { u ->
                    ctx.imageLoader.enqueue(
                        ImageRequest.Builder(ctx).data(u).size(pageSize).apply {
                            p.imageHeaders.forEach { (k, v) -> addHeader(k, v) }
                        }.build()
                    )
                }
            } else if (prefetchingChapters.add(nextChapter.chapterId)) {
                launch {
                    try {
                        val nextPages = runCatching { withContext(Dispatchers.IO) { p.pages(d.item, nextChapter) } }.getOrNull()
                        if (!nextPages.isNullOrEmpty()) {
                            chapterPagesCache[nextChapter.chapterId] = nextPages
                            nextPages.take(4).forEach { u ->
                                ctx.imageLoader.enqueue(
                                    ImageRequest.Builder(ctx).data(u).size(pageSize).apply {
                                        p.imageHeaders.forEach { (k, v) -> addHeader(k, v) }
                                    }.build()
                                )
                            }
                        }
                    } finally {
                        prefetchingChapters.remove(nextChapter.chapterId)
                    }
                }
            }
        }
    }
    val backdrop = rememberGlassBackdrop(Color.Black)
    val canGlass = android.os.Build.VERSION.SDK_INT >= 33
    val chromeState = remember { MutableTransitionState(true) }
    chromeState.targetState = chrome
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // Recorded for the glass bars only while they are on screen, so plain reading never pays for it.
        Box(Modifier.fillMaxSize().then(if (canGlass && (chrome || chromeState.currentState)) Modifier.glassBackdropSource(backdrop) else Modifier)) {
            if (pages.isEmpty()) {
                Column(Modifier.align(Alignment.Center).padding(horizontal = 32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val failure = error
                    if (failure != null) {
                        Text(failure, color = Color.White, fontSize = 14.sp, lineHeight = 20.sp, textAlign = TextAlign.Center)
                        GlassButton("重试", tone = ButtonTone.Tinted, colors = IdjDarkColors) { error = null; attempt++ }
                    } else GlassSpinner(color = Color.White)
                }
            } else {
                // U16：两种模式共用同一套缩放手势（对标 TGImageViewer.ZoomablePhotoPage 的两段式
                // pointerInput：detectTapGestures 在外层、捏合循环在内层；捏合只在双指时消费，
                // 单指滑动留给 LazyColumn / HorizontalPager；放大后双向滚动、翻页手势禁掉）。
                BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                    val viewportW = maxWidth
                    val mangaMax = LocalLayoutMetrics.current.mangaMaxWidth
                    val baseW = if (mangaMax != Dp.Unspecified) minOf(viewportW, mangaMax) else viewportW
                    val density = LocalDensity.current
                    val viewportPx = with(density) { viewportW.toPx() }
                    val basePx = with(density) { baseW.toPx() }
                    val contentW = baseW * scale
                    val zoomScope = rememberCoroutineScope()
                    val readerGestures = Modifier
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onDoubleTap = { tap -> toggleZoom(tap.x, viewportPx, basePx) },
                                onTap = { chrome = !chrome },
                            )
                        }
                        .pointerInput(viewportPx, basePx) {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false)
                                do {
                                    val event = awaitPointerEvent()
                                    if (event.changes.count { it.pressed } >= 2) {
                                        val zoomChange = event.calculateZoom()
                                        if (zoomChange != 1f) {
                                            val old = scale
                                            val next = MangaZoom.applyPinch(old, zoomChange)
                                            if (next != old) {
                                                scale = next
                                                if (MangaZoom.isZoomed(next)) {
                                                    // 捏合中心点在画面上不动：按新倍率重算横向滚动偏移。
                                                    val centroid = event.calculateCentroid()
                                                    val maxH = ((basePx * next) - viewportPx).coerceAtLeast(0f).toInt()
                                                    val targetH = MangaZoom.keepFocalScroll(hScroll.value, centroid.x, old, next, maxH)
                                                    zoomScope.launch { hScroll.scrollTo(targetH) }
                                                } else {
                                                    zoomScope.launch {
                                                        hScroll.scrollTo(0)
                                                        vScroll.scrollTo(0)
                                                    }
                                                }
                                            }
                                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                                        }
                                    }
                                } while (event.changes.any { it.pressed })
                            }
                        }
                    if (vertical) {
                        val list = rememberLazyListState(initialFirstVisibleItemIndex = if (index == startIndex) startPage.coerceIn(0, pages.size - 1) else 0)
                        LaunchedEffect(list) { snapshotFlow { list.firstVisibleItemIndex }.collect { current = it.coerceAtMost(pages.size - 1) } }
                        Box(
                            Modifier.fillMaxSize().clipToBounds().then(readerGestures)
                                .then(if (zoomed) Modifier.horizontalScroll(hScroll) else Modifier),
                            contentAlignment = Alignment.TopCenter,
                        ) {
                            LazyColumn(
                                Modifier.width(contentW).fillMaxHeight(),
                                state = list,
                            ) {
                                itemsIndexed(pages, key = { i, u -> "$i$u" }, contentType = { _, _ -> "page" }) { _, u -> PageImage(u, p.imageHeaders, ratios) }
                                item(key = "end", contentType = "end") { ChapterEnd(d, index) { index = it } }
                            }
                        }
                    } else {
                        val pager = rememberPagerState(if (index == startIndex) startPage.coerceIn(0, pages.size - 1) else 0) { pages.size + 1 }
                        LaunchedEffect(pager) { snapshotFlow { pager.currentPage }.collect { current = it.coerceAtMost(pages.size - 1) } }
                        // 切页时放大平移归零（每页的平移互不干扰；放大时本就翻不了页，缩回 1× 也归零）。
                        LaunchedEffect(current) { hScroll.scrollTo(0); vScroll.scrollTo(0) }
                        HorizontalPager(
                            pager,
                            Modifier.fillMaxSize().clipToBounds().then(readerGestures),
                            userScrollEnabled = !zoomed,
                        ) { i ->
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                if (i < pages.size) {
                                    Box(
                                        Modifier.fillMaxSize()
                                            .then(if (zoomed) Modifier.horizontalScroll(hScroll).verticalScroll(vScroll) else Modifier)
                                            .clipToBounds(),
                                        // 未放大时与原来一样居中；放大后顶对齐，纵向滚动从顶开始。
                                        contentAlignment = if (zoomed) Alignment.TopCenter else Alignment.Center,
                                    ) {
                                        PageImage(pages[i], p.imageHeaders, ratios, contentWidth = if (zoomed) contentW else null)
                                    }
                                } else ChapterEnd(d, index) { index = it }
                            }
                        }
                    }
                }
            }
        }
        AnimatedVisibility(chromeState, Modifier.fillMaxSize(), enter = fadeIn(Motion.fade()), exit = fadeOut(Motion.fade())) {
            Box(Modifier.fillMaxSize()) {
                val glass = if (canGlass) backdrop else null
                Row(Modifier.statusBarsPadding().padding(horizontal = 14.dp, vertical = 6.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    GlassIconButton(Icons.Filled.KeyboardArrowDown, "关闭", backdrop = glass, size = 44.dp, iconSize = 24.dp, dark = true, onClick = onBack)
                    Column(Modifier.weight(1f).glassSurface(RoundedCornerShape(22.dp), backdrop = glass, dark = true, shadowRadius = 8.dp).heightIn(min = 44.dp).padding(horizontal = 16.dp, vertical = 4.dp), verticalArrangement = Arrangement.Center) {
                        Text(d.item.title, color = Color.White, fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(chapter.title, color = Color.White.copy(0.7f), fontSize = 12.sp, lineHeight = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    GlassIconButton(
                        if (vertical) Icons.Filled.ViewDay else Icons.Filled.ViewCarousel, if (vertical) "切换为左右翻页" else "切换为上下滚动",
                        backdrop = glass, size = 44.dp, iconSize = 22.dp, dark = true,
                    ) { vertical = !vertical; sp.edit().putBoolean("stv.manga.vertical", vertical).apply() }
                }
                Column(
                    Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(horizontal = 24.dp, vertical = 10.dp).widthIn(max = 480.dp).fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    app.iduanju.music.ReaderMusicMiniBar(Modifier.fillMaxWidth())
                    Row(
                        Modifier.fillMaxWidth()
                            .glassSurface(RoundedCornerShape(50), backdrop = glass, dark = true, shadowRadius = 12.dp).padding(horizontal = 12.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PlainIconButton(Icons.Filled.SkipPrevious, "上一章", tint = Color.White, iconSize = 26.dp, enabled = index > 0) { index-- }
                        Text(if (pages.isEmpty()) "" else "${current + 1} / ${pages.size}", color = Color.White, fontSize = 13.sp, textAlign = TextAlign.Center, style = Tabular, modifier = Modifier.weight(1f))
                        PlainIconButton(Icons.Filled.SkipNext, "下一章", tint = Color.White, iconSize = 26.dp, enabled = index + 1 < d.chapters.size) { index++ }
                    }
                }
            }
        }
    }
}

private val Tabular = TextStyle(fontFeatureSettings = "tnum")

private fun mangaPageTargetSize(ctx: android.content.Context): coil.size.Size {
    val w = ctx.resources.displayMetrics.widthPixels.coerceIn(720, 1800)
    return coil.size.Size(coil.size.Dimension.Pixels(w), coil.size.Dimension.Undefined)
}

/** Full-width page. [ratios] keeps the aspect of pages already seen, so scrolling back never changes their height.
 * [contentWidth] is only set in paged mode while zoomed (U16): the page is wider than the viewport and the
 * surrounding horizontal/vertical scroll handles panning; vertical mode widens the LazyColumn instead. */
@Composable
private fun PageImage(url: String, headers: Map<String, String>, ratios: MutableMap<String, Float>, contentWidth: Dp? = null) {
    val ctx = LocalContext.current
    var retry by remember { mutableIntStateOf(0) }
    var phase by remember(url, retry) { mutableStateOf(PagePhase.Loading) }
    var ratio by remember(url) { mutableStateOf(ratios[url]) }
    val req = remember(url, retry) {
        ImageRequest.Builder(ctx).data(url).size(mangaPageTargetSize(ctx)).apply { headers.forEach { (k, v) -> addHeader(k, v) } }.build()
    }
    val known = ratio
    Box(Modifier.then(if (contentWidth != null) Modifier.width(contentWidth) else Modifier.fillMaxWidth()).then(if (known != null) Modifier.aspectRatio(known) else Modifier.heightIn(min = 420.dp)), contentAlignment = Alignment.Center) {
        AsyncImage(
            req, null, Modifier.fillMaxWidth(), contentScale = ContentScale.FillWidth,
            onSuccess = { s ->
                val size = s.painter.intrinsicSize
                if (size.width > 0f && size.height > 0f) { val r = size.width / size.height; ratios[url] = r; ratio = r }
                phase = PagePhase.Shown
            },
            onError = { phase = PagePhase.Failed },
        )
        when (phase) {
            PagePhase.Loading -> GlassSpinner(color = Color.White)
            PagePhase.Failed -> Box(Modifier.matchParentSize().clickable(remember { MutableInteractionSource() }, null, role = Role.Button) { retry++ }.semantics { contentDescription = "加载失败，点我重试" }, contentAlignment = Alignment.Center) { Text("加载失败，点我重试", color = Color.White.copy(0.6f), fontSize = 14.sp) }
            PagePhase.Shown -> {}
        }
    }
}

private enum class PagePhase { Loading, Shown, Failed }

@Composable
private fun ChapterEnd(d: MangaDetail, index: Int, go: (Int) -> Unit) {
    Column(Modifier.fillMaxWidth().heightIn(min = 240.dp).padding(horizontal = 32.dp, vertical = 24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically)) {
        Text("本章完", color = Color.White.copy(0.7f), fontSize = 15.sp)
        if (index + 1 < d.chapters.size) GlassButton("下一章：" + d.chapters[index + 1].title, colors = IdjDarkColors) { go(index + 1) }
        else Text("已是最新一章", color = Color.White.copy(0.5f), fontSize = 12.sp)
    }
}
