package app.iduanju.ui.tool

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.iduanju.core.tool.ToolComponent
import app.iduanju.ui.components.GlassSwitch
import app.iduanju.ui.components.GlassTextButton
import app.iduanju.ui.components.GlassTextField
import app.iduanju.ui.components.pressClick
import app.iduanju.ui.theme.IdjThemeColors

@Composable
internal fun ToolInput(component: ToolComponent, value: Any?, onValue: (Any?) -> Unit) {
    val id = component.id.ifBlank { component.key }
    val props = component.props
    val label = props.optString("label").ifBlank { props.optString("title") }
    when (component.type) {
        "textField", "textarea", "number", "date" -> GlassTextField(
            value = value?.toString() ?: props.optString("value"),
            onValueChange = onValue,
            label = label,
            placeholder = props.optString("placeholder"),
            singleLine = component.type == "textField" || component.type == "number" || component.type == "date",
            supporting = props.optString("supporting").ifBlank { null },
            fieldModifier = Modifier.testTag("tool_input_$id"),
        )
        "select", "multiSelect" -> {
            var expanded by remember { mutableStateOf(false) }
            val options = props.optJSONArray("options")?.let { array ->
                (0 until array.length()).map { array.opt(it)?.toString().orEmpty() }.filter { it.isNotEmpty() }
            }.orEmpty()
            Row(Modifier.fillMaxWidth().pressClick { expanded = true }.padding(vertical = 8.dp)) {
                Text(label, Modifier.weight(1f), color = IdjThemeColors.text)
                GlassTextButton(value?.toString()?.ifBlank { "选择" } ?: "选择", onClick = { expanded = true })
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    options.forEach { option -> DropdownMenuItem(text = { Text(option) }, onClick = { onValue(option); expanded = false }) }
                }
            }
        }
        "toggle" -> Row(Modifier.fillMaxWidth().pressClick { onValue(!(value as? Boolean ?: false)) }.padding(vertical = 8.dp)) {
            Text(label, Modifier.weight(1f), color = IdjThemeColors.text)
            GlassSwitch(value as? Boolean ?: false, null)
        }
        "slider" -> Slider(
            value = (value as? Number)?.toFloat() ?: props.optDouble("value", 0.0).toFloat(),
            onValueChange = onValue,
            valueRange = props.optDouble("min", 0.0).toFloat()..props.optDouble("max", 100.0).toFloat(),
            colors = SliderDefaults.colors(thumbColor = IdjThemeColors.accent, activeTrackColor = IdjThemeColors.accent),
            modifier = Modifier.testTag("tool_input_$id"),
        )
    }
}
