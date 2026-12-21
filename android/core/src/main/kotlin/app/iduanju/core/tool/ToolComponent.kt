package app.iduanju.core.tool

import org.json.JSONObject

data class ToolComponent(
    val type: String,
    val id: String = "",
    val key: String = "",
    val props: JSONObject = JSONObject(),
    val children: List<ToolComponent> = emptyList(),
    val unsupported: Boolean = false,
) {
    val text: String get() = props.optString("text")
    val title: String get() = props.optString("title")

    companion object {
        fun fromJson(raw: JSONObject): ToolComponent {
            val props = JSONObject(raw.toString()).apply { remove("children") }
            return ToolComponent(
                type = raw.optString("type", "empty").trim().take(100),
                id = raw.optString("id").trim().take(200),
                key = raw.optString("key").trim().take(200),
                props = props,
            )
        }
    }
}

data class ToolEffect(val type: String, val props: JSONObject = JSONObject())
data class ToolPage(
    val title: String,
    val body: List<ToolComponent>,
    val effects: List<ToolEffect> = emptyList(),
)

class ToolException(val code: String, message: String) : Exception(message) {
    companion object {
        fun parse(message: String) = ToolException("E_PARSE", message)
        fun limit(message: String) = ToolException("E_LIMIT", message)
        fun permission(message: String) = ToolException("E_PERMISSION", message)
        fun network(message: String) = ToolException("E_NETWORK", message)
    }
}
