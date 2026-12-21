package app.iduanju.ui.tool

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.iduanju.IdjApp
import app.iduanju.core.tool.ToolPage
import app.iduanju.core.tool.ToolMode
import app.iduanju.tool.ToolRuntime
import app.iduanju.tool.PluginToolRequestExecutor
import app.iduanju.tool.ToolSession
import app.iduanju.ui.components.BackButton
import app.iduanju.ui.components.DSNavBar
import app.iduanju.ui.components.GlassTextButton
import app.iduanju.ui.components.dsCard
import app.iduanju.ui.theme.IdjThemeColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

@Composable
fun ToolWorkspaceContent(
    page: ToolPage,
    values: Map<String, Any?>,
    onValue: (String, Any?) -> Unit,
    onAction: (String) -> Unit,
    running: Boolean = false,
    error: String? = null,
    onRetry: () -> Unit = {},
) {
    LazyColumn(
        Modifier.fillMaxSize().background(IdjThemeColors.bg),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (running) item("running") {
            Column(Modifier.fillMaxWidth().dsCard(16.dp).padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("正在执行…", color = IdjThemeColors.text)
                LinearProgressIndicator(Modifier.fillMaxWidth().testTag("tool_running"), color = IdjThemeColors.accent)
            }
        }
        error?.let { message -> item("error") {
            Column(Modifier.fillMaxWidth().dsCard(16.dp).padding(14.dp).testTag("tool_error"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("执行失败", color = IdjThemeColors.danger)
                Text(message, color = IdjThemeColors.secondary)
                GlassTextButton("重试", onClick = onRetry)
            }
        } }
        items(page.body, key = { component -> component.id.ifBlank { component.key }.ifBlank { "${component.type}:${component.hashCode()}" } }) { component ->
            ToolComponentRenderer(component, values, onValue, { if (!running) onAction(it) })
        }
    }
}

@Composable
fun ToolWorkspaceScreen(pluginId: String, toolId: String, onBack: () -> Unit) {
    val app = IdjApp.instance
    var session by remember { mutableStateOf<ToolSession?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var pendingAction by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(pluginId, toolId) {
        try {
            val created = withContext(Dispatchers.IO) {
                val runtime = ToolRuntime(app.plugins)
                val instance = app.plugins.video(pluginId).inst
                val catalog = runtime.catalog(pluginId)
                runtime.session(pluginId, catalog, PluginToolRequestExecutor(instance.host))
            }
            session?.close()
            session = created
            created.open(toolId)
            app.toolStore.recordOpen(pluginId, toolId)
        } catch (cause: Exception) { error = cause.message ?: cause.toString() }
    }
    DisposableEffect(session) {
        val activeSession = session
        onDispose { activeSession?.close() }
    }
    Column(Modifier.fillMaxSize().background(IdjThemeColors.bg).statusBarsPadding()) {
        DSNavBar(session?.currentTool?.name ?: "工具", leading = { BackButton(onClick = onBack) }, trailing = {
            GlassTextButton("刷新") { session?.refreshView() }
        })
        error?.let { Text(it, color = IdjThemeColors.danger, modifier = Modifier.padding(16.dp)) }
        if (session?.currentTool?.mode == ToolMode.WEB) {
            WebToolContainer(pluginId, session?.currentTool?.homepage.orEmpty(), Modifier.weight(1f))
        } else session?.page?.let { page ->
            ToolWorkspaceContent(
                page = page,
                values = session?.values.orEmpty(),
                onValue = { id, value -> session?.updateValue(id, value) },
                onAction = { action ->
                    if (session?.currentTool?.recipe?.optBoolean("confirmationRequired") == true) pendingAction = action
                    else session?.dispatch(action, JSONObject())
                },
                running = session?.running == true,
                error = session?.error,
                onRetry = { session?.dispatch("execute", JSONObject()) },
            )
        } ?: Text(if (error == null) "正在加载工具…" else "请返回后重试", color = IdjThemeColors.secondary, modifier = Modifier.padding(24.dp))
        session?.let { ToolEffects(it, onBack) }
        LaunchedEffect(session?.result) {
            val current = session ?: return@LaunchedEffect
            current.result?.let {
                app.toolStore.recordResult(pluginId, current.currentTool?.id ?: toolId, it.toString(), emptyMap(), emptySet())
            }
        }
    }
    if (pendingAction != null) {
        AlertDialog(
            onDismissRequest = { pendingAction = null },
            containerColor = IdjThemeColors.sheet,
            title = { Text("确认执行", color = IdjThemeColors.text) },
            text = { Text("此操作可能修改远端数据，请确认输入和权限。", color = IdjThemeColors.secondary) },
            confirmButton = { GlassTextButton("确认执行") {
                session?.dispatch(pendingAction!!, JSONObject()); pendingAction = null
            } },
            dismissButton = { GlassTextButton("取消", onClick = { pendingAction = null }) },
        )
    }
}
