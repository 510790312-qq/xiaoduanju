package app.iduanju.ui.rss

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import app.iduanju.IdjApp
import app.iduanju.core.rss.RssOpml
import app.iduanju.core.rss.RssSubscriptionDraft
import app.iduanju.ui.profile.Group
import app.iduanju.ui.profile.LinkRow
import app.iduanju.ui.profile.ProfileIcons
import app.iduanju.ui.profile.SettingsPage
import app.iduanju.ui.profile.SwitchRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun RssSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val repository = IdjApp.instance.rssRepository
    val prefs = context.getSharedPreferences("rss", Context.MODE_PRIVATE)
    val scope = rememberCoroutineScope()
    var refresh by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(prefs.getBoolean("background", false)) }
    var notifications by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(prefs.getBoolean("notifications", false)) }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/xml")) { uri ->
        if (uri != null) scope.launch(Dispatchers.IO) {
            val drafts = repository.feeds.map { RssSubscriptionDraft(it.name, it.url, it.groups) }
            val xml = RssOpml.export(drafts)
            runCatching { context.contentResolver.openOutputStream(uri)?.use { it.write(xml.toByteArray()) } }
        }
    }
    SettingsPage("RSS 设置", onBack) {
        Group("数据") {
            LinkRow("导出 OPML", ProfileIcons.backup, sub = "保留订阅名称和嵌套分组") { exporter.launch("i短剧-RSS.opml") }
        }
        Group("后台") {
            SwitchRow("周期刷新", ProfileIcons.sync, "默认关闭；开启后由系统调度", refresh) {
                refresh = it; prefs.edit().putBoolean("background", it).apply()
                app.iduanju.rss.RssSyncWorker.schedule(context, it)
            }
            SwitchRow("新文章通知", ProfileIcons.cloud, "只对数据库确认的新文章通知一次", notifications) {
                notifications = it; prefs.edit().putBoolean("notifications", it).apply()
            }
        }
    }
}
