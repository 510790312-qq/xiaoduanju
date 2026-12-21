package app.iduanju.ui.rss

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.NoteAdd
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.RssFeed
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.iduanju.rss.RssFeedRecord
import app.iduanju.ui.components.GlassBottomSheet
import app.iduanju.ui.components.GlassConfirm
import app.iduanju.ui.components.GlassSearchField
import app.iduanju.ui.components.GlassTextButton
import app.iduanju.ui.components.PlainIconButton
import app.iduanju.ui.components.dsCard
import app.iduanju.ui.components.pressClick
import app.iduanju.ui.theme.IdjThemeColors
import coil.compose.AsyncImage

@Composable
fun RssFeedManagerDialog(
    feeds: List<RssFeedRecord>,
    selectedFeedId: String?,
    onSelect: (String?) -> Unit,
    onDelete: (String) -> Unit,
    onEdit: (RssFeedRecord) -> Unit = {},
    onAdd: () -> Unit = {},
    onImport: () -> Unit = {},
    onPlugins: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val c = IdjThemeColors
    var query by remember { mutableStateOf("") }
    var deleting by remember { mutableStateOf<RssFeedRecord?>(null) }
    val filtered = feeds.filter {
        query.isBlank() || it.name.contains(query, true) || it.url.contains(query, true) || it.groups.any { group -> group.contains(query, true) }
    }
    GlassBottomSheet(onDismiss, title = "订阅管理", doneText = "完成") {
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RssManagerStat("订阅源", feeds.size.toString(), Modifier.weight(1f))
            RssManagerStat("插件", feeds.count { it.pluginId.isNotBlank() }.toString(), Modifier.weight(1f))
            RssManagerStat("分组", feeds.flatMap { it.groups }.distinct().size.toString(), Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            GlassTextButton("添加", Modifier.weight(1f).testTag("rss_add_feed"), icon = Icons.Outlined.Add, onClick = onAdd)
            GlassTextButton("导入 OPML", Modifier.weight(1f).testTag("rss_import_opml"), icon = Icons.AutoMirrored.Outlined.NoteAdd, onClick = onImport)
            GlassTextButton("阅读插件", Modifier.weight(1f).testTag("rss_import_plugin"), icon = Icons.Outlined.Extension, onClick = onPlugins)
        }
        GlassSearchField(
            query, { query = it }, Modifier.fillMaxWidth().testTag("rss_feed_search"),
            placeholder = "搜索订阅、分组或地址",
        )
        LazyColumn(
            Modifier.fillMaxWidth().heightIn(max = 480.dp).padding(top = 10.dp),
            contentPadding = PaddingValues(bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item("all") {
                Row(
                    Modifier.fillMaxWidth().dsCard(16.dp).pressClick { onSelect(null) }.padding(14.dp).testTag("rss_all_feeds"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Outlined.RssFeed, null, tint = if (selectedFeedId == null) c.accent else c.secondary)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text("全部订阅", color = if (selectedFeedId == null) c.accent else c.text, fontWeight = FontWeight.SemiBold)
                        Text("合并显示所有分组和来源", color = c.secondary, fontSize = 12.sp)
                    }
                    Text(feeds.size.toString(), color = c.secondary, fontSize = 13.sp)
                    if (selectedFeedId == null) Icon(Icons.Outlined.CheckCircle, "当前订阅", tint = c.accent, modifier = Modifier.padding(start = 8.dp))
                }
            }
            items(filtered, key = { it.id }) { feed ->
                Row(
                    Modifier.fillMaxWidth().dsCard(16.dp).pressClick { onSelect(feed.id) }.padding(start = 12.dp, top = 10.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(42.dp).clip(RoundedCornerShape(12.dp)).background(c.thumb), contentAlignment = Alignment.Center) {
                        if (feed.icon.isNotBlank()) AsyncImage(feed.icon, null, Modifier.size(42.dp), contentScale = ContentScale.Crop)
                        else Icon(Icons.Outlined.RssFeed, null, tint = if (selectedFeedId == feed.id) c.accent else c.secondary)
                    }
                    Column(Modifier.weight(1f).padding(horizontal = 11.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                feed.name, color = if (selectedFeedId == feed.id) c.accent else c.text,
                                fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            if (selectedFeedId == feed.id) Icon(Icons.Outlined.CheckCircle, "当前订阅", tint = c.accent, modifier = Modifier.padding(start = 6.dp).size(17.dp))
                        }
                        Text(
                            listOf(if (feed.pluginId.isBlank()) "RSS / Atom" else "阅读插件", feed.groups.joinToString(" / "))
                                .filter { it.isNotBlank() }.joinToString(" · "),
                            color = c.secondary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        Text(feed.url, color = c.tertiary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    PlainIconButton(Icons.Outlined.Edit, "编辑 ${feed.name}", Modifier.testTag("rss_edit_${feed.id}"), tint = c.secondary) { onEdit(feed) }
                    PlainIconButton(Icons.Outlined.Delete, "删除 ${feed.name}", Modifier.testTag("rss_delete_${feed.id}"), tint = c.danger) { deleting = feed }
                }
            }
            if (filtered.isEmpty()) item("empty") {
                Text("没有匹配的订阅", color = c.secondary, modifier = Modifier.padding(24.dp))
            }
        }
    }
    deleting?.let { feed ->
        GlassConfirm(
            onDismissRequest = { deleting = null },
            title = "删除订阅",
            message = "将删除“${feed.name}”及本机保存的文章和阅读状态，可从备份或原地址重新导入。",
            confirmText = "删除",
            destructive = true,
            onConfirm = { onDelete(feed.id); deleting = null },
        )
    }
}

@Composable
private fun RssManagerStat(label: String, value: String, modifier: Modifier) {
    val c = IdjThemeColors
    Column(modifier.clip(RoundedCornerShape(14.dp)).dsCard(14.dp).padding(horizontal = 12.dp, vertical = 10.dp)) {
        Text(label, color = c.secondary, fontSize = 11.sp)
        Text(value, color = c.text, fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 2.dp))
    }
}
