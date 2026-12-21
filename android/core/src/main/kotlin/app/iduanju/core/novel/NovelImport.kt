package app.iduanju.core.novel

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

data class NovelParsed(
    val title: String,
    val author: String?,
    val text: String,
    val chapters: List<Chapter>,
    /** Raw EPUB cover image bytes (JPEG/PNG/GIF/WebP), or null when the book has no cover. */
    val cover: ByteArray? = null,
) {
    data class Chapter(val title: String, val start: Int, val end: Int)
}

/** Local TXT/EPUB decoder and chapter splitter, matching the iOS NovelImport behavior. */
object NovelImport {
    /** TXT keeps the pre-existing 20 MB cap; EPUB is capped at 50 MB (iOS has no cap). */
    const val TXT_MAX_BYTES = 20 * 1024 * 1024
    const val EPUB_MAX_BYTES = 50 * 1024 * 1024
    /** Guard against zip bombs: total uncompressed EPUB payload must stay under this. */
    private const val EPUB_MAX_UNCOMPRESSED_BYTES = 200L * 1024 * 1024

    private val heading = Regex("""^(?:第[0-9零〇一二两三四五六七八九十百千万]+[章回节卷集部篇](?:[ 　:：·、.\-—].{0,30}|.{0,30})|(?:chapter)\s*\d+.{0,30}|序章.{0,20}|序言|前言|楔子.{0,20}|引子.{0,20}|尾声.{0,20}|后记|番外.{0,24})$""", RegexOption.IGNORE_CASE)

    fun parse(data: ByteArray, fileName: String): NovelParsed {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        val title = fileName.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.').ifBlank { "本地小说" }
        return when (ext) {
            "txt", "text", "" -> {
                require(data.isNotEmpty()) { "TXT 文件为空" }
                require(data.size <= TXT_MAX_BYTES) { "TXT 文件超过 20 MB" }
                val normalized = normalize(decode(data))
                require(normalized.isNotBlank()) { "TXT 文件没有正文" }
                NovelParsed(title, null, normalized, splitChapters(normalized))
            }
            "epub" -> {
                require(data.isNotEmpty()) { "EPUB 文件为空" }
                require(data.size <= EPUB_MAX_BYTES) { "EPUB 文件超过 50 MB" }
                parseEpub(data, title)
            }
            else -> throw IllegalArgumentException("不支持的格式：$ext（支持 TXT / EPUB）")
        }
    }

    fun decode(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte())
            return strict(bytes.copyOfRange(3, bytes.size), Charsets.UTF_8)
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte())
            return strict(bytes.copyOfRange(2, bytes.size), Charsets.UTF_16LE).trimStart('\uFEFF')
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte())
            return strict(bytes.copyOfRange(2, bytes.size), Charsets.UTF_16BE).trimStart('\uFEFF')
        for (charset in listOf(Charsets.UTF_8, Charset.forName("GB18030"), Charset.forName("Big5"))) {
            try { return strict(bytes, charset) } catch (_: CharacterCodingException) { }
        }
        throw IllegalArgumentException("无法识别文件编码（支持 UTF-8 / GB18030 / UTF-16）")
    }

    fun normalize(raw: String): String = raw.replace("\r\n", "\n").replace('\r', '\n')
        .split('\n').map { it.trim().trim('\u3000', '\u00A0') }.filter { it.isNotEmpty() }.joinToString("\n")

    fun splitChapters(text: String): List<NovelParsed.Chapter> {
        val lines = text.split('\n')
        val starts = arrayListOf<Pair<String, Int>>()
        var offset = 0
        for (line in lines) {
            if (line.length <= 40 && heading.matches(line)) starts += line to offset
            offset += line.length + 1
        }
        if (starts.isNotEmpty()) {
            val out = arrayListOf<NovelParsed.Chapter>()
            val first = starts.first()
            if (first.second > 0 && text.substring(0, first.second).trim().length > 80) out += NovelParsed.Chapter("前言", 0, first.second)
            starts.forEachIndexed { i, (name, start) ->
                val from = if (i == 0 && out.isEmpty()) 0 else start
                val end = starts.getOrNull(i + 1)?.second ?: text.length
                if (end > from) out += NovelParsed.Chapter(name, from, end)
            }
            return out
        }
        val out = arrayListOf<NovelParsed.Chapter>()
        var start = 0
        while (start < text.length) {
            var end = minOf(text.length, start + 8000)
            if (end < text.length) {
                val newline = text.indexOf('\n', end).takeIf { it >= 0 && it - end <= 2000 }
                if (newline != null) end = newline + 1
            }
            out += NovelParsed.Chapter("第 ${out.size + 1} 节", start, end)
            start = end
        }
        return out
    }

    // MARK: EPUB — mirrors iOS STV/Novel/NovelImport.swift EPUB.parse():
    // META-INF/container.xml → OPF → spine; title/author/cover from OPF metadata,
    // chapters in spine order with plain text extracted from each XHTML file.
    // java.util.zip replaces iOS's hand-rolled ZipArchive (stored + deflate).
    fun parseEpub(data: ByteArray, fallbackTitle: String): NovelParsed {
        val entries = readZipEntries(data)
        val container = readEntryText(entries, "META-INF/container.xml")
            ?: throw IllegalArgumentException("EPUB 解析失败：缺少 container.xml")
        val opfPath = firstMatch("""full-path\s*=\s*"([^"]+)"""", container)
            ?: firstMatch("""full-path\s*=\s*'([^']+)'""", container)
            ?: throw IllegalArgumentException("EPUB 解析失败：缺少 container.xml")
        val opfBytes = lookupEntry(entries, opfPath)
            ?: throw IllegalArgumentException("EPUB 解析失败：缺少 $opfPath")
        val pkg = parseOpf(opfBytes)
        val dir = opfPath.substringBeforeLast('/', "")

        var text = ""
        val chapters = arrayListOf<NovelParsed.Chapter>()
        for (idref in pkg.spine) {
            val item = pkg.manifest[idref] ?: continue
            if (!item.type.contains("html", ignoreCase = true)) continue
            val htmlBytes = lookupEntry(entries, resolveHref(item.href, dir)) ?: continue
            val html = runCatching { decode(htmlBytes) }.getOrNull() ?: continue
            val (headingText, body) = extractHtml(html)
            if (body.isEmpty()) continue
            val chapterTitle = headingText ?: "第 ${chapters.size + 1} 章"
            // Title is the chapter's first line unless the body already starts with it.
            val chunk = if (body.startsWith(chapterTitle)) body else chapterTitle + "\n" + body
            val start = text.length
            text += (if (text.isEmpty()) "" else "\n") + chunk
            chapters += NovelParsed.Chapter(chapterTitle, if (start == 0) 0 else start + 1, text.length)
        }
        require(chapters.isNotEmpty()) { "EPUB 解析失败：没有正文" }
        val cover = pkg.coverHref?.let { href -> lookupEntry(entries, resolveHref(href, dir)) }
        return NovelParsed(pkg.title ?: fallbackTitle, pkg.author, text, chapters, cover)
    }

    private fun readZipEntries(data: ByteArray): Map<String, ByteArray> {
        if (data.size < 2 || data[0] != 'P'.code.toByte() || data[1] != 'K'.code.toByte())
            throw IllegalArgumentException("EPUB 解析失败：不是 ZIP 文件")
        val out = linkedMapOf<String, ByteArray>()
        var total = 0L
        java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(data)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val bytes = zip.readBytes()
                    total += bytes.size
                    require(total <= EPUB_MAX_UNCOMPRESSED_BYTES) { "EPUB 解析失败：解压后体积过大" }
                    out.putIfAbsent(entry.name, bytes)
                }
                entry = zip.nextEntry
            }
        }
        return out
    }

    /** Exact-name lookup, falling back to a case-insensitive match (like iOS ZipArchive.data). */
    private fun lookupEntry(entries: Map<String, ByteArray>, name: String): ByteArray? =
        entries[name] ?: entries.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    private fun readEntryText(entries: Map<String, ByteArray>, name: String): String? {
        val bytes = lookupEntry(entries, name) ?: return null
        return runCatching { decode(bytes) }.getOrNull()
    }

    /** Minimal OPF reader: dc:title / dc:creator, manifest, spine, cover image (mirrors iOS EPUB.OPF). */
    private fun parseOpf(opfBytes: ByteArray): OpfPackage {
        val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            isXIncludeAware = false
            isExpandEntityReferences = false
            // Harden against XXE; EPUBs are local files but their XML is untrusted input.
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        }
        val doc = try {
            factory.newDocumentBuilder().parse(java.io.ByteArrayInputStream(opfBytes))
        } catch (e: Exception) {
            throw IllegalArgumentException("EPUB 解析失败：OPF 无法解析", e)
        }
        val manifest = linkedMapOf<String, OpfItem>()
        val spine = arrayListOf<String>()
        var title: String? = null
        var author: String? = null
        var coverId: String? = null
        val nodes = doc.getElementsByTagName("*")
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? org.w3c.dom.Element ?: continue
            when (el.tagName.substringAfter(':')) {
                "item" -> {
                    val id = el.getAttribute("id")
                    val href = el.getAttribute("href")
                    if (id.isNotEmpty() && href.isNotEmpty()) {
                        manifest[id] = OpfItem(href, el.getAttribute("media-type"), el.getAttribute("properties"))
                    }
                }
                "itemref" -> {
                    val idref = el.getAttribute("idref")
                    if (idref.isNotEmpty() && el.getAttribute("linear") != "no") spine += idref
                }
                "meta" -> if (el.getAttribute("name") == "cover") coverId = el.getAttribute("content").takeIf { it.isNotEmpty() }
                "title" -> if (title == null) title = el.textContent.trim().takeIf { it.isNotEmpty() }
                "creator" -> if (author == null) author = el.textContent.trim().takeIf { it.isNotEmpty() }
            }
        }
        val coverHref = coverId?.let { manifest[it] }?.takeIf { it.type.startsWith("image", ignoreCase = true) }?.href
            ?: manifest.values.firstOrNull { it.properties.contains("cover-image") }?.href
        return OpfPackage(title, author, manifest, spine, coverHref)
    }

    private data class OpfPackage(
        val title: String?,
        val author: String?,
        val manifest: Map<String, OpfItem>,
        val spine: List<String>,
        val coverHref: String?,
    )

    private data class OpfItem(val href: String, val type: String, val properties: String)

    /** Resolve an OPF-relative href against the OPF directory (mirrors iOS EPUB.resolve). */
    private fun resolveHref(href: String, dir: String): String {
        val clean = percentDecode(href.substringBefore('#'))
        val parts = arrayListOf<String>()
        if (dir.isNotEmpty()) parts += dir.split('/')
        for (p in clean.split('/')) {
            when {
                p == ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                p != "." && p.isNotEmpty() -> parts += p
            }
        }
        return parts.joinToString("/")
    }

    /** Percent-decode without turning '+' into a space (unlike URLDecoder). */
    private fun percentDecode(s: String): String {
        if ('%' !in s) return s
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < s.length) {
            if (s[i] == '%' && i + 2 < s.length) {
                val hex = s.substring(i + 1, i + 3).toIntOrNull(16)
                if (hex != null) {
                    out.write(hex)
                    i += 3
                    continue
                }
            }
            val cp = s.codePointAt(i)
            out.write(String(Character.toChars(cp)).toByteArray(Charsets.UTF_8))
            i += Character.charCount(cp)
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun firstMatch(pattern: String, s: String): String? =
        Regex(pattern, RegexOption.IGNORE_CASE).find(s)?.groupValues?.getOrNull(1)?.takeIf { it.isNotEmpty() }

    // MARK: XHTML → plain text (mirrors iOS HTMLText.extract: regex-based on purpose,
    // EPUBs with HTML entities or sloppy markup would trip a strict XML parser).

    /** XHTML chapter → (heading, plain paragraphs). */
    private fun extractHtml(html: String): Pair<String?, String> {
        var s = html
        for (tag in listOf("head", "script", "style")) {
            s = s.replace(Regex("<$tag[\\s\\S]*?</$tag>", RegexOption.IGNORE_CASE), "")
        }
        val heading = firstMatch("""<h[1-3][^>]*>([\s\S]*?)</h[1-3]>""", s)?.let { cleanHtmlText(it) }?.takeIf { it.isNotEmpty() }
            ?: firstMatch("""<title[^>]*>([\s\S]*?)</title>""", html)?.let { cleanHtmlText(it) }?.takeIf { it.isNotEmpty() }
        s = s.replace(Regex("""<br\s*/?>|</(p|div|h[1-6]|li|tr|blockquote|section)>""", RegexOption.IGNORE_CASE), "\n")
        val body = normalize(decodeEntities(stripTags(s)))
        return heading to body
    }

    private fun stripTags(s: String): String = s.replace(Regex("<[^>]+>"), "")

    private fun cleanHtmlText(s: String): String =
        decodeEntities(s).split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")

    private fun decodeEntities(s: String): String {
        if ('&' !in s) return s
        var out = s
        for ((k, v) in mapOf(
            "&nbsp;" to " ", "&lt;" to "<", "&gt;" to ">", "&quot;" to "\"", "&apos;" to "'",
            "&#39;" to "'", "&hellip;" to "…", "&mdash;" to "—", "&ldquo;" to "“", "&rdquo;" to "”",
            "&lsquo;" to "‘", "&rsquo;" to "’",
        )) out = out.replace(k, v)
        val numeric = Regex("&#(x?)([0-9a-fA-F]+);")
        val result = StringBuilder()
        var last = 0
        for (m in numeric.findAll(out)) {
            result.append(out, last, m.range.first)
            val hex = m.groupValues[1] == "x"
            val codePoint = m.groupValues[2].toIntOrNull(if (hex) 16 else 10)
            if (codePoint != null && codePoint in 0..0x10FFFF) {
                result.append(String(Character.toChars(codePoint)))
            }
            last = m.range.last + 1
        }
        result.append(out, last, out.length)
        return result.toString().replace("&amp;", "&")
    }

    private fun strict(bytes: ByteArray, charset: Charset): String = charset.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes)).toString()
}
