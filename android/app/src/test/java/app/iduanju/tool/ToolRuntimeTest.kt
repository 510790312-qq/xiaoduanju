package app.iduanju.tool

import app.iduanju.core.tool.ToolComponent
import app.iduanju.core.tool.ToolDescriptor
import app.iduanju.core.tool.ToolMode
import app.iduanju.core.tool.ToolPage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolRuntimeTest {
    @Test
    fun staleActionCannotOverwriteNewTool() = runBlocking {
        val native = object : ToolNativeExecutor {
            override fun view(tool: ToolDescriptor, page: String, values: Map<String, Any?>, state: Map<String, Any?>, result: Any?) =
                ToolPage(tool.id, listOf(ToolComponent("text", props = JSONObject().put("text", tool.id))))
            override fun action(tool: ToolDescriptor, action: String, values: Map<String, Any?>, state: Map<String, Any?>, event: JSONObject, page: String): JSONObject {
                Thread.sleep(150)
                return JSONObject().put("result", JSONObject().put("text", "旧任务"))
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val session = ToolSession(listOf(nativeTool("old"), nativeTool("other")), native, scope = scope)
        session.open("old")
        val old = session.dispatch("slow")
        session.open("other")
        old.join()

        assertEquals("other", session.currentTool?.id)
        assertFalse(session.result != null)
        session.close()
    }

    @Test
    fun actionUpdatesInputsAndRunsBoundedPolling() = runBlocking {
        val native = object : ToolNativeExecutor {
            override fun view(tool: ToolDescriptor, page: String, values: Map<String, Any?>, state: Map<String, Any?>, result: Any?) =
                ToolPage(tool.id, listOf(ToolComponent("text", props = JSONObject().put("text", result?.toString().orEmpty()))))
            override fun action(tool: ToolDescriptor, action: String, values: Map<String, Any?>, state: Map<String, Any?>, event: JSONObject, page: String): JSONObject {
                val count = (state["count"] as? Number)?.toInt() ?: 0
                return JSONObject().put("state", JSONObject().put("count", count + 1))
                    .put("result", JSONObject().put("text", "完成${count + 1}"))
                    .put("values", JSONObject().put("text", "保留"))
                    .put("next", if (count == 0) JSONObject().put("action", "poll").put("afterMs", 1) else JSONObject.NULL)
            }
        }
        val session = ToolSession(listOf(nativeTool("demo")), native, scope = CoroutineScope(SupervisorJob() + Dispatchers.IO))
        session.open("demo")
        val jobs = session.dispatch("start")
        joinAll(jobs)

        assertEquals("保留", session.values["text"])
        assertEquals(2, (session.state["count"] as? Number)?.toInt())
        assertTrue(session.page?.body?.single()?.text?.contains("完成2") == true)
        session.close()
    }

    private fun nativeTool(id: String) = ToolDescriptor(id = id, name = id, mode = ToolMode.NATIVE)
}
