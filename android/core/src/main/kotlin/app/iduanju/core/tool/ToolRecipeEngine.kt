package app.iduanju.core.tool

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

data class ToolResult(
    val components: List<ToolComponent>,
    val raw: Any? = null,
    val nextCursor: String? = null,
    val nextOffset: Long? = null,
    val hasMore: Boolean = false,
)

object ToolRecipeEngine {
    fun execute(
        recipe: JSONObject,
        values: Map<String, Any?>,
        state: Map<String, Any?>,
        executor: ToolRequestExecutor,
        settings: Map<String, Any?> = emptyMap(),
        env: Map<String, Any?> = emptyMap(),
    ): ToolResult {
        validateInputs(recipe.optJSONArray("inputs"), values)
        val request = request(recipe.optJSONObject("request") ?: throw ToolException.parse("Recipe 缺少 request"), values, state, settings, env)
        var response: ToolResponse? = null
        val attempts = request.retries.coerceIn(0, 3)
        for (attempt in 0..attempts) {
            try {
                response = executor.execute(request)
                break
            } catch (error: Exception) {
                if (attempt == attempts) throw if (error is ToolException) error else ToolException.network(error.message ?: "请求失败")
            }
        }
        val result = requireNotNull(response)
        if (result.status !in 200..299) throw ToolException("E_HTTP", "HTTP ${result.status}")
        if (result.body.toByteArray(Charsets.UTF_8).size > 20 shl 20) throw ToolException.limit("响应超过 20 MiB")
        val extracted = try {
            ToolExtractors.extract(recipe.optJSONObject("extract") ?: JSONObject().put("type", "text"), result.body, result.url)
        } catch (error: ToolException) {
            if (recipe.has("pagination") && error.code == "E_PARSE") null else throw error
        }
        if (extracted == null && !recipe.has("pagination") && !recipe.optJSONObject("output")?.optBoolean("allowEmpty", false).let { it == true }) {
            throw ToolException.parse("提取结果为空或字段不存在")
        }
        val pagination = recipe.optJSONObject("pagination")
        val nextCursor = pagination?.optString("nextCursor")?.takeIf { it.isNotBlank() }?.let {
            ToolExtractors.extract(JSONObject().put("type", "jsonpath").put("rule", it), result.body, result.url)?.toString()?.take(4000)
        }
        val hasMore = extracted.hasContent() && when {
            pagination == null -> false
            pagination.has("hasMore") && pagination.opt("hasMore") is Boolean -> pagination.optBoolean("hasMore")
            pagination?.has("hasMore") == true -> ToolExtractors.extract(
                JSONObject().put("type", "jsonpath").put("rule", pagination.optString("hasMore")), result.body, result.url,
            )?.toString().toBoolean()
            else -> nextCursor != null
        }
        val outputRule = recipe.optJSONObject("output") ?: JSONObject()
        val components = output(outputRule, extracted)
        val raw = if (outputRule.optString("type") == "components") null else extracted
        return ToolResult(components, raw, nextCursor, pagination?.optLong("nextOffset")?.takeIf { it >= 0 }, hasMore)
    }

    private fun request(raw: JSONObject, values: Map<String, Any?>, state: Map<String, Any?>, settings: Map<String, Any?>, env: Map<String, Any?>): ToolRequest {
        val resolved = resolve(raw, values, state, settings, env, null) as JSONObject
        val method = resolved.optString("method", "GET").uppercase()
        if (method !in setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD")) throw ToolException.parse("请求方法不支持")
        var url = placeholders(resolved.optString("url"), values + state)
        val parsed = url.toHttpUrlOrNull() ?: throw ToolException.parse("请求 URL 不合法")
        val query = resolved.optJSONObject("query")
        if (query != null) {
            val builder = parsed.newBuilder()
            query.keys().forEach { key -> builder.addQueryParameter(key.take(200), query.opt(key)?.toString().orEmpty()) }
            url = builder.build().toString()
        }
        val headers = LinkedHashMap<String, String>()
        resolved.optJSONObject("headers")?.let { source ->
            source.keys().asSequence().take(50).forEach { key ->
                val value = source.optString(key)
                if (key.isNotBlank() && !key.equals("host", true) && !key.equals("cookie", true) && !value.contains(Regex("[\\r\\n]"))) {
                    headers[key] = value.take(4000)
                }
            }
        }
        val bodySpec = resolved.optJSONObject("body")
        var body: ByteArray? = null
        var contentType = resolved.optString("contentType").ifBlank { null }
        if (bodySpec != null) {
            when {
                bodySpec.has("\$json") -> {
                    body = jsonBytes(bodySpec.opt("\$json")); contentType = contentType ?: "application/json; charset=utf-8"
                }
                bodySpec.has("\$form") -> {
                    val form = bodySpec.optJSONObject("\$form") ?: JSONObject()
                    body = form.keys().asSequence().joinToString("&") { key ->
                        URLEncoder.encode(key, "UTF-8") + "=" + URLEncoder.encode(form.opt(key)?.toString().orEmpty(), "UTF-8")
                    }.toByteArray(); contentType = contentType ?: "application/x-www-form-urlencoded"
                }
                bodySpec.has("\$text") -> {
                    body = bodySpec.opt("\$text")?.toString()?.toByteArray(); contentType = contentType ?: "text/plain; charset=utf-8"
                }
                bodySpec.has("\$base64") -> {
                    body = app.iduanju.core.util.Base64Codec.decode(bodySpec.optString("\$base64")); contentType = contentType ?: "application/octet-stream"
                }
                bodySpec.has("\$multipart") -> throw ToolException("E_UNSUPPORTED", "multipart 由 App 文件桥生成")
                else -> { body = bodySpec.toString().toByteArray(); contentType = contentType ?: "application/json; charset=utf-8" }
            }
        } else if (resolved.has("body") && resolved.opt("body") !is JSONObject) {
            body = resolved.opt("body")?.toString()?.toByteArray()
        }
        return ToolRequest(
            method, url, headers, body, contentType,
            resolved.optString("responseType", "text").take(30),
            resolved.optLong("timeoutMs", 30_000L).coerceIn(1_000L, 120_000L),
            resolved.optInt("retries", 0), resolved.optBoolean("followRedirects", true),
        )
    }

    private fun resolve(input: Any?, values: Map<String, Any?>, state: Map<String, Any?>, settings: Map<String, Any?>, env: Map<String, Any?>, response: Any?): Any? = when (input) {
        is JSONObject -> {
            val keys = input.keys().asSequence().toList()
            if (keys.size == 1 && keys.single() in setOf("\$value", "\$state", "\$settings", "\$env", "\$response")) {
                val key = keys.single()
                val path = input.optString(key)
                when (key) {
                    "\$value" -> values[path]
                    "\$state" -> state[path]
                    "\$settings" -> settings[path]
                    "\$env" -> env[path]
                    else -> response
                }
            } else {
                JSONObject().also { out -> input.keys().forEach { key -> out.put(key, resolve(input.opt(key), values, state, settings, env, response)) } }
            }
        }
        is JSONArray -> JSONArray((0 until input.length()).map { resolve(input.opt(it), values, state, settings, env, response) })
        else -> input
    }

    private fun placeholders(raw: String, values: Map<String, Any?>): String {
        var result = raw.trim()
        Regex("\\{([A-Za-z0-9_.-]+)\\}").findAll(raw).forEach { match ->
            val value = values[match.groupValues[1]]?.toString().orEmpty()
            result = result.replace(match.value, URLEncoder.encode(value, "UTF-8").replace("+", "%20"))
        }
        return result
    }

    private fun validateInputs(inputs: JSONArray?, values: Map<String, Any?>) {
        inputs ?: return
        for (index in 0 until minOf(inputs.length(), 200)) {
            val input = inputs.optJSONObject(index) ?: continue
            val id = input.optString("id")
            if (input.optBoolean("required") && values[id]?.toString().isNullOrBlank()) throw ToolException("E_INPUT", "请填写 ${input.optString("label").ifBlank { id }}")
        }
    }

    private data class ComponentBuild(val component: ToolComponent, val hasData: Boolean)

    private fun structuredOutput(rule: JSONObject, value: Any?): List<ToolComponent> {
        val built = buildComponents(rule.optJSONArray("components") ?: JSONArray(), value, 0)
        val components = built.map { it.component }.toMutableList()
        if (built.none { it.hasData }) {
            rule.optJSONObject("empty")?.let { empty ->
                components += buildComponent(empty, value, 0).map { it.component }
            }
        }
        return components.take(2000)
    }

    private fun buildComponents(rules: JSONArray, root: Any?, depth: Int): List<ComponentBuild> {
        if (depth > 32) return emptyList()
        val result = mutableListOf<ComponentBuild>()
        for (index in 0 until minOf(rules.length(), 2000)) {
            val rule = rules.optJSONObject(index) ?: continue
            result += buildComponent(rule, root, depth)
            if (result.size >= 2000) break
        }
        return result.take(2000)
    }

    private fun buildComponent(rule: JSONObject, root: Any?, depth: Int): List<ComponentBuild> {
        val path = rule.optString("path")
        val selected = if (rule.has("path")) {
            ToolExtractors.extract(JSONObject().put("type", "jsonpath").put("rule", path), root, "")
        } else root
        if ((rule.has("path") || rule.has("bind")) && !selected.hasContent()) return emptyList()
        if (rule.has("equals") && !jsonEquals(selected, rule.opt("equals"))) return emptyList()
        val values = if (rule.has("path") && selected is JSONArray && rule.optBoolean("each", true)) {
            (0 until minOf(selected.length(), 2000)).map { selected.opt(it) }
        } else listOf(selected)
        return values.mapNotNull { item ->
            if (!item.hasContent()) return@mapNotNull null
            val props = JSONObject()
            rule.keys().forEach { key ->
                if (key !in setOf("component", "id", "path", "equals", "data", "components", "bind", "each", "separator")) {
                    props.put(key, rule.opt(key))
                }
            }
            if (!props.has("copy")) props.put("copy", true)
            if (!props.has("share")) props.put("share", true)
            rule.optJSONObject("bind")?.let { bindings ->
                bindings.keys().forEach { key ->
                    val binding = bindings.opt(key)
                    val bindingPath = if (binding is JSONObject) binding.optString("path") else binding?.toString().orEmpty()
                    val bound = ToolExtractors.extract(JSONObject().put("type", "jsonpath").put("rule", bindingPath), item, "")
                    when {
                        bound.hasContent() -> props.put(key, bound)
                        binding is JSONObject && binding.has("default") -> props.put(key, binding.opt("default"))
                    }
                }
            }
            if (!props.has("text")) componentText(item, rule.optString("separator", "、"))?.let { props.put("text", it) }
            val children = buildComponents(rule.optJSONArray("components") ?: JSONArray(), item, depth + 1)
            val component = ToolComponent(
                type = rule.optString("component", "text").ifBlank { "text" },
                id = rule.optString("id"),
                props = props,
                children = children.map { it.component },
            )
            ComponentBuild(component, rule.optBoolean("data") || children.any { it.hasData })
        }
    }

    private fun jsonEquals(actual: Any?, expected: Any?): Boolean = when {
        actual == null || actual == JSONObject.NULL -> expected == null || expected == JSONObject.NULL
        actual is Number && expected is Number -> actual.toDouble() == expected.toDouble()
        else -> actual.toString() == expected.toString()
    }

    private fun componentText(value: Any?, separator: String): String? = when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> null
        is JSONArray -> (0 until minOf(value.length(), 2000)).mapNotNull { index ->
            value.opt(index).takeUnless { it is JSONObject || it is JSONArray || it == JSONObject.NULL }?.toString()
        }.joinToString(separator).ifBlank { null }
        else -> value.toString()
    }

    private fun output(rule: JSONObject, value: Any?): List<ToolComponent> {
        val type = rule.optString("type", "text").ifBlank { "text" }
        if (type == "components") return structuredOutput(rule, value)
        if (!value.hasContent()) return emptyList()
        val props = JSONObject()
            .put("title", rule.optString("title").take(2000))
            .put("copy", rule.optBoolean("copy", true))
            .put("share", rule.optBoolean("share", true))
        val values = when (value) {
            is JSONArray -> (0 until minOf(value.length(), 5000)).map { value.opt(it) }
            else -> listOf(value)
        }
        return values.map { item ->
            val text = when (item) {
                is JSONObject -> item.toString(2)
                is JSONArray -> item.toString()
                else -> item.toString()
            }
            val componentType = if (type == "cards" || type == "list") "card" else type
            val componentProps = JSONObject(props.toString())
            if (componentType in setOf("image", "audio", "video", "file")) componentProps.put("url", text)
            else componentProps.put("text", text)
            ToolComponent(componentType, props = componentProps)
        }.take(2000)
    }

    private fun Any?.hasContent(): Boolean = when (this) {
        null, JSONObject.NULL -> false
        is String -> isNotEmpty()
        is JSONArray -> length() > 0
        is JSONObject -> length() > 0
        else -> true
    }

    private fun jsonBytes(value: Any?): ByteArray = when (value) {
        is JSONObject -> value.toString().toByteArray()
        is JSONArray -> value.toString().toByteArray()
        else -> JSONObject.quote(value?.toString().orEmpty()).toByteArray()
    }
}
