package app.iduanju.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.iduanju.ui.theme.IdjThemeColors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** 翻页自由边在图标坐标（0..1）里的横位置：右页边 0.86 绕书脊 0.5 翻到左页边 0.14，余弦走伪 3D。 */
internal fun bookFlipEdgeX(t: Float): Float = 0.5f + 0.36f * cos(PI.toFloat() * t.coerceIn(0f, 1f))

/** 翻页中途的抬起量（0 在两端、1 在正中），页顶随之拱起，小尺寸下也看得出是页在翻不是线在挪。 */
internal fun bookFlipLift(t: Float): Float = sin(PI.toFloat() * t.coerceIn(0f, 1f))

/**
 * 小说 / 漫画的底部导航图标：和 [YMTabIcon] 同一套双遍蜡笔描边、选中缩放弹簧，
 * 只是字形是翻开的书，选中时一页从右翻到左（460ms 一次），而不是描边画入。
 *
 * 小说页内是文字行、漫画页内是分镜格，21dp 下靠线条疏密区分；翻动的那页也带着各自的内容线。
 * 未选中静态，重复点已选中的不重播（active 没变），切走再切回再翻一次；系统减弱动态时直接落位。
 * 绘制就是几条 Path，只在动画帧里走 Canvas，不碰布局。
 */
@Composable
fun YMBookTabIcon(manga: Boolean, size: Dp = 21.dp, active: Boolean = false, modifier: Modifier = Modifier) {
    val c = IdjThemeColors
    val reduceMotion = LocalReduceMotion.current
    val ink = if (active) c.accent else c.text.copy(alpha = 0.68f)
    val flip = remember { Animatable(1f) }
    var wasActive by remember { mutableStateOf(active) }
    LaunchedEffect(active, reduceMotion) {
        if (active && !wasActive && !reduceMotion) {
            flip.snapTo(0f)
            flip.animateTo(1f, tween(460, easing = FastOutSlowInEasing))
        } else if (!active || reduceMotion) {
            flip.snapTo(1f)
        }
        wasActive = active
    }
    val scale by animateFloatAsState(
        targetValue = if (active) 1.04f else 1f,
        animationSpec = spring(dampingRatio = 0.68f, stiffness = 420f),
        label = "ymBookTabScale",
    )
    Canvas(modifier.size(size).scale(scale)) {
        val s = this.size.minDimension
        fun x(v: Float) = v * s
        fun y(v: Float) = v * s
        val t = flip.value.coerceIn(0f, 1f)
        val flipping = t < 0.999f

        // 翻开的书：外轮廓（书脊顶凹下去、左右页边）+ 书脊线。
        val outline = Path().apply {
            moveTo(x(0.50f), y(0.25f))
            quadraticTo(x(0.37f), y(0.16f), x(0.13f), y(0.19f))
            lineTo(x(0.13f), y(0.80f))
            quadraticTo(x(0.37f), y(0.76f), x(0.50f), y(0.84f))
            quadraticTo(x(0.63f), y(0.76f), x(0.87f), y(0.80f))
            lineTo(x(0.87f), y(0.19f))
            quadraticTo(x(0.63f), y(0.16f), x(0.50f), y(0.25f))
            close()
        }
        val spine = Path().apply { moveTo(x(0.50f), y(0.25f)); lineTo(x(0.50f), y(0.84f)) }
        val details = if (manga) {
            // 分镜格：左两格、右上大格 + 下两小格。
            listOf(
                floatArrayOf(0.19f, 0.30f, 0.43f, 0.51f),
                floatArrayOf(0.19f, 0.56f, 0.43f, 0.72f),
                floatArrayOf(0.57f, 0.30f, 0.81f, 0.46f),
                floatArrayOf(0.57f, 0.51f, 0.68f, 0.72f),
                floatArrayOf(0.72f, 0.51f, 0.81f, 0.72f),
            ).map { r ->
                Path().apply {
                    addRect(androidx.compose.ui.geometry.Rect(x(r[0]), y(r[1]), x(r[2]), y(r[3])))
                }
            }
        } else {
            // 文字行：左右各三行，末行短一截。
            listOf(
                floatArrayOf(0.20f, 0.37f, 0.42f), floatArrayOf(0.20f, 0.49f, 0.42f), floatArrayOf(0.20f, 0.61f, 0.35f),
                floatArrayOf(0.58f, 0.37f, 0.80f), floatArrayOf(0.58f, 0.49f, 0.80f), floatArrayOf(0.58f, 0.61f, 0.73f),
            ).map { l -> Path().apply { moveTo(x(l[0]), y(l[1])); lineTo(x(l[2]), y(l[1])) } }
        }

        val lw = (if (active) 1.85.dp else 1.55.dp).toPx()
        fun stroke(w: Float) = Stroke(width = w, cap = StrokeCap.Round, join = StrokeJoin.Round)
        // 双遍蜡笔只给轮廓/书脊（和 YMTabIcon 同偏移同透明度）；页内细节单遍细线，21dp 不糊。
        translate(0.65.dp.toPx(), 0.7.dp.toPx()) {
            drawPath(outline, color = ink.copy(alpha = 0.32f), style = stroke(lw * 0.82f))
            drawPath(spine, color = ink.copy(alpha = 0.32f), style = stroke(lw * 0.82f))
        }
        drawPath(outline, color = ink, style = stroke(lw))
        drawPath(spine, color = ink, style = stroke(lw))
        // 翻页途中底下细节淡下去、落页时回来，避免三层线条打架。
        val detailAlpha = if (flipping) 1f - 0.75f * bookFlipLift(t) else 1f
        details.forEach { drawPath(it, color = ink.copy(alpha = ink.alpha * detailAlpha), style = stroke(1.1.dp.toPx())) }

        if (flipping) {
            val edge = bookFlipEdgeX(t)
            val lift = bookFlipLift(t)
            val mid = (0.5f + edge) / 2f
            val topY = 0.19f - 0.08f * lift
            val bottomY = 0.80f - 0.04f * lift
            val page = Path().apply {
                moveTo(x(0.50f), y(0.25f))
                quadraticTo(x(mid), y(0.15f - 0.06f * lift), x(edge), y(topY))
                lineTo(x(edge), y(bottomY))
                quadraticTo(x(mid), y(0.79f - 0.03f * lift), x(0.50f), y(0.84f))
                close()
            }
            drawPath(page, color = c.accent.copy(alpha = 0.18f))
            drawPath(page, color = ink, style = stroke(lw))
            // 页上的内容线跟着页宽走：页立到正中时自然收成一条线，不用特判隐藏之外的东西。
            if (abs(edge - 0.5f) > 0.05f) {
                fun at(f: Float) = 0.5f + (edge - 0.5f) * f
                val slant = 0.06f * lift
                val pageLines = if (manga) {
                    listOf(0.33f to 0.52f, 0.57f to 0.72f).map { (top, bottom) ->
                        Path().apply {
                            moveTo(x(at(0.16f)), y(top))
                            lineTo(x(at(0.84f)), y(top - slant))
                            lineTo(x(at(0.84f)), y(bottom - slant))
                            lineTo(x(at(0.16f)), y(bottom))
                            close()
                        }
                    }
                } else {
                    listOf(0.39f, 0.51f, 0.63f).map { lineY ->
                        Path().apply { moveTo(x(at(0.18f)), y(lineY)); lineTo(x(at(0.82f)), y(lineY - slant)) }
                    }
                }
                pageLines.forEach { drawPath(it, color = ink, style = stroke(1.1.dp.toPx())) }
            }
        }
    }
}
