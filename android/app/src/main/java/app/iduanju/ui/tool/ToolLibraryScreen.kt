package app.iduanju.ui.tool

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Shop
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material.icons.outlined.Widgets
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.iduanju.IdjApp
import app.iduanju.core.tool.ToolDescriptor
import app.iduanju.core.tool.ToolMode
import app.iduanju.tool.ToolHistoryEntry
import app.iduanju.tool.ToolRuntime
import app.iduanju.ui.components.DSNavBar
import app.iduanju.ui.components.GlassSearchField
import app.iduanju.ui.components.GlassTextButton
import app.iduanju.ui.components.LocalLayoutMetrics
import app.iduanju.ui.components.PlainIconButton
import app.iduanju.ui.components.ToneChip
import app.iduanju.ui.components.dsCard
import app.iduanju.ui.components.pressClick
import app.iduanju.ui.theme.IdjThemeColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class ToolEntry(val pluginId: String, val pluginName: String, val descriptor: ToolDescriptor) {
    val key get() = "$pluginId:${descriptor.id}"
}

@Composable
fun ToolLibraryScreen(onOpen: (String, String) -> Unit, onMarket: () -> Unit) {
    val app = IdjApp.instance
    var entries by remember { mutableStateOf<List<ToolEntry>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    val installed = app.plugins.plugins.filter { it.enabled && it.type == "tool" }
    LaunchedEffect(installed.map { it.id to it.version }) {
        error = null
        entries = withContext(Dispatchers.IO) {
            installed.flatMap { plugin ->
                runCatching { ToolRuntime(app.plugins).catalog(plugin.id).tools.map { ToolEntry(plugin.id, plugin.name, it) } }
                    .onFailure { error = it.message }.getOrElse { emptyList() }
            }
        }
    }
    val store = app.toolStore
    val wide = LocalLayoutMetrics.current.useRail
    var selected by remember { mutableStateOf<ToolEntry?>(null) }
    val open: (ToolEntry) -> Unit = { if (wide) selected = it else onOpen(it.pluginId, it.descriptor.id) }
    Row(Modifier.fillMaxSize()) {
        ToolLibraryContent(
            entries = entries,
            favorites = store.favorites,
            recent = store.recent,
            history = store.history,
            onFavorite = { store.setFavorite(it, !store.favorites.contains(it)) },
            onOpen = open,
            onMarket = onMarket,
            onClearHistory = store::clearHistory,
            onClearRecent = store::clearRecent,
            error = error,
            modifier = if (wide) Modifier.weight(1f) else Modifier,
        )
        if (wide) Box(Modifier.weight(1.2f)) {
            selected?.let { ToolWorkspaceScreen(it.pluginId, it.descriptor.id, onBack = { selected = null }) }
        }
    }
}

@Composable
fun ToolLibraryContent(
    entries: List<ToolEntry>,
    favorites: Set<String>,
    recent: List<String>,
    history: List<ToolHistoryEntry>,
    onFavorite: (String) -> Unit,
    onOpen: (ToolEntry) -> Unit,
    onMarket: () -> Unit,
    onClearHistory: () -> Unit = {},
    onClearRecent: () -> Unit = {},
    error: String? = null,
    modifier: Modifier = Modifier,
) {
    val c = IdjThemeColors
    var query by remember { mutableStateOf("") }
    var section by remember { mutableStateOf("全部") }
    val ordered = entries.sortedBy { recent.indexOf(it.key).let { index -> if (index < 0) 1000 else index } }
    val visible = ordered.filter { entry ->
        (section != "收藏" || entry.key in favorites) && entry.matches(query)
    }
    val recentEntries = recent.mapNotNull { key -> entries.firstOrNull { it.key == key } }.filter { it.matches(query) }.distinctBy { it.key }
    val visibleHistory = history.filter { query.isBlank() || it.summary.contains(query, true) }.take(20)
    Column(modifier.fillMaxSize().background(c.bg).statusBarsPadding()) {
        DSNavBar("工具", trailing = { PlainIconButton(Icons.Outlined.Shop, "工具市场", onClick = onMarket) })
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item("overview") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ToolOverviewCard("工具", entries.size, section == "全部", Modifier.weight(1f)) { section = "全部" }
                    ToolOverviewCard("已收藏", favorites.size, section == "收藏", Modifier.weight(1f)) { section = "收藏" }
                    ToolOverviewCard("最近", recent.size, section == "最近", Modifier.weight(1f)) { section = "最近" }
                }
            }
            item("search") {
                GlassSearchField(
                    query, { query = it }, Modifier.fillMaxWidth().testTag("tool_search"),
                    placeholder = "搜索工具、用途或插件",
                )
            }
            item("sections") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ToneChip("全部", section == "全部", neutral = true, small = true, count = entries.size) { section = "全部" }
                    ToneChip("收藏", section == "收藏", small = true, count = favorites.size) { section = "收藏" }
                    ToneChip("最近", section == "最近", small = true, count = recent.size) { section = "最近" }
                }
            }
            error?.let { item("error") { Text(it, color = c.danger, fontSize = 13.sp, modifier = Modifier.fillMaxWidth().dsCard(14.dp).padding(14.dp)) } }
            if (section == "最近") {
                if (recent.isNotEmpty()) item("clear-recent") {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        GlassTextButton("清空最近", onClick = onClearRecent)
                    }
                }
                if (recentEntries.isEmpty()) item("recent-empty") { ToolEmptyState("还没有最近使用的工具", onMarket = null) }
                items(recentEntries, key = { "recent:${it.key}" }) { entry ->
                    ToolCard(entry, entry.key in favorites, onFavorite, onOpen)
                }
                if (visibleHistory.isNotEmpty()) {
                    item("history-title") {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.History, null, tint = c.secondary, modifier = Modifier.size(18.dp))
                            Text("最近结果", color = c.secondary, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 8.dp).weight(1f))
                            GlassTextButton("清空历史", onClick = onClearHistory)
                        }
                    }
                    items(visibleHistory, key = { "history:${it.key}:${it.createdAtMs}" }) { row ->
                        val entry = entries.firstOrNull { it.key == row.key }
                        Column(Modifier.fillMaxWidth().dsCard(14.dp).then(if (entry != null) Modifier.pressClick { onOpen(entry) } else Modifier).padding(14.dp)) {
                            Text(row.summary, color = c.text, fontSize = 13.sp, lineHeight = 19.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                            Text(entry?.descriptor?.name ?: row.key.substringBefore(':'), color = c.secondary, fontSize = 11.sp, modifier = Modifier.padding(top = 5.dp))
                        }
                    }
                }
            } else {
                items(visible, key = { it.key }) { entry -> ToolCard(entry, entry.key in favorites, onFavorite, onOpen) }
                if (visible.isEmpty()) item("empty") {
                    ToolEmptyState(
                        if (section == "收藏") "收藏常用工具后会显示在这里" else if (entries.isEmpty()) "安装一个工具插件即可开始" else "没有匹配的工具",
                        onMarket = if (section == "全部" && entries.isEmpty()) onMarket else null,
                    )
                }
            }
        }
    }
}

@Composable
private fun ToolOverviewCard(label: String, count: Int, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val c = IdjThemeColors
    Column(modifier.dsCard(14.dp).pressClick(onClick = onClick).padding(12.dp)) {
        Text(label, color = if (selected) c.accent else c.secondary, fontSize = 11.sp)
        Text(count.toString(), color = c.text, fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 2.dp))
    }
}

@Composable
private fun ToolCard(entry: ToolEntry, favorite: Boolean, onFavorite: (String) -> Unit, onOpen: (ToolEntry) -> Unit) {
    val c = IdjThemeColors
    Row(
        Modifier.fillMaxWidth().dsCard(18.dp).pressClick { onOpen(entry) }.padding(start = 14.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(44.dp).clip(RoundedCornerShape(13.dp)).background(c.accentSoft), contentAlignment = Alignment.Center) {
            Icon(
                when (entry.descriptor.mode) {
                    ToolMode.RECIPE -> Icons.Outlined.Bolt
                    ToolMode.NATIVE -> Icons.Outlined.Widgets
                    ToolMode.WEB -> Icons.Outlined.Public
                },
                null, tint = c.accent, modifier = Modifier.size(23.dp),
            )
        }
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(entry.descriptor.name, color = c.text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (entry.descriptor.description.isNotBlank()) Text(
                entry.descriptor.description, color = c.secondary, fontSize = 12.sp, lineHeight = 17.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 3.dp),
            )
            Text(
                entry.pluginName + " · " + when (entry.descriptor.mode) {
                    ToolMode.RECIPE -> "接口配方"
                    ToolMode.NATIVE -> "原生交互"
                    ToolMode.WEB -> "网页工具"
                },
                color = c.tertiary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 5.dp),
            )
        }
        PlainIconButton(
            if (favorite) Icons.Outlined.Star else Icons.Outlined.StarBorder,
            if (favorite) "取消收藏 ${entry.descriptor.name}" else "收藏 ${entry.descriptor.name}",
            Modifier.testTag("tool_favorite_${entry.key}"), tint = if (favorite) c.accentWarm else c.secondary,
        ) { onFavorite(entry.key) }
    }
}

@Composable
private fun ToolEmptyState(message: String, onMarket: (() -> Unit)?) {
    val c = IdjThemeColors
    Column(
        Modifier.fillMaxWidth().dsCard(18.dp).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Outlined.Build, null, tint = c.secondary, modifier = Modifier.size(34.dp))
        Text(message, color = c.secondary, fontSize = 14.sp)
        onMarket?.let { GlassTextButton("打开工具市场", onClick = it) }
    }
}

private fun ToolEntry.matches(query: String): Boolean {
    val value = query.trim()
    if (value.isEmpty()) return true
    return listOf(descriptor.name, descriptor.description, descriptor.category, pluginName, descriptor.tags.joinToString(" "), descriptor.keywords.joinToString(" "))
        .any { it.contains(value, true) }
}
