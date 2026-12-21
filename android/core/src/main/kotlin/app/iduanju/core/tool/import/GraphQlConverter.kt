package app.iduanju.core.tool.import

import app.iduanju.core.tool.ToolCatalog
import app.iduanju.core.tool.ToolDescriptor
import app.iduanju.core.tool.ToolMode
import org.json.JSONArray
import org.json.JSONObject

object GraphQlConverter {
    fun convert(schema: JSONObject, endpoint: String = "https://example.com/graphql"): ToolCatalog {
        val root = schema.optJSONObject("data")?.optJSONObject("__schema") ?: schema.optJSONObject("__schema") ?: schema
        val types = (root.optJSONArray("types") ?: JSONArray()).objects().filter { it.optString("name").isNotBlank() }.associateBy { it.optString("name") }
        val tools = ArrayList<ToolDescriptor>()
        for (operation in listOf("query", "mutation", "subscription")) {
            val rootName = root.optJSONObject("${operation}Type")?.optString("name") ?: continue
            val fields = types[rootName]?.optJSONArray("fields")?.objects().orEmpty()
            fields.take(100).forEach { field ->
                val name = field.optString("name").take(200)
                if (name.isEmpty()) return@forEach
                val args = field.optJSONArray("args")?.objects().orEmpty().take(30)
                val inputs = JSONArray()
                val declarations = ArrayList<String>()
                val callArgs = ArrayList<String>()
                val variables = JSONObject()
                args.forEach { arg ->
                    val argName = arg.optString("name").take(200)
                    val type = namedType(arg.optJSONObject("type"))
                    inputs.put(JSONObject().put("id", argName).put("type", if (type == "Int" || type == "Float") "number" else "textField")
                        .put("label", argName).put("required", arg.optJSONObject("type")?.optString("kind") == "NON_NULL"))
                    declarations += "$$argName:${graphQlType(arg.optJSONObject("type"))}"
                    callArgs += "$argName:$$argName"
                    variables.put(argName, JSONObject().put("\$value", argName))
                }
                val selection = selection(field.optJSONObject("type"), types, 0)
                val document = "$operation $name(${declarations.joinToString(",")}){$name(${callArgs.joinToString(",")})$selection}"
                val body = JSONObject().put("query", document).put("variables", variables)
                val recipe = JSONObject().put("inputs", inputs)
                    .put("request", JSONObject().put("method", "POST").put("url", endpoint).put("responseType", "json")
                        .put("body", JSONObject().put("\$json", body)))
                    .put("extract", JSONObject().put("type", "jsonpath").put("rule", "$.data.$name"))
                    .put("output", JSONObject().put("type", "json"))
                if (operation == "mutation") recipe.put("confirmationRequired", true)
                if (operation == "subscription") recipe.put("responseType", "stream")
                tools += ToolDescriptor(
                    id = "$operation-$name", name = name, description = field.optString("description"),
                    category = operation, mode = ToolMode.RECIPE, recipe = recipe,
                )
            }
        }
        return ToolCatalog(tools)
    }

    private fun selection(type: JSONObject?, types: Map<String, JSONObject>, depth: Int): String {
        val name = namedType(type)
        val definition = types[name] ?: return ""
        if (definition.optString("kind") != "OBJECT" || depth >= 4) return ""
        val fields = definition.optJSONArray("fields")?.objects().orEmpty()
            .filter { namedType(it.optJSONObject("type")) in setOf("String", "ID", "Int", "Float", "Boolean") || it.optJSONObject("type")?.let(::namedType) in types }
            .take(20)
        if (fields.isEmpty()) return ""
        return fields.joinToString(" ", "{", "}") { field ->
            field.optString("name") + selection(field.optJSONObject("type"), types, depth + 1)
        }
    }

    private fun namedType(type: JSONObject?): String {
        var current = type
        while (current != null && current.optString("name").isBlank()) current = current.optJSONObject("ofType")
        return current?.optString("name", "String").orEmpty().ifBlank { "String" }
    }

    private fun graphQlType(type: JSONObject?): String {
        type ?: return "String"
        return when (type.optString("kind")) {
            "NON_NULL" -> graphQlType(type.optJSONObject("ofType")) + "!"
            "LIST" -> "[" + graphQlType(type.optJSONObject("ofType")) + "]"
            else -> namedType(type)
        }
    }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }
}
