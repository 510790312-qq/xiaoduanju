package app.iduanju.core.tool

import org.json.JSONArray
import org.json.JSONObject

enum class ToolMode(val wire: String) {
    RECIPE("recipe"), NATIVE("native"), WEB("web");
    companion object { fun parse(value: String) = entries.firstOrNull { it.wire == value.lowercase() } }
}

enum class ToolPermission(val wire: String) {
    WEB("web"), WEB_NETWORK("webNetwork"), STREAMS("streams"), FILES("files"), DOWNLOADS("downloads")
}

data class ToolCategory(val id: String, val name: String, val icon: String = "")

data class ToolDescriptor(
    val id: String,
    val name: String,
    val description: String = "",
    val category: String = "",
    val mode: ToolMode,
    val recipe: JSONObject? = null,
    val initialPage: String = "",
    val icon: String = "",
    val tags: List<String> = emptyList(),
    val homepage: String = "",
    val keywords: List<String> = emptyList(),
    val featured: Boolean = false,
    val requiredCapabilities: List<String> = emptyList(),
    val requiredComponents: List<String> = emptyList(),
    val modeRaw: String = mode.wire,
)

data class ToolCatalog(val tools: List<ToolDescriptor>, val categories: List<ToolCategory> = emptyList()) {
    companion object {
        fun parse(raw: JSONObject): ToolCatalog {
            val categories = objects(raw.optJSONArray("categories"), 100).mapNotNull { row ->
                val id = row.optString("id").trim().take(200)
                val name = row.optString("name").trim().take(200)
                if (id.isEmpty() || name.isEmpty()) null else ToolCategory(id, name, row.optString("icon").take(100))
            }
            val tools = objects(raw.optJSONArray("tools"), 500).map { row ->
                val modeRaw = row.optString("mode", "recipe").trim().lowercase().take(20)
                ToolDescriptor(
                    id = row.optString("id").trim().take(200),
                    name = row.optString("name").trim().take(200),
                    description = row.optString("description").trim().take(12000),
                    category = row.optString("category").trim().take(200),
                    mode = ToolMode.parse(modeRaw) ?: ToolMode.RECIPE,
                    recipe = row.optJSONObject("recipe"),
                    initialPage = row.optString("initialPage").trim().take(200),
                    icon = row.optString("icon").take(200),
                    tags = strings(row.optJSONArray("tags")),
                    homepage = row.optString("homepage").trim().take(4000),
                    keywords = strings(row.optJSONArray("keywords")),
                    featured = row.optBoolean("featured", false),
                    requiredCapabilities = strings(row.optJSONArray("requiredCapabilities")),
                    requiredComponents = strings(row.optJSONArray("requiredComponents")),
                    modeRaw = modeRaw,
                )
            }
            return ToolCatalog(tools, categories)
        }

        private fun objects(array: JSONArray?, limit: Int): List<JSONObject> =
            (0 until minOf(array?.length() ?: 0, limit)).mapNotNull { array?.optJSONObject(it) }

        private fun strings(array: JSONArray?): List<String> =
            (0 until minOf(array?.length() ?: 0, 100)).map { array?.optString(it)?.trim()?.take(200).orEmpty() }.filter { it.isNotEmpty() }
    }
}
