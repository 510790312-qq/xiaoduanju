package app.iduanju.ui.tool

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.iduanju.core.tool.ToolComponent
import app.iduanju.ui.components.dsCard
import app.iduanju.ui.theme.IdjThemeColors
import org.json.JSONArray

@Composable
internal fun ToolResult(component: ToolComponent) {
    val c = IdjThemeColors
    when (component.type) {
        "code", "json", "diff" -> SelectionContainer(Modifier.fillMaxWidth().dsCard(16.dp)) {
            Text(component.text, color = c.text, fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 20.sp, modifier = Modifier.padding(14.dp).testTag("tool_result"))
        }
        "card" -> SelectionContainer(Modifier.fillMaxWidth()) {
            Text(component.text, color = c.text, fontSize = 16.sp, lineHeight = 24.sp, modifier = Modifier.testTag("tool_result"))
        }
        "table" -> Column(Modifier.fillMaxWidth().dsCard(16.dp).testTag("tool_result").padding(12.dp)) {
            val rows = component.props.optJSONArray("rows") ?: JSONArray()
            (0 until minOf(rows.length(), 500)).forEach { rowIndex ->
                val row = rows.opt(rowIndex)
                val cells = row as? JSONArray
                Row(Modifier.fillMaxWidth()) {
                    if (cells != null) for (index in 0 until minOf(cells.length(), 20)) {
                        Text(cells.opt(index)?.toString().orEmpty(), Modifier.weight(1f), color = c.text, fontSize = 13.sp)
                    } else Text(row?.toString().orEmpty(), color = c.text)
                }
            }
        }
        "chart" -> {
            val data = component.props.optJSONArray("data") ?: JSONArray()
            val values = (0 until minOf(data.length(), 100)).map { (data.opt(it) as? Number)?.toFloat() ?: 0f }
            val max = values.maxOrNull()?.takeIf { it > 0f } ?: 1f
            Canvas(Modifier.fillMaxWidth().height(180.dp).testTag("tool_result")) {
                if (values.isNotEmpty()) values.forEachIndexed { index, value ->
                    val width = size.width / values.size
                    val height = size.height * (value / max).coerceIn(0f, 1f)
                    drawRect(c.accent, Offset(index * width + width * .15f, size.height - height), androidx.compose.ui.geometry.Size(width * .7f, height))
                }
            }
        }
        else -> Text(component.text, color = c.text, fontSize = 16.sp, lineHeight = 24.sp, modifier = Modifier.testTag("tool_result"))
    }
}
