package app.iduanju.core.plugin

import app.iduanju.core.util.Base64Codec
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * WeBox JS source (`WeBox.define({api,id,name,version,filters,list,search,detail,play})`)
 * imported as a synthesized idj1 video plugin: the original source is embedded verbatim
 * behind a small adapter that supplies the WeBox `ctx` (crypto/http/store/cache/settings/
 * signal/fail/url) on top of the idj1 `host` API and maps filters/list/search/detail/play
 * onto home/category/search/detail/play. Nothing site-specific lives here; domains are
 * harvested from the source text so the manifest allowlist covers its seed hosts, and any
 * further host the source learns at runtime goes through the normal domain-authorization
 * prompt (extraDomains), same as any other plugin.
 */
object WeBoxImport {
    class Rejected(message: String) : Exception(message)

    fun isWeBox(text: String): Boolean =
        text.contains("WeBox.define") && Regex("""WeBox\s*\.\s*define\s*\(""").containsMatchIn(text)

    private fun field(text: String, key: String): String? {
        // Only look inside the define({...}) head so later same-named keys don't win.
        val head = text.substringAfter("WeBox.define", "").take(2000)
        val m = Regex("""(?<![A-Za-z0-9_])$key\s*:\s*(['"])((?:\\.|(?!\1).)*)\1""").find(head) ?: return null
        return m.groupValues[2].replace("\\'", "'").replace("\\\"", "\"").replace("\\\\", "\\")
    }

    private fun boolField(text: String, key: String): Boolean {
        val head = text.substringAfter("WeBox.define", "").take(2000)
        return Regex("""(?<![A-Za-z0-9_])$key\s*:\s*true\b""").containsMatchIn(head)
    }

    private val ADULT = Regex("🔞|18\\+|18禁|成人|情色|\\bporn\\b", RegexOption.IGNORE_CASE)

    /** Hosts named in the source (URLs and bare domain strings), as wildcard-root rules. */
    fun domains(text: String): List<String> {
        val hosts = LinkedHashSet<String>()
        Regex("""https?://([a-zA-Z0-9.-]+\.[a-zA-Z]{2,})""").findAll(text).forEach { hosts += it.groupValues[1].lowercase() }
        Regex("""['"]([a-zA-Z0-9-]+\.[a-zA-Z0-9.-]*[a-zA-Z]{2,})['"]""").findAll(text).forEach {
            val h = it.groupValues[1].lowercase()
            // Skip file names / version-ish strings that merely look like domains.
            if (h.substringAfterLast('.') !in setOf("js", "json", "html", "css", "png", "jpg", "jpeg", "gif", "svg", "mp4", "m3u8", "txt", "md")) hosts += h
        }
        val rules = sortedSetOf<String>()
        for (h in hosts) {
            val rule = DomainRule.suggestedWildcard(h) ?: DomainRule.parse(h)?.text ?: continue
            rules += rule
            if (rules.size >= 200) break
        }
        return rules.toList()
    }

    /** Stable idj1 id from the WeBox id (must be reverse-domain, >=3 segments). */
    fun pluginId(weboxId: String?, seed: String): String {
        val clean = (weboxId ?: "").lowercase().replace(Regex("[^a-z0-9.-]"), "-").trim('.', '-')
        val parts = clean.split('.').filter { it.isNotEmpty() }
        val base = when {
            parts.size >= 3 -> parts.joinToString(".")
            parts.size == 2 -> "webox." + parts.joinToString(".")
            parts.size == 1 -> "webox.src." + parts[0]
            else -> "webox.src." + MessageDigest.getInstance("SHA-256").digest(seed.toByteArray())
                .joinToString("") { "%02x".format(it) }.take(12)
        }
        return base.take(100).trimEnd('.', '-')
    }

    /** The .idjplugin text for a WeBox source; throws [Rejected] with a user-facing reason. */
    fun bundle(text: String, fallbackName: String? = null): String {
        if (!isWeBox(text)) throw Rejected("不是 WeBox 源（缺少 WeBox.define）")
        val name = (field(text, "name") ?: fallbackName ?: "WeBox 源").take(40).ifBlank { "WeBox 源" }
        val version = field(text, "version")?.takeIf { PluginManifest.semver(it) != null } ?: "1.0.0"
        val id = pluginId(field(text, "id"), text)
        val domains = domains(text).ifEmpty { listOf("offline.invalid") }
        val adult = boolField(text, "adult") || ADULT.containsMatchIn(name)
        val source = mainJs(text)
        val hash = "sha256-" + Base64Codec.encode(MessageDigest.getInstance("SHA-256").digest(source.toByteArray()))
        val manifest = JSONObject().put("schema", 1).put("id", id).put("name", name).put("version", version)
            .put("author", JSONObject().put("name", "WeBox 导入")).put("type", "video").put("adult", adult)
            .put("minAppVersion", "1.5").put("entry", "main.js")
            .put("permissions", JSONObject().put("http", JSONArray(domains)).put("media", JSONArray(domains)).put("storage", true))
            .put("capabilities", JSONArray(listOf("home", "category", "search", "detail", "play", "filterPanel", "suggestions")))
            .put("integrity", JSONObject().put("files", JSONObject().put("main.js", hash)))
        return JSONObject().put("manifest", manifest).put("files", JSONObject().put("main.js", source)).toString()
    }

    /** Adapter + original source. The source runs inside a function scope so its top-level
     *  declarations cannot collide with the adapter or the idj1 export. */
    fun mainJs(source: String): String = buildString {
        append(ADAPTER_HEAD)
        append(source)
        if (!source.endsWith("\n")) append("\n")
        append(ADAPTER_TAIL)
    }

    private val ADAPTER_HEAD = """
let __weboxDef = null;
globalThis.WeBox = { define(d) { __weboxDef = d; } };
(function () {
""".trimIndent() + "\n"

    private val ADAPTER_TAIL = """
})();
if (!__weboxDef) throw host.error('E_INSTALL', 'WeBox 源未调用 WeBox.define');
const __def = __weboxDef;
function __ctx() {
  return {
    settings: host.settings || {},
    cache: { generation: 0, seconds: (s) => s },
    store: {
      get: async (k) => { const v = host.storage.get(String(k)); return v === undefined ? null : v; },
      set: async (k, v) => { host.storage.set(String(k), v); },
      remove: async (k) => { host.storage.remove(String(k)); }
    },
    crypto: {
      md5: (s) => host.crypto.md5(String(s)),
      sha1: (s) => host.crypto.sha1(String(s)),
      sha256: (s) => host.crypto.sha256(String(s)),
      aesEncrypt: (data, key, iv, o) => host.crypto.aes({ op: 'encrypt', mode: (o && o.mode) || 'cbc', data: String(data), key: String(key), iv: iv == null ? undefined : String(iv), in: (o && o.inputEncoding) || 'utf8', out: (o && o.outputEncoding) || 'base64' }),
      aesDecrypt: (data, key, iv, o) => host.crypto.aes({ op: 'decrypt', mode: (o && o.mode) || 'cbc', data: String(data), key: String(key), iv: iv == null ? undefined : String(iv), in: (o && o.inputEncoding) || 'base64', out: (o && o.outputEncoding) || 'utf8' })
    },
    http: {
      request: async (url, o) => __http(String(url), o || {}),
      get: async (url, o) => __http(String(url), Object.assign({}, o, { method: 'GET' })),
      post: async (url, o) => __http(String(url), Object.assign({}, o, { method: 'POST' }))
    },
    signal: { aborted: false, throwIfAborted() {} },
    fail: (code, message) => { throw host.error(__code(code), String(message || code)); },
    url: {
      origin: (u) => { const m = String(u).match(/^https?:\/\/[^/?#]+/i); return m ? m[0] : ''; },
      resolve: (base, rel) => host.url.resolve(String(base), String(rel))
    },
    log: (...a) => host.log(...a)
  };
}
function __code(code) {
  return ({ AUTH_REQUIRED: 'E_LOGIN_REQUIRED', NOT_FOUND: 'E_NOT_FOUND', NETWORK: 'E_NETWORK', UNSUPPORTED: 'E_UNSUPPORTED', INVALID_RESPONSE: 'E_PARSE' })[code] || 'E_INTERNAL';
}
async function __http(url, o) {
  const body = o.text !== undefined ? o.text : o.body;
  const r = await host.http.request({
    url, method: o.method || (body !== undefined ? 'POST' : 'GET'),
    headers: o.headers || {}, body, bodyType: 'text',
    timeout: o.timeoutMs || o.timeout || 20000, responseType: 'text'
  });
  return { status: r.status, headers: r.headers || {}, data: r.body, body: r.body, text: r.body, url: r.url };
}
function __items(r) {
  return ((r && r.items) || []).map((x) => ({
    id: String(x.id), title: x.title || '', cover: x.poster || x.cover || '',
    remarks: x.subtitle || x.remarks || '', desc: x.summary || x.description || ''
  }));
}
function __page(r) { return { items: __items(r), hasMore: !!(r && r.nextCursor), nextCursor: (r && r.nextCursor) || undefined }; }
async function __filters() {
  if (typeof __def.filters !== 'function') return [];
  const f = await __def.filters(__ctx());
  return Array.isArray(f) ? f : [];
}
function __cursor(page) { return page && page > 1 ? String(page) : null; }
export default {
  async home() {
    const filters = await __filters();
    const first = filters.find((f) => f && Array.isArray(f.options) && f.options.length);
    const categories = first ? first.options.map((o) => ({ id: String(o.value), name: String(o.label || o.value) })) : [];
    const req = { cursor: null, filters: {}, refresh: true };
    if (first) req.filters[first.key] = first.default !== undefined ? first.default : first.options[0].value;
    const r = await __def.list(__ctx(), req);
    return Object.assign({ categories }, __page(r));
  },
  async category({ id, page, filters: sel }) {
    const filters = await __filters();
    const first = filters.find((f) => f && Array.isArray(f.options) && f.options.length);
    const req = { cursor: __cursor(page), filters: {}, refresh: !page || page <= 1 };
    if (first) {
      const picked = id === '__filter' && Array.isArray(sel) && sel.length ? sel[0] : id;
      req.filters[first.key] = (picked && picked !== '__filter') ? picked : (first.default !== undefined ? first.default : first.options[0].value);
    }
    return __page(await __def.list(__ctx(), req));
  },
  async search({ keyword, page }) {
    return __page(await __def.search(__ctx(), { query: String(keyword || ''), cursor: __cursor(page), filters: {} }));
  },
  async detail({ id }) {
    const d = await __def.detail(__ctx(), { id: String(id) });
    return {
      title: d.title || '', cover: d.poster || d.cover || '', desc: d.summary || d.description || '',
      lines: (d.groups || []).map((g) => ({
        name: g.name || '播放',
        episodes: (g.episodes || []).map((e) => ({ id: encodeURIComponent(String(g.id || 'main')) + '|' + String(e.id), name: e.name || '' }))
      }))
    };
  },
  async filterPanel() {
    const filters = await __filters();
    return { rows: filters.filter((f) => f && Array.isArray(f.options) && f.options.length).map((f) => ({
      type: String(f.key), name: String(f.label || f.key), selectType: 2,
      items: f.options.map((o) => ({ id: String(o.value), name: String(o.label || o.value) }))
    })) };
  },
  async suggestions({ keyword, limit }) {
    const r = await __def.search(__ctx(), { query: String(keyword || ''), cursor: null, filters: {} });
    return { items: __items(r).slice(0, limit || 10) };
  },
  async play({ id, episodeId, line }) {
    const raw = String(episodeId || '');
    const sep = raw.indexOf('|');
    const groupId = sep > 0 ? decodeURIComponent(raw.slice(0, sep)) : 'main';
    const epId = sep > 0 ? raw.slice(sep + 1) : raw;
    const r = await __def.play(__ctx(), { contentId: String(id), episodeId: epId, groupId });
    return {
      streams: ((r && r.sources) || []).map((s) => ({
        url: s.url, name: s.name || '',
        format: /mpegurl|\.m3u8(?:[?#]|$)/i.test(String(s.mime || s.url || '')) ? 'hls' : 'mp4',
        headers: s.headers || {}
      }))
    };
  }
};
""".trimIndent() + "\n"
}
