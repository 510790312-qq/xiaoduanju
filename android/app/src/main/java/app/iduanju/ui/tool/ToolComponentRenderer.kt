package app.iduanju.ui.tool

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.iduanju.core.tool.ToolComponent
import app.iduanju.ui.components.ButtonTone
import app.iduanju.ui.components.GlassButton
import app.iduanju.ui.components.GlassTextButton
import app.iduanju.ui.components.dsCard
import app.iduanju.ui.components.pressClick
import app.iduanju.ui.theme.IdjThemeColors
import coil.compose.AsyncImage
import org.jsoup.Jsoup

@Composable
fun ToolComponentRenderer(
    component: ToolComponent,
    values: Map<String, Any?>,
    onValue: (String, Any?) -> Unit,
    onAction: (String) -> Unit,
) {
    val c = IdjThemeColors
    val props = component.props
    if (component.unsupported) {
        Column(Modifier.fillMaxWidth().dsCard(16.dp).padding(14.dp)) {
            Text("此组件暂不支持", color = c.danger, fontWeight = FontWeight.SemiBold)
            Text(props.optString("reason").ifBlank { component.text }, color = c.secondary, fontSize = 12.sp)
        }
        return
    }
    when (component.type) {
        "column", "list" -> Column(
            Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) { component.children.forEach { ToolComponentRenderer(it, values, onValue, onAction) } }
        "card" -> Column(
            Modifier.fillMaxWidth().dsCard(18.dp).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (component.title.isNotBlank()) Text(component.title, color = c.secondary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            if (component.children.isEmpty()) ToolResult(component)
            else component.children.forEach { ToolComponentRenderer(it, values, onValue, onAction) }
        }
        "row", "tabs", "pager", "grid" -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            component.children.forEach { ToolComponentRenderer(it, values, onValue, onAction) }
        }
        "text", "markdown" -> Text(component.text, color = c.text, fontSize = 16.sp, lineHeight = 24.sp)
        "heading" -> Text(props.optString("text").ifBlank { component.title }, color = c.text, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        "html" -> Text(Jsoup.parse(props.optString("html")).text(), color = c.text, fontSize = 16.sp, lineHeight = 24.sp)
        "code", "json", "table", "diff", "chart" -> Column {
            if (component.title.isNotBlank()) Text(component.title, color = c.secondary, fontSize = 13.sp, modifier = Modifier.padding(bottom = 6.dp))
            ToolResult(component)
        }
        "badge" -> Text(component.text.ifBlank { component.title }, color = c.accent, modifier = Modifier.clip(RoundedCornerShape(50)).background(c.accentSoft).padding(horizontal = 9.dp, vertical = 4.dp))
        "empty" -> Column(Modifier.fillMaxWidth().dsCard(16.dp).padding(20.dp)) {
            Text(component.title, color = c.text, fontWeight = FontWeight.SemiBold)
            Text(component.text, color = c.secondary, fontSize = 13.sp)
        }
        "progress" -> LinearProgressIndicator(
            progress = { props.optDouble("value", 0.0).toFloat().coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(), color = c.accent, trackColor = c.glass,
        )
        "textField", "textarea", "number", "select", "multiSelect", "toggle", "slider", "date" ->
            ToolInput(component, values[component.id] ?: props.opt("value")) { onValue(component.id, it) }
        "button", "refresh" -> GlassButton(
            component.title.ifBlank { "执行" }, Modifier.fillMaxWidth(),
            tone = if (component.type == "refresh") ButtonTone.Glass else ButtonTone.Primary,
            onClick = { onAction(props.optString("action").ifBlank { component.id }) },
        )
        "iconButton", "copy", "share", "download", "file" -> GlassTextButton(component.title.ifBlank { component.type }) {
            onAction(props.optString("action").ifBlank { component.type })
        }
        "link" -> {
            val context = LocalContext.current
            GlassTextButton(component.title.ifBlank { props.optString("url") }) {
                val target = props.optString("url")
                if (target.startsWith("https://") || target.startsWith("http://")) {
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(target))) }
                }
            }
        }
        "image" -> AsyncImage(
            props.optString("src").ifBlank { props.optString("url") }, props.optString("alt").ifBlank { "工具图片" },
            Modifier.fillMaxWidth().heightIn(min = 120.dp).clip(RoundedCornerShape(14.dp)).background(c.thumb), contentScale = ContentScale.FillWidth,
        )
        "audio", "video", "web" -> GlassTextButton(component.title.ifBlank { "打开内容" }) { onAction(props.optString("action").ifBlank { "open" }) }
        else -> Text(component.text.ifBlank { "不支持的组件：${component.type}" }, color = c.secondary)
    }
}
