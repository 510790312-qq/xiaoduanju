package app.iduanju.core.tool

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolContractTest {
    @Test
    fun unknownComponentDegradesAndJavascriptLinkIsRejected() {
        val page = ToolContract.validatePage(JSONObject("""{
          "title":"测试","body":[
            {"type":"futureComponent","text":"降级"},
            {"type":"link","title":"坏链接","url":"javascript:alert(1)"}
          ]
        }"""))
        assertEquals("futureComponent", page.body[0].type)
        assertTrue(page.body[0].unsupported)
        assertTrue(page.body[1].unsupported)
    }

    @Test
    fun rejectsExcessDepthAndDuplicateIds() {
        var current = JSONObject()
        val root = current
        repeat(40) {
            val child = JSONObject().put("type", "card")
            current.put("children", JSONArray().put(child))
            current = child
        }
        val depthError = runCatching { ToolContract.validatePage(JSONObject().put("body", JSONArray().put(root))) }.exceptionOrNull()
        assertTrue(depthError is ToolException)

        val duplicate = JSONObject().put("body", JSONArray()
            .put(JSONObject().put("type", "text").put("id", "same"))
            .put(JSONObject().put("type", "text").put("id", "same")))
        assertTrue(runCatching { ToolContract.validatePage(duplicate) }.exceptionOrNull() is ToolException)
    }

    @Test
    fun sanitizesHtmlActionsAndEffects() {
        val page = ToolContract.validatePage(JSONObject()
            .put("body", JSONArray()
                .put(JSONObject().put("type", "html").put("html", "<p>安全</p><script>alert(1)</script><a href=\"javascript:bad\">链接</a>"))
                .put(JSONObject().put("type", "button").put("title", "执行").put("action", "run")))
            .put("effects", JSONArray()
                .put(JSONObject().put("type", "copy").put("text", "结果"))
                .put(JSONObject().put("type", "deleteAllData"))))

        assertFalse(page.body[0].props.optString("html").contains("script"))
        assertEquals(1, page.effects.size)
        assertEquals("copy", page.effects.single().type)
        assertEquals("run", page.body[1].props.optString("action"))
    }
}
