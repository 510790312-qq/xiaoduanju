package app.iduanju.ui

/**
 * 连续点击底部「我的」开关成人内容的计数器（纯逻辑，可单测）。
 *
 * 规则：含从其他页切到「我的」的那一下在内，[windowMs] 时间窗内（自第一下起算）
 * 点满 [requiredTaps] 下触发一次并清零，之后可再连点同样下数触发下一次（关回去）；
 * 超时未点满则从当前这一下重新计数；点其他底部模块由调用方 [reset] 清零。
 */
internal class ProfileTapCounter(
    private val requiredTaps: Int = 5,
    private val windowMs: Long = 3_000L,
) {
    private var count = 0
    private var firstTapAtMs = 0L

    /** 点了一下「我的」；返回 true 表示这次点满、应开关成人内容。 */
    fun onProfileTap(nowMs: Long): Boolean {
        if (count == 0 || nowMs < firstTapAtMs || nowMs - firstTapAtMs > windowMs) {
            count = 1
            firstTapAtMs = nowMs
        } else {
            count++
        }
        if (count >= requiredTaps) {
            reset()
            return true
        }
        return false
    }

    fun reset() {
        count = 0
        firstTapAtMs = 0L
    }
}
