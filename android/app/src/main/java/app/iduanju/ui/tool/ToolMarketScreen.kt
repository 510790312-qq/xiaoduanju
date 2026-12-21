package app.iduanju.ui.tool

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.iduanju.IdjApp
import app.iduanju.ui.components.GlassSearchField
import app.iduanju.ui.components.GlassTextButton
import app.iduanju.ui.profile.Group
import app.iduanju.ui.profile.LinkRow
import app.iduanju.ui.profile.ProfileIcons
import app.iduanju.ui.profile.SubPage
import app.iduanju.ui.theme.IdjThemeColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ToolMarketScreen(onBack: () -> Unit) {
    val store = IdjApp.instance.plugins
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    val entries = store.subscriptions.flatMap { subscription ->
        subscription.plugins.filter {
            it.type == "tool" && (it.adult != true || IdjApp.instance.settings.adultUnlocked) &&
                toolMarketMatches(query, it.name, it.id, it.description.orEmpty(), subscription.name)
        }.map { subscription to it }
    }
    SubPage("工具市场", onBack, { false }, under = false) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(16.dp)) {
            item {
                GlassSearchField(query, { query = it }, placeholder = "搜索工具或订阅")
            }
            item {
                Group("订阅中的工具", footer = message ?: "安装、更新和权限确认沿用插件管理器") {
                    if (entries.isEmpty()) LinkRow("暂无工具", ProfileIcons.plugin, sub = "请先在插件页添加包含 type=tool 的订阅") {}
                }
            }
            items(entries, key = { "${it.first.url}:${it.second.id}" }) { (subscription, entry) ->
                Group {
                    val installed = store.plugins.firstOrNull { it.id == entry.id }
                    LinkRow(
                        entry.name, ProfileIcons.plugin,
                        sub = "${entry.id}\n${entry.description.orEmpty()}",
                        trailing = if (installed == null) "安装" else "v${installed.version}",
                    ) {
                        if (busy) return@LinkRow
                        busy = true; message = null
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) { store.interpret(entry.manifest, "订阅：${subscription.url}") }
                                message = "已完成 ${entry.name} 的安装/更新"
                            } catch (error: Exception) { message = error.message }
                            finally { busy = false }
                        }
                    }
                }
            }
        }
    }
}

fun toolMarketMatches(query: String, name: String, id: String, description: String, subscription: String): Boolean {
    val value = query.trim()
    return value.isEmpty() || listOf(name, id, description, subscription).any { it.contains(value, true) }
}
