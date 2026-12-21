package app.iduanju.core.tool

import app.iduanju.core.util.Base64Codec
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.helper.W3CDom
import javax.xml.xpath.XPathConstants
import javax.xml.xpath.XPathFactory

object ToolExtractors {
    fun extract(rule: JSONObject, input: Any?, baseUrl: String): Any? {
        val type = rule.optString("type", "text").lowercase()
        val value: Any? = when (type) {
            "text" -> scalarText(input)
            "jsonpath", "json" -> jsonPath(jsonInput(input), rule.optString("rule", "$"))
            "css" -> css(rule, scalarText(input), baseUrl)
            "xpath" -> xpath(rule, scalarText(input))
            "regex" -> regex(rule, scalarText(input))
            "binary", "base64" -> Base64Codec.encode(scalarText(input).toByteArray())
            "chain" -> {
                var current = input
                val steps = rule.optJSONArray("steps") ?: JSONArray()
                for (index in 0 until minOf(steps.length(), 20)) {
                    val step = steps.optJSONObject(index) ?: throw ToolException.parse("Chain 步骤必须是对象")
                    current = extract(step, current, baseUrl)
                }
                current
            }
            "each" -> {
                val nested = rule.optJSONObject("extract") ?: rule.optJSONObject("rule")
                    ?: throw ToolException.parse("Each 缺少 extract")
                val items = input as? JSONArray ?: JSONArray(listOf(input))
                JSONArray((0 until minOf(items.length(), 5000)).map { extract(nested, items.opt(it), baseUrl) })
            }
            else -> throw ToolException("E_UNSUPPORTED", "不支持的提取器：$type")
        }
        return if (rule.optBoolean("each", false) && value !is JSONArray && value != null) JSONArray(listOf(value)) else value
    }

    private fun css(rule: JSONObject, html: String, baseUrl: String): Any? {
        val selector = rule.optString("rule").ifBlank { rule.optString("selector") }
        if (selector.isBlank()) throw ToolException.parse("CSS 选择器为空")
        val elements = Jsoup.parse(html, baseUrl).select(selector).take(5000)
        val values = elements.map { element ->
            when (val attr = rule.optString("attr")) {
                "", "text" -> element.text()
                "html" -> element.html()
                "abs:href", "abs:src" -> element.attr(attr)
                else -> element.attr(attr)
            }
        }
        return if (rule.optBoolean("each", false)) JSONArray(values) else values.firstOrNull()
    }

    private fun xpath(rule: JSONObject, html: String): Any? {
        val expression = rule.optString("rule")
        if (expression.isBlank()) throw ToolException.parse("XPath 为空")
        return runCatching {
            val document = W3CDom().namespaceAware(false).fromJsoup(Jsoup.parse(html))
            val nodes = XPathFactory.newInstance().newXPath().evaluate(expression, document, XPathConstants.NODESET) as org.w3c.dom.NodeList
            val values = (0 until minOf(nodes.length, 5000)).map { nodes.item(it).textContent }
            if (rule.optBoolean("each", false)) JSONArray(values) else values.firstOrNull()
        }.getOrElse { throw ToolException.parse("XPath 执行失败：${it.message}") }
    }

    private fun regex(rule: JSONObject, text: String): Any? {
        val regex = runCatching { Regex(rule.optString("rule")) }.getOrElse { throw ToolException.parse("Regex 无效") }
        val group = rule.optInt("group", 1)
        val matches = regex.findAll(text.take(4 shl 20)).take(5000).mapNotNull { it.groupValues.getOrNull(group) }.toList()
        return if (rule.optBoolean("each", false)) JSONArray(matches) else matches.firstOrNull()
    }

    private fun jsonInput(input: Any?): Any? = when (input) {
        is JSONObject, is JSONArray -> input
        else -> try { org.json.JSONTokener(scalarText(input)).nextValue() } catch (_: Exception) { null }
    }

    private fun jsonPath(input: Any?, path: String): Any? {
        if (path == "$" || path.isBlank()) return input
        var current = input
        val tokens = path.removePrefix("$").removePrefix(".").split('.').filter { it.isNotEmpty() }
        for (token in tokens) {
            if (current == null || current == JSONObject.NULL) return null
            val name = token.substringBefore('[')
            if (name.isNotEmpty()) {
                current = when (current) {
                    is JSONObject -> if (current.has(name)) current.opt(name) else return null
                    is JSONArray -> {
                        val array = current
                        JSONArray((0 until array.length()).mapNotNull { index -> (array.opt(index) as? JSONObject)?.opt(name) })
                    }
                    else -> return null
                }
            }
            val brackets = Regex("\\[([^]]+)]").findAll(token).toList()
            for (bracket in brackets) {
                val selector = bracket.groupValues[1]
                current = when {
                    selector == "*" -> when (current) {
                        is JSONArray -> current
                        is JSONObject -> {
                            val obj = current
                            JSONArray(obj.keys().asSequence().map { obj.opt(it) }.toList())
                        }
                        else -> null
                    }
                    selector.toIntOrNull() != null -> (current as? JSONArray)?.opt(selector.toInt())
                    selector.startsWith("?(") -> filter(current as? JSONArray, selector)
                    else -> (current as? JSONArray)?.opt(selector.removePrefix("'").removeSuffix("'").toIntOrNull() ?: -1)
                }
            }
        }
        return current
    }

    private fun filter(array: JSONArray?, expression: String): JSONArray? {
        array ?: return null
        val match = Regex("\\?\\(@\\.([A-Za-z0-9_-]+)\\s*(==|!=)\\s*['\"]?([^)'\"]+)['\"]?\\)").find(expression) ?: return null
        val key = match.groupValues[1]
        val expected = match.groupValues[3]
        val equals = match.groupValues[2] == "=="
        return JSONArray((0 until array.length()).filter { index ->
            val actual = array.opt(index)?.let { if (it is JSONObject) it.opt(key)?.toString() else null }
            (actual == expected) == equals
        }.map { array.opt(it) })
    }

    private fun scalarText(input: Any?): String = when (input) {
        null, JSONObject.NULL -> ""
        is JSONObject -> input.toString()
        is JSONArray -> input.toString()
        else -> input.toString()
    }
}
