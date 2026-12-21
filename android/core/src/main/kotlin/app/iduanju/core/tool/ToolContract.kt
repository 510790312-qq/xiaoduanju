package app.iduanju.core.tool

import app.iduanju.core.util.NetGuard
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.safety.Safelist
import java.net.URI
import java.util.Collections
import java.util.IdentityHashMap

object ToolContract {
    private val allowedComponents = setOf(
        "column", "row", "card", "list", "grid", "tabs", "pager",
        "text", "heading", "code", "json", "markdown", "html", "image", "table", "badge", "empty", "progress",
        "textField", "textarea", "number", "select", "multiSelect", "toggle", "slider", "date", "file",
        "button", "iconButton", "link", "copy", "share", "download", "refresh",
        "diff", "chart", "audio", "video", "web",
    )
    private val allowedEffects = setOf("toast", "copy", "share", "download", "open", "navigate", "back", "pickFile", "refresh", "close")
    private val actionPattern = Regex("^[A-Za-z][A-Za-z0-9_.-]{0,199}$")

    fun validatePage(raw: JSONObject, allowWeb: Boolean = false): ToolPage {
        val context = Context(allowWeb)
        val body = components(raw.optJSONArray("body"), context, 0)
        val effects = components(raw.optJSONArray("effects"), 100).mapNotNull { value ->
            val props = value as? JSONObject ?: return@mapNotNull null
            val type = props.optString("type").trim().take(50)
            if (type !in allowedEffects) return@mapNotNull null
            if (type in setOf("open", "download") && props.optString("url").isNotBlank() && !safeUrl(props.optString("url"))) {
                return@mapNotNull null
            }
            ToolEffect(type, sanitize(props))
        }
        return ToolPage(raw.optString("title").trim().take(2000), body, effects)
    }

    private fun components(array: JSONArray?, limit: Int): List<JSONObject> =
        (0 until minOf(array?.length() ?: 0, limit)).mapNotNull { array?.opt(it) as? JSONObject }

    private fun components(array: JSONArray?, context: Context, depth: Int): List<ToolComponent> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            val raw = array.opt(index) as? JSONObject ?: return@mapNotNull null
            component(raw, context, depth)
        }
    }

    private fun component(raw: JSONObject, context: Context, depth: Int): ToolComponent {
        if (depth > 32) throw ToolException.limit("组件树深度超过 32")
        if (++context.nodes > 2000) throw ToolException.limit("组件节点超过 2000")
        if (context.visiting.put(raw, true) != null) throw ToolException.parse("组件树存在循环引用")
        try {
            val component = ToolComponent.fromJson(raw)
            if (component.id.isNotEmpty() && (!Regex("^[A-Za-z0-9_.:-]{1,200}$").matches(component.id) || !context.ids.add(component.id))) {
                throw ToolException.parse("组件 ID 非法或重复：${component.id}")
            }
            var unsupported = component.type !in allowedComponents
            if (component.type == "web" && !context.allowWeb) unsupported = true
            val props = sanitize(component.props)
            val action = props.optString("action")
            if (action.isNotEmpty() && !actionPattern.matches(action)) unsupported = true
            for (key in listOf("url", "src", "homepage", "poster")) {
                val value = props.optString(key)
                if (value.isNotEmpty() && !safeUrl(value)) unsupported = true
            }
            if (component.type == "html") {
                val html = props.optString("html").take(4 shl 20)
                props.put("html", Jsoup.clean(html, Safelist.relaxed().addProtocols("a", "href", "http", "https").addProtocols("img", "src", "http", "https")))
            }
            if (unsupported) props.put("reason", "当前版本不支持或包含不安全内容")
            val children = components(raw.optJSONArray("children"), context, depth + 1)
            return component.copy(props = props, children = children, unsupported = unsupported)
        } finally {
            context.visiting.remove(raw)
        }
    }

    private fun sanitize(raw: JSONObject): JSONObject {
        val out = JSONObject()
        raw.keys().asSequence().take(100).forEach { key ->
            if (key in setOf("children", "type", "id", "key")) return@forEach
            when (val value = raw.opt(key)) {
                is String -> out.put(key, value.take(4 shl 20))
                is Number, is Boolean, JSONObject.NULL -> out.put(key, value)
                is JSONObject -> runCatching { out.put(key, JSONObject(value.toString().take(4 shl 20))) }
                is JSONArray -> runCatching { out.put(key, JSONArray(value.toString().take(4 shl 20))) }
            }
        }
        return out
    }

    private fun safeUrl(raw: String): Boolean = runCatching {
        val uri = URI(raw.trim())
        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.lowercase()?.trim('[', ']') ?: return@runCatching false
        if (scheme != "http" && scheme != "https") return@runCatching false
        if (uri.rawUserInfo != null || host == "localhost" || host.endsWith(".local")) return@runCatching false
        !(if (NetGuard.isIPLiteral(host)) NetGuard.isBlockedIP(host) else NetGuard.resolvesToBlocked(host))
    }.getOrDefault(false)

    private class Context(val allowWeb: Boolean) {
        var nodes = 0
        val ids = HashSet<String>()
        val visiting: MutableMap<JSONObject, Boolean> = Collections.synchronizedMap(IdentityHashMap())
    }
}
