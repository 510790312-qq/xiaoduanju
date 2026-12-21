package app.iduanju.ui.rss

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.DoneAll
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.iduanju.core.rss.RssArticle
import app.iduanju.rss.RssFeedRecord
import app.iduanju.rss.RssFilter
import app.iduanju.ui.components.DSNavBar
import app.iduanju.ui.components.GlassSearchField
import app.iduanju.ui.components.GlassTextButton
import app.iduanju.ui.components.PlainIconButton
import app.iduanju.ui.components.ToneChip
import app.iduanju.ui.components.dsCard
import app.iduanju.ui.components.pressClick
import app.iduanju.ui.theme.IdjThemeColors
import coil.compose.AsyncImage
import org.jsoup.Jsoup
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun RssHomeContent(
    feeds: List<RssFeedRecord>,
    articles: List<RssArticle>,
    filter: RssFilter,
    onFilter: (RssFilter) -> Unit,
    onOpenArticle: (RssArticle) -> Unit,
    query: String = "",
    onQueryChange: (String) -> Unit = {},
    refreshing: Boolean = false,
    error: String? = null,
    selectedFeedId: String? = null,
    onSelectFeed: (String?) -> Unit = {},
    selectedGroup: String? = null,
    onSelectGroup: (String?) -> Unit = {},
    onRefresh: () -> Unit = {},
    onMarkAllRead: () -> Unit = {},
    onAdd: () -> Unit = {},
    onSettings: () -> Unit = {},
    onManage: () -> Unit = {},
    onLoadMore: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val c = IdjThemeColors
    val listState = rememberLazyListState()
    val groups = feeds.flatMap { it.groups }.distinct()
    val visible = articles.filter { article ->
        val inGroup = selectedGroup == null || feeds.firstOrNull { it.id == article.feedId }?.groups?.contains(selectedGroup) == true
        inGroup && when (filter) {
            RssFilter.ALL -> true
            RssFilter.UNREAD -> !article.read
            RssFilter.STARRED -> article.starred
            RssFilter.READ_LATER -> article.readLater
        }
    }
    LaunchedEffect(listState, visible.size) {
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }
            .collect { if (visible.isNotEmpty() && it >= visible.lastIndex - 4) onLoadMore() }
    }
    Column(modifier.fillMaxSize().background(c.bg).statusBarsPadding()) {
        DSNavBar(
            "RSS 阅读",
            leading = { GlassTextButton("订阅", onClick = onManage) },
            trailing = {
                Row {
                    PlainIconButton(Icons.Outlined.Add, "添加订阅", onClick = onAdd)
                    PlainIconButton(Icons.Outlined.Settings, "阅读设置", onClick = onSettings)
                }
            },
        )
        GlassSearchField(
            query, onQueryChange, Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            placeholder = "搜索标题、摘要、作者或标签", onSearch = { onQueryChange(query) },
        )
        if (groups.isNotEmpty()) Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 2.dp).testTag("rss_groups"),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ToneChip("全部分组", selectedGroup == null, neutral = true, small = true) { onSelectGroup(null) }
            groups.forEach { group ->
                ToneChip(group, selectedGroup == group, small = true, count = feeds.count { group in it.groups }) { onSelectGroup(group) }
            }
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            listOf(RssFilter.ALL to "全部", RssFilter.UNREAD to "未读", RssFilter.STARRED to "收藏", RssFilter.READ_LATER to "稍后读")
                .forEach { (value, label) ->
                    GlassTextButton(
                        label,
                        color = if (filter == value) c.accent else c.secondary,
                        fontWeight = if (filter == value) FontWeight.Bold else FontWeight.Medium,
                        onClick = { onFilter(value) },
                    )
                }
            PlainIconButton(Icons.Outlined.DoneAll, "当前列表标为已读", tint = c.secondary, onClick = onMarkAllRead)
            PlainIconButton(Icons.Outlined.Refresh, "刷新", tint = c.secondary, onClick = onRefresh)
        }
        error?.let {
            Text(it, color = c.danger, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.padding(16.dp))
        }
        if (visible.isEmpty()) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Text(if (refreshing) "正在刷新…" else "没有符合条件的文章", color = c.secondary, fontSize = 15.sp)
            }
        } else LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(visible, key = { it.id }) { article ->
                RssArticleRow(article, feeds.firstOrNull { it.id == article.feedId }?.name.orEmpty(), onOpenArticle)
            }
        }
        Spacer(Modifier.navigationBarsPadding())
    }
}

@Composable
private fun RssArticleRow(article: RssArticle, feedName: String, onOpen: (RssArticle) -> Unit) {
    val c = IdjThemeColors
    val summary = remember(article.summary) { Jsoup.parse(article.summary).text().trim() }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).dsCard(18.dp).pressClick { onOpen(article) }
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!article.read) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(c.accent).testTag("rss_unread"))
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    article.title,
                    color = if (article.read) c.secondary else c.text,
                    fontSize = 17.sp,
                    lineHeight = 23.sp,
                    fontWeight = if (article.read) FontWeight.Normal else FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (summary.isNotEmpty()) Text(
                summary,
                color = c.secondary, fontSize = 13.sp, lineHeight = 18.sp, maxLines = 2,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 5.dp),
            )
            if (article.tags.isNotEmpty()) Text(
                article.tags.joinToString(" · "),
                color = c.accent, fontSize = 11.sp, lineHeight = 16.sp, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 5.dp),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                listOf(feedName, article.author, formatDate(article.publishedAtMs)).filter { it.isNotBlank() }.joinToString(" · "),
                color = c.tertiary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        if (article.cover.isNotBlank()) {
            Spacer(Modifier.width(12.dp))
            AsyncImage(
                article.cover, null, Modifier.size(82.dp).clip(RoundedCornerShape(13.dp)).background(c.thumb),
                contentScale = ContentScale.Crop,
            )
        }
    }
}

private fun formatDate(value: Long): String = if (value <= 0L) "" else
    SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(value))
