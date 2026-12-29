package app.iduanju.core.plugin

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/**
 * SUB2: scan a detail/play page for subtitle addresses — the app-side fallback when
 * play() returns no subtitles at all. Pure function, no network: the caller fetches
 * the page (see [PluginVideo.fetchPageSubtitles]) and hands the HTML here.
 *
 * Sources, in priority order (first hit wins per URL):
 *  1. `<track kind="subtitles"|"captions" src srclang label>` — the precise one;
 *  2. JSON `subtitles` / `subtitle` fields anywhere in the page (e.g. a player config
 *     blob in a `<script>`): an array of `{url, lang, format}` objects (or plain URL
 *     strings), or a single such object. Entries are passed through to
 *     [PluginVideo.parseSubtitles] by the caller, so lang/format/name fallbacks and
 *     the P4 public-HTTPS guard apply exactly as for play() subtitles;
 *  3. quoted subtitle file URLs (`.vtt/.srt/.ass/.ssa/.ttml/.dfxp`, absolute or
 *     root-relative, optional query/fragment) — e.g. download links or player JSON
 *     under another key. Fuzzy by design: anything found here still has to pass the
 *     same-site check below and the P4 guard in parseSubtitles.
 *
 * Same-site rule (task requirement): a candidate is only kept when its host is the
 * page host or one of the episode's stream hosts, passed in as [allowedHosts].
 * Relative URLs are resolved against the page URL first. Nothing here fetches,
 * executes, or trusts the page beyond that: a hostile page can at most nominate a
 * same-site public-HTTPS address, which parseSubtitles still vets.
 */
internal object SubtitlePageExtractor {

    /** Subtitle file extensions accepted as bare links (same keys as PlayerMedia.subtitleMimeByName). */
    val SUBTITLE_EXTENSIONS = setOf("vtt", "srt", "ass", "ssa", "ttml", "dfxp")

    /** Raw candidates handed to parseSubtitles; the 20-track cap lives there. */
    const val MAX_CANDIDATES = 40

    private val TRACK_TAG = Regex("""<track\b[^<>]*>""", RegexOption.IGNORE_CASE)
    private val ATTR = Regex("""([A-Za-z_:][\w:.-]*)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+))""")
    private val QUOTED_SUB_URL = Regex(
        """["']((?:https?:)?//[^"'<>\s]*?\.(?:vtt|srt|ass|ssa|ttml|dfxp)(?:[?#][^"'<>\s]*)?|/[^"'<>\s]*?\.(?:vtt|srt|ass|ssa|ttml|dfxp)(?:[?#][^"'<>\s]*)?)["']""",
        RegexOption.IGNORE_CASE
    )
    private val JSON_SUBS_KEY = Regex(""""subtitles?"\s*:\s*""")

    /**
     * Scan [html] (fetched from [pageUrl]) for subtitle addresses. Returns a JSONArray
     * of `{url, lang?, format?, name?}` items with absolute, same-site URLs, deduped
     * by URL (first wins). Empty array when nothing usable is found.
     */
    fun extract(html: String, pageUrl: String, allowedHosts: Set<String>): JSONArray {
        val out = JSONArray()
        val seen = HashSet<String>()
        fun add(url: String?, lang: String?, format: String?, name: String?) {
            val raw = url?.trim().orEmpty()
            if (raw.isEmpty() || raw.length > 2000 || out.length() >= MAX_CANDIDATES) return
            val abs = resolveUrl(raw, pageUrl) ?: return
            val host = runCatching { URI(abs).host?.lowercase() }.getOrNull() ?: return
            if (host !in allowedHosts) return
            if (!seen.add(abs)) return
            val item = JSONObject().put("url", abs)
            if (!lang.isNullOrBlank()) item.put("lang", lang)
            if (!format.isNullOrBlank()) item.put("format", format)
            if (!name.isNullOrBlank()) item.put("name", name)
            out.put(item)
        }
        // 1. <track> tags: kind absent (defaults to subtitles), subtitles, or captions.
        for (m in TRACK_TAG.findAll(html).take(128)) {
            if (m.value.length > 8192) continue
            val attrs = ATTR.findAll(m.value).associate { match ->
                match.groupValues[1].lowercase() to match.groupValues[2]
                    .ifEmpty { match.groupValues[3] }.ifEmpty { match.groupValues[4] }
            }
            val kind = attrs["kind"]?.lowercase().orEmpty()
            if (kind.isNotEmpty() && kind != "subtitles" && kind != "captions") continue
            add(attrs["src"], attrs["srclang"], null, attrs["label"])
        }
        // 2. JSON subtitles/subtitle fields anywhere in the page.
        for (m in JSON_SUBS_KEY.findAll(html).take(32)) {
            var i = m.range.last + 1
            while (i < html.length && html[i].isWhitespace()) i++
            if (i >= html.length) continue
            when (html[i]) {
                '[' -> {
                    val end = matchBracket(html, i, '[', ']') ?: continue
                    runCatching { JSONArray(html.substring(i, end + 1)) }.getOrNull()?.let { arr ->
                        for (j in 0 until minOf(arr.length(), MAX_CANDIDATES)) {
                            when (val el = arr.opt(j)) {
                                is JSONObject -> add(
                                    el.optString("url"),
                                    el.optString("lang").ifEmpty { el.optString("language") },
                                    el.optString("format"),
                                    el.optString("name").ifEmpty { el.optString("label") }
                                        .ifEmpty { el.optString("title") },
                                )
                                is String -> add(el, null, null, null)
                            }
                        }
                    }
                }
                '{' -> {
                    val end = matchBracket(html, i, '{', '}') ?: continue
                    runCatching { JSONObject(html.substring(i, end + 1)) }.getOrNull()?.let { obj ->
                        if (obj.has("url")) add(
                            obj.optString("url"),
                            obj.optString("lang").ifEmpty { obj.optString("language") },
                            obj.optString("format"),
                            obj.optString("name").ifEmpty { obj.optString("label") }
                                .ifEmpty { obj.optString("title") },
                        )
                    }
                }
            }
        }
        // 3. Quoted subtitle file URLs anywhere in the page.
        for (m in QUOTED_SUB_URL.findAll(html)) add(m.groupValues[1], null, null, null)
        return out
    }

    /** Index of the bracket closing the value opened at [open], or null when unbalanced. Strings are skipped. */
    private fun matchBracket(s: String, open: Int, openCh: Char, closeCh: Char): Int? {
        var depth = 0
        var inStr = false
        var esc = false
        for (i in open until minOf(s.length, open + 64 * 1024)) {
            val c = s[i]
            if (inStr) {
                if (esc) esc = false else if (c == '\\') esc = true else if (c == '"') inStr = false
                continue
            }
            when (c) {
                '"' -> inStr = true
                openCh -> if (++depth > 32) return null
                closeCh -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return null
    }

    /** Absolute URL for [raw] (absolute, protocol-relative, or relative to [base]); null when unresolvable. */
    private fun resolveUrl(raw: String, base: String): String? {
        val unescaped = raw.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
        return runCatching {
            if (unescaped.startsWith("http://") || unescaped.startsWith("https://")) unescaped
            else URI(base).resolve(unescaped.replace(" ", "%20")).toString()
        }.getOrNull()
    }
}
