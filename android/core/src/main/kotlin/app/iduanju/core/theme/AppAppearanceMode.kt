package app.iduanju.core.theme

/**
 * 外观三档（U18，对标 iOS `AppAppearanceMode`，STV/Views/Theme.swift）。
 *
 * - `SYSTEM`：跟随系统（默认，与旧行为一致）。
 * - `LIGHT`：浅色；`DARK`：深色。
 * - 播放器、TV 端等强制深色的子树各自包了 `IdjTheme(dark = true)`，不受这里影响；
 *   只有 MainActivity 的根主题跟这档走。
 *
 * 纯模型，无 Android 框架依赖，可 JVM 单测。
 */
enum class AppAppearanceMode(val raw: String, val title: String) {
    SYSTEM("system", "跟随系统"),
    LIGHT("light", "浅色"),
    DARK("dark", "深色");

    /** 当前是否深色：跟随系统时取系统值。 */
    fun isDark(systemDark: Boolean): Boolean = when (this) {
        SYSTEM -> systemDark
        LIGHT -> false
        DARK -> true
    }

    companion object {
        /** 与 iOS `AppThemeStore.appearanceKey` 相同的持久化键。 */
        const val KEY = "stv.theme.appearance"

        /** 非法 / 缺失存值回落跟随系统。 */
        fun fromRaw(raw: String?): AppAppearanceMode =
            entries.firstOrNull { it.raw == raw } ?: SYSTEM
    }
}
