package app.iduanju.ui.rss

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.Bookmark
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.iduanju.IdjApp
import app.iduanju.core.rss.RssArticle
import app.iduanju.core.rss.RssReadability
import app.iduanju.ui.components.BackButton
import app.iduanju.ui.components.DSNavBar
import app.iduanju.ui.components.GlassSwitch
import app.iduanju.ui.components.GlassTextButton
import app.iduanju.ui.components.PlainIconButton
import app.iduanju.ui.components.dsCard
import app.iduanju.ui.theme.IdjThemeColors
import coil.compose.AsyncImage
import org.jsoup.Jsoup

@Composable
fun RssArticleScreen(id: String, onBack: () -> Unit) {
    val repository = IdjApp.instance.rssRepository
    val context = LocalContext.current
    val speech = remember { app.iduanju.rss.RssSpeechController(context) }
    val prefs = remember { context.getSharedPreferences("rss", Context.MODE_PRIVATE) }
    var fontSizeSp by remember { mutableIntStateOf(prefs.getInt("readerFontSizeSp", 18).coerceIn(15, 24)) }
    var showImages by remember { mutableStateOf(prefs.getBoolean("readerShowImages", true)) }
    DisposableEffect(Unit) { onDispose { speech.close() } }
    var article by remember(id) { mutableStateOf<RssArticle?>(null) }
    var error by remember(id) { mutableStateOf<String?>(null) }
    LaunchedEffect(id) {
        try { article = repository.openArticle(id) } catch (cause: Exception) { error = cause.message }
    }
    article?.let { current ->
        RssArticleContent(
            article = current,
            onBack = onBack,
            onStarred = {
                repository.setStarred(current.id, !current.starred)
                article = current.copy(starred = !current.starred)
            },
            onReadLater = {
                repository.setReadLater(current.id, !current.readLater)
                article = current.copy(readLater = !current.readLater)
            },
            onSpeech = {
                if (speech.playing) speech.pause() else speech.play(
                    Jsoup.parse(current.content.ifBlank { current.summary }).text(),
                )
            },
            speaking = speech.playing,
            speechError = speech.error,
            fontSizeSp = fontSizeSp,
            showImages = showImages,
            onFontSizeChange = {
                fontSizeSp = it.coerceIn(15, 24)
                prefs.edit().putInt("readerFontSizeSp", fontSizeSp).apply()
            },
            onShowImagesChange = {
                showImages = it
                prefs.edit().putBoolean("readerShowImages", it).apply()
            },
        )
    } ?: Column(Modifier.fillMaxSize().background(IdjThemeColors.bg).statusBarsPadding()) {
        DSNavBar("正文", leading = { BackButton(onClick = onBack) })
        Text(error ?: "正在加载正文…", color = IdjThemeColors.secondary, modifier = Modifier.padding(24.dp))
    }
}

@Composable
fun RssArticleContent(
    article: RssArticle,
    onBack: () -> Unit = {},
    onStarred: () -> Unit = {},
    onReadLater: () -> Unit = {},
    onSpeech: () -> Unit = {},
    speaking: Boolean = false,
    speechError: String? = null,
    fontSizeSp: Int = 18,
    showImages: Boolean = true,
    onFontSizeChange: (Int) -> Unit = {},
    onShowImagesChange: (Boolean) -> Unit = {},
) {
    val c = IdjThemeColors
    val context = LocalContext.current
    var showSettings by remember { mutableStateOf(false) }
    val body = article.content.ifBlank { article.summary }
    val document = remember(body, article.link) {
        Jsoup.parse(if (body.isBlank()) body else RssReadability.extract(body, article.link), article.link)
    }
    val root = document.selectFirst("article,main") ?: document.body()
    Column(Modifier.fillMaxSize().background(c.bg).statusBarsPadding()) {
        DSNavBar(
            "正文",
            leading = { BackButton(onClick = onBack) },
            trailing = {
                Row {
                    PlainIconButton(
                        if (article.starred) Icons.Outlined.Star else Icons.Outlined.StarBorder,
                        "收藏", tint = if (article.starred) c.accentWarm else c.text, onClick = onStarred,
                    )
                    PlainIconButton(
                        if (article.readLater) Icons.Outlined.Bookmark else Icons.Outlined.BookmarkBorder,
                        "稍后读", tint = if (article.readLater) c.accent else c.text, onClick = onReadLater,
                    )
                    PlainIconButton(
                        Icons.Outlined.Settings, "阅读排版", Modifier.testTag("rss_reading_settings"),
                    ) { showSettings = true }
                }
            },
        )
        Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 760.dp).fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    article.title, color = c.text, fontSize = 26.sp, lineHeight = 34.sp,
                    fontWeight = FontWeight.Bold, modifier = Modifier.testTag("rss_article_title"),
                )
                Text(
                    listOf(article.author, articleDate(article.publishedAtMs)).filter { it.isNotBlank() }.joinToString(" · "),
                    color = c.secondary, fontSize = 12.sp,
                )
                if (article.tags.isNotEmpty()) Text(
                    article.tags.joinToString(" · "), color = c.accent, fontSize = 12.sp, lineHeight = 17.sp,
                )
                if (showImages && (article.cover.startsWith("https://") || article.cover.startsWith("http://"))) {
                    AsyncImage(
                        article.cover, "文章封面",
                        Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(16.dp))
                            .background(c.thumb).testTag("rss_cover"),
                        contentScale = ContentScale.Crop,
                    )
                }
                Column(Modifier.fillMaxWidth().dsCard(18.dp).padding(18.dp)) {
                    if (body.isBlank()) Text("正文为空，可打开原文阅读。", color = c.secondary)
                    else RssDocumentBody(root, showImages, fontSizeSp) { target ->
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(target))) }
                    }
                }
                if (speechError != null) Text(speechError, color = c.danger, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    PlainIconButton(Icons.AutoMirrored.Outlined.VolumeUp, if (speaking) "暂停朗读" else "朗读", tint = if (speaking) c.accent else c.text, onClick = onSpeech)
                    PlainIconButton(Icons.Outlined.Share, "分享") {
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, article.title)
                            putExtra(Intent.EXTRA_TEXT, "${article.title}\n${article.link}")
                        }
                        context.startActivity(Intent.createChooser(intent, "分享文章"))
                    }
                    PlainIconButton(Icons.Outlined.OpenInBrowser, "打开原文") {
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(article.link)))
                        }
                    }
                }
            }
        }
    }
    if (showSettings) AlertDialog(
        onDismissRequest = { showSettings = false },
        containerColor = c.sheet,
        title = { Text("阅读排版", color = c.text, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PlainIconButton(Icons.Outlined.Remove, "减小字号") {
                        onFontSizeChange((fontSizeSp - 1).coerceIn(15, 24))
                    }
                    Text(
                        "$fontSizeSp sp", color = c.text, fontSize = 18.sp,
                        modifier = Modifier.weight(1f),
                    )
                    PlainIconButton(Icons.Outlined.Add, "增大字号", Modifier.testTag("rss_font_increase")) {
                        onFontSizeChange((fontSizeSp + 1).coerceIn(15, 24))
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("显示正文图片", color = c.text, modifier = Modifier.weight(1f))
                    GlassSwitch(
                        showImages, onShowImagesChange,
                        Modifier.testTag("rss_show_images"), label = "显示正文图片",
                    )
                }
            }
        },
        confirmButton = { GlassTextButton("完成") { showSettings = false } },
    )
}

private fun articleDate(value: Long): String = if (value <= 0L) "" else
    java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(value))
