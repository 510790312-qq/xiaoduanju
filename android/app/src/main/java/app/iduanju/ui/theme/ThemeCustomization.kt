package app.iduanju.ui.theme

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 我的 → 外观 的主题定制：主题颜色（预设 accent）+ 全局透明度。
 *
 * 每个预设给深/浅两套 accent（深色亮饱和、浅色压暗），都是按对比度挑过的：
 * accent 对页面背景 ≥ 4.9:1、[onAccentFor] 选出的字色对 accent ≥ 5.3:1（单测守着）。
 * [DEFAULT] 就是出厂荧光绿，选中它时 accent 相关 token 原样保留出厂值，不走派生。
 */
enum class ThemeAccent(val label: String, val darkAccent: Color, val lightAccent: Color) {
    DEFAULT("荧光绿", Color(0xFFC8F542), Color(0xFF4F6B00)),
    TEAL("青碧", Color(0xFF3FE0C5), Color(0xFF006B5E)),
    BLUE("蔚蓝", Color(0xFF5EB1FF), Color(0xFF0B5CAD)),
    VIOLET("紫罗兰", Color(0xFFB79CFF), Color(0xFF5B3DF0)),
    PINK("玫红", Color(0xFFFF7AB8), Color(0xFFC2185B)),
    CORAL("珊瑚橙", Color(0xFFFF9A62), Color(0xFFB34A00)),
    AMBER("琥珀金", Color(0xFFFFC94D), Color(0xFF8A5A00)),
    GRAPHITE("石墨", Color(0xFFE8E8EC), Color(0xFF3A3A40)),
    ;

    fun accent(dark: Boolean): Color = if (dark) darkAccent else lightAccent

    companion object {
        /** 存档里不认识的名字（旧版本 / 手改备份）一律回默认，绝不崩。 */
        fun fromName(name: String?): ThemeAccent = entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}

/**
 * 我的 → 外观 的模式切换：只有浅色 / 深色两档。
 * 未手动选过（存档无值）时不落档、跟随系统，选中态按系统当前模式显示；
 * 手动选过后以手动为准，系统深浅变化不再影响。
 */
enum class ThemeMode(val label: String, val dark: Boolean) {
    LIGHT("浅色模式", false),
    DARK("深色模式", true),
    ;

    companion object {
        /** 存档里不认识的名字（旧版本 / 手改备份）回 null = 跟随系统，绝不崩。 */
        fun fromNameOrNull(name: String?): ThemeMode? = entries.firstOrNull { it.name == name }
    }
}

/** 生效的深浅：手动档优先，未选过跟随系统。 */
internal fun resolveDark(mode: ThemeMode?, systemDark: Boolean): Boolean = mode?.dark ?: systemDark

/** 出厂透明度：沿用旧「液态玻璃通透度」的 72%，所有表面的透明度映射都锚定在这一点上。 */
const val THEME_TRANSPARENCY_DEFAULT = 0.72f

/**
 * 透明度入参归一：钳到 0..1 并量化到整百分点（滑杆显示的就是百分比，
 * 量化后拖动时最多 101 档重组，不会每个触摸事件都刷一遍全树）。NaN 回默认。
 */
internal fun normalizeTransparency(v: Float): Float =
    if (v.isNaN()) THEME_TRANSPARENCY_DEFAULT else (v.coerceIn(0f, 1f) * 100f).roundToInt() / 100f

/**
 * 一个表面 token 的不透明度随透明度 [t] 怎么走：分段线性，[t]=0 给 [opaque]（最实）、
 * [t]=[THEME_TRANSPARENCY_DEFAULT] 恰好给 [base]（出厂观感一点不变）、[t]=1 给 [clear]（最透）。
 * [opaque]/[clear] 由调用方按表面给死上下限，所以滑杆拉满也到不了全透明、拉空也不会糊成实心块之外。
 */
fun transparencyAlpha(base: Float, opaque: Float, clear: Float, t: Float): Float {
    val x = if (t.isNaN()) THEME_TRANSPARENCY_DEFAULT else t.coerceIn(0f, 1f)
    val a = if (x <= THEME_TRANSPARENCY_DEFAULT) {
        opaque + (base - opaque) * (x / THEME_TRANSPARENCY_DEFAULT)
    } else {
        base + (clear - base) * ((x - THEME_TRANSPARENCY_DEFAULT) / (1f - THEME_TRANSPARENCY_DEFAULT))
    }
    return a.coerceIn(0f, 1f)
}

/** WCAG 对比度（1..21）。 */
internal fun contrastRatio(a: Color, b: Color): Float {
    val (hi, lo) = if (a.luminance() >= b.luminance()) a.luminance() to b.luminance() else b.luminance() to a.luminance()
    return (hi + 0.05f) / (lo + 0.05f)
}

private val AccentInk = Color(0xFF0A0A0C)

/** accent 上的字色：近黑 / 白 谁对比度高用谁，不按深浅色写死。 */
internal fun onAccentFor(accent: Color): Color =
    if (contrastRatio(accent, AccentInk) >= contrastRatio(accent, Color.White)) AccentInk else Color.White

/** sRGB 线性插值（[f]=0 是 [a]，1 是 [b]），只混 RGB，alpha 取 [a] 的。 */
internal fun mixColor(a: Color, b: Color, f: Float): Color {
    val k = f.coerceIn(0f, 1f)
    return Color(
        red = a.red + (b.red - a.red) * k,
        green = a.green + (b.green - a.green) * k,
        blue = a.blue + (b.blue - a.blue) * k,
        alpha = a.alpha,
    )
}

/**
 * 解析用户输入的色值：`#RRGGBB` / `RRGGBB` / `#RGB` 缩写 / Android 的 `#AARRGGBB`
 * （alpha 丢掉，主题色永远不透明），大小写和首尾空格不限。认不出一律 null，调用方提示且不改主题。
 */
internal fun parseThemeColor(text: String): Color? {
    val hex = text.trim().removePrefix("#")
    if (hex.isEmpty() || hex.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) return null
    val rgb = when (hex.length) {
        3 -> hex.map { "$it$it" }.joinToString("")
        6 -> hex
        8 -> hex.substring(2)
        else -> return null
    }
    val v = rgb.toIntOrNull(16) ?: return null
    return Color(red = (v shr 16) and 0xFF, green = (v shr 8) and 0xFF, blue = v and 0xFF)
}

/** `#RRGGBB`（大写），存档和界面显示共用这一种写法。 */
internal fun formatThemeColor(color: Color): String =
    "#%02X%02X%02X".format(
        (color.red * 255f).roundToInt().coerceIn(0, 255),
        (color.green * 255f).roundToInt().coerceIn(0, 255),
        (color.blue * 255f).roundToInt().coerceIn(0, 255),
    )

/** 量化到 8 位通道：调色板拖出来的浮点色和存档里的 `#RRGGBB` 完全对上，重启不变色。 */
internal fun quantizeThemeColor(color: Color): Color = parseThemeColor(formatThemeColor(color)) ?: color.copy(alpha = 1f)

/** 调色板用的 HSV（hue 0..360，saturation/value 0..1）；手写换算，不碰 android.graphics，单测能跑。 */
internal data class ThemeHsv(val hue: Float, val saturation: Float, val value: Float)

internal fun colorToHsv(color: Color): ThemeHsv {
    val r = color.red; val g = color.green; val b = color.blue
    val max = maxOf(r, g, b); val min = minOf(r, g, b); val d = max - min
    val hue = when {
        d == 0f -> 0f
        max == r -> 60f * (((g - b) / d) % 6f)
        max == g -> 60f * ((b - r) / d + 2f)
        else -> 60f * ((r - g) / d + 4f)
    }
    return ThemeHsv(
        hue = (hue + 360f) % 360f,
        saturation = if (max == 0f) 0f else d / max,
        value = max,
    )
}

internal fun hsvToColor(hsv: ThemeHsv): Color {
    val h = ((hsv.hue % 360f) + 360f) % 360f
    val s = hsv.saturation.coerceIn(0f, 1f)
    val v = hsv.value.coerceIn(0f, 1f)
    val c = v * s
    val x = c * (1f - abs((h / 60f) % 2f - 1f))
    val m = v - c
    val (r, g, b) = when {
        h < 60f -> Triple(c, x, 0f)
        h < 120f -> Triple(x, c, 0f)
        h < 180f -> Triple(0f, c, x)
        h < 240f -> Triple(0f, x, c)
        h < 300f -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    return Color(red = r + m, green = g + m, blue = b + m)
}

/**
 * 自定义色在 [base]（深/浅）下真正生效的 accent。
 *
 * 对比度够（对页面背景 ≥ 4.5:1，和预设同一条线）就原色生效，一点不动；太暗（深色模式）/
 * 太亮（浅色模式）才沿白/黑方向挪到刚好够 4.5:1 为止（二分找最小挪动量，色相基本不跑）。
 * 纯蓝 #0000FF 这类明度拉满也不够亮的色靠混白解决，只调 HSV 的 value 是救不回来的。
 * 中明度色还有一个坑：近黑/白两种字色都只有约 4.45:1，所以第二步再挪一丁点，
 * 让 [onAccentFor] 挑出的字色也够 4.5:1（单测全色相扫过）。存档里存的始终是原色。
 */
internal fun deriveCustomAccent(custom: Color, base: IdjColors): Color {
    val target = if (base.dark) Color.White else Color.Black
    fun nudge(from: Color, ok: (Color) -> Boolean): Color {
        if (ok(from)) return from
        var lo = 0f; var hi = 1f
        repeat(24) {
            val mid = (lo + hi) / 2f
            if (ok(mixColor(from, target, mid))) hi = mid else lo = mid
        }
        return mixColor(from, target, hi)
    }
    val onPage = nudge(custom.copy(alpha = 1f)) { contrastRatio(it, base.bg) >= 4.5f }
    return nudge(onPage) { contrastRatio(onAccentFor(it), it) >= 4.5f }
}

/**
 * 把 [accent] 预设 + [transparency] 套到出厂 [base]（Dark/Light）上。
 *
 * 换色不只换 accent：accentSoft/accentLine 换色相保留出厂 alpha，onAccent 按对比度选，
 * 环境光晕 ambientWarm/ambientCool 用 accent 的同色相深浅档（保留出厂每档 alpha，强度不变）。
 * accentWarm/warmSoft 是警告/评分语义色，danger/favorite/ok/金银铜同理，都不动。
 * Material primary 在 IdjTheme 里直接取 accent，自动跟随。
 *
 * 透明度只动「面」：card/glass/bar/pin/rail。bg/surface/sheet/text 与边框不动——
 * 页面底和文字永远实，边框留着所以卡片拉到最透也还有轮廓。玻璃面本体（底部导航/搜索栏/
 * 弹窗/胶囊）在 components 里用同一个 [transparencyAlpha] 跟随。
 */
internal fun themedColors(base: IdjColors, accent: ThemeAccent, transparency: Float): IdjColors =
    themedColors(base, accent, null, transparency)

/** [custom] 非空时它就是主题色（经 [deriveCustomAccent] 钳制），预设只作回退；派生 token 的路和预设完全同一条。 */
internal fun themedColors(base: IdjColors, accent: ThemeAccent, custom: Color?, transparency: Float): IdjColors {
    val t = normalizeTransparency(transparency)
    val surfaces = base.copy(
        card = base.card.copy(alpha = if (base.dark) transparencyAlpha(base.card.alpha, 0.15f, 0.018f, t)
            else transparencyAlpha(base.card.alpha, 1f, 0.42f, t)),
        glass = base.glass.copy(alpha = if (base.dark) transparencyAlpha(base.glass.alpha, 0.18f, 0.03f, t)
            else transparencyAlpha(base.glass.alpha, 0.14f, 0.02f, t)),
        bar = base.bar.copy(alpha = if (base.dark) transparencyAlpha(base.bar.alpha, 0.96f, 0.52f, t)
            else transparencyAlpha(base.bar.alpha, 0.97f, 0.58f, t)),
        pin = base.pin.copy(alpha = if (base.dark) transparencyAlpha(base.pin.alpha, 0.97f, 0.58f, t)
            else transparencyAlpha(base.pin.alpha, 0.97f, 0.60f, t)),
        rail = base.rail.copy(alpha = if (base.dark) transparencyAlpha(base.rail.alpha, 0.10f, 0.015f, t)
            else transparencyAlpha(base.rail.alpha, 0.09f, 0.012f, t)),
    )
    if (custom == null && accent == ThemeAccent.DEFAULT) return surfaces
    val a = custom?.let { deriveCustomAccent(it, base) } ?: accent.accent(base.dark)
    val warm = base.ambientWarm
    val cool = base.ambientCool
    return surfaces.copy(
        accent = a,
        accentSoft = a.copy(alpha = base.accentSoft.alpha),
        accentLine = a.copy(alpha = base.accentLine.alpha),
        onAccent = onAccentFor(a),
        ambientWarm = listOf(
            a.copy(alpha = warm[0].alpha),
            (if (base.dark) mixColor(a, Color.Black, 0.5f) else mixColor(a, Color.White, 0.35f)).copy(alpha = warm[1].alpha),
        ),
        ambientCool = if (base.dark) listOf(
            mixColor(a, Color.Black, 0.2f).copy(alpha = cool[0].alpha),
            mixColor(a, Color.Black, 0.65f).copy(alpha = cool[1].alpha),
        ) else listOf(
            a.copy(alpha = cool[0].alpha),
            a.copy(alpha = cool[1].alpha),
        ),
    )
}

/**
 * 主题颜色 + 透明度的响应式持久化状态（SharedPreferences "idj"，和玻璃质感同文件，
 * 备份/还原整份带走）。IdjTheme 和各玻璃面直接读这里的 snapshot state，改了立即重组。
 *
 * 透明度复用旧键 `ui.glass.strength`：它本来就是用户调过的「通透度」，升级成全局透明度后
 * 老用户的值原地生效，不出现两个滑杆。GlassStylePref.strength 委托到这里。
 */
object ThemePref {
    private const val PREFS = "idj"
    private const val KEY_ACCENT = "ui.theme.accent"
    // 自定义原色 "#RRGGBB"；和预设同在 "idj" 文件里，备份整份带走（shouldBackupPrefKey 只挡凭据/本机键）。
    private const val KEY_CUSTOM = "ui.theme.custom"
    // 手动模式档位名；无值 = 从未手动选过、跟随系统。同在 "idj" 文件，备份整份带走。
    private const val KEY_MODE = "ui.theme.mode"
    private const val KEY_TRANSPARENCY = "ui.glass.strength"
    private val prefs by lazy {
        runCatching { app.iduanju.IdjApp.instance.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE) }.getOrNull()
    }

    var accent: ThemeAccent by mutableStateOf(ThemeAccent.fromName(prefs?.getString(KEY_ACCENT, null)))
        private set

    /** 手动模式；null = 未选过、跟随系统。IdjTheme 读它决定深浅，改了立即重组全 App。 */
    var mode: ThemeMode? by mutableStateOf(ThemeMode.fromNameOrNull(prefs?.getString(KEY_MODE, null)))
        private set

    fun updateMode(newMode: ThemeMode) {
        if (mode == newMode) return
        mode = newMode
        prefs?.edit()?.putString(KEY_MODE, newMode.name)?.apply()
    }

    /** 用户选的自定义原色（未钳制）；非空时压过预设，深浅生效色见 [effectiveAccent]。存档坏值解析不出就是 null。 */
    var custom: Color? by mutableStateOf(prefs?.getString(KEY_CUSTOM, null)?.let(::parseThemeColor))
        private set

    /** 当前深/浅下真正生效的 accent（音乐页等不走 IdjColors 的地方也用这个，别再直读预设）。 */
    fun effectiveAccent(dark: Boolean): Color =
        custom?.let { deriveCustomAccent(it, if (dark) Dark else Light) } ?: accent.accent(dark)

    /** 0 = 最实，1 = 最透；各表面自己的上下限见 [transparencyAlpha] 的调用处。 */
    var transparency: Float by mutableFloatStateOf(
        normalizeTransparency(prefs?.getFloat(KEY_TRANSPARENCY, THEME_TRANSPARENCY_DEFAULT) ?: THEME_TRANSPARENCY_DEFAULT),
    )
        private set

    fun updateAccent(newAccent: ThemeAccent) {
        if (accent == newAccent && custom == null) return
        accent = newAccent
        custom = null
        prefs?.edit()?.putString(KEY_ACCENT, newAccent.name)?.remove(KEY_CUSTOM)?.apply()
    }

    /** 自定义色立即生效并存原色；预设键原地留着，旧版本/手改备份读不懂自定义时还有预设可回。 */
    fun updateCustom(color: Color) {
        val c = quantizeThemeColor(color)
        if (custom == c) return
        custom = c
        prefs?.edit()?.putString(KEY_CUSTOM, formatThemeColor(c))?.apply()
    }

    fun updateTransparency(v: Float) {
        val c = normalizeTransparency(v)
        if (transparency == c) return
        transparency = c
        prefs?.edit()?.putFloat(KEY_TRANSPARENCY, c)?.apply()
    }

    /** 恢复默认：荧光绿 + 72% 透明度（玻璃质感是独立选择，不动）。 */
    fun reset() {
        updateAccent(ThemeAccent.DEFAULT)
        updateTransparency(THEME_TRANSPARENCY_DEFAULT)
    }

    val isDefault: Boolean get() = custom == null && accent == ThemeAccent.DEFAULT && transparency == THEME_TRANSPARENCY_DEFAULT

    /** 备份还原写完 prefs 后把内存状态拉回来，不用重启。 */
    fun reloadFromPrefs() {
        val p = prefs ?: return
        accent = ThemeAccent.fromName(p.getString(KEY_ACCENT, null))
        mode = ThemeMode.fromNameOrNull(p.getString(KEY_MODE, null))
        custom = p.getString(KEY_CUSTOM, null)?.let(::parseThemeColor)
        transparency = normalizeTransparency(p.getFloat(KEY_TRANSPARENCY, THEME_TRANSPARENCY_DEFAULT))
    }
}
