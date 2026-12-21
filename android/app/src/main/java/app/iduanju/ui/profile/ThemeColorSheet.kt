package app.iduanju.ui.profile

import app.iduanju.ui.components.gradientBorderBrush

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.iduanju.ui.components.ButtonSize
import app.iduanju.ui.components.ButtonTone
import app.iduanju.ui.components.GlassBottomSheet
import app.iduanju.ui.components.GlassButton
import app.iduanju.ui.components.GlassTextField
import app.iduanju.ui.theme.IdjThemeColors
import app.iduanju.ui.theme.ThemeAccent
import app.iduanju.ui.theme.ThemeHsv
import app.iduanju.ui.theme.ThemePref
import app.iduanju.ui.theme.colorToHsv
import app.iduanju.ui.theme.formatThemeColor
import app.iduanju.ui.theme.hsvToColor
import app.iduanju.ui.theme.onAccentFor
import app.iduanju.ui.theme.parseThemeColor
import app.iduanju.ui.theme.quantizeThemeColor

/**
 * 主题颜色弹窗（我的 → 外观 点「主题颜色」一行唤出）：预置颜色 / 自定义色值 / 调色板。
 *
 * 选色即时生效并落盘（ThemePref 是 snapshot state，弹窗和后面的页面一起变色就是预览），
 * 所以只有「完成」，不做假取消。色值输入要点「应用」或键盘完成才生效，非法只提示、不动主题。
 * 自定义色存原色；太暗/太亮时生效色由 deriveCustomAccent 挪到可读对比度，弹窗里写明。
 */
@Composable
internal fun ThemeColorSheet(onDismiss: () -> Unit) {
    val c = IdjThemeColors
    val initial = remember { ThemePref.custom ?: ThemePref.accent.accent(c.dark) }
    var hsv by remember { mutableStateOf(colorToHsv(initial)) }
    var hexText by remember { mutableStateOf(formatThemeColor(initial)) }
    var hexError by remember { mutableStateOf<String?>(null) }

    fun pickCustom(color: Color) {
        ThemePref.updateCustom(color)
        hexText = formatThemeColor(quantizeThemeColor(color))
        hexError = null
    }
    fun applyHex() {
        val parsed = parseThemeColor(hexText)
        if (parsed == null) {
            hexError = "色值认不出，试试 #C8F542、#F80 或 C8F542"
        } else {
            hsv = colorToHsv(parsed)
            pickCustom(parsed)
        }
    }

    GlassBottomSheet(onDismissRequest = onDismiss, title = "主题颜色", doneText = "完成", scroll = true) {
        Column(Modifier.fillMaxWidth().padding(bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            // 当前生效色一行：色块就是页面上真正用的 accent（自定义色钳制后的样子）。
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(34.dp).clip(CircleShape).background(c.accent).border(1.dp, gradientBorderBrush(c.glassBorder), CircleShape))
                Column(Modifier.weight(1f)) {
                    Text(ThemePref.custom?.let { "自定义 ${formatThemeColor(it)}" } ?: ThemePref.accent.label,
                        color = c.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text("选色立即生效；太暗或太亮的自定义色会自动调整明度，保证文字读得清",
                        color = c.secondary, fontSize = 12.sp, lineHeight = 16.sp)
                }
            }

            Text("预置颜色", color = c.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            ThemeAccent.entries.chunked(4).forEach { row ->
                Row(Modifier.fillMaxWidth()) {
                    row.forEach { preset ->
                        val on = ThemePref.custom == null && ThemePref.accent == preset
                        val swatch = preset.accent(c.dark)
                        Column(
                            Modifier.weight(1f)
                                .testTag("profile.theme.accent.${preset.name}")
                                .semantics { contentDescription = "主题颜色 ${preset.label}"; selected = on }
                                .clickable {
                                    ThemePref.updateAccent(preset)
                                    hsv = colorToHsv(swatch)
                                    hexText = formatThemeColor(swatch)
                                    hexError = null
                                }
                                .padding(vertical = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(
                                Modifier.size(40.dp).clip(CircleShape).background(swatch)
                                    .then(if (on) Modifier.border(2.5.dp, gradientBorderBrush(c.text), CircleShape)
                                        else Modifier.border(1.dp, gradientBorderBrush(c.glassBorder), CircleShape)),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (on) Icon(Icons.Filled.Check, null, tint = onAccentFor(swatch), modifier = Modifier.size(20.dp))
                            }
                            Text(preset.label, color = if (on) c.text else c.secondary, fontSize = 11.5.sp,
                                fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1)
                        }
                    }
                }
            }

            Text("自定义色值", color = c.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    GlassTextField(
                        value = hexText,
                        onValueChange = { hexText = it; hexError = null },
                        modifier = Modifier.weight(1f),
                        placeholder = "#C8F542",
                        clearable = false,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Characters,
                            autoCorrectEnabled = false,
                            imeAction = ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(onDone = { applyHex() }),
                        fieldModifier = Modifier.testTag("profile.theme.hex"),
                    )
                    GlassButton("应用", tone = ButtonTone.Tinted, modifier = Modifier.testTag("profile.theme.hex.apply")) { applyHex() }
                }
                if (hexError != null) Text(hexError!!, color = c.danger, fontSize = 12.sp, modifier = Modifier.padding(start = 4.dp))
            }

            Text("调色板", color = c.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            SaturationValuePad(hsv) { s, v ->
                hsv = hsv.copy(saturation = s, value = v)
                pickCustom(hsvToColor(hsv))
            }
            HueBar(hsv.hue) { h ->
                hsv = hsv.copy(hue = h)
                pickCustom(hsvToColor(hsv))
            }

            if (!ThemePref.isDefault) {
                GlassButton("恢复默认（荧光绿 + 72% 透明度）", tone = ButtonTone.Glass, size = ButtonSize.Small,
                    modifier = Modifier.align(Alignment.CenterHorizontally).testTag("profile.theme.reset")) {
                    ThemePref.reset()
                    val def = ThemeAccent.DEFAULT.accent(c.dark)
                    hsv = colorToHsv(def)
                    hexText = formatThemeColor(def)
                    hexError = null
                }
            }
        }
    }
}

/** 按下即取色、拖动跟手；落点消费掉，弹窗的纵向滚动抢不走调色板里的拖动。 */
private fun Modifier.pickDrag(onPick: (Offset, androidx.compose.ui.unit.IntSize) -> Unit): Modifier =
    pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            onPick(down.position, size)
            drag(down.id) { change ->
                change.consume()
                onPick(change.position, size)
            }
        }
    }

/** HSV 饱和度（横）× 明度（纵）方块：白→纯色横渐变叠透明→黑纵渐变，白圈光标带暗描边，深浅色都看得见。 */
@Composable
private fun SaturationValuePad(hsv: ThemeHsv, onPick: (Float, Float) -> Unit) {
    val pick by rememberUpdatedState(onPick)
    val shape = RoundedCornerShape(16.dp)
    Canvas(
        Modifier.fillMaxWidth().height(168.dp).clip(shape)
            .semantics { contentDescription = "调色板饱和度与明度" }
            .testTag("profile.theme.palette")
            .pickDrag { pos, size ->
                pick(
                    (pos.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f),
                    (1f - pos.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f),
                )
            },
    ) {
        val pure = hsvToColor(ThemeHsv(hsv.hue, 1f, 1f))
        drawRect(Brush.horizontalGradient(listOf(Color.White, pure), startX = 0f, endX = size.width))
        drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black), startY = 0f, endY = size.height))
        val at = Offset(hsv.saturation * size.width, (1f - hsv.value) * size.height)
        drawCircle(Color.Black.copy(alpha = 0.45f), 11.dp.toPx(), at, style = Stroke(3.dp.toPx()))
        drawCircle(Color.White, 11.dp.toPx(), at, style = Stroke(2.dp.toPx()))
    }
}

/** 色相条：0..360 全色相横渐变，光标同调色板。 */
@Composable
private fun HueBar(hue: Float, onPick: (Float) -> Unit) {
    val pick by rememberUpdatedState(onPick)
    Canvas(
        Modifier.fillMaxWidth().height(30.dp).clip(CircleShape)
            .semantics { contentDescription = "调色板色相" }
            .testTag("profile.theme.hue")
            .pickDrag { pos, size -> pick((pos.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f) * 360f) },
    ) {
        drawRect(
            Brush.horizontalGradient(
                (0..12).map { hsvToColor(ThemeHsv(it * 30f, 1f, 1f)) },
                startX = 0f, endX = size.width,
            ),
        )
        val at = Offset((hue / 360f).coerceIn(0f, 1f) * size.width, size.height / 2f)
        drawCircle(Color.Black.copy(alpha = 0.45f), 10.dp.toPx(), at, style = Stroke(3.dp.toPx()))
        drawCircle(Color.White, 10.dp.toPx(), at, style = Stroke(2.dp.toPx()))
    }
}
