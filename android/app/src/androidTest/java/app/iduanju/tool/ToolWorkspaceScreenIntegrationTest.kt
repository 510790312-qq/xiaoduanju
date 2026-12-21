package app.iduanju.tool

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import app.iduanju.IdjApp
import app.iduanju.ui.theme.IdjTheme
import app.iduanju.ui.tool.ToolWorkspaceScreen
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class ToolWorkspaceScreenIntegrationTest {
    @get:Rule val composeRule = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private val pluginId = "com.example.tool.text"

    @Before fun install() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val bundle = JSONObject()
            .put("manifest", JSONObject(assets.open("tool-local-text/manifest.json").bufferedReader().readText()))
            .put("files", JSONObject().put("main.js", assets.open("tool-local-text/main.js").bufferedReader().readText()))
        IdjApp.instance.plugins.install(bundle.toString(), "test")
    }

    @After fun uninstall() { IdjApp.instance.plugins.remove(pluginId) }

    @Test
    fun realWorkspaceRemainsOpenAfterSessionIsAssigned() {
        composeRule.setContent {
            IdjTheme { ToolWorkspaceScreen(pluginId, "uppercase", onBack = {}) }
        }
        composeRule.waitUntil(10_000L) {
            runCatching { composeRule.onNodeWithTag("tool_input_text").assertIsDisplayed() }.isSuccess
        }
        composeRule.onNodeWithTag("tool_input_text").assertIsDisplayed()
    }
}
