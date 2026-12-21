package app.iduanju.tool

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import app.iduanju.core.tool.ToolException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolFileBridgeTest {
    @Test
    fun fileHandleCannotBeUsedByAnotherPlugin() {
        val files = ToolFileBridge(InstrumentationRegistry.getInstrumentation().targetContext)
        val handle = files.register("plugin.a", Uri.parse("content://test/document"), "session-a")
        val error = runCatching { files.readBytes("plugin.b", handle) }.exceptionOrNull()
        assertTrue(error is ToolException)
        assertEquals("E_PERMISSION", (error as ToolException).code)
        files.closeSession("session-a")
        assertTrue(runCatching { files.stat("plugin.a", handle) }.exceptionOrNull() is ToolException)
    }

    @Test
    fun rejectsUnsafeDownloadNames() {
        val files = ToolFileBridge(InstrumentationRegistry.getInstrumentation().targetContext)
        assertTrue(runCatching { files.validateName("../secret.txt") }.exceptionOrNull() is ToolException)
        assertEquals("ok.txt", files.validateName("ok.txt"))
    }
}
