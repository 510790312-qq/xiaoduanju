package app.iduanju.rss

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.material3.Text
import app.iduanju.core.rss.RssArticle
import app.iduanju.ui.rss.RssFeedManagerDialog
import app.iduanju.ui.rss.RssHomeContent
import app.iduanju.ui.theme.IdjTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class RssHomeUiTest {
    @get:Rule val composeRule = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Test
    fun articleListExtractsSummaryAndShowsTagsAndUnreadState() {
        val unread = RssArticle(
            id = "rich", feedId = "f1", title = "富文本摘要",
            link = "https://example.com/rich", summary = "<p>摘要 <strong>加粗</strong></p>",
            tags = listOf("AI", "硬件"),
        )
        val read = unread.copy(id = "read", title = "已经读过", read = true, tags = emptyList())
        composeRule.setContent {
            IdjTheme(dark = false) {
                RssHomeContent(
                    feeds = listOf(RssFeedRecord("f1", "爱范儿", "https://www.ifanr.com/feed")),
                    articles = listOf(unread, read), filter = RssFilter.ALL, onFilter = {}, onOpenArticle = {},
                )
            }
        }

        composeRule.onAllNodesWithText("摘要 加粗").assertCountEquals(2)
        composeRule.onNodeWithText("AI · 硬件").assertIsDisplayed()
        composeRule.onAllNodesWithTag("rss_unread", useUnmergedTree = true).assertCountEquals(1)
    }

    @Test
    fun groupTabsSwitchBetweenSubscriptionGroups() {
        val tech = RssFeedRecord("tech", "科技媒体", "https://example.com/tech", groups = listOf("科技"))
        val life = RssFeedRecord("life", "生活媒体", "https://example.com/life", groups = listOf("生活"))
        val techArticle = RssArticle(id = "tech-a", feedId = "tech", title = "科技文章", link = "https://example.com/tech-a")
        val lifeArticle = RssArticle(id = "life-a", feedId = "life", title = "生活文章", link = "https://example.com/life-a")
        composeRule.setContent {
            var group by remember { mutableStateOf<String?>(null) }
            IdjTheme(dark = false) {
                RssHomeContent(
                    feeds = listOf(tech, life), articles = listOf(techArticle, lifeArticle),
                    filter = RssFilter.ALL, onFilter = {}, onOpenArticle = {},
                    selectedGroup = group, onSelectGroup = { group = it },
                )
            }
        }
        composeRule.onNodeWithText("科技", substring = false).performClick()
        composeRule.onNodeWithText("科技文章").assertIsDisplayed()
        composeRule.onNodeWithText("生活文章").assertDoesNotExist()
        composeRule.onNodeWithText("生活", substring = false).performClick()
        composeRule.onNodeWithText("生活文章").assertIsDisplayed()
        composeRule.onNodeWithText("科技文章").assertDoesNotExist()
    }

    @Test
    fun subscriptionManagerSearchesAndConfirmsDeletion() {
        composeRule.setContent {
            IdjTheme(dark = false) {
                RssFeedManagerDialog(
                    feeds = listOf(
                        RssFeedRecord("tech", "爱范儿", "https://www.ifanr.com/feed", groups = listOf("科技"), pluginId = "ifanr"),
                        RssFeedRecord("life", "生活周刊", "https://example.com/life", groups = listOf("生活")),
                    ),
                    selectedFeedId = null, onSelect = {}, onDelete = {}, onDismiss = {},
                )
            }
        }
        composeRule.onNodeWithTag("rss_add_feed").assertIsDisplayed()
        composeRule.onNode(hasSetTextAction()).performTextReplacement("科技")
        composeRule.onNodeWithText("爱范儿").assertIsDisplayed()
        composeRule.onNodeWithText("生活周刊").assertDoesNotExist()
        composeRule.onNodeWithTag("rss_delete_tech").performClick()
        composeRule.onNodeWithText("删除订阅").assertIsDisplayed()
        composeRule.onNodeWithText("取消").performClick()
        composeRule.onNodeWithText("爱范儿").assertIsDisplayed()
    }

    @Test
    fun markVisibleReadActionIsAvailable() {
        var called = false
        composeRule.setContent {
            IdjTheme(dark = false) {
                RssHomeContent(
                    feeds = emptyList(), articles = emptyList(), filter = RssFilter.ALL,
                    onFilter = {}, onOpenArticle = {}, onMarkAllRead = { called = true },
                )
            }
        }
        composeRule.onNodeWithContentDescription("当前列表标为已读").performClick()
        assertTrue(called)
    }

    @Test
    fun filterAndOpenArticle() {
        val first = RssArticle(
            id = "a1", feedId = "f1", title = "第一篇文章",
            link = "https://example.com/a1", summary = "未读摘要",
        )
        val read = first.copy(id = "a2", title = "已读文章", read = true)
        composeRule.setContent {
            var filter by remember { mutableStateOf(RssFilter.ALL) }
            var opened by remember { mutableStateOf<String?>(null) }
            IdjTheme(dark = false) {
                if (opened == null) {
                    RssHomeContent(
                        feeds = listOf(RssFeedRecord("f1", "示例", "https://example.com/feed")),
                        articles = listOf(first, read),
                        filter = filter,
                        onFilter = { filter = it },
                        onOpenArticle = { opened = it.id },
                    )
                } else {
                    Text("第一篇文章", Modifier.testTag("rss_article_title"))
                }
            }
        }

        composeRule.onNodeWithText("未读").performClick()
        composeRule.onNodeWithText("已读文章").assertDoesNotExist()
        composeRule.onNodeWithText("第一篇文章").performClick()
        composeRule.onNodeWithTag("rss_article_title").assertIsDisplayed()
    }
}
