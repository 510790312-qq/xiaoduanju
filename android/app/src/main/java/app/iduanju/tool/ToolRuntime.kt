package app.iduanju.tool

import app.iduanju.core.plugin.PluginException
import app.iduanju.core.plugin.PluginInstance
import app.iduanju.core.tool.ToolCatalog
import app.iduanju.core.tool.ToolContract
import app.iduanju.core.tool.ToolDescriptor
import app.iduanju.core.tool.ToolException
import app.iduanju.core.tool.ToolManifestSupport
import app.iduanju.core.tool.ToolPage
import app.iduanju.plugin.PluginStore
import org.json.JSONArray
import org.json.JSONObject

interface ToolNativeExecutor {
    fun view(tool: ToolDescriptor, page: String, values: Map<String, Any?>, state: Map<String, Any?>, result: Any?): ToolPage
    fun action(tool: ToolDescriptor, action: String, values: Map<String, Any?>, state: Map<String, Any?>, event: JSONObject, page: String): JSONObject
    fun close() = Unit
}

class ToolRuntime(private val loader: (String) -> PluginInstance) {
    constructor(store: PluginStore) : this({ store.video(it).inst })

    fun catalog(pluginId: String): ToolCatalog {
        val instance = loader(pluginId)
        val raw = call(instance, "catalog", JSONObject()) as? JSONObject
            ?: throw ToolException.parse("catalog 必须返回对象")
        val catalog = ToolCatalog.parse(raw)
        val problems = ToolManifestSupport.validate(instance.bundle.manifest, catalog)
        if (problems.isNotEmpty()) throw ToolException("E_INSTALL", problems.joinToString("；"))
        return catalog
    }

    fun session(pluginId: String, catalog: ToolCatalog, requestExecutor: app.iduanju.core.tool.ToolRequestExecutor): ToolSession =
        ToolSession(catalog.tools, nativeExecutor(pluginId), requestExecutor, pluginId = pluginId)

    private fun nativeExecutor(pluginId: String) = object : ToolNativeExecutor {
        override fun view(tool: ToolDescriptor, page: String, values: Map<String, Any?>, state: Map<String, Any?>, result: Any?): ToolPage {
            val raw = call(loader(pluginId), "view", JSONObject()
                .put("toolId", tool.id).put("page", page)
                .put("values", mapJson(values)).put("state", mapJson(state)).put("result", result)) as? JSONObject
                ?: throw ToolException.parse("view 必须返回对象")
            return ToolContract.validatePage(raw, loader(pluginId).bundle.manifest.web)
        }

        override fun action(tool: ToolDescriptor, action: String, values: Map<String, Any?>, state: Map<String, Any?>, event: JSONObject, page: String): JSONObject =
            call(loader(pluginId), "action", JSONObject()
                .put("toolId", tool.id).put("id", action).put("values", mapJson(values))
                .put("state", mapJson(state)).put("event", event).put("page", page)) as? JSONObject
                    ?: throw ToolException.parse("action 必须返回对象")

        override fun close() {
            WebToolSessions.clearPlugin(pluginId)
            app.iduanju.IdjApp.instance.toolStreams.clearPlugin(pluginId)
            app.iduanju.IdjApp.instance.toolFiles.clearPlugin(pluginId)
        }
    }

    private fun call(instance: PluginInstance, function: String, arg: JSONObject): Any = try {
        instance.call(function, arg, 30.0)
    } catch (error: PluginException) {
        throw ToolException(error.code, error.message ?: error.friendly)
    }
}

internal fun mapJson(map: Map<String, Any?>): JSONObject = JSONObject().also { out -> map.forEach { (key, value) -> out.put(key, value) } }

internal fun jsonObjectMap(raw: JSONObject?): Map<String, Any?> {
    raw ?: return emptyMap()
    return raw.keys().asSequence().associateWith { raw.opt(it) }
}
