package app.iduanju.tool

import app.iduanju.core.plugin.PluginException
import app.iduanju.core.plugin.PluginHost
import app.iduanju.core.tool.ToolException
import app.iduanju.core.tool.ToolRequest
import app.iduanju.core.tool.ToolRequestExecutor
import app.iduanju.core.tool.ToolResponse
import app.iduanju.core.util.Base64Codec
import org.json.JSONObject

class PluginToolRequestExecutor(private val host: PluginHost) : ToolRequestExecutor {
    override fun execute(request: ToolRequest): ToolResponse {
        val headers = JSONObject(request.headers)
        request.contentType?.let { headers.put("Content-Type", it) }
        val args = JSONObject()
            .put("method", request.method).put("url", request.url).put("headers", headers)
            .put("timeout", request.timeoutMs).put("responseType", request.responseType)
            .put("redirect", if (request.followRedirects) "follow" else "manual")
        request.body?.let { args.put("body", Base64Codec.encode(it)).put("bodyType", "base64") }
        host.beginCall()
        try {
            val raw = host.handle("http.request", args.toString())?.let(::JSONObject)
                ?: throw ToolException.network("请求没有返回结果")
            val body = when (val value = raw.opt("body")) {
                null, JSONObject.NULL -> ""
                is String -> value
                else -> value.toString()
            }
            return ToolResponse(raw.optInt("status"), raw.optString("url").ifBlank { request.url }, emptyMap(), body)
        } catch (error: PluginException) {
            throw ToolException(error.code, error.message ?: error.friendly)
        } finally {
            host.endCall()
        }
    }
}
