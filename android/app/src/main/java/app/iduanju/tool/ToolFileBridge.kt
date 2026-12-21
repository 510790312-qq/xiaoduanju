package app.iduanju.tool

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import app.iduanju.core.tool.ToolException
import org.json.JSONObject
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class ToolFileBridge(context: Context) {
    private val resolver = context.applicationContext.contentResolver
    private val handles = ConcurrentHashMap<String, Grant>()

    private data class Grant(val pluginId: String, val uri: Uri, val sessionId: String, val writable: Boolean = false)

    fun register(pluginId: String, uri: Uri, sessionId: String, writable: Boolean = false): String {
        require(uri.scheme == "content") { "文件必须通过系统选择器授权" }
        val id = UUID.randomUUID().toString()
        handles[id] = Grant(pluginId, uri, sessionId, writable)
        return id
    }

    fun readText(pluginId: String, handle: String, encoding: String = "UTF-8"): String =
        String(readBytes(pluginId, handle), runCatching { charset(encoding) }.getOrElse { Charsets.UTF_8 })

    fun readBytes(pluginId: String, handle: String): ByteArray = checked(pluginId, handle).let { grant ->
        resolver.openInputStream(grant.uri)?.use { it.readCapped(MAX_BYTES + 1) }?.also {
            if (it.size > MAX_BYTES) throw ToolException.limit("文件超过 20 MiB")
        } ?: throw ToolException("E_NOT_FOUND", "文件不可读")
    }

    fun stat(pluginId: String, handle: String): JSONObject {
        val grant = checked(pluginId, handle)
        var name = "document"
        var size = -1L
        resolver.query(grant.uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIndex >= 0) name = cursor.getString(nameIndex).orEmpty()
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
            }
        }
        return JSONObject().put("name", validateName(name)).put("size", size)
            .put("mime", resolver.getType(grant.uri) ?: "application/octet-stream")
    }

    fun write(pluginId: String, handle: String, content: ByteArray) {
        val grant = checked(pluginId, handle, write = true)
        if (content.size > MAX_BYTES) throw ToolException.limit("导出超过 20 MiB")
        resolver.openOutputStream(grant.uri, "wt")?.use { it.write(content) }
            ?: throw ToolException.network("无法写入用户选择的位置")
    }

    fun validateName(name: String): String {
        val clean = name.trim().take(200)
        if (clean.isEmpty() || clean == "." || clean == ".." || clean.contains('/') || clean.contains('\\') || clean.any { it.code < 32 }) {
            throw ToolException("E_PERMISSION", "文件名不安全")
        }
        return clean
    }

    fun closeSession(sessionId: String) { handles.entries.removeAll { it.value.sessionId == sessionId } }
    fun clearPlugin(pluginId: String) { handles.entries.removeAll { it.value.pluginId == pluginId } }

    private fun checked(pluginId: String, handle: String, write: Boolean = false): Grant {
        val grant = handles[handle] ?: throw ToolException.permission("文件句柄无效")
        if (grant.pluginId != pluginId) throw ToolException.permission("文件句柄属于其他插件")
        if (write && !grant.writable) throw ToolException.permission("此文件句柄不可写")
        return grant
    }

    private fun InputStream.readCapped(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(minOf(limit, 32 * 1024))
        val buffer = ByteArray(16 * 1024)
        while (out.size() < limit) {
            val count = read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (count < 0) break
            if (count > 0) out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }

    private companion object { const val MAX_BYTES = 20 shl 20 }
}
