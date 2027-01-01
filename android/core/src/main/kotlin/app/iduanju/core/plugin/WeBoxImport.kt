package app.iduanju.core.plugin

import app.iduanju.core.util.Base64Codec
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * WeBox JS source (`WeBox.define({api,id,name,version,filters,list,search,detail,play})`)
 * imported as a synthesized idj1 video plugin: the original source is embedded verbatim
 * behind a small adapter that supplies the WeBox `ctx` (crypto/http/store/cache/settings/
 * signal/fail/url/session/capabilities/html/binary) on top of the idj1 `host` API and maps filters/list/search/detail/play
 * onto home/category/search/detail/play. Nothing site-specific lives here; domains are
 * harvested from the source text so the manifest allowlist covers its seed hosts, and any
 * further host the source learns at runtime goes through the normal domain-authorization
 * prompt (extraDomains), same as any other plugin.
 */
object WeBoxImport {
    class Rejected(message: String) : Exception(message)

    fun isWeBox(text: String): Boolean =
        text.contains("WeBox.define") && Regex("""WeBox\s*\.\s*define\s*\(""").containsMatchIn(text)

    /**
     * Encrypted WeBox container (`WBXJS1.` + base64url ciphertext, `.webox.enc`):
     * the payload carries no algorithm/parameter header and there is no public
     * specification, so decoding depends on a secret embedded in the WeBox host.
     * Recognize it only to give a clear message instead of a generic parse error;
     * plaintext `.webox.js` sources import normally via [isWeBox].
     */
    fun isEncryptedWeBox(text: String): Boolean =
        text.trimStart().startsWith("WBXJS1.")

    /**
     * REXENC v2 encrypted source container, per the public WeBox-for-IOS
     * implementation (zhangx16/WeBox-for-IOS, GPL-3.0; reimplemented here from
     * the format description, not copied): `REXENC\n` + one-line JSON header
     * `{v:2,mkv:"rex-1",alg:"A256GCM",iv,kb}` + base64 ciphertext (AES-256-GCM,
     * 16-byte tag appended). The 32-byte content key is obtained by POSTing
     * `{kb, mkv:"rex-1"}` to the original key service, which may refuse
     * (401/403 = needs authorization the service recognizes). The decrypted
     * plaintext is an ordinary WeBox JS source and imports via [bundle].
     */
    fun isRexEnc(text: String): Boolean =
        text.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("REXENC")

    class RexContainer(val iv: ByteArray, val keyBlob: String, val ciphertext: ByteArray)

    private const val REX_MAX_BYTES = 2 * 1024 * 1024
    private const val REX_KEY_ENDPOINT = "https://api.rexnow.tv/api/widgets/key-session"

    fun parseRexEnc(text: String): RexContainer {
        val clean = text.trim('\uFEFF', ' ', '\t', '\r', '\n')
        if (clean.toByteArray(Charsets.UTF_8).size > REX_MAX_BYTES) throw Rejected("REXENC 文件超过 2 MB")
        if (!clean.startsWith("REXENC\n")) throw Rejected("REXENC 文件头或换行格式无效")
        val tail = clean.substring(7)
        val newline = tail.indexOf('\n')
        if (newline < 0 || tail.substring(0, newline).toByteArray(Charsets.UTF_8).size > 4096) {
            throw Rejected("REXENC JSON 头缺失或无效")
        }
        val header = runCatching { JSONObject(tail.substring(0, newline)) }.getOrNull()
            ?: throw Rejected("REXENC JSON 头缺失或无效")
        if (header.optDouble("v", -1.0) != 2.0 || header.optString("mkv") != "rex-1" ||
            header.optString("alg") != "A256GCM"
        ) throw Rejected("不支持此 REXENC 容器版本、密钥协议或算法")
        val iv = runCatching { Base64Codec.decode(header.optString("iv")) }.getOrNull()
        if (iv == null || iv.size != 12) throw Rejected("REXENC IV 长度无效")
        val keyBlob = header.optString("kb")
        val decodedKb = runCatching { Base64Codec.decode(keyBlob) }.getOrNull()
        if (decodedKb == null || decodedKb.size != 60) throw Rejected("REXENC 取钥参数长度无效")
        val body = tail.substring(newline + 1).filterNot { it.isWhitespace() }
        val ciphertext = runCatching { Base64Codec.decode(body) }.getOrNull()
        if (ciphertext == null || ciphertext.size <= 16) throw Rejected("REXENC 正文缺少有效密文或认证标签")
        return RexContainer(iv, keyBlob, ciphertext)
    }

    fun decryptRexEnc(container: RexContainer, key: ByteArray): String {
        if (key.size != 32) throw Rejected("REXENC 内容密钥长度无效")
        val plain = try {
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, container.iv))
                doFinal(container.ciphertext)
            }
        } catch (e: Exception) {
            throw Rejected("REXENC 认证解密失败，密钥不匹配或文件已损坏")
        }
        if (plain.size > REX_MAX_BYTES) throw Rejected("REXENC 解密正文超过限制")
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(plain)).toString()
        } catch (e: Exception) {
            throw Rejected("REXENC 解密正文不是有效 UTF-8 脚本")
        }
    }

    /** Blocking key fetch from the original service; [endpoint] overridable for tests. */
    fun fetchRexKey(keyBlob: String, endpoint: String = REX_KEY_ENDPOINT): ByteArray {
        if (!endpoint.startsWith("https://", ignoreCase = true) &&
            !endpoint.startsWith("http://127.0.0.1") && !endpoint.startsWith("http://localhost")
        ) throw Rejected("REXENC 取钥服务必须使用 HTTPS")
        val client = OkHttpClient.Builder()
            .connectTimeout(25, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).build()
        val payload = JSONObject().put("kb", keyBlob).put("mkv", "rex-1").toString()
        val request = Request.Builder().url(endpoint)
            .header("Accept", "application/json")
            .header("User-Agent", "WeBox/REXENC-v2")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        val (code, body) = try {
            client.newCall(request).execute().use { it.code to (it.body?.string() ?: "") }
        } catch (e: Exception) {
            throw Rejected("REXENC 取钥失败（网络：${e.javaClass.simpleName}）")
        }
        if (code == 401 || code == 403) throw Rejected("REXENC 取钥被拒绝，需要原服务认可的授权")
        if (code !in 200..299) throw Rejected("REXENC 取钥失败（HTTP $code）")
        if (body.toByteArray(Charsets.UTF_8).size > 65536) throw Rejected("REXENC 取钥响应无效")
        val key = runCatching {
            Base64Codec.decode(JSONObject(body).optString("key"))
        }.getOrNull()
        if (key == null || key.size != 32) throw Rejected("REXENC 取钥响应或内容密钥无效")
        return key
    }

    /** REXENC text → plaintext WeBox source. Blocking (key fetch). */
    fun decodeRexEnc(text: String, keyFetcher: (String) -> ByteArray = { fetchRexKey(it) }): String {
        val container = parseRexEnc(text)
        return decryptRexEnc(container, keyFetcher(container.keyBlob))
    }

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

    /** define.settings.fields -> idj1 manifest settings (editable in app; adapter also merges
     *  the typed defaults at runtime). Conservative regex over the fields array only; a field
     *  that does not parse cleanly is skipped rather than risking an invalid manifest. */
    fun settingsFields(text: String): JSONArray {
        val out = JSONArray()
        val start = Regex("""settings\s*:\s*\{\s*fields\s*:\s*\[""").find(text)?.range?.last ?: return out
        // Split the fields array into top-level {...} objects, respecting strings/nesting
        // (a field's options:[{label,value}] must not break the split).
        val objects = ArrayList<String>()
        var depth = 0; var objStart = -1; var quote: Char? = null; var i = start + 1
        while (i < text.length) {
            val c = text[i]
            if (quote != null) {
                if (c == '\\') i++ else if (c == quote) quote = null
            } else when (c) {
                '\'', '"', '`' -> quote = c
                '{' -> { if (depth == 0) objStart = i; depth++ }
                '}' -> { depth--; if (depth == 0 && objStart >= 0) { objects += text.substring(objStart, i + 1); objStart = -1 } }
                ']' -> if (depth == 0) break
            }
            i++
        }
        val seen = HashSet<String>()
        for (body in objects) {
            fun str(k: String) = Regex("""(?<![A-Za-z0-9_])$k\s*:\s*(['"])((?:\\.|(?!\1).)*)\1""").find(body)?.groupValues?.get(2)
            val key = str("key") ?: continue
            if (!Regex("^[a-zA-Z][a-zA-Z0-9_]{0,31}$").matches(key) || !seen.add(key)) continue
            val type = when (str("type")?.lowercase()) { "select" -> "select"; "secret", "password" -> "secret"; else -> "text" }
            val defRaw = Regex("""(?<![A-Za-z0-9_])default\s*:\s*('(?:\\.|[^'])*'|"(?:\\.|[^"])*"|-?[0-9.]+|true|false)""")
                .find(body)?.groupValues?.get(1)?.trim('\'', '"')
            val o = JSONObject().put("key", key).put("name", (str("label") ?: str("name") ?: key).take(40)).put("type", type)
            if (defRaw != null) o.put("default", defRaw)
            out.put(o)
            if (out.length() >= 20) break
        }
        return out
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
        settingsFields(text).takeIf { it.length() > 0 }?.let { manifest.put("settings", it) }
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
function __settings() {
  const out = {};
  const fields = (__def.settings && Array.isArray(__def.settings.fields)) ? __def.settings.fields : [];
  for (const f of fields) {
    if (f && f.key && f.default !== undefined) out[String(f.key)] = f.default;
  }
  const hostSettings = host.settings || {};
  for (const k of Object.keys(hostSettings)) {
    const v = hostSettings[k];
    if (v === undefined || v === null || v === '') continue;
    if (k in out && String(out[k]) === String(v)) continue;
    if (k in out && typeof out[k] === 'number' && !isNaN(Number(v))) out[k] = Number(v);
    else if (k in out && typeof out[k] === 'boolean') out[k] = (v === true || v === 'true' || v === '1');
    else out[k] = v;
  }
  return out;
}
function __capabilities() {
  const caps = ['html', 'crypto', 'memoryHls', 'imageHeaders', 'http', 'session', 'storage', 'settings', 'binary'];
  const truth = { html: true, crypto: true, memoryHls: true, imageHeaders: true, http: true, session: true, storage: true, settings: true, binary: true,
    compute: false, dom: false, browser: false, browserSession: false, mediaProcessor: false, livePlaylist: false,
    audio: false, imageDecoder: false, remoteDataImage: false, cencMp4: false, cencDash: false, login: false };
  for (const k of Object.keys(truth)) caps[k] = truth[k];
  caps.has = (n) => truth[String(n)] === true;
  return caps;
}
function __kv(prefix) {
  return {
    get: async (k) => { const v = host.storage.get(prefix + String(k)); return v === undefined ? null : v; },
    set: async (k, v) => { host.storage.set(prefix + String(k), v); },
    remove: async (k) => { host.storage.remove(prefix + String(k)); },
    clear: async () => {
      const idx = host.storage.get(prefix + '__index') || [];
      for (const k of idx) host.storage.remove(prefix + String(k));
      host.storage.remove(prefix + '__index');
    }
  };
}
function __session() {
  const base = __kv('webox.session.');
  return {
    get: base.get, remove: base.remove, clear: base.clear,
    set: async (k, v) => {
      await base.set(k, v);
      const idx = host.storage.get('webox.session.__index') || [];
      if (!idx.includes(String(k))) { idx.push(String(k)); host.storage.set('webox.session.__index', idx); }
    }
  };
}
function __node(n) {
  if (!n) return null;
  const wrap = (x) => __node(x);
  return {
    text: () => n.text(), html: () => n.html(), outerHtml: () => n.outerHtml(),
    attr: (k) => n.attr(k),
    select: (q) => n.select(q).map(wrap),
    selectFirst: (q) => wrap(n.selectFirst(q)),
    querySelectorAll: (q) => n.select(q).map(wrap),
    querySelector: (q) => wrap(n.selectFirst(q))
  };
}
function __ctx() {
  return {
    settings: __settings(),
    capabilities: __capabilities(),
    cache: { generation: 0, seconds: (s) => s },
    store: __kv(''),
    session: __session(),
    html: { parse: (text, base) => __node(host.html.parse(text == null ? '' : String(text), base ? String(base) : '')) },
    dom: null, browser: null, compute: null,
    binary: {
      base64Encode: (s) => host.codec.base64Encode(String(s)),
      base64Decode: (s) => host.codec.base64Decode(String(s)),
      hexEncode: (s) => host.codec.hexEncode(String(s)),
      hexDecode: (s) => host.codec.convert(String(s), 'hex', 'utf8'),
      toBase64: (s) => host.codec.base64Encode(String(s)),
      fromBase64: (s) => host.codec.base64Decode(String(s)),
      toHex: (s) => host.codec.hexEncode(String(s)),
      fromHex: (s) => host.codec.convert(String(s), 'hex', 'utf8')
    },
    crypto: {
      md5: (s) => host.crypto.md5(String(s)),
      sha1: (s) => host.crypto.sha1(String(s)),
      sha256: (s) => host.crypto.sha256(String(s)),
      sha512: (s) => host.crypto.sha512(String(s)),
      hmac: (alg, key, data, o) => host.crypto.hmac(String(alg), String(key), String(data), o || {}),
      randomHex: (n) => host.crypto.randomHex(n | 0),
      aesEncrypt: (data, key, iv, o) => host.crypto.aes({ op: 'encrypt', mode: (o && o.mode) || 'cbc', data: String(data), key: String(key), iv: iv == null ? undefined : String(iv), in: (o && o.inputEncoding) || 'utf8', out: (o && o.outputEncoding) || 'base64' }),
      aesDecrypt: (data, key, iv, o) => host.crypto.aes({ op: 'decrypt', mode: (o && o.mode) || 'cbc', data: String(data), key: String(key), iv: iv == null ? undefined : String(iv), in: (o && o.inputEncoding) || 'base64', out: (o && o.outputEncoding) || 'utf8' }),
      rsaEncrypt: (data, key, o) => {
        const arg = (data && typeof data === 'object') ? data : null;
        return host.crypto.rsa({
          op: 'encrypt',
          publicKeyPem: String(arg ? (arg.publicKeyPem || arg.publicKey || arg.key || '') : key),
          data: String(arg ? arg.data : data),
          in: (arg && arg.inputEncoding) || (o && o.inputEncoding) || 'utf8',
          out: (arg && arg.outputEncoding) || (o && o.outputEncoding) || 'base64',
          padding: (arg && arg.padding) || (o && o.padding) || undefined
        });
      },
      rsaDecrypt: () => { throw host.error('E_UNSUPPORTED', '当前宿主不支持 RSA 私钥解密（rsaDecrypt）'); },
      rsaVerify: (data, key, signature, o) => host.crypto.rsa({ op: 'verify', publicKeyPem: String(key), data: String(data), signature: String(signature), in: (o && o.inputEncoding) || 'utf8', hash: (o && o.hash) || 'sha256' })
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
  return ({
    AUTH_REQUIRED: 'E_LOGIN_REQUIRED', LOGIN_REQUIRED: 'E_LOGIN_REQUIRED',
    NOT_FOUND: 'E_NOT_FOUND', NETWORK: 'E_NETWORK', NETWORK_ERROR: 'E_NETWORK',
    UNSUPPORTED: 'E_UNSUPPORTED', INVALID_RESPONSE: 'E_PARSE', PARSE_ERROR: 'E_PARSE',
    CONFIG_REQUIRED: 'E_CONFIG', RATE_LIMITED: 'E_RATE_LIMIT', TIMEOUT: 'E_TIMEOUT',
    CANCELLED: 'E_CANCELLED', CANCELED: 'E_CANCELLED',
    INTERACTION_REQUIRED: 'E_INTERACTION', FORBIDDEN: 'E_PERMISSION',
    HTTP_ERROR: 'E_HTTP', MEMORY: 'E_MEMORY', INTERNAL: 'E_INTERNAL'
  })[code] || 'E_INTERNAL';
}
function __bytesToBase64(bytes) {
  let bin = '';
  const arr = Array.isArray(bytes) ? bytes : Array.from(bytes || []);
  for (let i = 0; i < arr.length; i += 8192) {
    bin += String.fromCharCode.apply(null, arr.slice(i, i + 8192).map((b) => b & 255));
  }
  return host.codec.convert(bin, 'latin1', 'base64');
}
const __mirrorSeen = {};
async function __http(url, o) {
  let full = url;
  if (o.query && typeof o.query === 'object') {
    const parts = [];
    for (const k of Object.keys(o.query)) {
      const v = o.query[k];
      if (v === undefined || v === null) continue;
      if (Array.isArray(v)) { for (const x of v) parts.push(encodeURIComponent(k) + '=' + encodeURIComponent(String(x))); }
      else parts.push(encodeURIComponent(k) + '=' + encodeURIComponent(String(v)));
    }
    if (parts.length) full += (full.includes('?') ? '&' : '?') + parts.join('&');
  }
  const headers = Object.assign({}, o.headers || {});
  let body; let bodyType = 'text';
  if (o.json !== undefined) {
    body = typeof o.json === 'string' ? o.json : JSON.stringify(o.json);
    bodyType = 'json';
    if (!Object.keys(headers).some((k) => k.toLowerCase() === 'content-type')) headers['Content-Type'] = 'application/json';
  } else if (o.form !== undefined) {
    body = o.form; bodyType = 'form';
  } else if (o.bytes !== undefined) {
    body = typeof o.bytes === 'string' ? o.bytes : __bytesToBase64(o.bytes);
    bodyType = 'base64';
  } else if (o.text !== undefined) {
    body = o.text;
  } else if (o.body !== undefined) {
    if (Array.isArray(o.body) || o.body instanceof Uint8Array) { body = __bytesToBase64(o.body); bodyType = 'base64'; }
    else if (typeof o.body === 'object' && o.body !== null) { body = JSON.stringify(o.body); bodyType = 'json'; }
    else body = o.body;
  }
  const want = String(o.responseType || 'text').toLowerCase();
  const hostType = want === 'json' ? 'json' : (want === 'base64' || want === 'bytes' || want === 'arraybuffer') ? 'base64' : 'text';
  // Sources retry seed hosts serially inside one operation; a 12-20 s per-request
  // timeout stacked across hosts blew the plugin operation budget. Cap one request
  // at 8 s, and fast-fail origins that timed out in the last 10 minutes at 1.5 s so
  // the source reaches a live host sooner on the next operation too.
  const origin = (full.match(/^https?:\/\/[^/?#]+/i) || [''])[0].toLowerCase();
  let dead = {};
  try { dead = host.storage.get('webox.deadOrigins') || {}; } catch (e) {}
  const asked = Number(o.timeoutMs || o.timeout || 12000) || 12000;
  let timeout = Math.min(Math.max(asked, 1000), 8000);
  if (origin && dead[origin] && Date.now() - dead[origin] < 600000) timeout = Math.min(timeout, 1500);
  // Mirror retries: the same method+path+body sent to another origin within
  // 2 minutes is a seed-host fallback. Cap those at 3 s so nine slow hosts
  // cannot stack past the 60 s operation budget before a live one answers
  // (device VPN: bootstrap 9x4 s + login/list 12 s hosts timed out home).
  const pathOnly = origin ? full.slice(origin.length).split(/[?#]/)[0] : full;
  const mirrorKey = (o.method || (body !== undefined ? 'POST' : 'GET')) + ' ' + pathOnly + ' ' + String(body || '').length;
  const nowMs = Date.now();
  for (const k of Object.keys(__mirrorSeen)) if (nowMs - __mirrorSeen[k].ts > 120000) delete __mirrorSeen[k];
  const seen = __mirrorSeen[mirrorKey];
  if (seen && origin && seen.origin !== origin) timeout = Math.min(timeout, 3000);
  if (origin) __mirrorSeen[mirrorKey] = { origin, ts: nowMs };
  const req = {
    url: full, method: o.method || (body !== undefined ? 'POST' : 'GET'),
    headers, body, bodyType,
    timeout, responseType: hostType
  };
  if (o.cookies && typeof o.cookies === 'object') req.cookies = o.cookies;
  if (o.redirect) req.redirect = String(o.redirect);
  let r;
  try {
    r = await host.http.request(req);
  } catch (e) {
    if (origin && e && (e.code === 'E_TIMEOUT' || e.code === 'E_NETWORK')) {
      try { dead[origin] = Date.now(); host.storage.set('webox.deadOrigins', dead); } catch (x) {}
      if (e.code === 'E_TIMEOUT') {
        const path = full.slice(origin.length).split(/[?#]/)[0];
        throw host.error('E_TIMEOUT', origin + path + ' 请求超时（' + Math.round(timeout / 1000) + 's）');
      }
    }
    throw e;
  }
  if (origin && dead[origin]) {
    try { delete dead[origin]; host.storage.set('webox.deadOrigins', dead); } catch (x) {}
  }
  if (o.maxResponseBytes && r.body !== undefined && r.body !== null) {
    const size = hostType === 'base64' ? Math.floor(String(r.body).length * 3 / 4)
      : (typeof r.body === 'string' ? r.body.length : JSON.stringify(r.body).length);
    if (size > o.maxResponseBytes) throw host.error('E_NETWORK', '响应超过源设定的上限 ' + o.maxResponseBytes + ' 字节');
  }
  return { status: r.status, ok: r.status >= 200 && r.status < 300, headers: r.headers || {}, data: r.body, body: r.body, text: typeof r.body === 'string' ? r.body : '', url: r.url };
}
function __poster(p) {
  if (!p) return { cover: '', coverHeaders: {} };
  if (typeof p === 'string') return { cover: p, coverHeaders: {} };
  if (typeof p === 'object') {
    if (p.url) return { cover: String(p.url), coverHeaders: p.headers || {} };
    const fb = Array.isArray(p.fallbacks) ? p.fallbacks : [];
    for (const f of fb) {
      const r = __poster(f);
      if (r.cover) return { cover: r.cover, coverHeaders: Object.assign({}, p.headers || {}, r.coverHeaders) };
    }
  }
  return { cover: '', coverHeaders: {} };
}
function __items(r) {
  return ((r && r.items) || []).map((x) => {
    const p = __poster(x.poster || x.cover);
    return {
      id: String(x.id), title: x.title || '', cover: p.cover, coverHeaders: p.coverHeaders,
      remarks: x.subtitle || x.remarks || '', desc: x.summary || x.description || ''
    };
  });
}
function __page(r) { return { items: __items(r), hasMore: !!(r && r.nextCursor), nextCursor: (r && r.nextCursor) || undefined }; }
async function __filters() {
  if (typeof __def.filters !== 'function') return [];
  const f = await __def.filters(__ctx(), { surface: 'filters', refresh: false });
  return Array.isArray(f) ? f : [];
}
function __cursor(page) { return page && page > 1 ? String(page) : null; }
export default {
  async home() {
    const filters = await __filters();
    const first = filters.find((f) => f && Array.isArray(f.options) && f.options.length);
    const categories = first ? first.options.map((o) => ({ id: String(o.value), name: String(o.label || o.value) })) : [];
    const req = { cursor: null, filters: {}, refresh: true, limit: 60, surface: 'home' };
    if (first) req.filters[first.key] = first.default !== undefined ? first.default : first.options[0].value;
    const r = await __def.list(__ctx(), req);
    return Object.assign({ categories }, __page(r));
  },
  async category({ id, page, filters: sel }) {
    const filters = await __filters();
    const first = filters.find((f) => f && Array.isArray(f.options) && f.options.length);
    const req = { cursor: __cursor(page), filters: {}, refresh: !page || page <= 1, limit: 60, surface: 'category' };
    if (first) {
      const picked = id === '__filter' && Array.isArray(sel) && sel.length ? sel[0] : id;
      req.filters[first.key] = (picked && picked !== '__filter') ? picked : (first.default !== undefined ? first.default : first.options[0].value);
    }
    return __page(await __def.list(__ctx(), req));
  },
  async search({ keyword, page }) {
    return __page(await __def.search(__ctx(), { query: String(keyword || ''), cursor: __cursor(page), filters: {}, limit: 60, surface: 'search', refresh: !page || page <= 1 }));
  },
  async detail({ id }) {
    const d = await __def.detail(__ctx(), { id: String(id), surface: 'detail', refresh: false });
    const p = __poster(d.poster || d.cover);
    return {
      title: d.title || '', cover: p.cover, coverHeaders: p.coverHeaders, desc: d.summary || d.description || '',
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
    const r = await __def.search(__ctx(), { query: String(keyword || ''), cursor: null, filters: {}, limit: limit || 10, surface: 'search', refresh: false });
    return { items: __items(r).slice(0, limit || 10) };
  },
  async play({ id, episodeId, line }) {
    const raw = String(episodeId || '');
    const sep = raw.indexOf('|');
    const groupId = sep > 0 ? decodeURIComponent(raw.slice(0, sep)) : 'main';
    const epId = sep > 0 ? raw.slice(sep + 1) : raw;
    const r = await __def.play(__ctx(), { contentId: String(id), episodeId: epId, groupId, purpose: 'play', refresh: false, surface: 'play' });
    const standard = []; const memory = []; const dropped = [];
    for (const s of ((r && r.sources) || [])) {
      const name = s.name || '';
      const proc = s.processor ? String(typeof s.processor === 'object' ? (s.processor.type || s.processor.kind || 'processor') : s.processor) : '';
      if (s.cenc || s.cencDash || s.h5e) {
        dropped.push((name || '线路') + '：' + (s.cencDash ? 'CENC DASH' : s.cenc ? 'CENC' : 'h5e') + ' 加密线路当前宿主不支持');
        continue;
      }
      if (proc && !['none', 'memoryHls', 'hls'].includes(proc)) {
        dropped.push((name || '线路') + '：需要 ' + proc + ' 处理器，当前宿主不支持');
        continue;
      }
      const mime = String(s.mime || '');
      if (/dash|mpd/i.test(mime) || String(s.url || '').split(/[?#]/)[0].toLowerCase().endsWith('.mpd')) {
        dropped.push((name || '线路') + '：DASH 线路当前宿主不支持');
        continue;
      }
      if (s.manifest) {
        const manifest = String(s.manifest);
        const base = String(s.baseUrl || s.url || '');
        if (!manifest.includes('#EXTM3U')) {
          dropped.push((name || '线路') + '：清单不是标准 HLS（可能为加密清单），当前宿主不支持');
          continue;
        }
        if (!/^https:\/\//i.test(base)) {
          dropped.push((name || '线路') + '：内存清单缺少 https 基准地址，当前宿主不支持');
          continue;
        }
        memory.push({ url: base, name, format: 'hls', headers: s.headers || {}, hlsManifest: manifest });
        continue;
      }
      if (s.url) {
        standard.push({
          url: s.url, name,
          format: (/mpegurl/i.test(mime) || String(s.url).split(/[?#]/)[0].toLowerCase().endsWith('.m3u8')) ? 'hls' : 'mp4',
          headers: s.headers || {}
        });
      } else {
        dropped.push((name || '线路') + '：未提供播放地址');
      }
    }
    const streams = standard.concat(memory);
    if (!streams.length) {
      const why = dropped.length ? dropped.join('；') : ((r && r.message) || '源未返回可播放线路');
      throw host.error('E_UNSUPPORTED', why);
    }
    if (dropped.length) host.log('WeBox 已跳过不支持的线路：' + dropped.join('；'));
    return { streams };
  }
};
""".trimIndent() + "\n"
}
