package app.iduanju.tool

import android.content.Context
import app.iduanju.core.plugin.PluginException
import app.iduanju.core.plugin.PluginManifest
import app.iduanju.core.tool.ToolException
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

object WebToolSessions {
    private val sessions = ConcurrentHashMap<String, WebToolSession>()

    fun get(context: Context, manifest: PluginManifest): WebToolSession =
        sessions.getOrPut(manifest.id) { WebToolSession(context.applicationContext, manifest) }

    fun has(pluginId: String): Boolean = sessions.containsKey(pluginId)

    fun clearPlugin(pluginId: String) { sessions.remove(pluginId)?.close() }

    fun handle(context: Context, manifest: PluginManifest, name: String, args: JSONObject): Any? {
        val session = get(context, manifest)
        return try {
            when (name) {
                "web.open", "web.navigate" -> { session.open(args.optString("url")); null }
                "web.back" -> { session.back(); null }
                "web.forward" -> { session.forward(); null }
                "web.reload" -> { session.reload(); null }
                "web.query" -> session.query(args.optString("selector"))
                "web.queryAll", "web.extract" -> session.queryAll(args.optString("selector"))
                "web.click" -> session.click(args.optString("selector"))
                "web.fill" -> session.fill(args.optString("selector"), args.optString("value"))
                "web.select" -> session.select(args.optString("selector"), args.optString("value"))
                "web.check" -> session.check(args.optString("selector"), args.optBoolean("checked"))
                "web.scroll" -> { session.scroll(args.optLong("x"), args.optLong("y")); null }
                "web.waitFor" -> session.waitFor(args.optString("selector"), args.optLong("timeoutMs", 10_000L))
                "web.evaluate" -> session.evaluate(args.optString("script"))
                "web.screenshot" -> session.screenshot()
                "web.close" -> { clearPlugin(manifest.id); null }
                else -> throw PluginException("E_UNSUPPORTED", "未知网页能力 $name")
            }
        } catch (error: ToolException) {
            throw PluginException(error.code, error.message ?: error.toString())
        }
    }
}
