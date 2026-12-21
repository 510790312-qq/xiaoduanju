package app.iduanju.core.adult

/**
 * 隐藏片源锁（U15，对标 iOS `SourceGate` 的 `lockEnabled` / `unlocked`）。
 *
 * iOS 模型（`STV/Library/SourceGate.swift`）：
 * - `lockEnabled`：用户开关，持久化（`stv.sources.lock`）。
 * - `unlocked`：本次启动是否已验证过；锁关时恒为 true，锁开时冷启动为 false，
 *   切后台时重锁（`relock()`，`STVApp` 的 `didEnterBackground`）。
 * - 所有成人内容是否可见 = 开关 AND `unlocked`：`showAdult* = unlocked && <sub>`，
 *   动态插件源 `!isAdult || unlocked`。
 *
 * 纯数据模型，无 Android 框架依赖，可 JVM 单测。界面层的验证（指纹 / 面容 /
 * 锁屏密码）由调用方先做完再调这里的状态转移；本模型只管状态，不弹任何 UI。
 */
data class SourceLockState(
    /** 隐藏片源锁是否开启（持久化）。 */
    val lockEnabled: Boolean,
    /** 本次启动是否已验证通过（仅内存，冷启动时按锁的状态初始化）。 */
    val unlocked: Boolean,
) {
    /** 关锁是否需要先验证：锁开着且本次还没验证过（iOS `setLock(false)` 的分支）。 */
    val needsAuthToTurnOff: Boolean get() = lockEnabled && !unlocked

    /** 某类成人内容是否可见：对应开关开 AND 本次已验证（iOS `showAdult*` 的折法）。 */
    fun adultVisible(adultOn: Boolean): Boolean = adultOn && unlocked

    /**
     * 开关锁（对标 iOS `setLock(_:)`，调用方已先完成验证）：
     * 开锁 → `lockEnabled = true, unlocked = true`（刚验证过）；
     * 关锁 → `lockEnabled = false, unlocked = true`（锁关了就不再拦）。
     */
    fun setLock(on: Boolean): SourceLockState =
        if (on) copy(lockEnabled = true, unlocked = true)
        else copy(lockEnabled = false, unlocked = true)

    /** 验证通过（对标 iOS `unlock()` 成功时）。 */
    fun unlock(): SourceLockState = copy(unlocked = true)

    /** 重锁（对标 iOS `relock()`，切后台 / 冷启动后调用）：锁开着就回到未验证。 */
    fun relock(): SourceLockState = if (lockEnabled) copy(unlocked = false) else this

    companion object {
        /** 冷启动初始状态（iOS `init`：`unlocked = !lockEnabled`）。 */
        fun initial(lockEnabled: Boolean): SourceLockState =
            SourceLockState(lockEnabled, !lockEnabled)
    }
}
