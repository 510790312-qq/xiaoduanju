package app.iduanju.tool

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import app.iduanju.core.tool.ToolDescriptor
import app.iduanju.core.tool.ToolMode
import app.iduanju.ui.theme.IdjTheme
import app.iduanju.ui.tool.ToolEntry
import app.iduanju.ui.tool.ToolLibraryContent
import org.junit.Rule
import org.junit.Test

class ToolLibraryUiTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun recentHistoryCanBeCleared() {
        var cleared = false
        val entry = ToolEntry("privacy", "隐私查询", ToolDescriptor("lookup", "隐私查询", mode = ToolMode.RECIPE))
        composeRule.setContent {
            IdjTheme(dark = false) {
                ToolLibraryContent(
                    entries = listOf(entry), favorites = emptySet(), recent = listOf(entry.key),
                    history = listOf(ToolHistoryEntry(entry.key, "完成", 1L)),
                    onFavorite = {}, onOpen = {}, onMarket = {}, onClearHistory = { cleared = true },
                )
            }
        }
        composeRule.onNodeWithTag("chip.最近").performClick()
        composeRule.onNodeWithText("清空历史").performClick()
        org.junit.Assert.assertTrue(cleared)
    }

    @Test
    fun librarySearchesAndFiltersFavorites() {
        val privacy = ToolEntry("privacy", "隐私查询", ToolDescriptor("lookup", "隐私查询", "查询 IP 与号码信息", mode = ToolMode.RECIPE))
        val json = ToolEntry("json", "JSON 工具", ToolDescriptor("format", "JSON 格式化", mode = ToolMode.RECIPE))
        composeRule.setContent {
            var favorites by remember { mutableStateOf(emptySet<String>()) }
            IdjTheme(dark = false) {
                ToolLibraryContent(
                    entries = listOf(privacy, json), favorites = favorites, recent = emptyList(), history = emptyList(),
                    onFavorite = { key -> favorites = if (key in favorites) favorites - key else favorites + key },
                    onOpen = {}, onMarket = {},
                )
            }
        }
        composeRule.onNode(hasSetTextAction()).performTextReplacement("隐私")
        composeRule.onNodeWithText("隐私查询").assertIsDisplayed()
        composeRule.onNodeWithText("JSON 格式化").assertDoesNotExist()
        composeRule.onNode(hasSetTextAction()).performTextReplacement("")
        composeRule.onNodeWithTag("tool_favorite_privacy:lookup").performClick()
        composeRule.onNodeWithText("收藏").performClick()
        composeRule.onNodeWithText("隐私查询").assertIsDisplayed()
        composeRule.onNodeWithText("JSON 格式化").assertDoesNotExist()
    }
}
