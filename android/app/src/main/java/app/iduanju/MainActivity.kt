package app.iduanju

import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import app.iduanju.ui.RootScreen
import app.iduanju.ui.theme.IdjTheme
import app.iduanju.ui.theme.IdjThemeColors
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

object PipHost {
    val isInPip = mutableStateOf(false)
    var onUserLeaveHint: (() -> Unit)? = null
}

class MainActivity : ComponentActivity() {
    private var startedOnce = false
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val autoRefreshSubsRunnable = Runnable {
        IdjApp.instance.plugins.autoRefreshSubscriptionsIfNeeded()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (app.iduanju.ui.tv.TvModePrefs.shouldRedirectToTv(this, intent)) {
            app.iduanju.ui.tv.TvModePrefs.openTvActivity(this)
            return
        }
        enableEdgeToEdge()
        val defaultOrientation = app.iduanju.ui.player.defaultAppOrientation(this)
        if (requestedOrientation != defaultOrientation) runCatching { requestedOrientation = defaultOrientation }
        if(BuildConfig.DEBUG) {
            app.iduanju.ui.UiEvidence.keepChrome=intent?.getBooleanExtra("qaKeepChrome",false) ?: false
            app.iduanju.ui.UiEvidence.page=intent?.getStringExtra("qaPage").orEmpty()
            if(app.iduanju.ui.UiEvidence.page=="novel")app.iduanju.ui.home.HomeJump.label="小说"
            app.iduanju.ui.UiEvidence.panel=intent?.getStringExtra("qaPanel")
            app.iduanju.ui.UiEvidence.scroll=intent?.getBooleanExtra("qaScroll",false) ?: false
            app.iduanju.ui.UiEvidence.landscape=intent?.getBooleanExtra("qaLandscape",false) ?: false
            app.iduanju.ui.UiEvidence.switchEpisode=intent?.getBooleanExtra("qaSwitch",false) ?: false
        }
        app.iduanju.ui.components.GlassRenderSafety.beginStartupRenderProbe()
        setContent {
            // U18：外观三档（跟随系统 / 浅色 / 深色）；读 settings.appearance 是 Compose 状态，
            // 切换后整棵树重组换色。播放器 / TV 端各自包了 IdjTheme(dark = true)，不受这里影响。
            val settings = app.iduanju.IdjApp.instance.settings
            IdjTheme(dark = settings.isDarkTheme(isSystemInDarkTheme())) {
                Surface(Modifier.fillMaxSize(), color = IdjThemeColors.bg) {
                    RootScreen(initialRoute = intent?.getStringExtra("route"))
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        mainHandler.removeCallbacks(autoRefreshSubsRunnable)
        if (!startedOnce) {
            startedOnce = true
            mainHandler.postDelayed(autoRefreshSubsRunnable, 2_500L)
            lifecycleScope.launch {
                val rss = IdjApp.instance.rssRepository
                if (rss.feeds.isNotEmpty()) rss.refresh()
            }
        } else {
            IdjApp.instance.plugins.autoRefreshSubscriptionsIfNeeded()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        PipHost.onUserLeaveHint?.invoke()
    }

    override fun onStop() {
        super.onStop()
        mainHandler.removeCallbacks(autoRefreshSubsRunnable)
        app.iduanju.ui.components.GlassRenderSafety.cancelPendingStartupProbe()
        // U15：切后台重锁隐藏片源（对标 iOS `didEnterBackground` → `SourceGate.relock()`）。
        // 冷启动本身已是锁定态（SettingsStore 里 `unlocked` 初始为 `!lockEnabled`）。
        // 注意：系统验证页弹出时本 Activity 也会走 onStop，但 relock 是幂等的——
        // 验证流程里的状态转移发生在验证成功之后，不会被这里打断。
        runCatching { app.iduanju.IdjApp.instance.settings.relockSources() }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!app.iduanju.ui.player.isPlayerWindowActive()) {
            val want = app.iduanju.ui.player.defaultAppOrientation(newConfig.smallestScreenWidthDp)
            if (requestedOrientation != want) runCatching { requestedOrientation = want }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        PipHost.isInPip.value = isInPictureInPictureMode
    }
}
