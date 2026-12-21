package app.iduanju.tool

import app.iduanju.core.tool.ToolException
import app.iduanju.core.tool.ToolRequest
import app.iduanju.core.util.NetGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class ToolStreamBridge {
    private data class Session(
        val events: Channel<JSONObject> = Channel(1024),
        var socket: WebSocket? = null,
        var call: okhttp3.Call? = null,
        var bytes: Long = 0L,
    )

    private val sessions = ConcurrentHashMap<String, Session>()
    private val owners = ConcurrentHashMap<String, String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()

    fun openWebSocket(url: String): String {
        check(url, setOf("ws", "wss"))
        val id = UUID.randomUUID().toString()
        val session = Session()
        sessions[id] = session
        session.socket = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) = accept(id, session, text)
            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) = accept(id, session, bytes.utf8())
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                offer(session, JSONObject().put("type", "error").put("message", t.message.orEmpty()))
                session.events.close()
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                offer(session, JSONObject().put("type", "complete").put("code", code))
                session.events.close()
            }
        })
        return id
    }

    fun openHttp(request: ToolRequest): String {
        check(request.url, setOf("http", "https"))
        val id = UUID.randomUUID().toString()
        val session = Session()
        sessions[id] = session
        scope.launch {
            try {
                val builder = Request.Builder().url(request.url)
                request.headers.forEach { (key, value) -> builder.header(key, value) }
                request.body?.let { builder.method(request.method, it.toRequestBody()) } ?: builder.method(request.method, null)
                client.newCall(builder.build()).apply { session.call = this }.execute().use { response ->
                    if (!response.isSuccessful) throw ToolException("E_HTTP", "HTTP ${response.code}")
                    response.body?.byteStream()?.bufferedReader()?.useLines { lines ->
                        lines.forEach { line ->
                            if (line.isNotEmpty()) {
                                val data = line.removePrefix("data:").trimStart()
                                val event = JSONObject().put("type", "message").put("data", data).put("text", data)
                                if (!offer(session, event)) throw ToolException.limit("流事件队列已满")
                            }
                        }
                    }
                }
                offer(session, JSONObject().put("type", "complete"))
                session.events.close()
            } catch (error: Exception) {
                offer(session, JSONObject().put("type", "error").put("message", error.message.orEmpty()))
                session.events.close()
            }
        }
        return id
    }

    fun next(id: String, timeoutMs: Long = 30_000L): JSONObject {
        val session = sessions[id] ?: throw ToolException("E_CLOSED", "流句柄无效或已关闭")
        return runBlocking {
            try { withTimeout(timeoutMs.coerceIn(1L, 60_000L)) { session.events.receive() } }
            catch (error: Exception) {
                if (error is ToolException) throw error
                if (!session.events.isClosedForReceive && sessions.containsKey(id)) throw ToolException("E_TIMEOUT", "等待流事件超时")
                throw ToolException("E_CLOSED", "流已结束")
            }
        }
    }

    fun send(id: String, data: String) {
        val session = sessions[id] ?: throw ToolException("E_CLOSED", "流句柄无效或已关闭")
        if (data.toByteArray().size > 64 shl 10) throw ToolException.limit("单条消息超过 64 KiB")
        val socket = session.socket ?: throw ToolException("E_UNSUPPORTED", "只有 WebSocket 支持 send")
        if (!socket.send(data)) throw ToolException.network("WebSocket 发送失败")
    }

    fun close(id: String) {
        owners.remove(id)
        sessions.remove(id)?.let { session ->
            session.socket?.close(1000, "closed")
            session.call?.cancel()
            session.events.close()
        }
    }

    fun bindOwner(id: String, pluginId: String) { if (sessions.containsKey(id)) owners[id] = pluginId }
    fun clearPlugin(pluginId: String) { owners.filterValues { it == pluginId }.keys.forEach(::close) }

    fun closeAll() {
        sessions.keys.toList().forEach(::close)
        scope.cancel()
    }

    private fun accept(id: String, session: Session, text: String) {
        session.bytes += text.toByteArray().size
        if (text.toByteArray().size > 64 shl 10 || session.bytes > 8 shl 20) {
            close(id)
            return
        }
        offer(session, JSONObject().put("type", "message").put("data", text).put("text", text))
    }

    private fun offer(session: Session, event: JSONObject): Boolean = session.events.trySend(event).isSuccess

    private fun check(raw: String, schemes: Set<String>) {
        val uri = runCatching { URI(raw) }.getOrNull() ?: throw ToolException.parse("流地址无效")
        val host = uri.host?.lowercase()?.trim('[', ']') ?: throw ToolException.parse("流地址缺少主机")
        if (uri.scheme?.lowercase() !in schemes || uri.rawUserInfo != null) throw ToolException("E_PERMISSION", "流协议不允许")
        val blocked = if (NetGuard.isIPLiteral(host)) NetGuard.isBlockedIP(host) else NetGuard.resolvesToBlocked(host)
        if (blocked) throw ToolException.permission("禁止连接内网地址")
    }
}
