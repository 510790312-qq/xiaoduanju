package app.iduanju

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.iduanju.ui.RootScreen
import app.iduanju.ui.components.GlassTabBar
import app.iduanju.ui.components.ToneChip
import app.iduanju.ui.components.YMTabGlyph
import app.iduanju.ui.components.YMTabIcon
import app.iduanju.ui.player.PortraitDockRow
import app.iduanju.ui.profile.LinkRow
import app.iduanju.ui.profile.SwitchRow
import app.iduanju.ui.theme.IdjTheme
import app.iduanju.ui.theme.IdjThemeColors
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * U19 无障碍：断言关键节点有 TalkBack 可读的 label。
 * 组件级用例不依赖网络；live 用例复用 HomeHeroLayoutTest 的做法，用真实首页数据走一遍
 * 首页搜索 → 底部导航 → 详情播放按钮 → 我的页设置入口。
 */
@RunWith(AndroidJUnit4::class)
class AccessibilityLabelsTest {
    @get:Rule
    val ui = createComposeRule()

    @Test
    fun tabBarExposesLabelsAndSelection() {
        ui.setContent {
            IdjTheme(dark = true) {
                Surface(Modifier.fillMaxSize(), color = IdjThemeColors.bg) {
                    GlassTabBar(
                        selected = 0,
                        items = listOf<Pair<String, @Composable (Boolean) -> Unit>>(
                            "首页" to { on -> YMTabIcon(YMTabGlyph.HOME, size = 21.dp, active = on) },
                            "找剧" to { on -> YMTabIcon(YMTabGlyph.DISCOVER, size = 21.dp, active = on) },
                            "我的" to { on -> YMTabIcon(YMTabGlyph.PROFILE, size = 21.dp, active = on) },
                        ),
                        onSelect = {},
                        searchSelected = false,
                        onSearch = {},
                        searchIcon = { on: Boolean -> YMTabIcon(YMTabGlyph.SEARCH, size = 20.dp, active = on) },
                    )
                }
            }
        }
        ui.onNodeWithContentDescription("首页").assertIsDisplayed()
        ui.onNodeWithContentDescription("首页").assertIsSelected()
        ui.onNodeWithContentDescription("找剧").assertIsDisplayed()
        ui.onNodeWithContentDescription("我的").assertIsDisplayed()
        ui.onNodeWithContentDescription("搜索").assertIsDisplayed()
    }

    @Test
    fun portraitDockPlayPauseAndFullscreenHaveLabels() {
        ui.setContent {
            IdjTheme(dark = true) {
                androidx.compose.foundation.layout.Box(Modifier.width(324.dp)) {
                    PortraitDockRow(
                        playing = true,
                        epPillText = "第 100/120 集",
                        episodesActive = false,
                        speedLabel = "1.25×",
                        speedActive = true,
                        danmakuCapable = true,
                        danmakuOn = false,
                        enabled = true,
                        canToggleOrientation = true,
                        onTogglePlay = {},
                        onEpisodes = {},
                        onSpeed = {},
                        onDanmaku = {},
                        onOrientation = {},
                    )
                }
            }
        }
        ui.onNodeWithContentDescription("暂停").assertIsDisplayed()
        ui.onNodeWithContentDescription("第 100/120 集").assertIsDisplayed()
        ui.onNodeWithContentDescription("倍速 1.25×").assertIsDisplayed()
        ui.onNodeWithContentDescription("开启弹幕").assertIsDisplayed()
        ui.onNodeWithContentDescription("横屏全屏").assertIsDisplayed()
    }

    @Test
    fun settingsRowsMergeTitleAndState() {
        ui.setContent {
            IdjTheme(dark = true) {
                androidx.compose.foundation.layout.Column {
                    ToneChip("全部", on = true, count = 5) {}
                    SwitchRow("自动检测更新", null, "启动时自动检查", true) {}
                    LinkRow("片源管理", null, trailing = "12 个片源") {}
                }
            }
        }
        // iOS 同款：chip 标题 + 数量、开关行标题 + 开关状态、链接行标题都应一次读出。
        ui.onNodeWithContentDescription("全部 5").assertIsDisplayed()
        ui.onNodeWithText("自动检测更新").assertIsOn()
        ui.onNodeWithText("片源管理", substring = true).assertHasClickAction()
    }

    @Test
    fun liveHomeSearchNavProfileAndDetailPlayHaveLabels() {
        ui.setContent {
            IdjTheme(dark = true) {
                Surface(Modifier.fillMaxSize(), color = IdjThemeColors.bg) { RootScreen() }
            }
        }
        // 首页加载完成（与 HomeHeroLayoutTest 同款等待条件）。
        ui.waitUntil(60000) { ui.onAllNodesWithTag("home.hero.pager").fetchSemanticsNodes().isNotEmpty() }
        assertTrue("首页搜索按钮应有 label", ui.onAllNodesWithContentDescription("搜索").fetchSemanticsNodes().isNotEmpty())
        ui.onNodeWithContentDescription("筛选与全部频道").assertIsDisplayed()
        ui.onNodeWithContentDescription("首页").assertIsDisplayed()
        ui.onNodeWithContentDescription("首页").assertIsSelected()
        ui.onNodeWithContentDescription("我的").assertIsDisplayed()

        // 详情播放按钮：点 hero CTA 进详情，等播放主按钮出现。
        ui.onAllNodesWithContentDescription("查看详情").onFirst().performClick()
        ui.waitUntil(60000) { hasDetailPlayLabel() }
        assertTrue("详情播放按钮应有 label", hasDetailPlayLabel())
        androidx.test.espresso.Espresso.pressBack()
        ui.waitUntil(60000) { ui.onAllNodesWithTag("home.hero.pager").fetchSemanticsNodes().isNotEmpty() }

        // 我的页设置入口：点底部导航「我的」，等片源管理行出现。
        ui.onNodeWithContentDescription("我的").performClick()
        ui.waitUntil(60000) { ui.onAllNodesWithText("片源管理", substring = true).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(hasText("片源管理", substring = true) and hasClickAction()).assertExists()
        assertTrue("我的页应有设置入口", ui.onAllNodesWithText("片源管理", substring = true).fetchSemanticsNodes().isNotEmpty())
    }

    private fun hasDetailPlayLabel(): Boolean = runCatching {
        ui.onAllNodes(hasClickAction()).fetchSemanticsNodes().any { n ->
            n.config.getOrNull(SemanticsProperties.ContentDescription)?.any {
                it.startsWith("开始播放") || it.startsWith("继续第") || it.startsWith("继续播放") || it == "观看直播"
            } == true
        }
    }.getOrDefault(false)
}
