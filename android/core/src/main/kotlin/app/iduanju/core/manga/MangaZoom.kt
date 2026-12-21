package app.iduanju.core.manga

import kotlin.math.roundToInt

/**
 * 漫画阅读器缩放纯逻辑（U16，对标 iOS `MangaReaderView` 的缩放规则）。
 *
 * - 倍率范围 1–3×：iOS `MagnificationGesture` 里 `max(1, min(3, baseScale * $0))`。
 * - 双击在 1× 与 2× 之间切换：iOS `scale = scale > 1 ? 1 : 2`。
 * - 放大后双向滚动：iOS 垂直模式 `scale > 1.01` 时 ScrollView 开 [.vertical, .horizontal]；
 *   Android 侧用“内容宽度 = 基准宽度 × 倍率 + 横向滚动”实现同一效果。
 *
 * 纯数学，无 Android / Compose 依赖，可 JVM 单测。
 */
object MangaZoom {
    /** 最小倍率：原图。 */
    const val MIN_SCALE = 1f
    /** 最大倍率。 */
    const val MAX_SCALE = 3f
    /** 双击切换到的倍率。 */
    const val DOUBLE_TAP_SCALE = 2f
    /** 判定为“已放大”的阈值（与 iOS `scale > 1.01` 一致）。 */
    private const val ZOOMED_THRESHOLD = 1.01f

    /** 把倍率钳制到 [1, 3]。 */
    fun clamp(scale: Float): Float = scale.coerceIn(MIN_SCALE, MAX_SCALE)

    /** 是否处于放大状态（需要开双向滚动 / 禁掉翻页手势）。 */
    fun isZoomed(scale: Float): Boolean = scale > ZOOMED_THRESHOLD

    /** 捏合：当前倍率 × 手势倍率变化，再钳制。 */
    fun applyPinch(current: Float, factor: Float): Float = clamp(current * factor)

    /** 双击：已放大 → 回 1×，否则 → 2×。 */
    fun doubleTapToggle(current: Float): Float =
        if (isZoomed(current)) MIN_SCALE else DOUBLE_TAP_SCALE

    /**
     * 捏合时保持手指中心点在画面上的位置不动，算出缩放后的横向滚动偏移。
     *
     * 内容坐标里手指点的位置是 `scrollX + centroidX`；倍率从 [oldScale] 变到
     * [newScale] 后该点在新内容坐标里是原来的 `newScale / oldScale` 倍，
     * 再减回手指的屏幕横坐标就是新的滚动偏移，最后钳制到 [0, maxScrollX]。
     */
    fun keepFocalScroll(
        scrollX: Int,
        centroidX: Float,
        oldScale: Float,
        newScale: Float,
        maxScrollX: Int,
    ): Int {
        if (oldScale <= 0f || newScale <= 0f) return scrollX.coerceIn(0, maxOf(0, maxScrollX))
        val focal = scrollX + centroidX
        val target = focal * (newScale / oldScale) - centroidX
        return target.roundToInt().coerceIn(0, maxOf(0, maxScrollX))
    }
}
