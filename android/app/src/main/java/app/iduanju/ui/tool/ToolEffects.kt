package app.iduanju.ui.tool

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import app.iduanju.IdjApp
import app.iduanju.core.tool.ToolEffect
import app.iduanju.core.tool.ToolRequest
import app.iduanju.tool.PluginToolRequestExecutor
import app.iduanju.tool.ToolSession
import app.iduanju.ui.LocalNavigate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ToolEffects(session: ToolSession, onBack: () -> Unit) {
    val context = LocalContext.current
    val app = IdjApp.instance
    val scope = rememberCoroutineScope()
    val navigate = LocalNavigate.current
    var pendingDownload by remember { mutableStateOf<ToolEffect?>(null) }
    var pendingPickId by remember { mutableStateOf("file") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val handle = app.toolFiles.register(session.pluginId, uri, session.pluginId + ":" + session.currentTool?.id)
            session.updateValue(pendingPickId, handle)
            session.updateValue("fileHandle", handle)
        }
    }
    val creator = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val effect = pendingDownload
        pendingDownload = null
        if (uri == null || effect == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                val bytes = effectBytes(effect, session)
                val handle = app.toolFiles.register(session.pluginId, uri, session.pluginId + ":" + session.currentTool?.id, writable = true)
                app.toolFiles.write(session.pluginId, handle, bytes)
                app.toolFiles.closeSession(session.pluginId + ":" + session.currentTool?.id)
            }.onFailure { Toast.makeText(context, it.message ?: "导出失败", Toast.LENGTH_SHORT).show() }
        }
    }
    LaunchedEffect(session.effects) {
        session.effects.forEach { effect ->
            when (effect.type) {
                "toast" -> Toast.makeText(context, effect.props.optString("text"), Toast.LENGTH_SHORT).show()
                "copy" -> context.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("工具结果", effect.props.optString("text")))
                "share" -> {
                    val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, effect.props.optString("text").ifBlank { effect.props.optString("url") })
                    context.startActivity(Intent.createChooser(intent, "分享工具结果"))
                }
                "open" -> {
                    val url = effect.props.optString("url")
                    if (url.startsWith("https://") || url.startsWith("http://")) {
                        context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
                    }
                }
                "navigate" -> navigate(effect.props.optString("route"))
                "back", "close" -> onBack()
                "refresh" -> session.refreshView()
                "pickFile" -> {
                    pendingPickId = effect.props.optString("id").ifBlank { "file" }
                    val accept = effect.props.optJSONArray("accept")?.let { array ->
                        (0 until array.length()).map { array.optString(it) }.filter { it.isNotBlank() }.toTypedArray()
                    } ?: arrayOf("*/*")
                    picker.launch(accept)
                }
                "download" -> {
                    pendingDownload = effect
                    creator.launch(app.toolFiles.validateName(effect.props.optString("name", "result.bin")))
                }
            }
        }
        session.consumeEffects()
    }
}

private suspend fun effectBytes(effect: ToolEffect, session: ToolSession): ByteArray {
    effect.props.optString("text").takeIf { it.isNotEmpty() }?.let { return it.toByteArray() }
    effect.props.optString("content").takeIf { it.isNotEmpty() }?.let { return it.toByteArray() }
    effect.props.optString("bytes").takeIf { it.isNotEmpty() }?.let { return app.iduanju.core.util.Base64Codec.decode(it) }
    val url = effect.props.optString("url")
    if (url.isNotBlank()) return withContext(Dispatchers.IO) {
        val host = IdjApp.instance.plugins.video(session.pluginId).inst.host
        val response = PluginToolRequestExecutor(host).execute(ToolRequest(url = url, responseType = "base64"))
        if (response.status !in 200..299) throw app.iduanju.core.tool.ToolException("E_HTTP", "HTTP ${response.status}")
        app.iduanju.core.util.Base64Codec.decode(response.body)
    }
    throw app.iduanju.core.tool.ToolException("E_INPUT", "下载内容为空")
}
