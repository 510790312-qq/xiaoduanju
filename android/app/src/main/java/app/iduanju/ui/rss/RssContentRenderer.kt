package app.iduanju.ui.rss

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.iduanju.ui.theme.IdjThemeColors
import coil.compose.AsyncImage
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode

@Composable
fun RssDocumentBody(
    root: Element,
    showImages: Boolean,
    fontSizeSp: Int,
    onOpenLink: (String) -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        root.childNodes().forEach { node -> RssNode(node, showImages, fontSizeSp, onOpenLink) }
    }
}

@Composable
private fun RssNode(node: Node, showImages: Boolean, fontSizeSp: Int, onOpenLink: (String) -> Unit) {
    when (node) {
        is TextNode -> if (node.text().isNotBlank()) RssParagraph(listOf(node), fontSizeSp, onOpenLink)
        is Element -> RssElement(node, showImages, fontSizeSp, onOpenLink)
    }
}

@Composable
private fun RssElement(element: Element, showImages: Boolean, fontSizeSp: Int, onOpenLink: (String) -> Unit) {
    val c = IdjThemeColors
    when (element.normalName()) {
        "p" -> RssMixedParagraph(element, showImages, fontSizeSp, onOpenLink)
        "h1", "h2", "h3", "h4", "h5", "h6" -> {
            val size = when (element.normalName()) {
                "h1" -> fontSizeSp + 8
                "h2" -> fontSizeSp + 6
                "h3" -> fontSizeSp + 4
                else -> fontSizeSp + 2
            }
            Text(
                inlineText(element.childNodes(), c.accent, onOpenLink),
                color = c.text,
                fontSize = size.sp,
                lineHeight = (size * 1.4f).sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("rss_heading").semantics { heading() },
            )
        }
        "img" -> if (showImages) RssBodyImage(element)
        "figure" -> Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            element.select("img[src]").take(100).forEach { if (showImages) RssBodyImage(it) }
            element.selectFirst("figcaption")?.let { RssCaption(it, fontSizeSp, onOpenLink) }
        }
        "figcaption" -> RssCaption(element, fontSizeSp, onOpenLink)
        "blockquote" -> Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.glass).testTag("rss_quote"),
        ) {
            Box(Modifier.width(3.dp).height(56.dp).background(c.accent))
            Text(
                inlineText(element.childNodes(), c.accent, onOpenLink),
                color = c.secondary,
                fontSize = (fontSizeSp - 1).coerceAtLeast(14).sp,
                lineHeight = (fontSizeSp * 1.65f).sp,
                fontStyle = FontStyle.Italic,
                modifier = Modifier.weight(1f).padding(horizontal = 16.dp, vertical = 13.dp),
            )
        }
        "ul", "ol" -> Column(
            Modifier.fillMaxWidth().testTag("rss_list"),
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            element.children().filter { it.normalName() == "li" }.take(200).forEachIndexed { index, item ->
                Row(Modifier.fillMaxWidth()) {
                    Text(
                        if (element.normalName() == "ol") "${index + 1}." else "•",
                        color = c.accent,
                        fontSize = fontSizeSp.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.width(28.dp),
                    )
                    Text(
                        inlineText(item.childNodes(), c.accent, onOpenLink),
                        color = c.text,
                        fontSize = fontSizeSp.sp,
                        lineHeight = (fontSizeSp * 1.65f).sp,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
        "pre" -> Box(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.elevated)
                .horizontalScroll(rememberScrollState()).testTag("rss_code").padding(16.dp),
        ) {
            Text(
                element.text(),
                color = c.text,
                fontFamily = FontFamily.Monospace,
                fontSize = (fontSizeSp - 3).coerceAtLeast(12).sp,
                lineHeight = (fontSizeSp * 1.5f).sp,
                softWrap = false,
            )
        }
        "table" -> RssTable(element, fontSizeSp, onOpenLink)
        "hr" -> Box(Modifier.fillMaxWidth().height(1.dp).background(c.hairline))
        "div", "section", "article", "main", "body", "header", "footer" -> {
            if (element.hasClass("editor-image-source")) RssCaption(element, fontSizeSp, onOpenLink)
            else if (element.isInlineContainer()) RssParagraph(element.childNodes(), fontSizeSp, onOpenLink)
            else Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                element.childNodes().forEach { RssNode(it, showImages, fontSizeSp, onOpenLink) }
            }
        }
        else -> if (element.isInlineContainer()) RssParagraph(element.childNodes(), fontSizeSp, onOpenLink)
        else Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            element.childNodes().forEach { RssNode(it, showImages, fontSizeSp, onOpenLink) }
        }
    }
}

@Composable
private fun RssMixedParagraph(element: Element, showImages: Boolean, fontSizeSp: Int, onOpenLink: (String) -> Unit) {
    val images = element.select("img[src]")
    if (images.isEmpty()) {
        RssParagraph(element.childNodes(), fontSizeSp, onOpenLink)
        return
    }
    val chunks = ArrayList<List<Node>>()
    val inline = ArrayList<Node>()
    fun flush() {
        if (inline.any { it is TextNode && it.text().isNotBlank() || it is Element && it.text().isNotBlank() }) {
            chunks += inline.toList()
        }
        inline.clear()
    }
    element.childNodes().forEach { child ->
        val image = child as? Element
        if (image?.normalName() == "img") {
            flush()
            chunks += listOf(image)
        } else if (image != null && image.select("img[src]").isNotEmpty()) {
            flush()
            chunks += listOf(image)
        } else inline += child
    }
    flush()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        chunks.forEach { chunk ->
            val single = chunk.singleOrNull() as? Element
            if (single?.normalName() == "img") {
                if (showImages) RssBodyImage(single)
            } else if (single != null && single.select("img[src]").isNotEmpty()) {
                RssElement(single, showImages, fontSizeSp, onOpenLink)
            } else RssParagraph(chunk, fontSizeSp, onOpenLink)
        }
    }
}

@Composable
private fun RssParagraph(nodes: List<Node>, fontSizeSp: Int, onOpenLink: (String) -> Unit) {
    val c = IdjThemeColors
    val text = inlineText(nodes, c.accent, onOpenLink)
    if (text.isNotBlank()) Text(
        text,
        color = c.text,
        fontSize = fontSizeSp.sp,
        lineHeight = (fontSizeSp * 1.72f).sp,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun RssCaption(element: Element, fontSizeSp: Int, onOpenLink: (String) -> Unit) {
    val c = IdjThemeColors
    Text(
        inlineText(element.childNodes(), c.accent, onOpenLink),
        color = c.secondary,
        fontSize = (fontSizeSp - 4).coerceAtLeast(12).sp,
        lineHeight = (fontSizeSp * 1.25f).sp,
        modifier = Modifier.fillMaxWidth().testTag("rss_image_caption"),
    )
}

@Composable
private fun RssBodyImage(image: Element) {
    val c = IdjThemeColors
    val source = image.attr("abs:src").ifBlank { image.attr("src") }
    if (!source.startsWith("https://") && !source.startsWith("http://")) return
    var ratio by remember(source) { mutableFloatStateOf(16f / 9f) }
    AsyncImage(
        model = source,
        contentDescription = image.attr("alt").ifBlank { "正文图片" },
        modifier = Modifier.fillMaxWidth().aspectRatio(ratio).clip(RoundedCornerShape(12.dp))
            .background(c.thumb).testTag("rss_image"),
        contentScale = ContentScale.Fit,
        onSuccess = { state ->
            val size = state.painter.intrinsicSize
            if (size.width > 0f && size.height > 0f) ratio = (size.width / size.height).coerceIn(0.35f, 4f)
        },
    )
}

@Composable
private fun RssTable(table: Element, fontSizeSp: Int, onOpenLink: (String) -> Unit) {
    val c = IdjThemeColors
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.glass)
            .horizontalScroll(rememberScrollState()).testTag("rss_table").padding(8.dp),
    ) {
        table.select("tr").take(100).forEach { row ->
            Row {
                row.children().filter { it.normalName() == "th" || it.normalName() == "td" }.take(12).forEach { cell ->
                    Text(
                        inlineText(cell.childNodes(), c.accent, onOpenLink),
                        color = c.text,
                        fontSize = (fontSizeSp - 3).coerceAtLeast(12).sp,
                        lineHeight = (fontSizeSp * 1.35f).sp,
                        fontWeight = if (cell.normalName() == "th") FontWeight.Bold else FontWeight.Normal,
                        modifier = Modifier.widthIn(min = 88.dp, max = 240.dp).padding(10.dp),
                    )
                }
            }
            Spacer(Modifier.fillMaxWidth().height(1.dp).background(c.hairline))
        }
    }
}

private fun Element.isInlineContainer(): Boolean = childNodes().none {
    it is Element && it.normalName() in setOf("p", "h1", "h2", "h3", "h4", "h5", "h6", "figure", "blockquote", "ul", "ol", "pre", "table", "div", "section", "article", "hr")
}

private fun inlineText(nodes: List<Node>, accent: Color, onOpenLink: (String) -> Unit): AnnotatedString {
    data class PendingLink(val start: Int, val end: Int, val target: String)
    val links = ArrayList<PendingLink>()
    val result = buildAnnotatedString {
        fun appendNode(node: Node) {
            when (node) {
                is TextNode -> append(node.text())
                is Element -> {
                    if (node.normalName() == "img") return
                    if (node.normalName() == "br") {
                        append('\n')
                        return
                    }
                    val style = SpanStyle(
                        fontWeight = if (node.normalName() in setOf("b", "strong")) FontWeight.Bold else null,
                        fontStyle = if (node.normalName() in setOf("i", "em")) FontStyle.Italic else null,
                        fontFamily = if (node.normalName() == "code") FontFamily.Monospace else null,
                        textDecoration = when (node.normalName()) {
                            "u" -> TextDecoration.Underline
                            "s", "del" -> TextDecoration.LineThrough
                            else -> null
                        },
                    )
                    val start = length
                    withStyle(style) { node.childNodes().forEach(::appendNode) }
                    val target = node.attr("abs:href").ifBlank { node.attr("href") }
                    if (node.normalName() == "a" && length > start && (target.startsWith("https://") || target.startsWith("http://"))) {
                        addStyle(SpanStyle(color = accent, textDecoration = TextDecoration.Underline), start, length)
                        links += PendingLink(start, length, target)
                    }
                }
            }
        }
        nodes.forEach(::appendNode)
    }
    return buildAnnotatedString {
        append(result)
        links.forEach { link ->
            addLink(
                LinkAnnotation.Clickable(
                    tag = link.target,
                    styles = TextLinkStyles(SpanStyle(color = accent, textDecoration = TextDecoration.Underline)),
                    linkInteractionListener = { onOpenLink(link.target) },
                ),
                link.start,
                link.end,
            )
        }
    }
}
