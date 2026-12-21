package app.iduanju

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import app.iduanju.ui.home.ChannelSheet
import app.iduanju.ui.theme.IdjTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ChannelFeatureSettingsTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun rssAndToolsHaveNavigationSwitchesAndCustomNames() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("idj", Context.MODE_PRIVATE)
        val oldRss = prefs.getBoolean("stv.home.showRss", true)
        val oldTools = prefs.getBoolean("stv.home.showTools", true)
        val oldLabels = prefs.getString("stv.home.bottomTabLabels", "{}").orEmpty()
        try {
            prefs.edit().putBoolean("stv.home.showRss", true).putBoolean("stv.home.showTools", true)
                .putString("stv.home.bottomTabLabels", "{}").apply()
            IdjApp.instance.settings.reloadFromPrefs()
            composeRule.setContent {
                IdjTheme(dark = false) {
                    ChannelSheet(emptyList(), emptyList(), "", onDismiss = {}, onPickKey = { _, _ -> })
                }
            }
            composeRule.onNodeWithText("功能频道与导航开关").performClick()
            composeRule.onNodeWithTag("feature_rss").assertIsDisplayed()
            composeRule.onNodeWithTag("feature_tools").assertIsDisplayed()
            composeRule.onNodeWithTag("feature_rss").performClick()
            composeRule.onNodeWithTag("feature_tools").performClick()
            assertFalse(prefs.getBoolean("stv.home.showRss", true))
            assertFalse(prefs.getBoolean("stv.home.showTools", true))
            composeRule.onNodeWithTag("customize_navigation_names").performClick()
            composeRule.onNodeWithTag("nav_name_rss").performClick()
            composeRule.onNode(hasSetTextAction() and hasContentDescription("短标签名称")).performTextReplacement("新闻")
            composeRule.onNodeWithText("保存").performClick()
            assertTrue(prefs.getString("stv.home.bottomTabLabels", "").orEmpty().contains("新闻"))
        } finally {
            prefs.edit().putBoolean("stv.home.showRss", oldRss).putBoolean("stv.home.showTools", oldTools)
                .putString("stv.home.bottomTabLabels", oldLabels).apply()
            IdjApp.instance.settings.reloadFromPrefs()
        }
    }
}
