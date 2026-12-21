package app.iduanju.core.tool.import

import app.iduanju.core.tool.ToolCatalog
import app.iduanju.core.tool.ToolDescriptor
import app.iduanju.core.tool.ToolException
import app.iduanju.core.tool.ToolMode
import org.json.JSONArray
import org.json.JSONObject
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.LoaderOptions

object OpenApiConverter {
    fun convert(document: JSONObject): ToolCatalog {
        val server = document.optJSONArray("servers")?.optJSONObject(0)?.optString("url")?.trim()?.trimEnd('/').orEmpty()
        val paths = document.optJSONObject("paths") ?: JSONObject()
        val tools = ArrayList<ToolDescriptor>()
        paths.keys().asSequence().sorted().forEach { path ->
            val item = paths.optJSONObject(path) ?: return@forEach
            item.keys().asSequence().map { it.lowercase() }.filter { it in setOf("get", "post", "put", "patch", "delete") }.sorted().forEach methods@{ method ->
                if (tools.size >= 500) return@methods
                val operation = item.optJSONObject(method) ?: return@methods
                val operationId = operation.optString("operationId").ifBlank { "$method $path" }
                val id = operationId.replace(Regex("[^A-Za-z0-9_.-]"), "-").take(200).ifBlank { "tool-${tools.size}" }
                val inputs = JSONArray()
                val query = JSONObject()
                val pathParameters = item.optJSONArray("parameters") ?: JSONArray()
                val parameters = JSONArray(pathParameters.toAnyList() + (operation.optJSONArray("parameters")?.toAnyList() ?: emptyList()))
                (0 until minOf(parameters.length(), 200)).forEach { index ->
                    val parameter = parameters.optJSONObject(index) ?: return@forEach
                    val name = parameter.optString("name").take(200)
                    if (name.isEmpty()) return@forEach
                    val schema = parameter.optJSONObject("schema") ?: JSONObject()
                    inputs.put(input(name, schema, parameter.optBoolean("required")))
                    if (parameter.optString("in") == "query") query.put(name, JSONObject().put("\$value", name))
                }
                val request = JSONObject()
                    .put("method", method.uppercase()).put("url", server + path)
                    .put("responseType", "json")
                if (query.length() > 0) request.put("query", query)
                operation.optJSONObject("requestBody")?.optJSONObject("content")?.let { content ->
                    content.optJSONObject("application/json")?.optJSONObject("schema")?.let { schema ->
                        val properties = schema.optJSONObject("properties") ?: JSONObject()
                        val body = JSONObject()
                        properties.keys().forEach { name ->
                            body.put(name, JSONObject().put("\$value", name))
                            inputs.put(input(name, properties.optJSONObject(name) ?: JSONObject(), schema.optJSONArray("required")?.toAnyList()?.contains(name) == true))
                        }
                        request.put("body", JSONObject().put("\$json", body))
                    }
                    if (content.has("multipart/form-data")) request.put("body", JSONObject().put("\$multipart", JSONObject()))
                }
                val recipe = JSONObject().put("inputs", inputs).put("request", request)
                    .put("extract", JSONObject().put("type", "jsonpath").put("rule", "$"))
                    .put("output", JSONObject().put("type", "json").put("copy", true).put("share", true))
                if (method != "get") recipe.put("confirmationRequired", true)
                tools += ToolDescriptor(
                    id = id,
                    name = operation.optString("summary").ifBlank { operationId }.take(200),
                    description = operation.optString("description").take(12000),
                    mode = ToolMode.RECIPE,
                    recipe = recipe,
                )
            }
        }
        return ToolCatalog(tools)
    }

    fun convertYaml(text: String): ToolCatalog {
        require(text.toByteArray().size <= 8 shl 20) { "OpenAPI 文档超过 8 MiB" }
        val value = Yaml(SafeConstructor(LoaderOptions())).load<Any>(text)
        val wrapped = JSONObject.wrap(value) as? JSONObject ?: throw ToolException("E_PARSE", "OpenAPI YAML 顶层必须是对象")
        return convert(wrapped)
    }

    private fun input(name: String, schema: JSONObject, required: Boolean): JSONObject {
        val type = when (schema.optString("type")) {
            "boolean" -> "toggle"
            "integer", "number" -> "number"
            "string" -> if (schema.optString("format") == "binary") "file" else "textField"
            else -> "textField"
        }
        return JSONObject().put("id", name).put("type", type).put("label", name).put("required", required)
    }
}

private fun JSONArray.toAnyList(): List<Any?> = (0 until length()).map { opt(it) }
