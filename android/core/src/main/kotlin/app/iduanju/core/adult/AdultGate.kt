package app.iduanju.core.adult

/**
 * 成人内容开关拆分（U14，对标 iOS `SourceGate`）。
 *
 * - `master`：总开关（Android 原来的 `adultUnlocked` / `gate.adult`，18+ 确认后开启）。
 * - `channels` / `manga` / `huangguo`：三个分开关（成人 Telegram 频道 / 成人漫画源 / 黄果）。
 * - 实际是否显示 = 总开关 AND 对应分开关（与 iOS `showAdultChannels` /
 *   `showAdultManga` / `showHuangguo` 的 `unlocked && <sub>` 完全一致）。
 *
 * 纯数据模型，无 Android 框架依赖，可 JVM 单测。
 */
data class AdultGateState(
    val master: Boolean,
    val channels: Boolean,
    val manga: Boolean,
    val huangguo: Boolean,
) {
    /** 成人 Telegram 频道是否显示。 */
    val showAdultChannels: Boolean get() = master && channels
    /** 成人漫画源是否显示。 */
    val showAdultManga: Boolean get() = master && manga
    /** 黄果（视频站 / App 源 / AI 站）是否显示。 */
    val showHuangguo: Boolean get() = master && huangguo

    /** 导出为便携备份字段（U25 映射语义，见 [BackupEncoding]）。 */
    fun encodeForExport(): BackupEncoding = BackupEncoding(
        // adultUnlocked 保持 iOS 的语义：只等于黄果，不等于总开关。
        adultUnlocked = huangguo,
        adultChannels = channels,
        adultManga = manga,
        // 总开关单独存一个新键，iOS 恢复时会忽略不认识的键。
        adultMaster = master,
    )

    companion object {
        fun allOff(): AdultGateState = AdultGateState(false, false, false, false)

        /**
         * 旧数据迁移：本机只有旧总开关（`gate.adult`）时，它之前管全部成人内容，
         * 所以旧总开关开 = 三个分开关都开，旧总开关关 = 都关。
         */
        fun migrateFromLegacy(master: Boolean): AdultGateState =
            AdultGateState(master, master, master, master)

        /**
         * 从便携备份解码（U25）。三种备份要区分，因为 `adultUnlocked` 的含义不同：
         *
         * - 新版 Android 备份：`homePrefs` 里有 `adultChannels` / `adultManga` /
         *   `adultMaster`，`adultUnlocked` = 黄果。按新键原样恢复。
         * - iOS 备份：`homePrefs` 里有 `adultChannels` / `adultManga`，没有
         *   `adultMaster`，`adultUnlocked` = 黄果（iOS `AppBackup` 第 1244 行）。
         *   iOS 没有持久化的总开关概念，总开关按“任一分开关开则开”推导——
         *   iOS 上任一成人内容可见时总闸必然是开的；全关时推导为关，行为上等价。
         * - 旧版 Android 备份：只有 `adultUnlocked`，当时它是总开关。
         *   按 [migrateFromLegacy] 恢复，总开关与三分开关都等于它。
         * - 两个来源都没有（极旧备份）：不改变现有状态——调用方不要调本函数，
         *   本函数仅在至少一个来源存在时才应被调用；这里返回全关以防误用。
         */
        fun fromBackup(
            homePrefsAdultChannels: Boolean?,
            homePrefsAdultManga: Boolean?,
            homePrefsAdultMaster: Boolean?,
            adultUnlocked: Boolean?,
        ): AdultGateState {
            val hasNewKeys = homePrefsAdultChannels != null || homePrefsAdultManga != null ||
                homePrefsAdultMaster != null
            if (!hasNewKeys) {
                // 旧版 Android 备份：adultUnlocked 就是总开关。
                return migrateFromLegacy(adultUnlocked ?: false)
            }
            val hg = adultUnlocked ?: false
            val master = homePrefsAdultMaster
                ?: (homePrefsAdultChannels == true || homePrefsAdultManga == true || hg)
            return AdultGateState(
                master = master,
                channels = homePrefsAdultChannels ?: false,
                manga = homePrefsAdultManga ?: false,
                huangguo = hg,
            )
        }
    }
}

/** 便携备份里的成人开关字段。`adultUnlocked` 恒等于黄果（iOS 语义），不是总开关。 */
data class BackupEncoding(
    val adultUnlocked: Boolean,
    val adultChannels: Boolean,
    val adultManga: Boolean,
    val adultMaster: Boolean,
)
