package app.iduanju.ui.player

import app.iduanju.ui.components.gradientBorderBrush

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import app.iduanju.ui.components.GlassSlider
import app.iduanju.ui.components.OptionChip
import app.iduanju.ui.theme.IdjDarkColors

/** 字幕 / 声音翻译 panel: mode, source language, subtitle size, original line on/off. */
@Composable
internal fun TranslatePanel(translate: TranslateController) {
    PanelTitle("字幕 / 声音翻译", null)
    translate.status?.let {
        Text(it, color = IdjDarkColors.accent, fontSize = 12.sp, lineHeight = 16.sp, modifier = Modifier.padding(top = 6.dp))
    }
    Spacer(Modifier.height(10.dp))
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TranslateMode.entries.forEach { m ->
            OptionChip(m.label, translate.mode == m, onMedia = true) { translate.applyMode(m) }
        }
    }
    if (translate.downloadProgress >= 0f) {
        Spacer(Modifier.height(10.dp))
        LinearProgressIndicator(
            progress = { translate.downloadProgress.coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth().height(4.dp).clip(CircleShape),
            color = IdjDarkColors.accent,
            trackColor = Color.White.copy(0.14f),
        )
    }
    PanelLabelText("源语言")
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TranslateLang.entries.forEach { l ->
            OptionChip(l.label, translate.lang == l, onMedia = true) { translate.applyLang(l) }
        }
    }
    PanelLabelText("译文字号")
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(15f to "小", 18f to "中", 21f to "大", 24f to "特大").forEach { (sp, label) ->
            OptionChip(label, translate.fontSp == sp, onMedia = true) { translate.applyFontSp(sp) }
        }
    }
    PanelLabelText("原文")
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OptionChip("显示原文小字", translate.showOriginal, onMedia = true) { translate.applyShowOriginal(true) }
        OptionChip("只显示译文", !translate.showOriginal, onMedia = true) { translate.applyShowOriginal(false) }
    }
    PanelLabelText("译文框背景透明度 ${(translate.bgAlpha * 100).roundToInt()}%")
    GlassSlider(
        value = translate.bgAlpha,
        onValueChange = { translate.applyBgAlpha(it) },
        valueRange = 0f..0.92f,
        colors = IdjDarkColors,
        label = "译文框背景透明度",
    )
}

@Composable
private fun PanelLabelText(text: String) =
    Text(text, color = Color.White.copy(0.55f), fontSize = 12.sp, modifier = Modifier.padding(start = 2.dp, top = 14.dp, bottom = 8.dp))

/**
 * Translated subtitle over the video, above the console. Shows the Chinese line big, the
 * original small (when enabled), and a status pill while downloading / on failure.
 */
@Composable
internal fun BoxScope.TranslateOverlay(translate: TranslateController, dims: PlayerDimens) {
    if (!translate.active) return
    val hasLine = translate.translated.isNotEmpty() || translate.original.isNotEmpty()
    if (!hasLine && translate.status == null) return
    // Freely draggable subtitle box: position is stored as fractions of the free space so
    // it survives rotation/resize and stays inside the video bounds in both orientations.
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current
    val defaultBottomPx = with(density) { (if (dims.wide) 104.dp else 148.dp).toPx() }
    Box(
        Modifier.fillMaxSize().onSizeChanged { containerSize = it },
    ) {
        val freeX = (containerSize.width - boxSize.width).coerceAtLeast(0)
        val freeY = (containerSize.height - boxSize.height).coerceAtLeast(0)
        val fracX = if (translate.posX >= 0f) translate.posX else 0.5f
        val fracY = if (translate.posY >= 0f) translate.posY
            else if (freeY > 0) ((freeY - defaultBottomPx) / freeY).coerceIn(0f, 1f) else 0.85f
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .offset { IntOffset((fracX * freeX).roundToInt(), (fracY * freeY).roundToInt()) }
                .onSizeChanged { boxSize = it }
                .widthIn(max = if (dims.wide) 760.dp else 560.dp)
                .padding(horizontal = 12.dp)
                .pointerInput(freeX, freeY) {
                    detectDragGestures { change, drag ->
                        change.consume()
                        // Read live state, not the captured fractions, so consecutive
                        // drag events accumulate instead of jumping back.
                        val curX = if (translate.posX >= 0f) translate.posX else fracX
                        val curY = if (translate.posY >= 0f) translate.posY else fracY
                        val nx = if (freeX > 0) curX + drag.x / freeX else curX
                        val ny = if (freeY > 0) curY + drag.y / freeY else curY
                        translate.applyPos(nx, ny)
                    }
                },
        ) {
            if (hasLine) {
                Column(
                    Modifier.clip(RoundedCornerShape(12.dp))
                        .background(Color.Black.copy(translate.bgAlpha))
                        .border(0.5.dp, gradientBorderBrush(Color.White.copy(0.10f + translate.bgAlpha * 0.08f)), RoundedCornerShape(12.dp))
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    val main = translate.translated.ifBlank { translate.original }
                    Text(
                        main, color = Color.White, fontSize = translate.fontSp.sp,
                        lineHeight = (translate.fontSp * 1.35f).sp, fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                        style = TextStyle(shadow = Shadow(Color.Black.copy(0.9f), blurRadius = 5f)),
                    )
                    if (translate.showOriginal && translate.translated.isNotBlank() && translate.original.isNotBlank() &&
                        translate.original != translate.translated
                    ) {
                        Text(
                            translate.original, color = Color.White.copy(0.78f),
                            fontSize = (translate.fontSp * 0.72f).sp, lineHeight = (translate.fontSp * 0.95f).sp,
                            textAlign = TextAlign.Center, modifier = Modifier.padding(top = 3.dp),
                            style = TextStyle(shadow = Shadow(Color.Black.copy(0.9f), blurRadius = 4f)),
                        )
                    }
                }
            }
            translate.status?.let { status ->
                Spacer(Modifier.height(8.dp))
                Row(
                    Modifier.clip(CircleShape).background(Color(0xFF181A20).copy(0.88f))
                        .border(0.5.dp, gradientBorderBrush(Color.White.copy(0.10f)), CircleShape)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(status, color = Color.White.copy(0.88f), fontSize = 12.sp, maxLines = 2, textAlign = TextAlign.Center)
                    if (translate.downloadProgress in 0f..1f) {
                        Spacer(Modifier.width(8.dp))
                        Text("${(translate.downloadProgress * 100).toInt()}%", color = IdjDarkColors.accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}
