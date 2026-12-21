package app.iduanju.ui.rss

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.NoteAdd
import androidx.compose.material.icons.outlined.RssFeed
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.iduanju.ui.components.DSNavBar
import app.iduanju.ui.components.GlassButton
import app.iduanju.ui.components.ButtonTone
import app.iduanju.ui.components.dsCard
import app.iduanju.ui.theme.IdjThemeColors

@Composable
fun RssEmptyScreen(onAdd: () -> Unit, onImport: () -> Unit, onPlugins: () -> Unit) {
    val c = IdjThemeColors
    Column(Modifier.fillMaxSize().background(c.bg).statusBarsPadding()) {
        DSNavBar("RSS 阅读")
        Column(
            Modifier.fillMaxWidth().weight(1f).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Column(
                Modifier.fillMaxWidth().dsCard(24.dp).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(Icons.Outlined.RssFeed, null, Modifier.size(42.dp), tint = c.accent)
                Spacer(Modifier.height(16.dp))
                Text("订阅你的信息源", color = c.text, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Text(
                    "支持 RSS、Atom、OPML 与 idj1 阅读插件。文章、已读和收藏状态都保存在本机。",
                    color = c.secondary, fontSize = 14.sp, lineHeight = 21.sp,
                    modifier = Modifier.padding(top = 8.dp, bottom = 20.dp),
                )
                GlassButton("添加 RSS / Atom", Modifier.fillMaxWidth(), icon = Icons.Outlined.Add, onClick = onAdd)
                Spacer(Modifier.height(10.dp))
                GlassButton("导入 OPML", Modifier.fillMaxWidth(), tone = ButtonTone.Tinted, icon = Icons.Outlined.NoteAdd, onClick = onImport)
                Spacer(Modifier.height(10.dp))
                GlassButton("从插件导入", Modifier.fillMaxWidth(), tone = ButtonTone.Glass, icon = Icons.Outlined.Extension, onClick = onPlugins)
            }
        }
    }
}
