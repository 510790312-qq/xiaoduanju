package app.iduanju.tool

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import app.iduanju.core.tool.ToolComponent
import app.iduanju.core.tool.ToolPage
import app.iduanju.ui.theme.IdjTheme
import app.iduanju.ui.tool.ToolWorkspaceContent
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test

class ToolWorkspaceUiTest {
    @get:Rule val composeRule = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Test
    fun runningAndExecutionErrorsAreVisibleAndRetryable() {
        val running = mutableStateOf(true)
        val error = mutableStateOf<String?>(null)
        composeRule.setContent {
            IdjTheme {
                ToolWorkspaceContent(
                    page = ToolPage("查询", emptyList()), values = emptyMap(), onValue = { _, _ -> }, onAction = {},
                    running = running.value, error = error.value,
                    onRetry = { running.value = true; error.value = null },
                )
            }
        }
        composeRule.onNodeWithText("正在执行…").assertIsDisplayed()
        composeRule.runOnUiThread { running.value = false; error.value = "网络超时，请检查代理后重试" }
        composeRule.onNodeWithText("网络超时，请检查代理后重试").assertIsDisplayed()
        composeRule.onNodeWithText("重试").performClick()
        composeRule.onNodeWithText("正在执行…").assertIsDisplayed()
    }

    @Test
    fun structuredCardShowsLabelAndValue() {
        composeRule.setContent {
            IdjTheme {
                ToolWorkspaceContent(
                    page = ToolPage("查询", listOf(
                        ToolComponent("card", id = "qq", props = JSONObject().put("title", "QQ 号码").put("text", "2308817010")),
                    )),
                    values = emptyMap(), onValue = { _, _ -> }, onAction = {},
                )
            }
        }
        composeRule.onNodeWithText("QQ 号码").assertIsDisplayed()
        composeRule.onNodeWithText("2308817010").assertIsDisplayed()
    }

    @Test
    fun inputAndExecuteRenderResult() {
        composeRule.setContent {
            var values by remember { mutableStateOf<Map<String, Any?>>(emptyMap()) }
            var page by remember {
                mutableStateOf(ToolPage("文本工具", listOf(
                    ToolComponent("textarea", id = "text", props = JSONObject().put("label", "输入文本")),
                    ToolComponent("button", id = "run", props = JSONObject().put("title", "开始").put("action", "run")),
                )))
            }
            IdjTheme {
                ToolWorkspaceContent(
                    page = page,
                    values = values,
                    onValue = { id, value -> values = values + (id to value) },
                    onAction = {
                        page = page.copy(body = page.body + ToolComponent("code", id = "output", props = JSONObject().put("text", "完成：" + values["text"])))
                    },
                )
            }
        }

        composeRule.onNodeWithTag("tool_input_text").performTextInput("hello")
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        composeRule.onNodeWithText("开始").performClick()
        composeRule.onNodeWithTag("tool_result").assertTextContains("完成：hello")
    }
}
