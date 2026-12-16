package app.iduanju.ui.tv.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import app.iduanju.ui.player.DanmakuPrefs
import app.iduanju.ui.player.PlayerSession
import app.iduanju.ui.player.speedText
import app.iduanju.ui.theme.IdjThemeColors
import app.iduanju.ui.tv.components.TvIcon
import app.iduanju.ui.tv.components.TvIconView
import app.iduanju.ui.tv.components.TvListGroup
import app.iduanju.ui.tv.components.TvListRow
import app.iduanju.ui.tv.components.TvMenuOption
import app.iduanju.ui.tv.components.TvOverlay
import app.iduanju.ui.tv.components.TvOverlayHost
import app.iduanju.ui.tv.components.TvOverlaySpec
import app.iduanju.ui.tv.components.TvOverlayVariant
import app.iduanju.ui.tv.components.TvToggleSwitch
import app.iduanju.ui.tv.detail.TvEpisodePicker
import app.iduanju.ui.tv.detail.defaultPickerState
import app.iduanju.ui.tv.detail.tvEpisodeLines
import app.iduanju.ui.tv.theme.TvDimens
import kotlin.math.abs
import kotlin.math.roundToInt

/** 原版倍速预设。 */
val PLAYER_SPEEDS = listOf(0.75f, 1f, 1.25f, 1.5f, 2f, 3f)
val TV_DANMAKU_OPACITIES = listOf(0.40f, 0.60f, 0.75f, 0.85f, 1.00f)
private const val EPISODE_PREFIX = "player-ep"

/** Open synchronously on OK; the host owns dismissal and focus restoration. */
internal class TvPlayerPanels(private val host: TvOverlayHost, private val session: PlayerSession) {
    private var layer: TvOverlay? = null
    private var danmakuLayer: TvOverlay? = null

    val isDanmakuPanelOpen: Boolean
        get() = danmakuLayer != null && host.isShowing

    private fun open(spec: TvOverlaySpec) {
        if (!host.isShowing) {
            danmakuLayer = null
            layer = host.open(spec)
        }
    }

    fun close() {
        layer?.let(host::close)
        layer = null
        danmakuLayer = null
    }

    fun episodes() {
        val detail = session.detail ?: return
        if (session.live) {
            val options = session.episodes.mapIndexed { idx, ep ->
                TvMenuOption(
                    key = "ch:$idx:${ep.vid}",
                    label = ep.title.ifBlank { "频道 ${ep.ep}" },
                    detail = ep.page?.takeIf { it.isNotBlank() },
                    isSelected = idx == session.epIndex,
                ) {
                    session.select(idx)
                }
            }.ifEmpty { return }
            open(TvOverlaySpec(
                title = "频道 · 共${options.size}个",
                subtitle = detail.title,
                variant = TvOverlayVariant.Side,
                autofocusKey = CHANNEL_MENU_FOCUS_KEY,
                animateTransitions = false,
                returnFocusKey = "player:episodes",
            ) {
                TvPlayerMenu(CHANNEL_MENU_FOCUS_KEY, options)
            })
            return
        }
        val current = session.episode?.ep ?: 0
        val lines = tvEpisodeLines(detail)
        val state = mutableStateOf(defaultPickerState(detail, current, session.line?.id))
        open(TvOverlaySpec(
            title = "选集 · 共${session.episodes.size}集", subtitle = detail.title, variant = TvOverlayVariant.Side,
            autofocusKey = "$EPISODE_PREFIX:ep:$current", animateTransitions = false,
        ) {
            TvEpisodePicker(lines, state.value, EPISODE_PREFIX, current, onChange = { state.value = it }, onPick = { line, episode ->
                close()
                session.selectTvEpisode(line.id, episode.ep)
            }, modifier = Modifier.padding(top = TvDimens.spaceMd))
        })
    }

    fun speed() {
        if (session.live) return
        val options = PLAYER_SPEEDS.map { speed ->
            TvMenuOption("speed:$speed", speedText(speed), isSelected = speed == session.speed) { session.applySpeed(speed) }
        }
        open(TvOverlaySpec(
            "倍速", "选 1.0× 即恢复原速", autofocusKey = SPEED_MENU_FOCUS_KEY,
            animateTransitions = false, returnFocusKey = "player:speed",
        ) {
            TvPlayerMenu(SPEED_MENU_FOCUS_KEY, options)
        })
    }

    fun quality() {
        open(TvOverlaySpec(
            title = if (session.live) "线路" else "画质与线路",
            subtitle = if (session.live) "切换直播信号线路" else "切换后保持集数与进度",
            autofocusKey = QUALITY_MENU_FOCUS_KEY,
            animateTransitions = false, returnFocusKey = "player:quality",
        ) {
            androidx.compose.runtime.LaunchedEffect(session.seriesId, session.episode?.ep) {
                if (session.streams.isEmpty()) session.ensureStreams()
            }
            TvPlayerMenu(QUALITY_MENU_FOCUS_KEY, qualityOptions())
        })
    }

    private fun qualityOptions(): List<TvMenuOption> {
        val qualities = session.streams.distinctBy { it.streamId }.map { s ->
            val label = if (session.live) session.liveLineName(s) else (s.quality ?: "自动")
            TvMenuOption("quality:${s.streamId}", label, detail = s.quality?.takeIf { it != label }, isSelected = s.streamId == session.stream?.streamId) {
                session.streams.firstOrNull { it.streamId == s.streamId }?.let(session::selectStream)
            }
        }
        val lines = session.lines.filter { it.episodes.isNotEmpty() }.distinctBy { it.id }.map { line ->
            val selected = line.id == session.line?.id
            TvMenuOption("line:${line.id}", line.name, detail = if (selected) "当前线路" else if (session.live) "${line.episodes.size} 个频道" else "${line.episodes.size} 集", isSelected = selected) {
                session.lines.indexOfFirst { it.id == line.id && it.episodes.isNotEmpty() }
                    .takeIf { it >= 0 }?.let(session::selectLine)
            }
        }
        return (qualities + lines).ifEmpty { listOf(TvMenuOption("quality:none", if (session.live) "默认线路" else "自动", isSelected = true) {}) }
    }

    fun danmaku(isEnabled: () -> Boolean, onToggleEnabled: () -> Unit, onToast: (String) -> Unit) {
        if (host.isShowing) return
        val opened = host.open(
            TvOverlaySpec(
                title = "弹幕设置",
                subtitle = "适配电视大屏，调节字号、流速与显示区域",
                variant = TvOverlayVariant.Side,
                autofocusKey = "tv-dm:font",
                animateTransitions = false,
                returnFocusKey = "player:danmaku-settings",
            ) {
                TvDanmakuSettingsPanel(
                    host = host,
                    enabled = isEnabled(),
                    onToggleEnabled = onToggleEnabled,
                    onToast = onToast,
                )
            },
        )
        layer = opened
        danmakuLayer = opened
    }
}

@Composable
private fun TvDanmakuSettingsPanel(
    host: TvOverlayHost,
    enabled: Boolean,
    onToggleEnabled: () -> Unit,
    onToast: (String) -> Unit,
) {
    TvListGroup(Modifier.fillMaxWidth().padding(top = TvDimens.spaceSm)) {
        TvListRow(
            key = "tv-dm:toggle",
            title = "弹幕开关",
            onClick = onToggleEnabled,
            subtitle = if (enabled) "当前已开启实时弹幕" else "当前已关闭弹幕显示",
            trailing = { TvToggleSwitch(enabled) },
        )
        TvListRow(
            key = "tv-dm:font",
            title = "弹幕字号",
            onClick = {
                host.menu(
                    title = "弹幕字号",
                    subtitle = "大屏推荐 26sp～40sp（165%～250%）",
                    options = DanmakuPrefs.TV_FONT_PRESETS.map { (label, scale) ->
                        TvMenuOption(
                            key = "dm-font:${(scale * 100f).roundToInt()}",
                            label = label,
                            detail = "${(scale * 100f).roundToInt()}%",
                            isSelected = abs(DanmakuPrefs.fontScale - scale) < 0.08f,
                        ) {
                            DanmakuPrefs.fontScale = scale
                        }
                    },
                )
            },
            subtitle = "提供小号至 40sp 巨幕多档字号",
            trailing = { TvDmValueTrailing("${DanmakuPrefs.fontPercent}% · ${DanmakuPrefs.fontSp.roundToInt()}sp") },
        )
        TvListRow(
            key = "tv-dm:speed",
            title = "弹幕速度",
            onClick = {
                host.menu(
                    title = "弹幕滚动速度",
                    subtitle = "7 档速度，从 16s 超慢到 3.8s 飞速",
                    options = DanmakuPrefs.SPEED_LABELS.indices.map { idx ->
                        TvMenuOption(
                            key = "dm-speed:$idx",
                            label = DanmakuPrefs.SPEED_LABELS[idx],
                            detail = DanmakuPrefs.SPEED_DURATION_LABELS[idx],
                            isSelected = DanmakuPrefs.speedLevel == idx,
                        ) {
                            DanmakuPrefs.speedLevel = idx
                        }
                    },
                )
            },
            subtitle = "调整弹幕横穿电视画面的时长",
            trailing = { TvDmValueTrailing("${DanmakuPrefs.speedLabel} · ${DanmakuPrefs.speedDurationLabel}") },
        )
        TvListRow(
            key = "tv-dm:area",
            title = "显示区域",
            onClick = {
                host.menu(
                    title = "弹幕显示区域",
                    subtitle = "控制弹幕最多占据画面的顶部比例",
                    options = DanmakuPrefs.AREA_LABELS.indices.map { idx ->
                        TvMenuOption(
                            key = "dm-area:$idx",
                            label = DanmakuPrefs.AREA_LABELS[idx],
                            isSelected = DanmakuPrefs.areaLevel == idx,
                        ) {
                            DanmakuPrefs.areaLevel = idx
                        }
                    },
                )
            },
            trailing = { TvDmValueTrailing(DanmakuPrefs.areaLabel) },
        )
        TvListRow(
            key = "tv-dm:opacity",
            title = "不透明度",
            onClick = {
                host.menu(
                    title = "弹幕不透明度",
                    subtitle = "调低可减少对画面的遮挡",
                    options = TV_DANMAKU_OPACITIES.map { v ->
                        val pct = (v * 100f).roundToInt()
                        TvMenuOption(
                            key = "dm-op:$pct",
                            label = "$pct%",
                            isSelected = abs(DanmakuPrefs.opacity - v) < 0.08f,
                        ) {
                            DanmakuPrefs.opacity = v
                        }
                    },
                )
            },
            trailing = { TvDmValueTrailing("${(DanmakuPrefs.opacity * 100f).roundToInt()}%") },
        )
        TvListRow(
            key = "tv-dm:subtitle",
            title = "防挡字幕",
            onClick = { DanmakuPrefs.avoidSubtitle = !DanmakuPrefs.avoidSubtitle },
            subtitle = "自动避开画面底部字幕区域",
            trailing = { TvToggleSwitch(DanmakuPrefs.avoidSubtitle) },
        )
        TvListRow(
            key = "tv-dm:reset",
            title = "恢复默认设置",
            onClick = {
                DanmakuPrefs.resetDefaults()
                onToast("弹幕设置已恢复默认")
            },
            icon = TvIcon.Restore,
        )
    }
}

@Composable
private fun TvDmValueTrailing(text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(TvDimens.spaceXs), verticalAlignment = Alignment.CenterVertically) {
        Text(text, color = IdjThemeColors.accent, fontSize = TvDimens.textMeta, maxLines = 1, overflow = TextOverflow.Ellipsis)
        TvIconView(TvIcon.ChevronRight, tint = IdjThemeColors.secondary)
    }
}
