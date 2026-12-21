package app.iduanju.ui.tool

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import app.iduanju.IdjApp
import app.iduanju.tool.WebToolSessions

@Composable
fun WebToolContainer(pluginId: String, homepage: String, modifier: Modifier = Modifier) {
    val app = IdjApp.instance
    val manifest = app.plugins.manifest(pluginId) ?: return
    val session = WebToolSessions.get(app, manifest)
    LaunchedEffect(pluginId, homepage) { session.open(homepage) }
    DisposableEffect(session) { onDispose { WebToolSessions.clearPlugin(pluginId) } }
    AndroidView(factory = { session.webView }, modifier = modifier)
}
