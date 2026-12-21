package app.iduanju.rss

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import app.iduanju.core.rss.RssArticle
import app.iduanju.ui.rss.RssArticleContent
import app.iduanju.ui.theme.IdjTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class RssArticleUiTest {
    @get:Rule val composeRule = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Test
    fun articleRendersImagesAndSafeLinks() {
        composeRule.setContent {
            IdjTheme {
                RssArticleContent(article = RssArticle(
                    id = "rich", title = "图文", link = "https://example.com/rich",
                    content = "<article><p>正文</p><img src=\"https://example.com/cover.jpg\"><a href=\"https://example.com/ref\">参考链接</a></article>",
                ))
            }
        }
        composeRule.onNodeWithContentDescription("正文图片").assertIsDisplayed()
        composeRule.onNodeWithText("参考链接").assertIsDisplayed()
    }

    @Test
    fun richArticleKeepsComponentsInDocumentOrder() {
        composeRule.setContent {
            IdjTheme(dark = false) {
                RssArticleContent(article = RssArticle(
                    id = "components", title = "组件排版", link = "https://example.com/components",
                    cover = "https://example.com/cover.jpg",
                    content = """<article>
                        <h2>小标题</h2>
                        <p>前置段落 <a href="https://example.com/ref">正文链接</a></p>
                        <figure><img src="https://example.com/body.jpg" alt="芯片照片"><figcaption>图片说明</figcaption></figure>
                        <div class="editor-image-source">图片来源：爱范儿</div>
                        <p>后置段落</p>
                        <blockquote><p>引用文字</p></blockquote>
                        <ul><li>第一项</li><li>第二项</li></ul>
                        <ol><li>步骤一</li></ol>
                        <pre><code>val answer = 42</code></pre>
                        <table><tr><th>项目</th><th>结果</th></tr><tr><td>阅读</td><td>正常</td></tr></table>
                        </article>""",
                ))
            }
        }

        composeRule.onNodeWithTag("rss_cover").assertExists()
        composeRule.onNodeWithTag("rss_heading").assertExists()
        composeRule.onNodeWithText("正文链接", substring = true).assertExists()
        composeRule.onNodeWithTag("rss_image").assertExists()
        composeRule.onAllNodesWithTag("rss_image_caption").assertCountEquals(2)
        composeRule.onNodeWithTag("rss_quote").assertExists()
        composeRule.onAllNodesWithTag("rss_list").assertCountEquals(2)
        composeRule.onNodeWithTag("rss_code").assertExists()
        composeRule.onNodeWithTag("rss_table").assertExists()
        composeRule.onNodeWithText("前置段落 正文链接").assertIsDisplayed()
        composeRule.onNodeWithTag("rss_image").assertIsDisplayed()
        composeRule.onNodeWithText("后置段落").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("rss_table").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun readingSettingsAdjustFontAndHideImages() {
        composeRule.setContent {
            var fontSize by remember { mutableIntStateOf(18) }
            var showImages by remember { mutableStateOf(true) }
            IdjTheme(dark = false) {
                RssArticleContent(
                    article = RssArticle(
                        id = "settings", title = "阅读设置", link = "https://example.com/settings",
                        cover = "https://example.com/cover.jpg", content = "<p>设置后的正文</p>",
                    ),
                    fontSizeSp = fontSize,
                    showImages = showImages,
                    onFontSizeChange = { fontSize = it },
                    onShowImagesChange = { showImages = it },
                )
            }
        }

        composeRule.onNodeWithTag("rss_reading_settings").performClick()
        composeRule.onNodeWithTag("rss_font_increase").performClick()
        composeRule.onNodeWithText("19 sp").assertIsDisplayed()
        composeRule.onNodeWithTag("rss_show_images").performClick()
        composeRule.onNodeWithText("完成").performClick()
        composeRule.onNodeWithTag("rss_cover").assertDoesNotExist()
        composeRule.onNodeWithText("设置后的正文").assertIsDisplayed()
    }

    @Test
    fun articleActionsAndSpeechAreAvailable() {
        var speechStarted = false
        composeRule.setContent {
            var article by remember {
                mutableStateOf(RssArticle(
                    id = "a1", title = "第一篇文章", link = "https://example.com/a1",
                    content = "<article><p>完整正文内容</p><p>第二段</p></article>",
                ))
            }
            IdjTheme {
                RssArticleContent(
                    article = article,
                    onStarred = { article = article.copy(starred = !article.starred) },
                    onReadLater = { article = article.copy(readLater = !article.readLater) },
                    onSpeech = { speechStarted = true },
                )
            }
        }

        composeRule.onNodeWithTag("rss_article_title").assertIsDisplayed()
        composeRule.onNodeWithText("完整正文内容").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("收藏").performClick()
        composeRule.onNodeWithContentDescription("稍后读").performClick()
        composeRule.onNodeWithContentDescription("朗读").performClick()
        assertTrue(speechStarted)
    }
}
