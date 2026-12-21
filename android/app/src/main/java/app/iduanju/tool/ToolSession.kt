package app.iduanju.tool

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.iduanju.core.tool.ToolComponent
import app.iduanju.core.tool.ToolDescriptor
import app.iduanju.core.tool.ToolEffect
import app.iduanju.core.tool.ToolContract
import app.iduanju.core.tool.ToolMode
import app.iduanju.core.tool.ToolPage
import app.iduanju.core.tool.ToolRecipeEngine
import app.iduanju.core.tool.ToolRequestExecutor
import app.iduanju.core.tool.ToolResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

class ToolSession(
    private val tools: List<ToolDescriptor>,
    private val native: ToolNativeExecutor,
    private val requestExecutor: ToolRequestExecutor = ToolRequestExecutor { throw app.iduanju.core.tool.ToolException("E_UNSUPPORTED", "当前工具不能发请求") },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1)),
    val pluginId: String = "",
) {
    var currentTool by mutableStateOf<ToolDescriptor?>(null)
        private set
    var page by mutableStateOf<ToolPage?>(null)
        private set
    var currentPage by mutableStateOf("main")
        private set
    var values by mutableStateOf<Map<String, Any?>>(emptyMap())
        private set
    var state by mutableStateOf<Map<String, Any?>>(emptyMap())
        private set
    var result by mutableStateOf<Any?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var running by mutableStateOf(false)
        private set
    var effects by mutableStateOf<List<ToolEffect>>(emptyList())
        private set
    @Volatile private var generation = 0L
    private var job: Job? = null

    fun open(toolId: String) {
        val tool = tools.firstOrNull { it.id == toolId } ?: throw IllegalArgumentException("工具不存在：$toolId")
        val token = synchronized(this) { ++generation }
        job?.cancel()
        currentTool = tool
        currentPage = tool.initialPage.ifBlank { "main" }
        values = defaultValues(tool)
        state = emptyMap()
        result = null
        error = null
        page = null
        effects = emptyList()
        job = scope.launch { refreshCurrent(token, tool) }
    }

    fun updateValue(id: String, value: Any?) {
        values = values + (id to value)
    }

    fun dispatch(actionId: String, event: JSONObject = JSONObject()): Job {
        val tool = currentTool ?: return Job().apply { complete() }
        val token = generation
        val task = scope.launch {
            running = true
            error = null
            try {
                var action = actionId
                var polls = 0
                while (polls++ < 100) {
                    val output = if (tool.mode == ToolMode.RECIPE) {
                        val executed = ToolRecipeEngine.execute(tool.recipe ?: JSONObject(), values, state, requestExecutor)
                        JSONObject().put("result", executed)
                    } else {
                        native.action(tool, action, values, state, event, currentPage)
                    }
                    if (!isCurrent(token, tool)) return@launch
                    output.optJSONObject("values")?.let { values = values + jsonObjectMap(it) }
                    output.optJSONObject("state")?.let { state = state + jsonObjectMap(it) }
                    if (output.has("result") && !output.isNull("result")) result = output.opt("result")
                    output.optString("page").takeIf { it.isNotBlank() }?.let { currentPage = it }
                    output.optJSONArray("effects")?.let { rawEffects ->
                        effects = ToolContract.validatePage(JSONObject().put("effects", rawEffects), allowWeb = true).effects
                    }
                    refreshCurrent(token, tool)
                    val next = output.optJSONObject("next") ?: break
                    action = next.optString("action").takeIf { it.isNotBlank() } ?: break
                    val delayMs = next.optLong("afterMs", 0L).coerceIn(0L, 60_000L)
                    if (delayMs > 0L) delay(delayMs)
                    if (!isCurrent(token, tool)) return@launch
                }
            } catch (cause: Exception) {
                if (isCurrent(token, tool)) error = cause.message ?: cause.toString()
            } finally {
                if (isCurrent(token, tool)) running = false
            }
        }
        job = task
        return task
    }

    fun refreshView(): Job {
        val tool = currentTool ?: return Job().apply { complete() }
        val token = generation
        return scope.launch { refreshCurrent(token, tool) }.also { job = it }
    }

    fun consumeEffects() { effects = emptyList() }

    fun close() {
        synchronized(this) { generation++ }
        job?.cancel()
        currentTool = null
        page = null
        result = null
        running = false
        effects = emptyList()
        native.close()
        scope.cancel()
    }

    private fun refreshCurrent(token: Long, tool: ToolDescriptor) {
        if (!isCurrent(token, tool)) return
        val nextPage = when (tool.mode) {
            ToolMode.RECIPE -> recipePage(tool, result as? ToolResult)
            ToolMode.WEB -> ToolPage(tool.name, emptyList())
            else -> native.view(tool, currentPage, values, state, result)
        }
        if (isCurrent(token, tool)) page = nextPage
    }

    private fun recipePage(tool: ToolDescriptor, output: ToolResult?): ToolPage {
        val inputs = tool.recipe?.optJSONArray("inputs")
        val body = ArrayList<ToolComponent>()
        if (inputs != null) {
            for (index in 0 until minOf(inputs.length(), 200)) {
                val input = inputs.optJSONObject(index) ?: continue
                val id = input.optString("id")
                body += ToolComponent(
                    type = input.optString("type", "textField"), id = id,
                    props = JSONObject(input.toString()).put("value", values[id]?.toString().orEmpty()),
                )
            }
        }
        body += ToolComponent("button", id = "execute", props = JSONObject().put("title", "开始").put("action", "execute"))
        output?.components?.let(body::addAll)
        return ToolPage(tool.name, body)
    }

    private fun defaultValues(tool: ToolDescriptor): Map<String, Any?> {
        val inputs = tool.recipe?.optJSONArray("inputs") ?: return emptyMap()
        return (0 until minOf(inputs.length(), 200)).mapNotNull { index ->
            val input = inputs.optJSONObject(index) ?: return@mapNotNull null
            val id = input.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            id to input.opt("default")
        }.toMap()
    }

    private fun isCurrent(token: Long, tool: ToolDescriptor) = generation == token && currentTool?.id == tool.id
}
