package app.iduanju.tool

import app.iduanju.IdjApp
import app.iduanju.core.plugin.PluginException
import app.iduanju.core.plugin.PluginManifest
import app.iduanju.core.tool.ToolRequest
import app.iduanju.core.util.Base64Codec
import org.json.JSONObject

object ToolHostBridge {
    fun handle(manifest: PluginManifest, name: String, args: JSONObject): Any? {
        val app = IdjApp.instance
        return try {
            when (name) {
                "file.pick" -> JSONObject().put("effect", "pickFile").put("accept", args.opt("accept") ?: "*/*")
                "file.readText" -> app.toolFiles.readText(manifest.id, args.optString("handle"), args.optString("encoding", "UTF-8"))
                "file.readBytes" -> Base64Codec.encode(app.toolFiles.readBytes(manifest.id, args.optString("handle")))
                "file.stat" -> app.toolFiles.stat(manifest.id, args.optString("handle"))
                "file.write" -> {
                    val bytes = if (args.has("bytes")) Base64Codec.decode(args.optString("bytes")) else args.optString("content").toByteArray()
                    app.toolFiles.validateName(args.optString("name", "result.bin"))
                    app.toolFiles.write(manifest.id, args.optString("handle"), bytes)
                    JSONObject().put("ok", true)
                }
                "stream.openHttp" -> {
                    val headers = args.optJSONObject("headers")?.keys()?.asSequence()?.associateWith { args.optJSONObject("headers")?.optString(it).orEmpty() }?.orEmpty().orEmpty()
                    val body = args.optString("body").takeIf { it.isNotEmpty() }?.let(Base64Codec::decode)
                    app.toolStreams.openHttp(ToolRequest(
                        method = args.optString("method", "GET"), url = args.optString("url"), headers = headers,
                        body = body, timeoutMs = args.optLong("timeoutMs", 30_000L),
                    )).also { app.toolStreams.bindOwner(it, manifest.id) }
                }
                "stream.openWebSocket" -> app.toolStreams.openWebSocket(args.optString("url")).also { app.toolStreams.bindOwner(it, manifest.id) }
                "stream.next" -> app.toolStreams.next(args.optString("streamId"), args.optLong("timeoutMs", 30_000L))
                "stream.send" -> {
                    app.toolStreams.send(args.optString("streamId"), args.optString("data")); JSONObject().put("ok", true)
                }
                "stream.close" -> { app.toolStreams.close(args.optString("streamId")); JSONObject().put("ok", true) }
                "tool.progress" -> JSONObject().put("ok", true).put("value", args.opt("value")).put("text", args.optString("text"))
                "tool.isCancelled" -> false
                "tool.share", "tool.download", "tool.open" -> JSONObject().put("effect", name.removePrefix("tool.")).put("payload", args)
                else -> if (name.startsWith("web.")) WebToolSessions.handle(app, manifest, name, args) else throw PluginException("E_UNSUPPORTED", "未知工具能力 $name")
            }
        } catch (error: app.iduanju.core.tool.ToolException) {
            throw PluginException(error.code, error.message ?: error.toString())
        }
    }
}
