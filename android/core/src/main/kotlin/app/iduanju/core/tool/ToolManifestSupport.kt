package app.iduanju.core.tool

import app.iduanju.core.plugin.PluginManifest
import app.iduanju.core.plugin.PluginType
import java.net.URI

object ToolManifestSupport {
    fun validate(manifest: PluginManifest, catalog: ToolCatalog): List<String> {
        val problems = ArrayList<String>()
        if (manifest.type != PluginType.tool) return problems
        if (manifest.toolApiVersion != 1) problems += "toolApiVersion 必须为 1"
        if (manifest.webNetwork && !manifest.web) problems += "webNetwork 必须同时声明 web"
        if (catalog.tools.isEmpty()) problems += "工具目录不能为空"
        if (catalog.tools.size > 500) problems += "工具目录最多 500 个"
        val ids = HashSet<String>()
        catalog.tools.forEach { tool ->
            if (!Regex("^[A-Za-z0-9._-]{1,200}$").matches(tool.id)) problems += "工具 ID 不合法：${tool.id}"
            if (!ids.add(tool.id)) problems += "工具 ID 重复：${tool.id}"
            if (tool.name.isBlank() || tool.name.length > 200) problems += "工具名称不能为空且不超过 200 字：${tool.id}"
            if (ToolMode.parse(tool.modeRaw) == null) problems += "工具模式不支持：${tool.modeRaw}"
            when (tool.mode) {
                ToolMode.RECIPE -> {
                    val request = tool.recipe?.optJSONObject("request")
                    if (request == null || request.optString("url").isBlank() || tool.recipe?.optJSONObject("output") == null) {
                        problems += "Recipe 工具缺少 request/output：${tool.id}"
                    }
                }
                ToolMode.NATIVE -> {
                    for (capability in listOf("view", "action")) {
                        if (capability !in manifest.capabilities) problems += "Native 工具必须实现 $capability：${tool.id}"
                    }
                }
                ToolMode.WEB -> {
                    if (!manifest.web) problems += "Web 工具必须声明 web 权限：${tool.id}"
                    if (!safeHttp(tool.homepage)) problems += "Web 工具 homepage 必须是 http(s)：${tool.id}"
                }
            }
        }
        return problems
    }

    private fun safeHttp(value: String): Boolean = runCatching {
        val uri = URI(value)
        (uri.scheme == "http" || uri.scheme == "https") && !uri.host.isNullOrBlank() && uri.rawUserInfo == null
    }.getOrDefault(false)
}
