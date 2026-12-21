package app.iduanju.tool

import app.iduanju.core.tool.ToolException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolStreamBridgeTest {
    @Test
    fun closedStreamInvalidatesHandle() = runBlocking {
        val streams = ToolStreamBridge()
        val id = streams.openWebSocket("wss://example.com/socket")
        streams.close(id)
        val error = runCatching { streams.next(id, 1) }.exceptionOrNull()
        assertTrue(error is ToolException)
        assertEquals("E_CLOSED", (error as ToolException).code)
        streams.close(id)
        streams.closeAll()
    }

    @Test
    fun rejectsNonWebSocketAndPrivateAddresses() {
        val streams = ToolStreamBridge()
        assertTrue(runCatching { streams.openWebSocket("https://example.com/socket") }.exceptionOrNull() is ToolException)
        assertTrue(runCatching { streams.openWebSocket("ws://127.0.0.1/socket") }.exceptionOrNull() is ToolException)
        streams.closeAll()
    }
}
