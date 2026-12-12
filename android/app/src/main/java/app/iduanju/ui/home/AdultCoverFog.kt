package app.iduanju.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import app.iduanju.IdjApp

/**
 * 首页频道小眼睛：闭眼（默认）时成人源封面打雾，睁眼后清晰显示；普通源永不打雾。
 *
 * 成人判定按 seriesId 前缀逐条走（而不是按页面传标记），这样混合来源的路径
 * （继续观看、编辑版式 hero/榜单、频道帖子等）也不会漏：
 * - `huangguo:` 黄果整站成人源；
 * - `cms:<key>:…` 查成人 CMS 站 key 集合；
 * - `plugin:<id>:…` 查成人插件 id 集合；
 * - 其余（红果裸 id、TVBox、TG、direct 等）不是成人源。
 */
object AdultCoverFog {
    fun fogged(adultSource: Boolean, eyeOpen: Boolean): Boolean = adultSource && !eyeOpen

    fun isAdultSeries(seriesId: String, adultCmsKeys: Set<String>, adultPluginIds: Set<String>): Boolean = when {
        seriesId.startsWith("huangguo:") -> true
        seriesId.startsWith("cms:") -> seriesId.removePrefix("cms:").substringBefore(':') in adultCmsKeys
        seriesId.startsWith("plugin:") -> seriesId.removePrefix("plugin:").substringBefore(':') in adultPluginIds
        else -> false
    }

    fun foggedSeries(seriesId: String, adultCmsKeys: Set<String>, adultPluginIds: Set<String>, eyeOpen: Boolean): Boolean =
        fogged(isAdultSeries(seriesId, adultCmsKeys, adultPluginIds), eyeOpen)
}

/**
 * 当前小眼睛状态下的逐条打雾判定：`val fog = rememberAdultCoverFog(); fog(seriesId)`。
 * 读 settings.adultEyeOpen 与成人站/插件清单的 snapshot，开关眼睛或增删成人源都会重组。
 */
@Composable
fun rememberAdultCoverFog(): (String) -> Boolean {
    val app = IdjApp.instance
    val eyeOpen = app.settings.adultEyeOpen
    val adultCmsKeys = app.cms.sites.filter { it.adult }.map { it.key }.toSet()
    val adultPluginIds = app.plugins.plugins.filter { it.adult }.map { it.id }.toSet()
    return remember(eyeOpen, adultCmsKeys, adultPluginIds) {
        { seriesId: String -> AdultCoverFog.foggedSeries(seriesId, adultCmsKeys, adultPluginIds, eyeOpen) }
    }
}

/** 打雾模糊（API 31+ 生效，低版本靠 [FogVeil] 雾层降级）。 */
fun fogBlurModifier(fogged: Boolean): Modifier =
    if (fogged) Modifier.blur(16.dp, BlurredEdgeTreatment.Rectangle) else Modifier

/** 白色雾层，盖在封面图上、徽标/渐变之下；须放在封面所在的 Box 内。 */
@Composable
fun BoxScope.FogVeil(fogged: Boolean) {
    if (fogged) Box(Modifier.matchParentSize().background(Color.White.copy(alpha = 0.32f)))
}
