package app.iduanju.ui.rss

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.iduanju.IdjApp
import app.iduanju.core.rss.RssArticle
import app.iduanju.rss.RssFeedRecord
import app.iduanju.ui.components.GlassTextButton
import app.iduanju.ui.components.GlassTextField
import app.iduanju.ui.components.LocalLayoutMetrics
import app.iduanju.ui.components.pressClick
import app.iduanju.ui.theme.IdjThemeColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.unit.sp

@Composable
fun RssHomeScreen(onOpenArticle: (String) -> Unit, onSettings: () -> Unit) {
    val app = IdjApp.instance
    val viewModel = remember { RssHomeViewModel(app.rssRepository) }
    var showAdd by remember { mutableStateOf(false) }
    var showPlugins by remember { mutableStateOf(false) }
    var showFeeds by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<RssFeedRecord?>(null) }
    var editName by remember { mutableStateOf("") }
    var editGroups by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    val context = LocalContext.current
    val wide = LocalLayoutMetrics.current.useRail
    var wideArticleId by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val opmlLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        readOpml(input)
                    } ?: error("无法读取 OPML 文件")
                }
            }.onSuccess(viewModel::importOpml).onFailure { viewModel.reportError(it.message) }
        }
    }

    if (viewModel.feeds.isEmpty()) {
        RssEmptyScreen({ showAdd = true }, { opmlLauncher.launch(arrayOf("*/*")) }, { showPlugins = true })
    } else {
        Row(Modifier.fillMaxSize()) {
            RssHomeContent(
                feeds = viewModel.feeds,
                articles = viewModel.articles,
                filter = viewModel.filter,
                onFilter = viewModel::updateFilter,
                onOpenArticle = { article: RssArticle ->
                    if (wide) wideArticleId = article.id else onOpenArticle(article.id)
                },
                query = viewModel.query,
                onQueryChange = viewModel::updateQuery,
                refreshing = viewModel.busy,
                error = viewModel.error,
                selectedFeedId = viewModel.selectedFeedId,
                onSelectFeed = viewModel::selectFeed,
                selectedGroup = viewModel.selectedGroup,
                onSelectGroup = viewModel::selectGroup,
                onRefresh = viewModel::refresh,
                onMarkAllRead = viewModel::markVisibleRead,
                onAdd = { showAdd = true },
                onSettings = onSettings,
                onManage = { showFeeds = true },
                onLoadMore = viewModel::loadMore,
                modifier = if (wide) Modifier.weight(1f) else Modifier,
            )
            if (wide) {
                Box(Modifier.weight(1.15f)) {
                    wideArticleId?.let { id ->
                        RssArticleScreen(id = id, onBack = { wideArticleId = null })
                    } ?: Column(Modifier.fillMaxSize(), horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally, verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center) {
                        Text("选择文章开始阅读", color = IdjThemeColors.secondary)
                    }
                }
            }
        }
    }

    if (showAdd) {
        val c = IdjThemeColors
        AlertDialog(
            onDismissRequest = { if (!viewModel.busy) showAdd = false },
            containerColor = c.sheet,
            title = { Text("添加订阅", color = c.text) },
            text = {
                GlassTextField(
                    url, { url = it }, Modifier.fillMaxWidth(),
                    label = "RSS / Atom 地址", placeholder = "https://example.com/feed.xml",
                    singleLine = false, maxLines = 3,
                )
            },
            confirmButton = {
                GlassTextButton("添加", enabled = url.isNotBlank() && !viewModel.busy) {
                    viewModel.addFeed(url.trim()); showAdd = false; url = ""
                }
            },
            dismissButton = { GlassTextButton("取消", onClick = { showAdd = false }) },
        )
    }
    if (showFeeds) {
        RssFeedManagerDialog(
            feeds = viewModel.feeds,
            selectedFeedId = viewModel.selectedFeedId,
            onSelect = { viewModel.selectFeed(it); showFeeds = false },
            onDelete = viewModel::removeFeed,
            onEdit = {
                editing = it; editName = it.name; editGroups = it.groups.joinToString("，")
            },
            onAdd = { showFeeds = false; showAdd = true },
            onImport = { showFeeds = false; opmlLauncher.launch(arrayOf("*/*")) },
            onPlugins = { showFeeds = false; showPlugins = true },
            onDismiss = { showFeeds = false },
        )
    }
    editing?.let { feed ->
        val c = IdjThemeColors
        AlertDialog(
            onDismissRequest = { editing = null },
            containerColor = c.sheet,
            title = { Text("编辑订阅", color = c.text) },
            text = {
                Column {
                    GlassTextField(editName, { editName = it }, label = "名称")
                    GlassTextField(editGroups, { editGroups = it }, Modifier.padding(top = 12.dp), label = "分组", placeholder = "多个分组用逗号分隔")
                }
            },
            confirmButton = { GlassTextButton("保存") {
                viewModel.updateFeed(feed, editName, editGroups); editing = null
            } },
            dismissButton = { GlassTextButton("取消", onClick = { editing = null }) },
        )
    }
    if (showPlugins) {
        val c = IdjThemeColors
        val plugins = app.plugins.rssPlugins(app.settings.adultUnlocked)
        AlertDialog(
            onDismissRequest = { showPlugins = false },
            containerColor = c.sheet,
            title = { Text("RSS 阅读插件", color = c.text) },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    if (plugins.isEmpty()) Text("先在「我的 → 插件」安装 type=rss 的 idj1 插件。", color = c.secondary)
                    plugins.forEach { plugin ->
                        Column(Modifier.fillMaxWidth().pressClick {
                            viewModel.addPlugin(plugin.id); showPlugins = false
                        }.padding(vertical = 12.dp)) {
                            Text(plugin.name, color = c.text)
                            Text(plugin.id, color = c.secondary, fontSize = 12.sp)
                        }
                    }
                }
            },
            confirmButton = { GlassTextButton("关闭", onClick = { showPlugins = false }) },
        )
    }
}

private fun readOpml(input: java.io.InputStream): String {
    val limit = (8 shl 20) + 1
    val out = java.io.ByteArrayOutputStream(32 * 1024)
    val buffer = ByteArray(16 * 1024)
    while (out.size() < limit) {
        val count = input.read(buffer, 0, minOf(buffer.size, limit - out.size()))
        if (count < 0) break
        if (count > 0) out.write(buffer, 0, count)
    }
    val bytes = out.toByteArray()
    require(bytes.size <= 8 shl 20) { "OPML 文件超过 8 MiB" }
    return String(bytes, Charsets.UTF_8)
}
