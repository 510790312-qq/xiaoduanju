//! TVBox JavaScript (`type: 3`, `.js` api — drpy engines and CatVod-style
//! spiders) sites on desktop, via the embedded QuickJS engine
//! (`rquickjs`, already in the tree for idj1 plugins) instead of a
//! bundled Node: no extra ~30MB runtime to package per platform, the
//! same binary serves Windows and macOS, and the spider environment is
//! byte-identical to Android/iOS — the shared `shared/tvbox/js`
//! bootstrap + libraries are embedded with `include_str!` and only the
//! native half of `shared/tvbox/HOST_ABI.md` (`__tv(name, argsJson)`)
//! is implemented here: `http` (app proxy policy, manual redirects,
//! GBK-aware text), `html.*` + `pdfh/pdfa/pd/pdfl` (jsoup/drpy
//! selector semantics over `scraper`), `joinUrl`, `local.*`
//! (persisted per namespace), `hash`, `cipher` (AES/DES/3DES/RC4),
//! `rsa`, `gbk`, `inflate`, `json5`, `s2t/t2s` (identity, like the
//! non-ICU Android path), `proxyUrl`, `log`. The bootstrap defines
//! the globals spiders expect (`req`, `fetch`, `http`, `pdfh`…,
//! `local`, `getProxy`, `setTimeout`, `atob/btoa`, `URL`…); this
//! module adds `localStorage`/`sessionStorage` on top of `local.*`.
//!
//! One worker thread per site key (max 4, LRU eviction, like the
//! JAR/Python host pools) owns the QuickJS context, so spider state
//! (drpy `rule`, login cookies kept in variables) survives between
//! home/category/detail/search/player calls. Calls time out after
//! 90s (QuickJS interrupt handler + poll deadline; the worker is then
//! discarded). Modules (`assets://js/lib/…`, bare library names,
//! http(s), relative to the importing module) resolve exactly like
//! Android's `JsModules`; downloads are cached under
//! `data_dir/tvbox/js/` (30-minute freshness, stale cache kept on
//! network failure, a well-known helper file falls back to the
//! bundled copy). Subscription-derived URLs (api, ext, module
//! addresses) stay inside this module and error messages never echo
//! them.

use crate::jar_runtime::JarProxyReply;
use crate::maccms_tvbox::{
    detail_from_vod, extract_maccms_items, parse_lenient_json, parse_pagecount, t4_categories,
};
use crate::models::{CategoryDef, HomeResult, MacCmsSite, MediaDetail, PageResult};
use crate::plugin_runtime::LogSink;
use crate::script_cache::ScriptCacheGen;
use crate::security::is_blocked_private_host;
use base64::{engine::general_purpose::STANDARD as B64, Engine as _};
use futures_util::StreamExt;
use md5::{Digest as _, Md5};
use parking_lot::Mutex;
use rquickjs::loader::{Loader, Resolver};
use rquickjs::{Context, Ctx, Function, Module, Runtime};
use serde_json::{json, Value};
use std::collections::{HashMap, VecDeque};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::mpsc::{channel, Sender};
use std::sync::Arc;
use std::time::{Duration, Instant};
use url::Url;

const MODULE_MAX_BYTES: usize = 8 * 1024 * 1024;
const HTTP_MAX_BYTES: usize = 20 * 1024 * 1024;
const CALL_TIMEOUT: Duration = Duration::from_secs(90);
const MAX_WORKERS: usize = 4;
/// Downloaded modules are refreshed after 30 minutes (Android
/// `ScriptCache` parity); a failed refresh keeps the cache.
const MODULE_FRESH: Duration = Duration::from_secs(30 * 60);
const LIB_PREFIX: &str = "assets://js/lib/";
const ENTRY_NAME: &str = "idj-entry.js";
const MISSING_SCRIPT: &str = "该 JS 站点缺少脚本地址，请刷新或重新导入配置";
const BOOTSTRAP: &str = include_str!("../../../shared/tvbox/js/bootstrap.js");

/// Bundled spider libraries (`shared/tvbox/js/lib`), embedded so the
/// desktop binary needs no sidecar files. Names are what scripts
/// import (`assets://js/lib/<name>` or the bare `<name>`).
fn bundled_lib(name: &str) -> Option<&'static str> {
    Some(match name {
        "cat.js" => include_str!("../../../shared/tvbox/js/lib/cat.js"),
        "cheerio.min.js" => include_str!("../../../shared/tvbox/js/lib/cheerio.min.js"),
        "crypto-js.js" => include_str!("../../../shared/tvbox/js/lib/crypto-js.js"),
        "dayjs.min.js" => include_str!("../../../shared/tvbox/js/lib/dayjs.min.js"),
        "gbk.js" => include_str!("../../../shared/tvbox/js/lib/gbk.js"),
        "http.js" => include_str!("../../../shared/tvbox/js/lib/http.js"),
        "jinja.js" => include_str!("../../../shared/tvbox/js/lib/jinja.js"),
        "jsencrypt.js" => include_str!("../../../shared/tvbox/js/lib/jsencrypt.js"),
        "json5.js" => include_str!("../../../shared/tvbox/js/lib/json5.js"),
        "jsonpath.js" => include_str!("../../../shared/tvbox/js/lib/jsonpath.js"),
        "node-rsa.js" => include_str!("../../../shared/tvbox/js/lib/node-rsa.js"),
        "pako.min.js" => include_str!("../../../shared/tvbox/js/lib/pako.min.js"),
        "similarity.js" => include_str!("../../../shared/tvbox/js/lib/similarity.js"),
        "underscore-esm.min.js" => {
            include_str!("../../../shared/tvbox/js/lib/underscore-esm.min.js")
        }
        "uri.min.js" => include_str!("../../../shared/tvbox/js/lib/uri.min.js"),
        "模板.js" => include_str!("../../../shared/tvbox/js/lib/模板.js"),
        _ => return None,
    })
}

// ------------------------------------------------------------ site spec

/// True for a plain `.js` address (http(s), local path, or an endpoint
/// whose query ends in `.js` — the Android `SiteKind.of` shapes).
pub fn is_js_address(raw: &str) -> bool {
    let t = raw.trim();
    if t.is_empty() || t.starts_with('{') || t.starts_with('[') || t.chars().any(char::is_whitespace)
    {
        return false;
    }
    let path = t.split(['?', '#']).next().unwrap_or("").to_ascii_lowercase();
    if path.ends_with(".js") {
        return true;
    }
    t.split_once('?')
        .is_some_and(|(_, q)| q.trim_end_matches('/').to_ascii_lowercase().ends_with(".js"))
}

/// Sites the JS runtime should serve. Records imported before JS
/// support already carry `kind == "js"`; the api shape check keeps a
/// hand-edited record from reaching the loader without a script.
pub fn is_js_site(site: &MacCmsSite) -> bool {
    site.kind == "js" && is_js_address(&site.api)
}

fn is_http_url(u: &str) -> bool {
    let l = u.trim().to_ascii_lowercase();
    l.starts_with("http://") || l.starts_with("https://")
}

fn is_local_url(u: &str) -> bool {
    let l = u.trim().to_ascii_lowercase();
    l.starts_with("clan://") || l.starts_with("file://")
}

/// Browser-style join (Android `TVBoxUrl.join`): strings stay raw, no
/// re-encoding of what the config/script author wrote.
pub fn join_url(base: &str, ref_: &str) -> String {
    let r = ref_.trim();
    if r.is_empty() {
        return base.to_string();
    }
    let scheme_end = r.find(':').filter(|&i| {
        i > 0
            && r[..i]
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || matches!(c, '+' | '-' | '.'))
            && r[..i].chars().next().is_some_and(|c| c.is_ascii_alphabetic())
    });
    if scheme_end.is_some() || base.is_empty() {
        return r.to_string();
    }
    let Some(base_scheme_end) = base.find(':') else {
        return r.to_string();
    };
    let scheme = &base[..=base_scheme_end];
    if let Some(rest) = r.strip_prefix("//") {
        return format!("{scheme}//{rest}");
    }
    let clean = base.split(['#', '?']).next().unwrap_or(base);
    let authority_start = clean
        .find("://")
        .map(|i| i + 3)
        .unwrap_or(base_scheme_end + 1);
    let root_end = clean[authority_start..]
        .find('/')
        .map(|i| authority_start + i);
    let (root, path) = match root_end {
        Some(i) => (&clean[..i], &clean[i..]),
        None => (clean, "/"),
    };
    if r.starts_with('?') {
        return format!("{clean}{r}");
    }
    if r.starts_with('#') {
        return format!("{}{r}", base.split('#').next().unwrap_or(base));
    }
    let cut = r.find(['?', '#']).unwrap_or(r.len());
    let (rel, tail) = r.split_at(cut);
    let mut segs: Vec<&str> = Vec::new();
    if !rel.starts_with('/') {
        let dir = path.rsplit_once('/').map(|(d, _)| d).unwrap_or("");
        segs.extend(dir.split('/').filter(|s| !s.is_empty()));
    }
    let parts: Vec<&str> = rel.split('/').collect();
    for (i, p) in parts.iter().enumerate() {
        match *p {
            ".." => {
                segs.pop();
            }
            "." => {}
            "" if i + 1 < parts.len() => {}
            _ => segs.push(p),
        }
    }
    let dir = matches!(parts.last(), Some(&".") | Some(&"..")) && !segs.is_empty();
    format!(
        "{root}/{}{}{tail}",
        segs.join("/"),
        if dir { "/" } else { "" }
    )
}

fn file_name_of(url: &str) -> String {
    url.split(['?', '#'])
        .next()
        .unwrap_or(url)
        .trim_end_matches('/')
        .rsplit('/')
        .next()
        .unwrap_or("")
        .to_string()
}

fn percent_decode(s: &str) -> String {
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%'
            && i + 2 < bytes.len()
            && (bytes[i + 1] as char).is_ascii_hexdigit()
            && (bytes[i + 2] as char).is_ascii_hexdigit()
        {
            let hex = std::str::from_utf8(&bytes[i + 1..i + 3]).unwrap_or("");
            if let Ok(v) = u8::from_str_radix(hex, 16) {
                out.push(v);
                i += 3;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn percent_encode(s: &str) -> String {
    let mut out = String::new();
    for b in s.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else {
            out.push_str(&format!("%{b:02X}"));
        }
    }
    out
}

/// `proxy://do=js…` and hard-coded `127.0.0.1:9978` spider addresses →
/// this desktop core's local proxy, with `siteKey` appended when
/// missing so the `/proxy` route can find the owning site's worker.
pub fn rewrite_local_proxy_url(raw: &str, proxy_port: u16, site_key: &str) -> String {
    let u = raw.trim();
    let mut out = if let Some(rest) = u.strip_prefix("proxy://") {
        format!(
            "http://127.0.0.1:{proxy_port}/proxy?{}",
            rest.trim_start_matches('?')
        )
    } else if let Some(rest) = u
        .strip_prefix("http://127.0.0.1:9978")
        .or_else(|| u.strip_prefix("http://localhost:9978"))
    {
        format!("http://127.0.0.1:{proxy_port}{rest}")
    } else {
        u.to_string()
    };
    if out.starts_with(&format!("http://127.0.0.1:{proxy_port}/proxy"))
        && (out.contains("do=js") || out.contains("do=csp"))
        && !out.contains("siteKey=")
        && !site_key.is_empty()
    {
        let sep = if out.contains('?') { '&' } else { '?' };
        out.push(sep);
        out.push_str("siteKey=");
        out.push_str(&percent_encode(site_key));
    }
    out
}

/// Host/spider errors are shown to the user; strip any address a
/// spider (or its exception text) embedded, then cap the length.
fn host_error_message(err: &str) -> String {
    let mut out = String::new();
    let mut rest = err.trim();
    loop {
        let found = ["http://", "https://"]
            .iter()
            .filter_map(|scheme| rest.find(scheme).map(|i| (i, scheme.len())))
            .min_by_key(|(i, _)| *i);
        let Some((i, scheme_len)) = found else {
            out.push_str(rest);
            break;
        };
        out.push_str(&rest[..i + scheme_len]);
        out.push('…');
        let tail = &rest[i + scheme_len..];
        let end = tail
            .find(|c: char| {
                c.is_whitespace() || matches!(c, '"' | '\'' | '<' | '>' | ')' | ']' | '}')
            })
            .unwrap_or(tail.len());
        rest = &tail[end..];
    }
    let trimmed: String = out.chars().take(300).collect();
    if trimmed.trim().is_empty() {
        "JS 站点调用失败".to_string()
    } else {
        trimmed
    }
}

/// Spider JSON strings are occasionally wrapped in noise; take the
/// outermost object, empty object when there is none.
fn parse_spider_json(text: &str) -> Value {
    let t = text.trim_start_matches('\u{FEFF}').trim();
    if t.is_empty() {
        return json!({});
    }
    if let Ok(v) = serde_json::from_str::<Value>(t) {
        return v;
    }
    if let (Some(start), Some(end)) = (t.find('{'), t.rfind('}')) {
        if end > start {
            if let Ok(v) = serde_json::from_str::<Value>(&t[start..=end]) {
                return v;
            }
        }
    }
    json!({})
}

fn allow_private_tvbox() -> bool {
    std::env::var("IDJ_TVBOX_ALLOW_PRIVATE")
        .is_ok_and(|v| matches!(v.trim(), "1" | "true" | "yes"))
}

// ---------------------------------------------------------------- http

struct HttpReply {
    code: u16,
    url: String,
    headers: Vec<(String, Vec<String>)>,
    body: Vec<u8>,
}

impl HttpReply {
    fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(k, _)| k.eq_ignore_ascii_case(name))
            .and_then(|(_, v)| v.last())
            .map(|s| s.as_str())
    }
}

/// Blocking HTTP for the spider thread: requests run on the app's
/// tokio runtime (proxy policy included), redirects are followed
/// manually so every hop passes the private-host guard. Loopback is
/// allowed only on this core's own proxy port (spiders call
/// `getProxy()` addresses back), like Android's `TVBoxNet.check`.
struct HttpHost {
    rt: tokio::runtime::Handle,
    client: reqwest::Client,
    unverified: reqwest::Client,
    proxy_port: u16,
}

impl HttpHost {
    fn new(rt: tokio::runtime::Handle, proxy_port: u16) -> Result<Self, String> {
        let build = |verify: bool| {
            let mut builder = reqwest::Client::builder()
                .redirect(reqwest::redirect::Policy::none())
                .connect_timeout(Duration::from_secs(10));
            if !verify {
                builder = builder
                    .danger_accept_invalid_certs(true)
                    .danger_accept_invalid_hostnames(true);
            }
            crate::net_proxy::apply_proxy_policy(builder)
                .build()
                .map_err(|e| format!("JS 运行时 HTTP 客户端初始化失败：{e}"))
        };
        Ok(Self {
            rt,
            client: build(true)?,
            unverified: build(false)?,
            proxy_port,
        })
    }

    #[allow(clippy::too_many_arguments)]
    fn execute(
        &self,
        url: &str,
        method: &str,
        headers: &[(String, String)],
        body: Option<Vec<u8>>,
        timeout: Duration,
        redirect: bool,
        verify: bool,
        max_bytes: usize,
    ) -> Result<HttpReply, String> {
        let client = if verify {
            self.client.clone()
        } else {
            self.unverified.clone()
        };
        let proxy_port = self.proxy_port;
        let url = url.trim().to_string();
        let method = method.to_ascii_uppercase();
        let headers = headers.to_vec();
        // The guard runs inside the async block too (redirect hops);
        // capture the pieces it needs instead of &self.
        let guard = move |u: &Url| -> Result<(), String> {
            if !matches!(u.scheme(), "http" | "https") {
                return Err("只支持 http(s) 地址".to_string());
            }
            let host = u.host_str().unwrap_or("");
            let lower = host.to_ascii_lowercase();
            let loopback = lower == "localhost"
                || lower.ends_with(".localhost")
                || lower == "::1"
                || lower.starts_with("127.");
            if loopback {
                if u.port_or_known_default() == Some(proxy_port) {
                    return Ok(());
                }
                return Err("不允许访问本机地址".to_string());
            }
            if !allow_private_tvbox() && is_blocked_private_host(host) {
                return Err("该地址为内网地址，已拦截".to_string());
            }
            Ok(())
        };
        self.rt.block_on(async move {
            // Url::parse percent-encodes non-ASCII path characters,
            // which script/rule addresses in the wild routinely contain.
            let mut cur = Url::parse(&url).map_err(|_| "地址无效".to_string())?;
            let mut cur_method = reqwest::Method::from_bytes(method.as_bytes())
                .unwrap_or(reqwest::Method::GET);
            let mut cur_body = body;
            for hop in 0..=8 {
                guard(&cur)?;
                let mut builder = client
                    .request(cur_method.clone(), cur.clone())
                    .timeout(timeout);
                let mut has_ua = false;
                for (k, v) in &headers {
                    if k.trim().is_empty()
                        || k.eq_ignore_ascii_case("accept-encoding")
                        || k.eq_ignore_ascii_case("content-length")
                    {
                        continue;
                    }
                    if k.eq_ignore_ascii_case("user-agent") {
                        has_ua = true;
                    }
                    // Header values with non-ASCII (Chinese Referer
                    // paths) are percent-encoded instead of rejected,
                    // matching Android's unsafe-header fallback.
                    let value: String = v
                        .trim()
                        .chars()
                        .map(|c| {
                            if (' '..='~').contains(&c) {
                                c.to_string()
                            } else {
                                percent_encode(&c.to_string())
                            }
                        })
                        .collect();
                    builder = builder.header(k.trim(), value);
                }
                if !has_ua {
                    builder = builder.header("User-Agent", "okhttp/4.12.0");
                }
                if !cur.username().is_empty()
                    && !headers.iter().any(|(k, _)| k.eq_ignore_ascii_case("authorization"))
                {
                    builder =
                        builder.basic_auth(cur.username(), cur.password().map(|p| p.to_string()));
                }
                if cur_method != reqwest::Method::GET && cur_method != reqwest::Method::HEAD {
                    builder = builder.body(cur_body.clone().unwrap_or_default());
                }
                let resp = builder
                    .send()
                    .await
                    .map_err(|e| {
                        // No URL in the message (subscription-derived);
                        // the failure class is enough to act on.
                        if e.is_timeout() {
                            "请求超时".to_string()
                        } else if e.is_connect() {
                            "网络请求失败（连接失败）".to_string()
                        } else if e.is_redirect() {
                            "网络请求失败（跳转异常）".to_string()
                        } else if e.is_body() || e.is_decode() {
                            "网络请求失败（响应读取失败）".to_string()
                        } else {
                            "网络请求失败".to_string()
                        }
                    })?;
                let code = resp.status().as_u16();
                let location = resp
                    .headers()
                    .get(reqwest::header::LOCATION)
                    .and_then(|v| v.to_str().ok())
                    .map(|s| s.to_string());
                if redirect
                    && matches!(code, 301 | 302 | 303 | 307 | 308)
                    && location.is_some()
                    && hop < 8
                {
                    let next = cur
                        .join(location.as_deref().unwrap_or(""))
                        .map_err(|_| "跳转地址无效".to_string())?;
                    if code == 303 || ((code == 301 || code == 302) && cur_method == reqwest::Method::POST)
                    {
                        cur_method = reqwest::Method::GET;
                        cur_body = None;
                    }
                    cur = next;
                    continue;
                }
                let final_url = resp.url().to_string();
                let mut resp_headers: Vec<(String, Vec<String>)> = Vec::new();
                for (k, v) in resp.headers() {
                    let value = String::from_utf8_lossy(v.as_bytes()).into_owned();
                    match resp_headers.iter_mut().find(|(name, _)| name == k.as_str()) {
                        Some((_, values)) => values.push(value),
                        None => resp_headers.push((k.as_str().to_string(), vec![value])),
                    }
                }
                let mut body_bytes: Vec<u8> = Vec::new();
                let mut stream = resp.bytes_stream();
                while let Some(chunk) = stream.next().await {
                    let chunk = chunk.map_err(|_| "网络请求失败".to_string())?;
                    if body_bytes.len() + chunk.len() > max_bytes {
                        return Err(format!("内容超过 {} MB", max_bytes >> 20));
                    }
                    body_bytes.extend_from_slice(&chunk);
                }
                return Ok(HttpReply {
                    code,
                    url: final_url,
                    headers: resp_headers,
                    body: body_bytes,
                });
            }
            Err("跳转次数过多".to_string())
        })
    }
}

/// Charset-aware text decoding (Android `TextDecode`): forced
/// charset, BOM, content-type, meta/xml sniffing, then UTF-8 with a
/// GB18030 fallback when UTF-8 decoding produced replacements.
fn decode_text(bytes: &[u8], content_type: Option<&str>, forced: Option<&str>) -> String {
    fn encoding_for(name: &str) -> Option<&'static encoding_rs::Encoding> {
        let lower = name.trim().to_ascii_lowercase();
        if matches!(lower.as_str(), "gbk" | "gb2312" | "gb18030" | "gb_2312" | "x-gbk") {
            return Some(encoding_rs::GB18030);
        }
        encoding_rs::Encoding::for_label(lower.as_bytes())
    }
    if let Some(enc) = forced.filter(|s| !s.trim().is_empty()).and_then(encoding_for) {
        return enc.decode(bytes).0.into_owned();
    }
    if bytes.starts_with(&[0xEF, 0xBB, 0xBF]) {
        return String::from_utf8_lossy(&bytes[3..]).into_owned();
    }
    if let Some(ct) = content_type {
        if let Some(pos) = ct.to_ascii_lowercase().find("charset=") {
            let name: String = ct[pos + 8..]
                .trim_start_matches(['"', '\''])
                .chars()
                .take_while(|c| c.is_ascii_alphanumeric() || *c == '-')
                .collect();
            if let Some(enc) = encoding_for(&name) {
                return enc.decode(bytes).0.into_owned();
            }
        }
    }
    let head = String::from_utf8_lossy(&bytes[..bytes.len().min(2048)]).to_ascii_lowercase();
    for marker in ["charset=", "encoding="] {
        if let Some(pos) = head.find(marker) {
            let name: String = head[pos + marker.len()..]
                .trim_start_matches(['"', '\'', ' '])
                .chars()
                .take_while(|c| c.is_ascii_alphanumeric() || *c == '-')
                .collect();
            if let Some(enc) = encoding_for(&name) {
                if enc != encoding_rs::UTF_8 {
                    return enc.decode(bytes).0.into_owned();
                }
            }
        }
    }
    let utf = String::from_utf8_lossy(bytes).into_owned();
    if utf.contains('\u{FFFD}') {
        let gb = encoding_rs::GB18030.decode(bytes).0.into_owned();
        if !gb.contains('\u{FFFD}') {
            return gb;
        }
    }
    utf
}

// ------------------------------------------------------------ module cache

/// Downloaded spider modules on disk, shared by every JS site: a
/// fresh copy is used at once, a stale one is refreshed and kept when
/// the refresh fails (Android `ScriptCache` semantics, minus the
/// background refresh thread — the entry module's mtime is part of
/// the worker fingerprint, so a refreshed engine respawns its site).
struct ModuleCache {
    dir: PathBuf,
    cache_gen: ScriptCacheGen,
}

impl ModuleCache {
    fn file_for(&self, url: &str) -> PathBuf {
        self.dir
            .join(hex::encode(Md5::digest(url.as_bytes())))
    }

    fn load(&self, http: &HttpHost, url: &str) -> Result<String, String> {
        if is_local_url(url) {
            return read_local_module(url);
        }
        if !is_http_url(url) {
            // Plain local path (configs shared for desktop use).
            return std::fs::read_to_string(url)
                .map_err(|_| format!("本地脚本不存在：{}", file_name_of(url)));
        }
        let file = self.file_for(url);
        let fresh = self.cache_gen.file_is_fresh(&file, MODULE_FRESH);
        if fresh {
            if let Ok(text) = std::fs::read_to_string(&file) {
                return Ok(text);
            }
        }
        match self.download(http, url, &file) {
            Ok(text) => Ok(text),
            Err(e) => match std::fs::read_to_string(&file) {
                Ok(text) if !text.is_empty() => Ok(text),
                _ => Err(e),
            },
        }
    }

    fn download(&self, http: &HttpHost, url: &str, file: &Path) -> Result<String, String> {
        let reply = http.execute(
            url,
            "GET",
            &[],
            None,
            Duration::from_secs(20),
            true,
            true,
            MODULE_MAX_BYTES,
        )?;
        if !(200..300).contains(&reply.code) {
            return Err(format!(
                "无法下载脚本 {}：HTTP {}",
                file_name_of(url),
                reply.code
            ));
        }
        let text = decode_text(&reply.body, reply.header("content-type"), None);
        let head = text.trim_start().to_ascii_lowercase();
        if head.starts_with("<!doctype") || head.starts_with("<html") {
            return Err(format!("脚本地址返回的是网页：{}", file_name_of(url)));
        }
        if std::fs::create_dir_all(&self.dir).is_ok() {
            let tmp = self
                .dir
                .join(format!("{}.tmp", std::process::id()));
            if std::fs::write(&tmp, &text).is_ok() && std::fs::rename(&tmp, file).is_err() {
                let _ = std::fs::remove_file(&tmp);
            }
        }
        Ok(text)
    }

    /// Entry module mtime (millis) for the worker fingerprint; 0 for
    /// local files / missing cache. Ensures the entry is downloaded
    /// (or refreshed) before a worker spawns, like the Python host.
    fn ensure_entry(&self, http: &HttpHost, api: &str) -> Result<u64, String> {
        if !is_http_url(api) {
            // Local entry: existence is checked by the loader; clan://
            // gets its explicit error there.
            return Ok(0);
        }
        self.load(http, api)?;
        Ok(self
            .file_for(api)
            .metadata()
            .and_then(|m| m.modified())
            .ok()
            .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
            .map(|d| d.as_millis() as u64)
            .unwrap_or(0))
    }
}

fn read_local_module(url: &str) -> Result<String, String> {
    if url.to_ascii_lowercase().starts_with("clan://") {
        return Err(
            "clan:// 本地 JS 脚本地址桌面端暂不支持，请改用文件路径或 http(s) 地址".to_string(),
        );
    }
    let raw = url.trim();
    let stripped = if raw.get(..7).is_some_and(|p| p.eq_ignore_ascii_case("file://")) {
        &raw[7..]
    } else {
        raw
    };
    let path = if stripped.len() >= 3
        && stripped.starts_with('/')
        && stripped.as_bytes()[1].is_ascii_alphabetic()
        && stripped.as_bytes()[2] == b':'
    {
        &stripped[1..]
    } else {
        stripped
    };
    let path = percent_decode(path.split(['?', '#']).next().unwrap_or(path));
    let meta = std::fs::metadata(&path)
        .map_err(|_| format!("本地脚本不存在：{}", file_name_of(url)))?;
    if meta.len() > MODULE_MAX_BYTES as u64 {
        return Err("JS 脚本过大，已拒绝加载".to_string());
    }
    let bytes =
        std::fs::read(&path).map_err(|_| format!("本地脚本不存在：{}", file_name_of(url)))?;
    Ok(decode_text(&bytes, None, None))
}

// ---------------------------------------------------------------- html

/// One parsed document. `root` is the tree root for a full document
/// (jsoup `Document` parity: select/text/outer cover everything) or
/// the wrapped element for table fragments (`<tr>…` alone would be
/// dropped by the HTML5 parser without its table context).
struct Doc {
    html: scraper::Html,
    root: ego_tree::NodeId,
}

fn parse_doc(src: &str) -> Doc {
    if let Some((wrapped, depth)) = wrap_table_fragment(src) {
        let html = scraper::Html::parse_fragment(&wrapped);
        let mut node = html.tree.root().id();
        for _ in 0..=depth {
            let next = html
                .tree
                .get(node)
                .and_then(|n| {
                    n.children()
                        .find(|c| matches!(c.value(), scraper::Node::Element(_)))
                })
                .map(|c| c.id());
            match next {
                Some(id) => node = id,
                None => break,
            }
        }
        return Doc { html, root: node };
    }
    let html = scraper::Html::parse_document(src);
    let root = html.tree.root().id();
    Doc { html, root }
}

fn wrap_table_fragment(src: &str) -> Option<(String, usize)> {
    let t = src.trim_start();
    if !t.starts_with('<') {
        return None;
    }
    let tag: String = t[1..]
        .chars()
        .take_while(|c| c.is_ascii_alphanumeric())
        .collect::<String>()
        .to_ascii_lowercase();
    match tag.as_str() {
        "tr" => Some((format!("<table><tbody>{src}</tbody></table>"), 2)),
        "td" | "th" => Some((format!("<table><tbody><tr>{src}</tr></tbody></table>"), 3)),
        "tbody" | "thead" | "tfoot" | "caption" | "colgroup" => {
            Some((format!("<table>{src}</table>"), 1))
        }
        "col" => Some((format!("<table><colgroup>{src}</colgroup></table>"), 2)),
        _ => None,
    }
}

fn normalize_text(s: &str) -> String {
    s.split_whitespace().collect::<Vec<_>>().join(" ")
}

impl Doc {
    fn element(&self, id: ego_tree::NodeId) -> Option<scraper::ElementRef<'_>> {
        self.html
            .tree
            .get(id)
            .and_then(scraper::ElementRef::wrap)
    }

    fn is_root(&self, id: ego_tree::NodeId) -> bool {
        id == self.root && self.element(id).is_none()
    }

    fn text(&self, id: ego_tree::NodeId) -> String {
        // jsoup `text()`: whitespace-normalized, with a space at block
        // boundaries but none between inline elements
        // (`<span>备注<em>广告</em></span>` -> `备注广告`).
        const BLOCK: &[&str] = &[
            "address", "article", "aside", "blockquote", "br", "dd", "div", "dl", "dt",
            "fieldset", "figcaption", "figure", "footer", "form", "h1", "h2", "h3", "h4",
            "h5", "h6", "header", "hr", "li", "main", "nav", "ol", "p", "pre", "section",
            "table", "td", "th", "tr", "ul",
        ];
        fn walk(doc: &Doc, id: ego_tree::NodeId, out: &mut String) {
            let Some(node) = doc.html.tree.get(id) else {
                return;
            };
            match node.value() {
                scraper::Node::Text(text) => out.push_str(&text.text),
                scraper::Node::Element(el) => {
                    let block = BLOCK.contains(&el.name());
                    if block {
                        out.push(' ');
                    }
                    for child in node.children() {
                        walk(doc, child.id(), out);
                    }
                    if block {
                        out.push(' ');
                    }
                }
                _ => {
                    for child in node.children() {
                        walk(doc, child.id(), out);
                    }
                }
            }
        }
        let mut out = String::new();
        walk(self, id, &mut out);
        normalize_text(&out)
    }

    fn own_text(&self, id: ego_tree::NodeId) -> String {
        let Some(node) = self.html.tree.get(id) else {
            return String::new();
        };
        let mut parts = Vec::new();
        for child in node.children() {
            if let scraper::Node::Text(t) = child.value() {
                parts.push(t.text.to_string());
            }
        }
        normalize_text(&parts.join(" "))
    }

    fn outer(&self, id: ego_tree::NodeId) -> String {
        match self.element(id) {
            Some(el) => el.html(),
            None => self.html.html(),
        }
    }

    fn inner(&self, id: ego_tree::NodeId) -> String {
        match self.element(id) {
            Some(el) => el.inner_html(),
            None => self.html.html(),
        }
    }

    fn attr(&self, id: ego_tree::NodeId, name: &str) -> Option<String> {
        self.element(id)
            .and_then(|el| el.value().attr(name).map(|v| v.to_string()))
    }

    fn tag_name(&self, id: ego_tree::NodeId) -> String {
        self.element(id)
            .map(|el| el.value().name().to_ascii_lowercase())
            .unwrap_or_default()
    }
}

/// A node in one of the host's documents: (document index, node id).
type NodeKey = (usize, ego_tree::NodeId);

#[derive(Clone, Debug, PartialEq)]
enum Pseudo {
    Eq(i32),
    Gt(i32),
    Lt(i32),
    First,
    Last,
    Even,
    Odd,
    Contains(String),
    ContainsOwn(String),
    Matches(String),
}

/// First jsoup pseudo-class scraper does not know, at selector top
/// level (not inside `:has(…)` / attribute brackets / quotes).
/// Returns (byte index, pseudo, byte index just past it).
fn find_pseudo(s: &str) -> Option<(usize, Pseudo, usize)> {
    let bytes = s.as_bytes();
    let mut depth = 0i32;
    let mut quote: Option<u8> = None;
    let mut i = 0;
    while i < bytes.len() {
        let c = bytes[i];
        if let Some(q) = quote {
            if c == q {
                quote = None;
            }
            i += 1;
            continue;
        }
        match c {
            b'"' | b'\'' => quote = Some(c),
            b'(' | b'[' => depth += 1,
            b')' | b']' => depth -= 1,
            b':' if depth == 0 => {
                let rest = &s[i..];
                for (name, make) in [
                    (":eq(", 0u8),
                    (":nth(", 0),
                    (":gt(", 1),
                    (":lt(", 2),
                    (":containsOwn(", 3),
                    (":contains(", 4),
                    (":matches(", 5),
                ] {
                    if let Some(arg) = rest.strip_prefix(name) {
                        // Argument may be quoted and contain `)`.
                        let (value, consumed) = parse_pseudo_arg(arg)?;
                        let pseudo = match make {
                            0 => Pseudo::Eq(value.trim().parse().ok()?),
                            1 => Pseudo::Gt(value.trim().parse().ok()?),
                            2 => Pseudo::Lt(value.trim().parse().ok()?),
                            3 => Pseudo::ContainsOwn(value),
                            4 => Pseudo::Contains(value),
                            _ => Pseudo::Matches(value),
                        };
                        return Some((i, pseudo, i + name.len() + consumed));
                    }
                }
                for (name, pseudo) in [
                    (":first", Pseudo::First),
                    (":last", Pseudo::Last),
                    (":even", Pseudo::Even),
                    (":odd", Pseudo::Odd),
                ] {
                    if let Some(after) = rest.strip_prefix(name) {
                        // `:first-child` etc. are real CSS, not jsoup `:first`.
                        if !after.starts_with(['-', '_'])
                            && !after.chars().next().is_some_and(|c| c.is_ascii_alphanumeric())
                        {
                            return Some((i, pseudo, i + name.len()));
                        }
                    }
                }
            }
            _ => {}
        }
        i += 1;
    }
    None
}

/// `(argument, bytes consumed including the closing paren)`.
fn parse_pseudo_arg(arg: &str) -> Option<(String, usize)> {
    let t = arg.trim_start();
    let skipped = arg.len() - t.len();
    if let Some(q) = t.chars().next().filter(|c| *c == '"' || *c == '\'') {
        let end = t[1..].find(q)? + 1;
        let value = t[1..end].to_string();
        let rest = &t[end + 1..];
        let close = rest.find(')')?;
        return Some((value, skipped + end + 1 + close + 1));
    }
    let close = t.find(')')?;
    Some((t[..close].trim().to_string(), skipped + close + 1))
}

/// Commas outside brackets and quotes.
fn split_top(s: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut cur = String::new();
    let mut depth = 0i32;
    let mut quote: Option<char> = None;
    for c in s.chars() {
        match quote {
            Some(q) => {
                if c == q {
                    quote = None;
                }
                cur.push(c);
            }
            None => match c {
                '"' | '\'' => {
                    quote = Some(c);
                    cur.push(c);
                }
                '(' | '[' => {
                    depth += 1;
                    cur.push(c);
                }
                ')' | ']' => {
                    depth -= 1;
                    cur.push(c);
                }
                ',' if depth == 0 => out.push(std::mem::take(&mut cur)),
                _ => cur.push(c),
            },
        }
    }
    out.push(cur);
    out
}

fn clean_selector(css: &str) -> String {
    // jsoup accepts quoted :contains (handled as pseudo) and drops
    // :visible/:enabled/:selected; scraper knows neither.
    let mut out = css.trim().to_string();
    for name in [":visible", ":enabled", ":selected"] {
        out = out.replace(name, "");
    }
    out
}

/// jQuery-flavoured selection (Android `HtmlQuery`): positional
/// pseudos count inside the matched set, `:contains` filters by text.
fn select_nodes(docs: &[Doc], roots: &[NodeKey], css: &str) -> Vec<NodeKey> {
    let clean = clean_selector(css);
    if clean.is_empty() {
        return Vec::new();
    }
    let mut out: Vec<NodeKey> = Vec::new();
    for group in split_top(&clean) {
        if group.trim().is_empty() {
            continue;
        }
        for key in select_group(docs, roots, group.trim()) {
            if !out.contains(&key) {
                out.push(key);
            }
        }
    }
    out
}

fn select_group(docs: &[Doc], roots: &[NodeKey], selector: &str) -> Vec<NodeKey> {
    let mut ctx: Vec<NodeKey> = roots.to_vec();
    let mut rest = selector.to_string();
    let mut self_compound = false;
    loop {
        let found = find_pseudo(&rest);
        let part = match &found {
            Some((at, _, _)) => rest[..*at].to_string(),
            None => rest.clone(),
        };
        ctx = apply_part(docs, &ctx, &part, self_compound);
        let Some((_, pseudo, past)) = found else {
            return ctx;
        };
        ctx = pick_pseudo(docs, ctx, &pseudo);
        rest = rest[past..].to_string();
        if rest.trim().is_empty() {
            return ctx;
        }
        self_compound = !(rest.starts_with(char::is_whitespace)
            || rest.starts_with(['>', '+', '~']));
    }
}

fn pick_pseudo(docs: &[Doc], list: Vec<NodeKey>, pseudo: &Pseudo) -> Vec<NodeKey> {
    let len = list.len() as i32;
    let idx = |n: i32| if n < 0 { len + n } else { n };
    match pseudo {
        Pseudo::Eq(n) => list
            .into_iter()
            .nth(idx(*n).max(0) as usize)
            .filter(|_| idx(*n) >= 0)
            .into_iter()
            .collect(),
        Pseudo::Gt(n) => list
            .into_iter()
            .enumerate()
            .filter(|(i, _)| *i as i32 > idx(*n))
            .map(|(_, k)| k)
            .collect(),
        Pseudo::Lt(n) => list
            .into_iter()
            .enumerate()
            .filter(|(i, _)| *i as i32 >= 0 && (*i as i32) < idx(*n))
            .map(|(_, k)| k)
            .collect(),
        Pseudo::First => list.into_iter().take(1).collect(),
        Pseudo::Last => list.into_iter().rev().take(1).collect(),
        Pseudo::Even => list
            .into_iter()
            .enumerate()
            .filter(|(i, _)| i % 2 == 0)
            .map(|(_, k)| k)
            .collect(),
        Pseudo::Odd => list
            .into_iter()
            .enumerate()
            .filter(|(i, _)| i % 2 == 1)
            .map(|(_, k)| k)
            .collect(),
        Pseudo::Contains(text) => list
            .into_iter()
            .filter(|k| docs[k.0].text(k.1).contains(text.as_str()))
            .collect(),
        Pseudo::ContainsOwn(text) => list
            .into_iter()
            .filter(|k| docs[k.0].own_text(k.1).contains(text.as_str()))
            .collect(),
        Pseudo::Matches(pattern) => {
            let Ok(re) = regex::Regex::new(pattern) else {
                return Vec::new();
            };
            list.into_iter()
                .filter(|k| re.is_match(&docs[k.0].text(k.1)))
                .collect()
        }
    }
}

/// `self_compound`: `part` continues the compound of the current
/// elements (`li:eq(0).on a`); otherwise it selects descendants.
fn apply_part(docs: &[Doc], ctx: &[NodeKey], part: &str, self_compound: bool) -> Vec<NodeKey> {
    if part.trim().is_empty() {
        return if self_compound {
            ctx.to_vec()
        } else {
            descend(docs, ctx, "*")
        };
    }
    if !self_compound {
        return descend(docs, ctx, part.trim());
    }
    let mut depth = 0i32;
    let end = part
        .char_indices()
        .find(|(_, c)| {
            match c {
                '(' | '[' => depth += 1,
                ')' | ']' => depth -= 1,
                _ => {}
            }
            depth == 0 && (c.is_whitespace() || matches!(c, '>' | '+' | '~'))
        })
        .map(|(i, _)| i)
        .unwrap_or(part.len());
    let compound = &part[..end];
    let kept: Vec<NodeKey> = if compound.trim().is_empty() {
        ctx.to_vec()
    } else {
        ctx.iter()
            .copied()
            .filter(|k| matches_compound(&docs[k.0], k.1, compound))
            .collect()
    };
    let tail = part[end..].trim();
    if tail.is_empty() {
        kept
    } else {
        descend(docs, &kept, tail)
    }
}

fn matches_compound(doc: &Doc, id: ego_tree::NodeId, compound: &str) -> bool {
    let Some(el) = doc.element(id) else {
        return false;
    };
    match scraper::Selector::parse(compound.trim()) {
        Ok(sel) => sel.matches(&el),
        Err(_) => false,
    }
}

fn descend(docs: &[Doc], ctx: &[NodeKey], part: &str) -> Vec<NodeKey> {
    let mut out: Vec<NodeKey> = Vec::new();
    let push = |key: NodeKey, out: &mut Vec<NodeKey>| {
        if !out.contains(&key) {
            out.push(key);
        }
    };
    if let Some(sibling) = part.strip_prefix(['+', '~']) {
        let adjacent = part.starts_with('+');
        let body = sibling.trim();
        let cut = body
            .find(|c: char| c.is_whitespace() || c == '>')
            .unwrap_or(body.len());
        let (compound, tail) = body.split_at(cut);
        for key in ctx {
            let doc = &docs[key.0];
            let Some(node) = doc.html.tree.get(key.1) else {
                continue;
            };
            let mut sibs: Vec<ego_tree::NodeId> = Vec::new();
            let mut next = node.next_sibling();
            while let Some(n) = next {
                if matches!(n.value(), scraper::Node::Element(_)) {
                    sibs.push(n.id());
                    if adjacent {
                        break;
                    }
                }
                next = n.next_sibling();
            }
            let hit: Vec<NodeKey> = sibs
                .into_iter()
                .filter(|id| compound.is_empty() || matches_compound(doc, *id, compound))
                .map(|id| (key.0, id))
                .collect();
            if tail.trim().is_empty() {
                for h in hit {
                    push(h, &mut out);
                }
            } else {
                for h in descend(docs, &hit, tail.trim()) {
                    push(h, &mut out);
                }
            }
        }
        return out;
    }
    let Ok(sel) = scraper::Selector::parse(part) else {
        return Vec::new();
    };
    for key in ctx {
        let doc = &docs[key.0];
        if doc.is_root(key.1) {
            for el in doc.html.select(&sel) {
                push((key.0, el.id()), &mut out);
            }
        } else if let Some(el) = doc.element(key.1) {
            for found in el.select(&sel) {
                if found.id() != key.1 {
                    push((key.0, found.id()), &mut out);
                }
            }
        }
    }
    out
}

fn rel_nodes(docs: &[Doc], key: NodeKey, op: &str) -> Vec<NodeKey> {
    let doc = &docs[key.0];
    let Some(node) = doc.html.tree.get(key.1) else {
        return Vec::new();
    };
    let element_children = |n: ego_tree::NodeRef<'_, scraper::Node>| -> Vec<NodeKey> {
        n.children()
            .filter(|c| matches!(c.value(), scraper::Node::Element(_)))
            .map(|c| (key.0, c.id()))
            .collect()
    };
    match op {
        "parent" => node
            .parent()
            .filter(|p| matches!(p.value(), scraper::Node::Element(_)))
            .map(|p| vec![(key.0, p.id())])
            .unwrap_or_default(),
        "children" => element_children(node),
        "next" | "prev" => {
            let mut sib = if op == "next" {
                node.next_sibling()
            } else {
                node.prev_sibling()
            };
            while let Some(n) = sib {
                if matches!(n.value(), scraper::Node::Element(_)) {
                    return vec![(key.0, n.id())];
                }
                sib = if op == "next" {
                    n.next_sibling()
                } else {
                    n.prev_sibling()
                };
            }
            Vec::new()
        }
        "siblings" => node
            .parent()
            .map(|p| {
                element_children(p)
                    .into_iter()
                    .filter(|k| k.1 != key.1)
                    .collect()
            })
            .unwrap_or_default(),
        _ => Vec::new(),
    }
}

/// XPath subset spiders actually use: `//tag`, `/a/b`, `..`, `*`,
/// predicates `[@a='v']` / `[@a]` / `[n]` / `[contains(@a,'v')]` /
/// `[contains(text(),'v')]`, and a trailing `@attr` / `text()`.
/// Returns node keys or strings.
enum XpathOut {
    Nodes(Vec<NodeKey>),
    Strings(Vec<String>),
}

fn xpath_query(docs: &[Doc], start: NodeKey, query: &str) -> XpathOut {
    let q = query.trim();
    if q.is_empty() {
        return XpathOut::Nodes(Vec::new());
    }
    // Split steps on `/` outside brackets/quotes; `//` = descendant.
    let mut steps: Vec<(bool, String)> = Vec::new();
    let mut descendant = false;
    let mut cur = String::new();
    let mut depth = 0i32;
    let mut quote: Option<char> = None;
    let chars: Vec<char> = q.chars().collect();
    let mut i = 0;
    if q.starts_with("//") {
        descendant = true;
        i = 2;
    } else if q.starts_with('/') {
        i = 1;
    }
    while i < chars.len() {
        let c = chars[i];
        match quote {
            Some(qc) => {
                if c == qc {
                    quote = None;
                }
                cur.push(c);
            }
            None => match c {
                '"' | '\'' => {
                    quote = Some(c);
                    cur.push(c);
                }
                '[' => {
                    depth += 1;
                    cur.push(c);
                }
                ']' => {
                    depth -= 1;
                    cur.push(c);
                }
                '/' if depth == 0 => {
                    if !cur.trim().is_empty() {
                        steps.push((descendant, std::mem::take(&mut cur)));
                    }
                    if i + 1 < chars.len() && chars[i + 1] == '/' {
                        descendant = true;
                        i += 1;
                    } else {
                        descendant = false;
                    }
                }
                _ => cur.push(c),
            },
        }
        i += 1;
    }
    if !cur.trim().is_empty() {
        steps.push((descendant, cur));
    }
    let mut ctx: Vec<NodeKey> = vec![start];
    for (desc, step) in &steps {
        let step = step.trim();
        if let Some(attr) = step.strip_prefix('@') {
            let values = ctx
                .iter()
                .filter_map(|k| docs[k.0].attr(k.1, attr.trim()))
                .collect();
            return XpathOut::Strings(values);
        }
        if step == "text()" {
            let values = ctx.iter().map(|k| docs[k.0].text(k.1)).collect();
            return XpathOut::Strings(values);
        }
        if step == "." {
            continue;
        }
        if step == ".." {
            ctx = ctx
                .iter()
                .flat_map(|k| rel_nodes(docs, *k, "parent"))
                .collect();
            continue;
        }
        let (tag, predicates) = match step.find('[') {
            Some(at) => (&step[..at], &step[at..]),
            None => (step, ""),
        };
        let tag = tag.trim().to_ascii_lowercase();
        let mut candidates: Vec<NodeKey> = Vec::new();
        for key in &ctx {
            let pool: Vec<NodeKey> = if *desc {
                descend(docs, &[*key], "*")
            } else {
                rel_nodes(docs, *key, "children")
            };
            for cand in pool {
                if (tag == "*" || docs[cand.0].tag_name(cand.1) == tag)
                    && !candidates.contains(&cand)
                {
                    candidates.push(cand);
                }
            }
        }
        ctx = apply_xpath_predicates(docs, candidates, predicates);
        if ctx.is_empty() {
            break;
        }
    }
    XpathOut::Nodes(ctx)
}

fn apply_xpath_predicates(docs: &[Doc], mut list: Vec<NodeKey>, predicates: &str) -> Vec<NodeKey> {
    let mut rest = predicates.trim();
    while rest.starts_with('[') {
        let Some(close) = rest.find(']') else { break };
        let pred = rest[1..close].trim();
        rest = rest[close + 1..].trim();
        if let Ok(n) = pred.parse::<usize>() {
            list = list.into_iter().nth(n.saturating_sub(1)).into_iter().collect();
            continue;
        }
        if let Some(inner) = pred
            .strip_prefix("contains(")
            .and_then(|s| s.strip_suffix(')'))
        {
            let mut parts = inner.splitn(2, ',');
            let what = parts.next().unwrap_or("").trim();
            let needle = parts
                .next()
                .unwrap_or("")
                .trim()
                .trim_matches(['"', '\''])
                .to_string();
            list = list
                .into_iter()
                .filter(|k| {
                    let hay = if let Some(attr) = what.strip_prefix('@') {
                        docs[k.0].attr(k.1, attr).unwrap_or_default()
                    } else {
                        docs[k.0].text(k.1)
                    };
                    hay.contains(&needle)
                })
                .collect();
            continue;
        }
        if let Some(attr) = pred.strip_prefix('@') {
            let (name, want) = match attr.split_once('=') {
                Some((n, v)) => (
                    n.trim().to_string(),
                    Some(v.trim().trim_matches(['"', '\'']).to_string()),
                ),
                None => (attr.trim().to_string(), None),
            };
            list = list
                .into_iter()
                .filter(|k| match (&want, docs[k.0].attr(k.1, &name)) {
                    (Some(w), Some(v)) => &v == w,
                    (None, Some(_)) => true,
                    _ => false,
                })
                .collect();
        }
    }
    list
}

// ------------------------------------------------------------ pdf rules

/// drpy / Hiker rules (Android `PdfRule`): `a&&b&&Text`,
/// `a&&href||data-src`, `.x--.ad&&Text`, `li:eq(1)`, `Html`.
fn pdf_alternatives(rule: &str) -> Vec<String> {
    let parts: Vec<&str> = rule.split("||").collect();
    if parts.len() == 1 {
        return vec![rule.to_string()];
    }
    let mut out: Vec<String> = Vec::new();
    for p in parts {
        if !out.is_empty() && !p.contains("&&") && out.last().is_some_and(|l| l.contains("&&")) {
            let last = out.last_mut().expect("non-empty");
            last.push_str("||");
            last.push_str(p);
        } else {
            out.push(p.to_string());
        }
    }
    out
}

fn pdf_one(docs: &mut Vec<Doc>, doc_idx: usize, rule: &str, base: &str) -> String {
    for alt in pdf_alternatives(rule) {
        let value = pdf_single(docs, doc_idx, alt.trim(), base);
        if !value.is_empty() {
            return value;
        }
    }
    String::new()
}

fn pdf_list(docs: &mut Vec<Doc>, doc_idx: usize, rule: &str) -> Vec<String> {
    for alt in pdf_alternatives(rule) {
        let els = pdf_elements(docs, doc_idx, alt.trim(), false);
        if !els.is_empty() {
            return els.iter().map(|k| docs[k.0].outer(k.1)).collect();
        }
    }
    Vec::new()
}

fn pdf_pairs(
    docs: &mut Vec<Doc>,
    doc_idx: usize,
    rule: &str,
    text_rule: &str,
    url_rule: &str,
    base: &str,
) -> Vec<String> {
    let els = pdf_elements(docs, doc_idx, rule.trim(), false);
    let mut out = Vec::new();
    for key in els {
        let outer = docs[key.0].outer(key.1);
        docs.push(parse_doc(&outer));
        let idx = docs.len() - 1;
        let text = pdf_one(docs, idx, text_rule, "").trim().to_string();
        let url = pdf_one(docs, idx, url_rule, base);
        out.push(format!("{text}${url}"));
    }
    out
}

fn pdf_single(docs: &mut Vec<Doc>, doc_idx: usize, rule: &str, base: &str) -> String {
    if rule.is_empty() {
        return String::new();
    }
    let root = docs[doc_idx].root;
    if rule == "body&&Text" || rule == "Text" {
        return docs[doc_idx].text(root);
    }
    if rule == "body&&Html" || rule == "Html" {
        return docs[doc_idx].inner(root);
    }
    let (selector, option) = match rule.rfind("&&") {
        Some(cut) => (&rule[..cut], rule[cut + 2..].trim()),
        None => (rule, ""),
    };
    let els = pdf_elements(docs, doc_idx, selector, true);
    let Some(first) = els.first().copied() else {
        return String::new();
    };
    match option {
        "" => docs[first.0].outer(first.1),
        "Text" => els
            .iter()
            .map(|k| docs[k.0].text(k.1))
            .collect::<Vec<_>>()
            .join(" "),
        "Html" => els
            .iter()
            .map(|k| docs[k.0].inner(k.1))
            .collect::<Vec<_>>()
            .join(""),
        _ => option
            .split("||")
            .map(|name| pdf_attr(docs, &els, name.trim(), base))
            .find(|v| !v.is_empty())
            .unwrap_or_default(),
    }
}

fn pdf_attr(docs: &[Doc], els: &[NodeKey], name: &str, base: &str) -> String {
    let mut value = els
        .iter()
        .find_map(|k| docs[k.0].attr(k.1, name))
        .unwrap_or_default();
    if name.to_ascii_lowercase().contains("style") && value.contains("url(") {
        if let Some(start) = value.find("url(") {
            let rest = &value[start + 4..];
            if let Some(end) = rest.find(')') {
                value = rest[..end].trim().trim_matches(['\'', '"']).to_string();
            }
        }
    }
    let lower_name = name.to_ascii_lowercase();
    let link_attr = ["url", "src", "href", "-original", "-src", "-play", "-url", "style"]
        .iter()
        .any(|suffix| lower_name.ends_with(suffix))
        || lower_name.starts_with("data-")
        || lower_name.starts_with("url-")
        || lower_name.starts_with("src-");
    let keep_scheme = ["ftp:", "magnet:", "thunder:", "ws:", "data:", "javascript:"]
        .iter()
        .any(|scheme| value.to_ascii_lowercase().starts_with(scheme));
    if !value.is_empty() && !base.is_empty() && link_attr && !keep_scheme {
        value = if value.contains("http") && !value.starts_with('/') {
            value[value.find("http").unwrap_or(0)..].to_string()
        } else {
            join_url(base, &value)
        };
    }
    value
}

fn pdf_elements(
    docs: &mut Vec<Doc>,
    doc_idx: usize,
    rule: &str,
    first: bool,
) -> Vec<NodeKey> {
    let segs: Vec<&str> = rule
        .split("&&")
        .map(|s| s.trim())
        .filter(|s| !s.is_empty())
        .collect();
    let mut ctx: Vec<NodeKey> = vec![(doc_idx, docs[doc_idx].root)];
    for (i, seg) in segs.iter().enumerate() {
        let bits: Vec<&str> = seg.split("--").collect();
        let mut css = bits[0].trim().to_string();
        let last_word = css.rsplit(' ').next().unwrap_or("");
        let indexed = [":eq", ":lt", ":gt", ":first", ":last", ":not", ":even", ":odd", ":has", ":contains", ":matches", ":empty"]
            .iter()
            .any(|p| last_word.contains(p))
            || last_word == "body"
            || last_word.starts_with('#');
        if !indexed && (first || i + 1 < segs.len()) {
            css.push_str(":eq(0)");
        }
        ctx = select_nodes(docs, &ctx, &css);
        if ctx.is_empty() {
            return ctx;
        }
        let drop: Vec<&str> = bits[1..]
            .iter()
            .map(|s| s.trim())
            .filter(|s| !s.is_empty())
            .collect();
        if !drop.is_empty() {
            // Clone-with-removals, emulated by stripping the dropped
            // elements' outer HTML and re-parsing (the same trick the
            // shared cheerio facade uses).
            let mut next: Vec<NodeKey> = Vec::new();
            for key in ctx {
                let mut outer = docs[key.0].outer(key.1);
                let tag = docs[key.0].tag_name(key.1);
                for selector in &drop {
                    for hit in select_nodes(docs, &[key], selector) {
                        let hit_outer = docs[hit.0].outer(hit.1);
                        if let Some(at) = outer.find(&hit_outer) {
                            outer.replace_range(at..at + hit_outer.len(), "");
                        }
                    }
                }
                docs.push(parse_doc(&outer));
                let idx = docs.len() - 1;
                let root = docs[idx].root;
                let found = if tag.is_empty() {
                    vec![(idx, root)]
                } else {
                    select_nodes(docs, &[(idx, root)], &format!("{tag}:eq(0)"))
                };
                next.extend(found);
            }
            ctx = next;
            if ctx.is_empty() {
                return ctx;
            }
        }
    }
    ctx
}

// ---------------------------------------------------------------- crypto

fn fit_key(alg: &str, key: &[u8]) -> Vec<u8> {
    match alg {
        "aes" => {
            if matches!(key.len(), 16 | 24 | 32) {
                key.to_vec()
            } else {
                let n = if key.len() < 16 {
                    16
                } else if key.len() < 24 {
                    24
                } else {
                    32
                };
                let mut out = vec![0u8; n];
                out[..key.len().min(n)].copy_from_slice(&key[..key.len().min(n)]);
                out
            }
        }
        "des" => {
            let mut out = vec![0u8; 8];
            out[..key.len().min(8)].copy_from_slice(&key[..key.len().min(8)]);
            out
        }
        _ => {
            // 3des: 24 bytes, or K1K2K1 built from a shorter key.
            if key.len() >= 24 {
                key[..24].to_vec()
            } else {
                let mut first = vec![0u8; 16];
                first[..key.len().min(16)].copy_from_slice(&key[..key.len().min(16)]);
                let mut out = first;
                let mut tail = vec![0u8; 8];
                tail[..key.len().min(8)].copy_from_slice(&key[..key.len().min(8)]);
                out.extend_from_slice(&tail);
                out
            }
        }
    }
}

fn pad_data(data: &[u8], pad: &str, block: usize) -> Vec<u8> {
    match pad {
        "none" | "nopadding" => data.to_vec(),
        "zero" | "zeropadding" => {
            if data.len() % block == 0 {
                data.to_vec()
            } else {
                let mut out = data.to_vec();
                out.resize(data.len() + block - data.len() % block, 0);
                out
            }
        }
        _ => {
            let n = block - data.len() % block;
            let mut out = data.to_vec();
            out.extend(std::iter::repeat_n(n as u8, n));
            out
        }
    }
}

fn unpad_data(data: &[u8], pad: &str, block: usize) -> Result<Vec<u8>, String> {
    match pad {
        "none" | "nopadding" => Ok(data.to_vec()),
        "zero" | "zeropadding" => {
            let end = data.iter().rposition(|b| *b != 0).map(|i| i + 1).unwrap_or(0);
            Ok(data[..end].to_vec())
        }
        _ => {
            let n = data.last().copied().unwrap_or(0) as usize;
            if n == 0
                || n > block
                || n > data.len()
                || data[data.len() - n..].iter().any(|b| *b as usize != n)
            {
                return Err("解密失败：填充无效".to_string());
            }
            Ok(data[..data.len() - n].to_vec())
        }
    }
}

/// One block cipher behind every mode, so `cipher` accepts the same
/// alg/mode/pad matrix as Android's `HostCrypto`.
trait BlockCipherOps {
    fn block_size(&self) -> usize;
    fn encrypt_block(&self, block: &mut [u8]);
    fn decrypt_block(&self, block: &mut [u8]);
}

macro_rules! block_ops {
    ($name:ident, $ty:ty, $size:expr) => {
        struct $name($ty);
        impl BlockCipherOps for $name {
            fn block_size(&self) -> usize {
                $size
            }
            fn encrypt_block(&self, block: &mut [u8]) {
                use cipher::BlockEncrypt;
                let mut b = cipher::generic_array::GenericArray::clone_from_slice(block);
                self.0.encrypt_block(&mut b);
                block.copy_from_slice(&b);
            }
            fn decrypt_block(&self, block: &mut [u8]) {
                use cipher::BlockDecrypt;
                let mut b = cipher::generic_array::GenericArray::clone_from_slice(block);
                self.0.decrypt_block(&mut b);
                block.copy_from_slice(&b);
            }
        }
    };
}
block_ops!(Aes128Ops, aes::Aes128, 16);
block_ops!(Aes192Ops, aes::Aes192, 16);
block_ops!(Aes256Ops, aes::Aes256, 16);
block_ops!(DesOps, des::Des, 8);
block_ops!(TdesOps, des::TdesEde3, 8);

fn cipher_host(
    alg: &str,
    mode: &str,
    pad: &str,
    encrypt: bool,
    key: &[u8],
    iv: Option<&[u8]>,
    data: &[u8],
) -> Result<Vec<u8>, String> {
    let alg = alg.to_ascii_lowercase();
    if alg == "rc4" {
        return Ok(rc4(key, data));
    }
    let mode = if mode.is_empty() {
        "cbc".to_string()
    } else {
        mode.to_ascii_lowercase()
    };
    let pad = pad.to_ascii_lowercase();
    let key = fit_key(&alg, key);
    if mode == "gcm" {
        if alg != "aes" {
            return Err("GCM 只支持 AES".to_string());
        }
        use aes_gcm::{aead::Aead, KeyInit as _};
        let iv = iv.unwrap_or(&[0u8; 12]);
        if iv.len() != 12 {
            return Err("GCM 需要 12 字节 iv".to_string());
        }
        let nonce = aes_gcm::Nonce::from_slice(iv);
        return match key.len() {
            16 => {
                let c = aes_gcm::Aes128Gcm::new_from_slice(&key).map_err(|e| e.to_string())?;
                if encrypt {
                    c.encrypt(nonce, data)
                } else {
                    c.decrypt(nonce, data)
                }
                .map_err(|_| "AES-GCM 加解密失败".to_string())
            }
            _ => {
                let c = aes_gcm::Aes256Gcm::new_from_slice(&key).map_err(|e| e.to_string())?;
                if encrypt {
                    c.encrypt(nonce, data)
                } else {
                    c.decrypt(nonce, data)
                }
                .map_err(|_| "AES-GCM 加解密失败".to_string())
            }
        };
    }
    use cipher::KeyInit as _;
    let ops: Box<dyn BlockCipherOps> = match (alg.as_str(), key.len()) {
        ("aes", 16) => Box::new(Aes128Ops(
            aes::Aes128::new_from_slice(&key).map_err(|e| e.to_string())?,
        )),
        ("aes", 24) => Box::new(Aes192Ops(
            aes::Aes192::new_from_slice(&key).map_err(|e| e.to_string())?,
        )),
        ("aes", _) => Box::new(Aes256Ops(
            aes::Aes256::new_from_slice(&key).map_err(|e| e.to_string())?,
        )),
        ("des", _) => Box::new(DesOps(
            des::Des::new_from_slice(&key).map_err(|e| e.to_string())?,
        )),
        ("3des" | "tripledes" | "desede", _) => Box::new(TdesOps(
            des::TdesEde3::new_from_slice(&key).map_err(|e| e.to_string())?,
        )),
        _ => return Err(format!("不支持的加密算法 {alg}")),
    };
    let block = ops.block_size();
    let mut iv_block = vec![0u8; block];
    if let Some(iv) = iv {
        iv_block[..iv.len().min(block)].copy_from_slice(&iv[..iv.len().min(block)]);
    }
    let input = if encrypt {
        pad_data(data, &pad, block)
    } else {
        data.to_vec()
    };
    let out = match mode.as_str() {
        "ecb" | "cbc" => {
            if input.len() % block != 0 {
                return Err("数据长度不是块大小的倍数".to_string());
            }
            let mut out = Vec::with_capacity(input.len());
            let mut prev = iv_block.clone();
            for chunk in input.chunks(block) {
                let mut b = chunk.to_vec();
                if encrypt {
                    if mode == "cbc" {
                        for i in 0..block {
                            b[i] ^= prev[i];
                        }
                    }
                    ops.encrypt_block(&mut b);
                    prev = b.clone();
                } else {
                    let cipher_block = b.clone();
                    ops.decrypt_block(&mut b);
                    if mode == "cbc" {
                        for i in 0..block {
                            b[i] ^= prev[i];
                        }
                    }
                    prev = cipher_block;
                }
                out.extend_from_slice(&b);
            }
            out
        }
        "cfb" | "ofb" | "ctr" => {
            let mut out = Vec::with_capacity(input.len());
            let mut state = iv_block.clone();
            let mut counter = iv_block.clone();
            for chunk in input.chunks(block) {
                let keystream = if mode == "ctr" {
                    let mut ks = counter.clone();
                    ops.encrypt_block(&mut ks);
                    // Big-endian counter increment (CTR128BE parity).
                    for i in (0..block).rev() {
                        counter[i] = counter[i].wrapping_add(1);
                        if counter[i] != 0 {
                            break;
                        }
                    }
                    ks
                } else {
                    let mut ks = state.clone();
                    ops.encrypt_block(&mut ks);
                    ks
                };
                let mut b: Vec<u8> = chunk
                    .iter()
                    .zip(keystream.iter())
                    .map(|(a, k)| a ^ k)
                    .collect();
                if mode == "cfb" {
                    // Feedback is the ciphertext block (padded to a
                    // full block for a partial tail, then cut off).
                    let mut feedback = if encrypt { b.clone() } else { chunk.to_vec() };
                    feedback.resize(block, 0);
                    state = feedback;
                } else if mode == "ofb" {
                    state = keystream;
                }
                out.append(&mut b);
            }
            out
        }
        other => return Err(format!("不支持的加密模式 {other}")),
    };
    if encrypt {
        Ok(out)
    } else {
        unpad_data(&out, &pad, block)
    }
}

fn rc4(key: &[u8], data: &[u8]) -> Vec<u8> {
    let mut s: Vec<u8> = (0..=255).collect();
    let mut j = 0usize;
    for i in 0..256 {
        j = (j + s[i] as usize + key[i % key.len().max(1)] as usize) % 256;
        s.swap(i, j);
    }
    let (mut i, mut j) = (0usize, 0usize);
    data.iter()
        .map(|b| {
            i = (i + 1) % 256;
            j = (j + s[i] as usize) % 256;
            s.swap(i, j);
            b ^ s[(s[i] as usize + s[j] as usize) % 256]
        })
        .collect()
}

fn rsa_der(key: &str) -> Result<Vec<u8>, String> {
    let cleaned: String = key
        .lines()
        .filter(|line| !line.contains("-----"))
        .collect::<Vec<_>>()
        .join("");
    let cleaned: String = cleaned.chars().filter(|c| !c.is_whitespace()).collect();
    B64.decode(cleaned.as_bytes())
        .map_err(|_| "RSA 密钥无法识别".to_string())
}

fn rsa_public_key(key: &str) -> Result<rsa::RsaPublicKey, String> {
    use rsa::pkcs1::DecodeRsaPublicKey;
    use rsa::pkcs8::DecodePublicKey;
    let der = rsa_der(key)?;
    rsa::RsaPublicKey::from_pkcs1_der(&der)
        .or_else(|_| rsa::RsaPublicKey::from_public_key_der(&der))
        .map_err(|_| "RSA 公钥无法识别".to_string())
}

fn rsa_private_key(key: &str) -> Result<rsa::RsaPrivateKey, String> {
    use rsa::pkcs1::DecodeRsaPrivateKey;
    use rsa::pkcs8::DecodePrivateKey;
    let der = rsa_der(key)?;
    rsa::RsaPrivateKey::from_pkcs1_der(&der)
        .or_else(|_| rsa::RsaPrivateKey::from_pkcs8_der(&der))
        .map_err(|_| "RSA 私钥无法识别".to_string())
}

fn rsa_host(
    op: &str,
    key: &str,
    public: bool,
    pad: &str,
    hash: &str,
    data: &[u8],
    sig: &[u8],
) -> Result<Value, String> {
    use rsa::traits::PublicKeyParts;
    use sha1::Digest as _;
    match op {
        "sign" => {
            let private = rsa_private_key(key)?;
            let signed = match hash.to_ascii_lowercase().replace('-', "").as_str() {
                "sha256" => private.sign(
                    rsa::Pkcs1v15Sign::new::<sha2::Sha256>(),
                    &sha2::Sha256::digest(data),
                ),
                "sha384" => private.sign(
                    rsa::Pkcs1v15Sign::new::<sha2::Sha384>(),
                    &sha2::Sha384::digest(data),
                ),
                "sha512" => private.sign(
                    rsa::Pkcs1v15Sign::new::<sha2::Sha512>(),
                    &sha2::Sha512::digest(data),
                ),
                "md5" => private.sign(
                    rsa::Pkcs1v15Sign::new_unprefixed(),
                    &md5_digest_info(data),
                ),
                _ => private.sign(
                    rsa::Pkcs1v15Sign::new::<sha1::Sha1>(),
                    &sha1::Sha1::digest(data),
                ),
            }
            .map_err(|_| "RSA 签名失败".to_string())?;
            Ok(json!(B64.encode(signed)))
        }
        "verify" => {
            let public_key = rsa_public_key(key)?;
            let ok = match hash.to_ascii_lowercase().replace('-', "").as_str() {
                "sha256" => public_key.verify(
                    rsa::Pkcs1v15Sign::new::<sha2::Sha256>(),
                    &sha2::Sha256::digest(data),
                    sig,
                ),
                "sha384" => public_key.verify(
                    rsa::Pkcs1v15Sign::new::<sha2::Sha384>(),
                    &sha2::Sha384::digest(data),
                    sig,
                ),
                "sha512" => public_key.verify(
                    rsa::Pkcs1v15Sign::new::<sha2::Sha512>(),
                    &sha2::Sha512::digest(data),
                    sig,
                ),
                "md5" => public_key.verify(
                    rsa::Pkcs1v15Sign::new_unprefixed(),
                    &md5_digest_info(data),
                    sig,
                ),
                _ => public_key.verify(
                    rsa::Pkcs1v15Sign::new::<sha1::Sha1>(),
                    &sha1::Sha1::digest(data),
                    sig,
                ),
            }
            .is_ok();
            Ok(json!(ok))
        }
        _ => {
            let encrypt = op != "decrypt";
            let size = if public {
                (rsa_public_key(key)?.n().bits() + 7) / 8
            } else {
                (rsa_private_key(key)?.n().bits() + 7) / 8
            };
            // Block-wise, so inputs longer than the modulus work like
            // the JS libraries' "long" variants.
            let step = if !encrypt || pad == "none" {
                size
            } else {
                size - if pad == "oaep" { 42 } else { 11 }
            };
            if step == 0 {
                return Err("RSA 密钥太短".to_string());
            }
            let mut rng = rand::thread_rng();
            let mut out = Vec::new();
            let mut at = 0;
            loop {
                let n = step.min(data.len() - at);
                let chunk = &data[at..at + n];
                let done = if public {
                    let public_key = rsa_public_key(key)?;
                    if encrypt {
                        match pad {
                            "oaep" => public_key
                                .encrypt(&mut rng, rsa::Oaep::new::<sha1::Sha1>(), chunk),
                            "none" => rsa_raw_public(&public_key, chunk, size),
                            _ => public_key.encrypt(&mut rng, rsa::Pkcs1v15Encrypt, chunk),
                        }
                    } else {
                        // Public-key "decrypt" (verify-style recovery).
                        rsa_raw_public(&public_key, chunk, size)
                    }
                } else {
                    let private = rsa_private_key(key)?;
                    if encrypt {
                        rsa_raw_private(&private, chunk, size)
                    } else {
                        match pad {
                            "oaep" => private.decrypt(rsa::Oaep::new::<sha1::Sha1>(), chunk),
                            "none" => rsa_raw_private(&private, chunk, size),
                            _ => private.decrypt(rsa::Pkcs1v15Encrypt, chunk),
                        }
                    }
                }
                .map_err(|_| "RSA 加解密失败".to_string())?;
                out.extend_from_slice(&done);
                at += n;
                if at >= data.len() {
                    break;
                }
            }
            Ok(json!(B64.encode(out)))
        }
    }
}

/// PKCS#1 v1.5 DigestInfo prefix for MD5 (the `md-5` crate has no
/// AssociatedOid for `Pkcs1v15Sign::new`).
fn md5_digest_info(data: &[u8]) -> Vec<u8> {
    let mut out = vec![
        0x30, 0x20, 0x30, 0x0c, 0x06, 0x08, 0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x02, 0x05,
        0x05, 0x00, 0x04, 0x10,
    ];
    out.extend_from_slice(&Md5::digest(data));
    out
}

fn rsa_raw_public(
    key: &rsa::RsaPublicKey,
    data: &[u8],
    size: usize,
) -> Result<Vec<u8>, rsa::Error> {
    use rsa::traits::PublicKeyParts;
    let m = rsa::BigUint::from_bytes_be(data);
    if m >= *key.n() {
        return Err(rsa::Error::MessageTooLong);
    }
    let c = m.modpow(key.e(), key.n());
    let bytes = c.to_bytes_be();
    let mut out = vec![0u8; size.saturating_sub(bytes.len())];
    out.extend_from_slice(&bytes);
    Ok(out)
}

fn rsa_raw_private(
    key: &rsa::RsaPrivateKey,
    data: &[u8],
    size: usize,
) -> Result<Vec<u8>, rsa::Error> {
    use rsa::traits::{PrivateKeyParts, PublicKeyParts};
    let m = rsa::BigUint::from_bytes_be(data);
    if m >= *key.n() {
        return Err(rsa::Error::MessageTooLong);
    }
    let c = m.modpow(key.d(), key.n());
    let bytes = c.to_bytes_be();
    let mut out = vec![0u8; size.saturating_sub(bytes.len())];
    out.extend_from_slice(&bytes);
    Ok(out)
}

fn inflate_host(data: &[u8], kind: &str) -> Result<Vec<u8>, String> {
    use std::io::Read as _;
    let mut out = Vec::new();
    let limit = (HTTP_MAX_BYTES + 1) as u64;
    let read = |reader: &mut dyn std::io::Read, out: &mut Vec<u8>| -> Result<(), String> {
        reader
            .take(limit)
            .read_to_end(out)
            .map_err(|_| "解压失败".to_string())?;
        if out.len() > HTTP_MAX_BYTES {
            return Err(format!("内容超过 {} MB", HTTP_MAX_BYTES >> 20));
        }
        Ok(())
    };
    match kind {
        "gzip" => read(&mut flate2::read::GzDecoder::new(data), &mut out)?,
        "raw" => read(&mut flate2::read::DeflateDecoder::new(data), &mut out)?,
        _ => read(&mut flate2::read::ZlibDecoder::new(data), &mut out)?,
    }
    Ok(out)
}

// ---------------------------------------------------------------- host ABI

/// Native half of `shared/tvbox/HOST_ABI.md`, one per spider worker.
/// HTML documents live until the spider call returns (`end_call`).
struct HostState {
    site_key: String,
    proxy_port: u16,
    data_dir: PathBuf,
    http: Arc<HttpHost>,
    log: Option<LogSink>,
    docs: Vec<Doc>,
    nodes: Vec<NodeKey>,
    pdf_cache: Vec<(String, usize)>,
}

impl HostState {
    fn end_call(&mut self) {
        self.docs.clear();
        self.nodes.clear();
        self.pdf_cache.clear();
    }

    fn node_id(&mut self, key: NodeKey) -> i64 {
        if let Some(at) = self.nodes.iter().position(|k| *k == key) {
            return at as i64 + 1;
        }
        self.nodes.push(key);
        self.nodes.len() as i64
    }

    fn node_key(&self, id: i64) -> Option<NodeKey> {
        if id < 1 {
            return None;
        }
        self.nodes.get(id as usize - 1).copied()
    }

    fn load_doc(&mut self, html: &str) -> usize {
        self.docs.push(parse_doc(html));
        self.docs.len() - 1
    }

    fn pdf_doc(&mut self, html: &str) -> usize {
        if let Some((_, idx)) = self.pdf_cache.iter().find(|(key, _)| key == html) {
            return *idx;
        }
        let idx = self.load_doc(html);
        self.pdf_cache.push((html.to_string(), idx));
        if self.pdf_cache.len() > 6 {
            self.pdf_cache.remove(0);
        }
        idx
    }

    fn storage_path(&self, ns: &str) -> PathBuf {
        let ns = if ns.is_empty() { &self.site_key } else { ns };
        self.data_dir
            .join("tvbox")
            .join("js-local")
            .join(format!("{}.json", hex::encode(Md5::digest(ns.as_bytes()))))
    }

    fn storage_get(&self, ns: &str, key: &str) -> Option<String> {
        let text = std::fs::read_to_string(self.storage_path(ns)).ok()?;
        let map: HashMap<String, String> = serde_json::from_str(&text).ok()?;
        map.get(key).cloned()
    }

    fn storage_set(&self, ns: &str, key: &str, value: Option<&str>) {
        let path = self.storage_path(ns);
        let mut map: HashMap<String, String> = std::fs::read_to_string(&path)
            .ok()
            .and_then(|text| serde_json::from_str(&text).ok())
            .unwrap_or_default();
        match value {
            Some(v) => {
                map.insert(key.to_string(), v.to_string());
            }
            None => {
                map.remove(key);
            }
        }
        if let Some(parent) = path.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        if let Ok(text) = serde_json::to_string(&map) {
            let tmp = path.with_extension("tmp");
            if std::fs::write(&tmp, text).is_ok() && std::fs::rename(&tmp, &path).is_err() {
                let _ = std::fs::remove_file(&tmp);
            }
        }
    }

    /// `__tv(name, argsJson)` → `{"v":…}` / `{"e":"…"}` JSON text.
    fn call(&mut self, name: &str, args_json: &str) -> String {
        let args: Value = if args_json.trim().is_empty() {
            json!({})
        } else {
            serde_json::from_str(args_json).unwrap_or_else(|_| json!({}))
        };
        match self.dispatch(name, &args) {
            Ok(v) => json!({ "v": v }).to_string(),
            Err(e) => json!({ "e": e }).to_string(),
        }
    }

    fn dispatch(&mut self, name: &str, a: &Value) -> Result<Value, String> {
        let s = |k: &str| -> String {
            match a.get(k) {
                Some(Value::String(v)) => v.clone(),
                Some(Value::Null) | None => String::new(),
                Some(other) => other.to_string(),
            }
        };
        let bytes = |k: &str| -> Vec<u8> {
            let raw = s(k);
            if raw.is_empty() {
                Vec::new()
            } else {
                B64.decode(raw.trim()).unwrap_or_default()
            }
        };
        match name {
            "http" => self.http_call(a),
            "html.load" => {
                let idx = self.load_doc(&s("html"));
                let root = self.docs[idx].root;
                Ok(json!(self.node_id((idx, root))))
            }
            "html.select" => {
                let roots: Vec<NodeKey> = a
                    .get("ids")
                    .and_then(|v| v.as_array())
                    .map(|ids| {
                        ids.iter()
                            .filter_map(|id| id.as_i64())
                            .filter_map(|id| self.node_key(id))
                            .collect()
                    })
                    .unwrap_or_default();
                let found = select_nodes(&self.docs, &roots, &s("css"));
                let ids: Vec<i64> = found.into_iter().map(|key| self.node_id(key)).collect();
                Ok(json!(ids))
            }
            "html.text" => Ok(json!(self
                .node_key(a.get("id").and_then(|v| v.as_i64()).unwrap_or(0))
                .map(|k| self.docs[k.0].text(k.1))
                .unwrap_or_default())),
            "html.html" => Ok(json!(self
                .node_key(a.get("id").and_then(|v| v.as_i64()).unwrap_or(0))
                .map(|k| self.docs[k.0].inner(k.1))
                .unwrap_or_default())),
            "html.outer" => Ok(json!(self
                .node_key(a.get("id").and_then(|v| v.as_i64()).unwrap_or(0))
                .map(|k| self.docs[k.0].outer(k.1))
                .unwrap_or_default())),
            "html.attr" => Ok(match self
                .node_key(a.get("id").and_then(|v| v.as_i64()).unwrap_or(0))
                .and_then(|k| self.docs[k.0].attr(k.1, &s("k")))
            {
                Some(v) => json!(v),
                None => Value::Null,
            }),
            "html.rel" => {
                let found = self
                    .node_key(a.get("id").and_then(|v| v.as_i64()).unwrap_or(0))
                    .map(|k| rel_nodes(&self.docs, k, &s("op")))
                    .unwrap_or_default();
                let ids: Vec<i64> = found.into_iter().map(|key| self.node_id(key)).collect();
                Ok(json!(ids))
            }
            "html.xpath" => {
                let Some(key) = self.node_key(a.get("id").and_then(|v| v.as_i64()).unwrap_or(0))
                else {
                    return Ok(json!([]));
                };
                match xpath_query(&self.docs, key, &s("q")) {
                    XpathOut::Strings(values) => Ok(json!(values
                        .into_iter()
                        .map(|v| json!({ "s": v }))
                        .collect::<Vec<_>>())),
                    XpathOut::Nodes(keys) => {
                        let out: Vec<Value> = keys
                            .into_iter()
                            .map(|k| {
                                let id = self.node_id(k);
                                json!({ "n": id })
                            })
                            .collect();
                        Ok(json!(out))
                    }
                }
            }
            "pdfh" => {
                let idx = self.pdf_doc(&s("html"));
                Ok(json!(pdf_one(&mut self.docs, idx, &s("rule"), "")))
            }
            "pd" => {
                let idx = self.pdf_doc(&s("html"));
                Ok(json!(pdf_one(&mut self.docs, idx, &s("rule"), &s("base"))))
            }
            "pdfa" => {
                let idx = self.pdf_doc(&s("html"));
                Ok(json!(pdf_list(&mut self.docs, idx, &s("rule"))))
            }
            "pdfl" => {
                let idx = self.pdf_doc(&s("html"));
                Ok(json!(pdf_pairs(
                    &mut self.docs,
                    idx,
                    &s("rule"),
                    &s("list"),
                    &s("url"),
                    &s("base"),
                )))
            }
            "joinUrl" => Ok(json!(join_url(&s("base"), &s("ref")))),
            "local.get" => Ok(match self.storage_get(&s("ns"), &s("k")) {
                Some(v) => json!(v),
                None => Value::Null,
            }),
            "local.set" => {
                self.storage_set(&s("ns"), &s("k"), Some(&s("v")));
                Ok(Value::Null)
            }
            "local.delete" => {
                self.storage_set(&s("ns"), &s("k"), None);
                Ok(Value::Null)
            }
            "hash" => {
                let data = bytes("b64");
                let hashed = match a.get("hmacB64") {
                    Some(Value::String(_)) => {
                        let key = bytes("hmacB64");
                        let key = if key.is_empty() { vec![0u8] } else { key };
                        crate::crypto_host::hmac_bytes(&s("alg"), &key, &data)?
                    }
                    _ => crate::crypto_host::hash_bytes(&s("alg"), &data)?,
                };
                Ok(json!(hex::encode(hashed)))
            }
            "cipher" => {
                let iv = if s("ivB64").is_empty() {
                    None
                } else {
                    Some(bytes("ivB64"))
                };
                let out = cipher_host(
                    &s("alg"),
                    &s("mode"),
                    &s("pad"),
                    a.get("encrypt").and_then(|v| v.as_bool()).unwrap_or(false),
                    &bytes("keyB64"),
                    iv.as_deref(),
                    &bytes("dataB64"),
                )?;
                Ok(json!(B64.encode(out)))
            }
            "rsa" => rsa_host(
                &s("op"),
                &s("key"),
                a.get("public").and_then(|v| v.as_bool()).unwrap_or(false),
                &s("pad"),
                &s("hash"),
                &bytes("dataB64"),
                &bytes("sigB64"),
            ),
            "gbk" => {
                if s("op") == "encode" {
                    let text = s("s");
                    let (encoded, _, _) = encoding_rs::GB18030.encode(&text);
                    Ok(json!(B64.encode(encoded.as_ref())))
                } else {
                    Ok(json!(encoding_rs::GB18030
                        .decode(&bytes("b64"))
                        .0
                        .into_owned()))
                }
            }
            "inflate" => Ok(json!(B64.encode(inflate_host(&bytes("b64"), &s("kind"))?))),
            "json5" => parse_lenient_json(&s("s")),
            // Simplified/traditional conversion is identity off ICU
            // (Android parity for the non-ICU path).
            "s2t" | "t2s" => Ok(json!(s("s"))),
            "proxyUrl" => {
                let kind = s("kind");
                let kind = if kind.is_empty() { "js" } else { &kind };
                let site_key = s("siteKey");
                let site_key = if site_key.is_empty() {
                    self.site_key.clone()
                } else {
                    site_key
                };
                Ok(json!(format!(
                    "http://127.0.0.1:{}/proxy?do={}&siteKey={}",
                    self.proxy_port,
                    kind,
                    percent_encode(&site_key)
                )))
            }
            "log" => {
                if let Some(sink) = &self.log {
                    let msg: String = s("m").chars().take(500).collect();
                    if !msg.trim().is_empty() {
                        sink("js", "INFO", &msg);
                    }
                }
                Ok(Value::Null)
            }
            other => Err(format!("未知的宿主接口 {other}")),
        }
    }

    fn http_call(&mut self, a: &Value) -> Result<Value, String> {
        let s = |k: &str| -> String {
            match a.get(k) {
                Some(Value::String(v)) => v.clone(),
                Some(Value::Null) | None => String::new(),
                Some(other) => other.to_string(),
            }
        };
        let url = s("url");
        if is_local_url(&url) {
            let text = read_local_module(&url)?;
            return Ok(json!({
                "code": 200,
                "url": url,
                "headers": {},
                "body": if s("out") == "b64" { B64.encode(text.as_bytes()) } else { text },
            }));
        }
        let mut headers: Vec<(String, String)> = Vec::new();
        if let Some(Value::Object(map)) = a.get("headers") {
            for (k, v) in map {
                let value = match v {
                    Value::String(text) => text.clone(),
                    Value::Array(items) => items
                        .iter()
                        .filter_map(|item| item.as_str())
                        .collect::<Vec<_>>()
                        .join("; "),
                    other => other.to_string(),
                };
                headers.push((k.clone(), value));
            }
        }
        let body = if !s("bodyB64").is_empty() {
            Some(B64.decode(s("bodyB64").trim()).unwrap_or_default())
        } else if a.get("body").is_some_and(|v| !v.is_null()) {
            Some(s("body").into_bytes())
        } else {
            None
        };
        let timeout_ms = a
            .get("timeout")
            .and_then(|v| v.as_i64())
            .filter(|t| *t > 0)
            .unwrap_or(10_000)
            .clamp(1_000, 60_000) as u64;
        let redirect = a.get("redirect").and_then(|v| v.as_bool()).unwrap_or(true);
        let verify = a.get("verify").and_then(|v| v.as_bool()).unwrap_or(true);
        let method = s("method");
        let reply = self.http.execute(
            &url,
            if method.is_empty() { "GET" } else { &method },
            &headers,
            body,
            Duration::from_millis(timeout_ms),
            redirect,
            verify,
            HTTP_MAX_BYTES,
        )?;
        let mut header_map = serde_json::Map::new();
        for (k, values) in &reply.headers {
            header_map.insert(k.clone(), json!(values));
        }
        let charset = s("charset");
        let body_text = if s("out") == "b64" {
            B64.encode(&reply.body)
        } else {
            decode_text(
                &reply.body,
                reply.header("content-type"),
                if charset.is_empty() {
                    None
                } else {
                    Some(charset.as_str())
                },
            )
        };
        Ok(json!({
            "code": reply.code,
            "url": reply.url,
            "headers": header_map,
            "body": body_text,
        }))
    }
}

// ---------------------------------------------------------------- worker

struct ModuleResolver {
    entry: String,
}

impl Resolver for ModuleResolver {
    fn resolve<'js>(&mut self, _ctx: &Ctx<'js>, base: &str, name: &str) -> rquickjs::Result<String> {
        Ok(normalize_module(&self.entry, base, name))
    }
}

/// Android `JsModules.normalize`: `assets://js/lib/…`, bare library
/// names, http(s)/local as-is, relative against the importing module.
fn normalize_module(entry: &str, base: &str, name: &str) -> String {
    if name == ENTRY_NAME || name.starts_with(LIB_PREFIX) {
        return name.to_string();
    }
    if let Some(rest) = name.strip_prefix("assets://") {
        return format!("{LIB_PREFIX}{}", rest.rsplit('/').next().unwrap_or(rest));
    }
    if is_http_url(name) || is_local_url(name) {
        return name.to_string();
    }
    if !name.starts_with('.') && !name.starts_with('/') && bundled_lib(name).is_some() {
        return format!("{LIB_PREFIX}{name}");
    }
    if base.starts_with(LIB_PREFIX) {
        return format!(
            "{LIB_PREFIX}{}",
            name.strip_prefix("./")
                .unwrap_or(name)
                .strip_prefix('/')
                .unwrap_or(name.strip_prefix("./").unwrap_or(name))
        );
    }
    join_url(if base.is_empty() || base == ENTRY_NAME { entry } else { base }, name)
}

struct ModuleLoader {
    entry: String,
    cache: Arc<ModuleCache>,
    http: Arc<HttpHost>,
    failure: Arc<Mutex<Option<String>>>,
}

impl Loader for ModuleLoader {
    fn load<'js>(
        &mut self,
        ctx: &Ctx<'js>,
        name: &str,
    ) -> rquickjs::Result<Module<'js, rquickjs::module::Declared>> {
        match self.load_source(name) {
            Ok(source) => Module::declare(ctx.clone(), name, source),
            Err(message) => {
                *self.failure.lock() = Some(message.clone());
                Err(rquickjs::Error::new_loading_message(name, message))
            }
        }
    }
}

impl ModuleLoader {
    fn load_source(&self, name: &str) -> Result<String, String> {
        if let Some(lib) = name.strip_prefix(LIB_PREFIX) {
            return bundled_lib(lib)
                .map(|s| s.to_string())
                .ok_or_else(|| format!("内置脚本库里没有 {lib}"));
        }
        let text = match self.cache.load(&self.http, name) {
            Ok(text) => text,
            Err(e) => {
                // A repository that forgot one of the well-known
                // helper files still works with the bundled one.
                let file = percent_decode(&file_name_of(name));
                match bundled_lib(&file) {
                    Some(lib) => lib.to_string(),
                    None => {
                        return Err(format!(
                            "无法下载脚本 {}：{}",
                            file_name_of(name),
                            host_error_message(&e)
                        ))
                    }
                }
            }
        };
        if text.starts_with("//bb") {
            return Err(format!(
                "{} 是 QuickJS 字节码（//bb），本机引擎无法加载",
                file_name_of(name)
            ));
        }
        Ok(if name == self.entry {
            rewrite_spider_id(&text)
        } else {
            text
        })
    }
}

/// Entry modules may assign a bare `__JS_SPIDER__`; the bootstrap
/// reads it from `globalThis` (Android loader parity).
fn rewrite_spider_id(source: &str) -> String {
    let mut out = String::with_capacity(source.len());
    let mut rest = source;
    loop {
        let Some(at) = rest.find("__JS_SPIDER__") else {
            out.push_str(rest);
            break;
        };
        let before = &rest[..at];
        let prev_ok = before
            .chars()
            .last()
            .is_none_or(|c| !(c.is_ascii_alphanumeric() || c == '_' || c == '$' || c == '.'));
        let global_prefix = before.ends_with("globalThis.");
        if prev_ok || global_prefix {
            if global_prefix {
                out.push_str(&before[..before.len() - "globalThis.".len()]);
            } else {
                out.push_str(before);
            }
            out.push_str("globalThis.__JS_SPIDER__");
        } else {
            out.push_str(before);
            out.push_str("__JS_SPIDER__");
        }
        rest = &rest[at + "__JS_SPIDER__".len()..];
    }
    out
}

struct Job {
    method: String,
    args: Value,
    reply: Sender<Result<String, String>>,
}

enum WorkerMsg {
    Call(Job),
    Shutdown,
}

struct Worker {
    tx: Sender<WorkerMsg>,
    fingerprint: String,
    id: u64,
}

static NEXT_WORKER_ID: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);

/// One spider context on its own thread (QuickJS contexts are
/// thread-confined), driven through the bootstrap's
/// `__idj.start/poll` protocol exactly like Android's `JsSpider`.
struct Spider {
    runtime: Runtime,
    ctx: Context,
    host: Arc<Mutex<HostState>>,
    deadline_ms: Arc<AtomicI64>,
}

fn js_error_text(ctx: &Ctx<'_>, err: &rquickjs::Error) -> String {
    let exc = ctx.catch();
    if let Some(obj) = exc.as_object() {
        if let Ok(message) = obj.get::<_, String>("message") {
            if !message.is_empty() {
                return message;
            }
        }
    }
    if let Some(text) = exc.as_string().and_then(|s| s.to_string().ok()) {
        if !text.is_empty() {
            return text;
        }
    }
    err.to_string()
}

impl Spider {
    fn eval_string(&self, code: &str) -> Result<String, String> {
        self.ctx.with(|ctx| {
            let value: rquickjs::Value = ctx
                .eval(code)
                .map_err(|e| js_error_text(&ctx, &e))?;
            Ok(match value.as_string().and_then(|s| s.to_string().ok()) {
                Some(text) => text,
                None => String::new(),
            })
        })
    }

    fn drain_jobs(&self) {
        while self.runtime.is_job_pending() {
            if self.runtime.execute_pending_job().is_err() {
                break;
            }
        }
    }

    fn run(&mut self, method: &str, args: &Value) -> Result<String, String> {
        let deadline = Instant::now() + CALL_TIMEOUT;
        self.deadline_ms.store(
            chrono::Utc::now().timestamp_millis() + CALL_TIMEOUT.as_millis() as i64,
            Ordering::SeqCst,
        );
        let result = self.run_inner(method, args, deadline);
        self.deadline_ms.store(0, Ordering::SeqCst);
        self.host.lock().end_call();
        result
    }

    fn run_inner(&mut self, method: &str, args: &Value, deadline: Instant) -> Result<String, String> {
        let args_json = serde_json::to_string(args).unwrap_or_else(|_| "[]".to_string());
        let start = format!(
            "__idj.start({}, {})",
            serde_json::to_string(method).unwrap_or_else(|_| "\"\"".to_string()),
            serde_json::to_string(&args_json).unwrap_or_else(|_| "\"[]\"".to_string())
        );
        self.eval_string(&start)?;
        loop {
            self.drain_jobs();
            let poll = self.eval_string("__idj.poll()")?;
            let state: Value = serde_json::from_str(&poll).unwrap_or_else(|_| json!({}));
            if state.get("done").and_then(|v| v.as_bool()) == Some(true) {
                if let Some(error) = state.get("e") {
                    let message = error.as_str().unwrap_or("脚本出错");
                    return Err(host_error_message(if message.is_empty() {
                        "脚本出错"
                    } else {
                        message
                    }));
                }
                return Ok(state
                    .get("v")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string());
            }
            if Instant::now() >= deadline {
                return Err(format!(
                    "JS 站点调用超时（{} 秒），已终止该站点运行时",
                    CALL_TIMEOUT.as_secs()
                ));
            }
            let wait = state.get("wait").and_then(|v| v.as_i64()).unwrap_or(0);
            if wait > 0 {
                std::thread::sleep(Duration::from_millis(wait.min(100) as u64));
            }
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn spawn_worker(
    site: MacCmsSite,
    data_dir: PathBuf,
    proxy_port: u16,
    log: Option<LogSink>,
    http: Arc<HttpHost>,
    cache: Arc<ModuleCache>,
    fingerprint: String,
) -> Result<Worker, String> {
    let (tx, rx) = channel::<WorkerMsg>();
    let (init_tx, init_rx) = channel::<Result<(), String>>();
    let builder = std::thread::Builder::new()
        .name("idj-js-spider".to_string())
        .stack_size(16 * 1024 * 1024);
    builder
        .spawn(move || {
            let spider = match init_spider(&site, &data_dir, proxy_port, log, http, cache) {
                Ok(mut spider) => {
                    let init_args = json!([site.ext, site.key, 3]);
                    match spider.run("init", &init_args) {
                        Ok(_) => {
                            let _ = init_tx.send(Ok(()));
                            spider
                        }
                        Err(e) => {
                            let _ = init_tx.send(Err(e));
                            return;
                        }
                    }
                }
                Err(e) => {
                    let _ = init_tx.send(Err(e));
                    return;
                }
            };
            let mut spider = spider;
            while let Ok(msg) = rx.recv() {
                match msg {
                    WorkerMsg::Shutdown => {
                        let _ = spider.run("destroy", &json!([]));
                        break;
                    }
                    WorkerMsg::Call(job) => {
                        let result = spider.run(&job.method, &job.args);
                        let _ = job.reply.send(result);
                    }
                }
            }
        })
        .map_err(|e| format!("JS 运行时线程启动失败：{e}"))?;
    match init_rx.recv_timeout(CALL_TIMEOUT + Duration::from_secs(30)) {
        Ok(Ok(())) => Ok(Worker {
            tx,
            fingerprint,
            id: NEXT_WORKER_ID.fetch_add(1, Ordering::SeqCst),
        }),
        Ok(Err(e)) => Err(e),
        Err(_) => Err("JS 站点初始化超时".to_string()),
    }
}

fn init_spider(
    site: &MacCmsSite,
    data_dir: &Path,
    proxy_port: u16,
    log: Option<LogSink>,
    http: Arc<HttpHost>,
    cache: Arc<ModuleCache>,
) -> Result<Spider, String> {
    let host = Arc::new(Mutex::new(HostState {
        site_key: site.key.clone(),
        proxy_port,
        data_dir: data_dir.to_path_buf(),
        http: http.clone(),
        log,
        docs: Vec::new(),
        nodes: Vec::new(),
        pdf_cache: Vec::new(),
    }));
    let runtime = Runtime::new().map_err(|e| format!("JS 引擎初始化失败：{e}"))?;
    runtime.set_memory_limit(128 * 1024 * 1024);
    runtime.set_max_stack_size(4 * 1024 * 1024);
    let deadline_ms = Arc::new(AtomicI64::new(0));
    let interrupt_deadline = deadline_ms.clone();
    runtime.set_interrupt_handler(Some(Box::new(move || {
        let deadline = interrupt_deadline.load(Ordering::SeqCst);
        deadline > 0 && chrono::Utc::now().timestamp_millis() > deadline
    })));
    let failure = Arc::new(Mutex::new(None));
    runtime.set_loader(
        ModuleResolver {
            entry: site.api.clone(),
        },
        ModuleLoader {
            entry: site.api.clone(),
            cache,
            http,
            failure: failure.clone(),
        },
    );
    let ctx = Context::full(&runtime).map_err(|e| format!("JS 引擎初始化失败：{e}"))?;
    let spider = Spider {
        runtime,
        ctx,
        host: host.clone(),
        deadline_ms,
    };
    spider.deadline_ms.store(
        chrono::Utc::now().timestamp_millis() + CALL_TIMEOUT.as_millis() as i64,
        Ordering::SeqCst,
    );
    let setup = spider.ctx.with(|ctx| -> Result<(), String> {
        let host_fn = {
            let host = host.clone();
            Function::new(ctx.clone(), move |name: String, args_json: String| -> String {
                host.lock().call(&name, &args_json)
            })
            .map_err(|e| js_error_text(&ctx, &e))?
        };
        ctx.globals()
            .set("__tv", host_fn)
            .map_err(|e| js_error_text(&ctx, &e))?;
        let _: rquickjs::Value = ctx
            .eval(BOOTSTRAP)
            .map_err(|e| format!("JS 引导脚本失败：{}", js_error_text(&ctx, &e)))?;
        let storage_snippet = format!(
            r#"
            if (typeof globalThis.localStorage === 'undefined') {{
              var __lsNs = {};
              var __lsKeys = function () {{
                try {{ return JSON.parse(local.get(__lsNs, '__ls_keys') || '[]'); }} catch (e) {{ return []; }}
              }};
              var __lsSaveKeys = function (keys) {{ local.set(__lsNs, '__ls_keys', JSON.stringify(keys)); }};
              globalThis.localStorage = {{
                getItem: function (k) {{ var v = local.get(__lsNs, String(k)); return v === '' || v === undefined ? null : v; }},
                setItem: function (k, v) {{
                  k = String(k);
                  var keys = __lsKeys();
                  if (keys.indexOf(k) < 0) {{ keys.push(k); __lsSaveKeys(keys); }}
                  local.set(__lsNs, k, String(v));
                }},
                removeItem: function (k) {{
                  k = String(k);
                  __lsSaveKeys(__lsKeys().filter(function (x) {{ return x !== k; }}));
                  local.delete(__lsNs, k);
                }},
                clear: function () {{
                  __lsKeys().forEach(function (k) {{ local.delete(__lsNs, k); }});
                  __lsSaveKeys([]);
                }},
                key: function (i) {{ var keys = __lsKeys(); return i >= 0 && i < keys.length ? keys[i] : null; }},
                get length() {{ return __lsKeys().length; }},
              }};
            }}
            if (typeof globalThis.sessionStorage === 'undefined') {{
              var __ss = {{}};
              globalThis.sessionStorage = {{
                getItem: function (k) {{ return Object.prototype.hasOwnProperty.call(__ss, k) ? __ss[k] : null; }},
                setItem: function (k, v) {{ __ss[String(k)] = String(v); }},
                removeItem: function (k) {{ delete __ss[String(k)]; }},
                clear: function () {{ __ss = {{}}; }},
                key: function (i) {{ var keys = Object.keys(__ss); return i >= 0 && i < keys.length ? keys[i] : null; }},
                get length() {{ return Object.keys(__ss).length; }},
              }};
            }}
            "#,
            serde_json::to_string(&site.key).unwrap_or_else(|_| "\"\"".to_string())
        );
        let _: rquickjs::Value = ctx
            .eval(storage_snippet.as_str())
            .map_err(|e| js_error_text(&ctx, &e))?;
        Ok(())
    });
    if let Err(e) = setup {
        spider.deadline_ms.store(0, Ordering::SeqCst);
        return Err(host_error_message(&e));
    }
    // Load the entry module (Android `JsSpider.init`): static import
    // first, dynamic-import retry so a module body throw is reported.
    let api_json = serde_json::to_string(&site.api).unwrap_or_else(|_| "\"\"".to_string());
    let import_code = format!("import * as m from {api_json}; __idj.attach(m);");
    let import_result = spider.ctx.with(|ctx| {
        Module::evaluate(ctx.clone(), ENTRY_NAME, import_code.as_str())
            .map(|_| ())
            .map_err(|e| js_error_text(&ctx, &e))
    });
    spider.drain_jobs();
    let mut status = spider
        .eval_string("__idj.status()")
        .unwrap_or_else(|_| "{}".to_string());
    let status_value: Value = serde_json::from_str(&status).unwrap_or_else(|_| json!({}));
    if status_value.get("ok").and_then(|v| v.as_bool()) != Some(true)
        && status_value
            .get("e")
            .and_then(|v| v.as_str())
            .is_none_or(|e| e.is_empty())
    {
        let retry = format!(
            "import({api_json}).then(function (m) {{ __idj.attach(m); }}).catch(__idj.fail)"
        );
        let _ = spider.eval_string(&retry);
        spider.drain_jobs();
        status = spider
            .eval_string("__idj.status()")
            .unwrap_or_else(|_| "{}".to_string());
    }
    spider.deadline_ms.store(0, Ordering::SeqCst);
    spider.host.lock().end_call();
    let status_value: Value = serde_json::from_str(&status).unwrap_or_else(|_| json!({}));
    if status_value.get("ok").and_then(|v| v.as_bool()) != Some(true) {
        let reason = failure
            .lock()
            .clone()
            .or_else(|| {
                status_value
                    .get("e")
                    .and_then(|v| v.as_str())
                    .filter(|e| !e.is_empty())
                    .map(|e| e.to_string())
            })
            .or_else(|| import_result.err())
            .unwrap_or_else(|| "模块执行出错".to_string());
        return Err(format!(
            "脚本加载失败：{}",
            host_error_message(&reason)
        ));
    }
    Ok(spider)
}

// ---------------------------------------------------------------- runtime

#[derive(Default)]
struct WorkerPool {
    workers: HashMap<String, Worker>,
    /// Least-recently-used first.
    order: VecDeque<String>,
}

impl WorkerPool {
    fn touch(&mut self, key: &str) {
        self.order.retain(|k| k != key);
        self.order.push_back(key.to_string());
    }
}

pub struct JsRuntime {
    data_dir: PathBuf,
    proxy_port: u16,
    log: Option<LogSink>,
    http: Arc<HttpHost>,
    cache: Arc<ModuleCache>,
    pool: Mutex<WorkerPool>,
}

impl JsRuntime {
    pub fn new(
        data_dir: PathBuf,
        proxy_port: u16,
        log: Option<LogSink>,
        rt: tokio::runtime::Handle,
    ) -> Self {
        // Client construction only fails on TLS backend problems;
        // surface that as a per-call error instead of failing core
        // startup for users who never open a JS site.
        let http = HttpHost::new(rt.clone(), proxy_port).unwrap_or_else(|_| HttpHost {
            rt,
            client: reqwest::Client::new(),
            unverified: reqwest::Client::new(),
            proxy_port,
        });
        let cache = ModuleCache {
            dir: data_dir.join("tvbox").join("js"),
            cache_gen: ScriptCacheGen::new(),
        };
        Self {
            data_dir,
            proxy_port,
            log,
            http: Arc::new(http),
            cache: Arc::new(cache),
            pool: Mutex::new(WorkerPool::default()),
        }
    }

    /// Config refresh / re-import: cached modules count as stale and
    /// are refetched on next use, so a revised script takes effect
    /// instead of running the old copy for the rest of the window.
    pub fn invalidate_script_cache(&self) {
        self.cache.cache_gen.invalidate();
    }

    fn get_or_spawn(&self, site: &MacCmsSite, entry_mtime: u64) -> Result<(Sender<WorkerMsg>, u64), String> {
        // Entry mtime included: a refreshed engine must respawn the
        // worker, which loaded the old module graph. Proxy included
        // for the same reason (fixed in the clients at spawn).
        let fingerprint = format!(
            "{}|{}|{}|{}",
            site.api,
            site.ext,
            entry_mtime,
            crate::net_proxy::effective_proxy_url().unwrap_or_default()
        );
        let mut stale: Vec<Worker> = Vec::new();
        {
            let mut pool = self.pool.lock();
            if let Some(worker) = pool
                .workers
                .get(&site.key)
                .filter(|w| w.fingerprint == fingerprint)
            {
                let tx = (worker.tx.clone(), worker.id);
                pool.touch(&site.key);
                return Ok(tx);
            }
            if let Some(old) = pool.workers.remove(&site.key) {
                pool.order.retain(|k| k != &site.key);
                stale.push(old);
            }
        }
        for worker in stale {
            let _ = worker.tx.send(WorkerMsg::Shutdown);
        }
        // Spawn outside the pool lock: init runs spider code (rule
        // download, 预处理) and must not block other sites' calls.
        let spawned = spawn_worker(
            site.clone(),
            self.data_dir.clone(),
            self.proxy_port,
            self.log.clone(),
            self.http.clone(),
            self.cache.clone(),
            fingerprint.clone(),
        )?;
        let mut evicted: Vec<Worker> = Vec::new();
        let tx = {
            let mut pool = self.pool.lock();
            match pool
                .workers
                .get(&site.key)
                .filter(|w| w.fingerprint == fingerprint)
            {
                Some(worker) => {
                    let tx = (worker.tx.clone(), worker.id);
                    pool.touch(&site.key);
                    evicted.push(spawned);
                    tx
                }
                None => {
                    let tx = (spawned.tx.clone(), spawned.id);
                    if let Some(old) = pool.workers.insert(site.key.clone(), spawned) {
                        evicted.push(old);
                    }
                    pool.touch(&site.key);
                    tx
                }
            }
        };
        loop {
            let victim = {
                let mut pool = self.pool.lock();
                if pool.workers.len() <= MAX_WORKERS {
                    None
                } else {
                    match pool.order.iter().find(|k| *k != &site.key).cloned() {
                        Some(key) => {
                            pool.order.retain(|k| k != &key);
                            pool.workers.remove(&key)
                        }
                        None => None,
                    }
                }
            };
            match victim {
                Some(worker) => evicted.push(worker),
                None => break,
            }
        }
        for worker in evicted {
            let _ = worker.tx.send(WorkerMsg::Shutdown);
        }
        Ok(tx)
    }

    fn forget(&self, key: &str, worker_id: u64) {
        let mut pool = self.pool.lock();
        if pool.workers.get(key).is_some_and(|w| w.id == worker_id) {
            if let Some(worker) = pool.workers.remove(key) {
                let _ = worker.tx.send(WorkerMsg::Shutdown);
            }
            pool.order.retain(|k| k != key);
        }
    }

    fn call_blocking(&self, site: &MacCmsSite, method: &str, args: &Value) -> Result<String, String> {
        if !is_js_address(&site.api) {
            return Err(MISSING_SCRIPT.to_string());
        }
        if site.api.trim().to_ascii_lowercase().starts_with("clan://") {
            return Err(
                "clan:// 本地 JS 脚本地址桌面端暂不支持，请改用文件路径或 http(s) 地址"
                    .to_string(),
            );
        }
        let entry_mtime = self.cache.ensure_entry(&self.http, &site.api)?;
        let mut last_died = String::new();
        for attempt in 0..2 {
            let (tx, worker_id) = self.get_or_spawn(site, entry_mtime)?;
            let (reply_tx, reply_rx) = channel::<Result<String, String>>();
            let sent = tx.send(WorkerMsg::Call(Job {
                method: method.to_string(),
                args: args.clone(),
                reply: reply_tx,
            }));
            if sent.is_err() {
                last_died = "JS 运行时已退出".to_string();
                self.forget(&site.key, worker_id);
                if attempt == 1 {
                    break;
                }
                continue;
            }
            match reply_rx.recv_timeout(CALL_TIMEOUT + Duration::from_secs(30)) {
                Ok(Ok(text)) => return Ok(text),
                Ok(Err(e)) => {
                    if e.contains("超时") {
                        self.forget(&site.key, worker_id);
                    }
                    return Err(e);
                }
                Err(_) => {
                    // Worker died or is wedged past the call deadline:
                    // discard it and retry once on a fresh context.
                    last_died = "JS 运行时已退出".to_string();
                    self.forget(&site.key, worker_id);
                    if attempt == 1 {
                        break;
                    }
                }
            }
        }
        Err(if last_died.is_empty() {
            "JS 运行时已退出".to_string()
        } else {
            last_died
        })
    }

    async fn call_string(
        self: &Arc<Self>,
        site: &MacCmsSite,
        method: &str,
        args: Value,
    ) -> Result<String, String> {
        let runtime = self.clone();
        let site = site.clone();
        let method = method.to_string();
        tokio::task::spawn_blocking(move || runtime.call_blocking(&site, &method, &args))
            .await
            .map_err(|e| format!("JS 调用任务失败：{e}"))?
    }

    /// `proxyLocal`: forwards `/proxy?do=js&siteKey=…` to the site's worker.
    pub async fn proxy(
        self: &Arc<Self>,
        site: &MacCmsSite,
        params: HashMap<String, String>,
    ) -> Result<JarProxyReply, String> {
        let text = self
            .call_string(site, "proxyLocal", json!([params]))
            .await?;
        if text.trim().is_empty() {
            return Ok(JarProxyReply {
                code: 404,
                content_type: "text/plain; charset=utf-8".to_string(),
                body: Vec::new(),
                headers: Vec::new(),
            });
        }
        let v = parse_spider_json(&text);
        let code = match v.get("code") {
            Some(Value::Number(n)) => n.as_u64().unwrap_or(200) as u16,
            Some(Value::String(s)) => s.trim().parse::<u16>().unwrap_or(200),
            _ => 200,
        };
        let content_type = v
            .get("type")
            .and_then(|x| x.as_str())
            .unwrap_or("application/octet-stream")
            .to_string();
        let body = match v.get("b64").and_then(|x| x.as_str()) {
            Some(b64) if !b64.is_empty() => B64
                .decode(b64.trim())
                .map_err(|_| "JS 代理返回的数据无效".to_string())?,
            _ => Vec::new(),
        };
        let mut headers = Vec::new();
        if let Some(Value::Object(map)) = v.get("headers") {
            for (k, val) in map {
                if let Some(s) = val.as_str() {
                    headers.push((k.clone(), s.to_string()));
                }
            }
        }
        Ok(JarProxyReply {
            code,
            content_type,
            body,
            headers,
        })
    }

    // ------------------------------------------------------------ site calls

    fn rewrite_cover(&self, site: &MacCmsSite, cover: &str) -> String {
        rewrite_local_proxy_url(cover, self.proxy_port, &site.key)
    }

    pub async fn home(self: &Arc<Self>, site: &MacCmsSite) -> Result<HomeResult, String> {
        let home_raw = self.call_string(site, "homeContent", json!([true])).await;
        let video_raw = self.call_string(site, "homeVideoContent", json!([])).await;
        if let (Err(e), Err(_)) = (&home_raw, &video_raw) {
            return Err(e.clone());
        }
        let home = home_raw
            .as_deref()
            .map(parse_spider_json)
            .unwrap_or_else(|_| json!({}));
        let mut categories = vec![CategoryDef {
            id: "__latest__".to_string(),
            name: "推荐".to_string(),
            is_rank: false,
            group: None,
            is_home: true,
        }];
        categories.extend(t4_categories(&home));
        let mut items = extract_maccms_items(&home, &site.key);
        if let Ok(video) = &video_raw {
            let video_items = extract_maccms_items(&parse_spider_json(video), &site.key);
            if !video_items.is_empty() {
                items = video_items;
            }
        }
        for it in &mut items {
            it.cover = self.rewrite_cover(site, &it.cover);
        }
        if categories.len() <= 1 && items.is_empty() {
            return Err(
                "站点没有返回分类和内容，可刷新配置后重试，或换一个站点".to_string(),
            );
        }
        Ok(HomeResult { categories, items })
    }

    pub async fn category(
        self: &Arc<Self>,
        site: &MacCmsSite,
        type_id: &str,
        page: i32,
    ) -> Result<PageResult, String> {
        if type_id.is_empty() || type_id == "__latest__" {
            let home = self.home(site).await?;
            return Ok(PageResult {
                has_more: false,
                items: if page > 1 { Vec::new() } else { home.items },
                page,
                next_offset: None,
                session_id: None,
                next_cursor: None,
            });
        }
        // Category filters (extend) are not wired up on desktop yet,
        // same as the JAR/Python paths; `filter: true` matches Android.
        let text = self
            .call_string(
                site,
                "categoryContent",
                json!([type_id, page.to_string(), true, {}]),
            )
            .await?;
        let resp = parse_spider_json(&text);
        let mut items = extract_maccms_items(&resp, &site.key);
        for it in &mut items {
            it.cover = self.rewrite_cover(site, &it.cover);
        }
        let pagecount = parse_pagecount(&resp);
        if items.is_empty() && page <= 1 {
            return Err("该分类下没有内容，可刷新配置后重试，或换一个分类".to_string());
        }
        Ok(PageResult {
            has_more: !items.is_empty() && page < pagecount,
            items,
            page,
            next_offset: None,
            session_id: None,
            next_cursor: None,
        })
    }

    pub async fn search(
        self: &Arc<Self>,
        site: &MacCmsSite,
        keyword: &str,
        page: i32,
    ) -> Result<PageResult, String> {
        let text = self
            .call_string(
                site,
                "searchContent",
                json!([keyword, false, page.to_string()]),
            )
            .await?;
        let resp = parse_spider_json(&text);
        let mut items = extract_maccms_items(&resp, &site.key);
        for it in &mut items {
            it.cover = self.rewrite_cover(site, &it.cover);
        }
        let pagecount = parse_pagecount(&resp);
        Ok(PageResult {
            has_more: !items.is_empty() && page < pagecount,
            items,
            page,
            next_offset: None,
            session_id: None,
            next_cursor: None,
        })
    }

    pub async fn detail(
        self: &Arc<Self>,
        site: &MacCmsSite,
        vod_id: &str,
    ) -> Result<MediaDetail, String> {
        let text = self
            .call_string(site, "detailContent", json!([[vod_id]]))
            .await?;
        let resp = parse_spider_json(&text);
        let first = resp
            .get("list")
            .and_then(|v| v.as_array())
            .and_then(|a| a.first())
            .ok_or_else(|| "未找到该剧集详情".to_string())?;
        // Episode ids are opaque spider tokens resolved via playerContent.
        let mut detail = detail_from_vod(site, vod_id, first, true);
        detail.cover = self.rewrite_cover(site, &detail.cover);
        Ok(detail)
    }

    /// `playerContent`: (stream url, headers) — direct links plus the
    /// spider's request headers, routed through the existing local
    /// proxy by the caller exactly like JAR/Python streams.
    /// `parse: 1` with a non-direct page URL is an explicit error,
    /// while local `/proxy` addresses count as direct.
    pub async fn play(
        self: &Arc<Self>,
        site: &MacCmsSite,
        flag: &str,
        episode_id: &str,
    ) -> Result<(String, HashMap<String, String>), String> {
        let text = self
            .call_string(site, "playerContent", json!([flag, episode_id, []]))
            .await?;
        let resp = parse_spider_json(&text);
        let raw_url = match resp.get("url") {
            Some(Value::String(s)) => s.trim().to_string(),
            Some(Value::Array(arr)) => arr
                .iter()
                .filter_map(|v| v.as_str())
                .map(|s| s.trim().to_string())
                .find(|s| {
                    let l = s.to_ascii_lowercase();
                    l.starts_with("http://")
                        || l.starts_with("https://")
                        || l.starts_with("proxy://")
                })
                .unwrap_or_default(),
            _ => String::new(),
        };
        if raw_url.is_empty() {
            return Err("JS 站点未返回播放地址".to_string());
        }
        let mut headers = HashMap::new();
        match resp.get("header") {
            Some(Value::Object(map)) => {
                for (k, v) in map {
                    if let Some(s) = v.as_str() {
                        headers.insert(k.clone(), s.to_string());
                    }
                }
            }
            Some(Value::String(s)) => {
                if let Ok(Value::Object(map)) = serde_json::from_str::<Value>(s) {
                    for (k, v) in map {
                        if let Some(vs) = v.as_str() {
                            headers.insert(k, vs.to_string());
                        }
                    }
                }
            }
            _ => {}
        }
        // `url|User-Agent=…&Referer=…` header suffix (TVBox stream form).
        let raw_url = split_stream_headers(&raw_url, &mut headers);
        let url = rewrite_local_proxy_url(&raw_url, self.proxy_port, &site.key);
        let needs_parse = matches!(resp.get("parse"), Some(Value::Number(n)) if n.as_i64() == Some(1))
            || resp.get("parse").and_then(|v| v.as_str()) == Some("1");
        let lower = url.to_ascii_lowercase();
        let direct = lower.contains(".m3u8")
            || lower.contains(".mp4")
            || lower.contains(".flv")
            || lower.contains(".mkv")
            || crate::jar_runtime::is_local_proxy_url(&url, self.proxy_port);
        if needs_parse && !direct {
            return Err(
                "该线路需要网页嗅探解析，桌面端暂不支持；可换一条线路或在安卓端播放".to_string(),
            );
        }
        Ok((url, headers))
    }
}

/// Splits a trailing `|Header=value&…` suffix off a play address into
/// `headers` (only when the suffix really looks like headers, so a
/// `|` inside a signed URL survives).
fn split_stream_headers(raw: &str, headers: &mut HashMap<String, String>) -> String {
    let mut bar = raw.find('|');
    while let Some(at) = bar {
        let suffix = &raw[at + 1..];
        let looks_like_headers = suffix.split('&').all(|pair| {
            pair.split_once('=').is_some_and(|(name, _)| {
                let name = name.trim().to_ascii_lowercase();
                matches!(
                    name.as_str(),
                    "user-agent" | "ua" | "referer" | "referrer" | "origin" | "cookie" | "host"
                        | "authorization"
                ) || name.starts_with("x-")
                    || name.starts_with("accept")
            })
        });
        if looks_like_headers {
            for pair in suffix.split('&') {
                if let Some((name, value)) = pair.split_once('=') {
                    let name = match name.trim().to_ascii_lowercase().as_str() {
                        "ua" | "useragent" | "user-agent" => "User-Agent".to_string(),
                        "referrer" | "referer" => "Referer".to_string(),
                        "origin" => "Origin".to_string(),
                        "cookie" => "Cookie".to_string(),
                        "host" => "Host".to_string(),
                        "authorization" => "Authorization".to_string(),
                        other => other.to_string(),
                    };
                    headers
                        .entry(name)
                        .or_insert_with(|| percent_decode(value.trim()));
                }
            }
            return raw[..at].trim().to_string();
        }
        bar = raw[at + 1..].find('|').map(|next| at + 1 + next);
    }
    raw.to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn site(kind: &str, api: &str, ext: &str) -> MacCmsSite {
        MacCmsSite {
            key: "站点".to_string(),
            name: "JS站".to_string(),
            api: api.to_string(),
            kind: kind.to_string(),
            ext: ext.to_string(),
            ..Default::default()
        }
    }

    #[test]
    fn js_address_shapes_and_proxy_rewrite() {
        assert!(is_js_site(&site("js", "https://x.example.com/drpy2.min.js", "")));
        assert!(is_js_site(&site("js", "https://x.example.com/get?f=drpy.js", "")));
        assert!(is_js_site(&site("js", "./lib/drpy.js", "")));
        assert!(!is_js_site(&site("js", "csp_Drpy", "")));
        assert!(!is_js_site(&site("jar", "https://x.example.com/drpy.js", "")));
        assert_eq!(
            rewrite_local_proxy_url("proxy://do=js&url=x", 1234, "k 1"),
            "http://127.0.0.1:1234/proxy?do=js&url=x&siteKey=k%201"
        );
        assert_eq!(
            rewrite_local_proxy_url("http://127.0.0.1:9978/proxy?do=js&siteKey=k", 1234, "k"),
            "http://127.0.0.1:1234/proxy?do=js&siteKey=k"
        );
        assert_eq!(join_url("https://h.example/a/b", "../c?d=1"), "https://h.example/c?d=1");
        assert_eq!(join_url("https://h.example/a/b.js", "./模板.js"), "https://h.example/a/模板.js");
        assert_eq!(join_url("https://h.example/a/b.js", "//o.example/x.js"), "https://o.example/x.js");
        assert_eq!(
            normalize_module("https://h.example/lib/drpy.js", ENTRY_NAME, "./模板.js"),
            "https://h.example/lib/模板.js"
        );
        assert_eq!(
            normalize_module("https://h.example/drpy.js", "assets://js/lib/cheerio.min.js", "./jinja.js"),
            "assets://js/lib/jinja.js"
        );
        assert_eq!(
            normalize_module("https://h.example/drpy.js", ENTRY_NAME, "pako.min.js"),
            "assets://js/lib/pako.min.js"
        );
        let msg = host_error_message("Error: https://secret.example.com/x.js?token=1 failed");
        assert!(!msg.contains("secret.example.com") && !msg.contains("token"));
    }

    #[test]
    fn cipher_matrix_round_trips() {
        for mode in ["cbc", "ecb", "cfb", "ofb", "ctr"] {
            let ct = cipher_host("aes", mode, "pkcs7", true, b"abcdefghabcdefgh", Some(b"1234567812345678"), "明文abc".as_bytes()).unwrap();
            let pt = cipher_host("aes", mode, "pkcs7", false, b"abcdefghabcdefgh", Some(b"1234567812345678"), &ct).unwrap();
            assert_eq!(pt, "明文abc".as_bytes(), "aes {mode}");
        }
        // Partial-block stream modes with no padding.
        let ct = cipher_host("aes", "cfb", "none", true, b"abcdefghabcdefgh", Some(b"1234567812345678"), b"short").unwrap();
        assert_eq!(ct.len(), 5);
        assert_eq!(
            cipher_host("aes", "cfb", "none", false, b"abcdefghabcdefgh", Some(b"1234567812345678"), &ct).unwrap(),
            b"short"
        );
        for (alg, key) in [("des", &b"k1k2k3k4"[..]), ("3des", &b"k1k2k3k4k5k6k7k8k9k0k1k2"[..])] {
            let ct = cipher_host(alg, "ecb", "pkcs7", true, key, None, b"d").unwrap();
            assert_eq!(cipher_host(alg, "ecb", "pkcs7", false, key, None, &ct).unwrap(), b"d", "{alg}");
        }
        // RC4 known vector: Key / Plaintext -> BBF316E8D940AF0AD3
        assert_eq!(hex::encode(rc4(b"Key", b"Plaintext")), "bbf316e8d940af0ad3");
        let ct = cipher_host("aes", "gcm", "none", true, b"abcdefghabcdefgh", Some(b"123456781234"), b"gcm-data").unwrap();
        assert_eq!(
            cipher_host("aes", "gcm", "none", false, b"abcdefghabcdefgh", Some(b"123456781234"), &ct).unwrap(),
            b"gcm-data"
        );
    }

    #[test]
    fn rsa_round_trip_and_sign() {
        use rsa::pkcs8::{EncodePrivateKey, EncodePublicKey};
        let mut rng = rand::thread_rng();
        let private = rsa::RsaPrivateKey::new(&mut rng, 1024).unwrap();
        let public = rsa::RsaPublicKey::from(&private);
        let pub_b64 = B64.encode(public.to_public_key_der().unwrap().as_bytes());
        let pri_b64 = B64.encode(private.to_pkcs8_der().unwrap().as_bytes());
        let ct = rsa_host("encrypt", &pub_b64, true, "pkcs1", "", "短".as_bytes(), &[]).unwrap();
        let ct_bytes = B64.decode(ct.as_str().unwrap()).unwrap();
        let pt = rsa_host("decrypt", &pri_b64, false, "pkcs1", "", &ct_bytes, &[]).unwrap();
        assert_eq!(
            String::from_utf8(B64.decode(pt.as_str().unwrap()).unwrap()).unwrap(),
            "短"
        );
        for hash in ["sha1", "sha256", "md5"] {
            let sig = rsa_host("sign", &pri_b64, false, "", hash, b"x", &[]).unwrap();
            let sig_bytes = B64.decode(sig.as_str().unwrap()).unwrap();
            let ok = rsa_host("verify", &pub_b64, true, "", hash, b"x", &sig_bytes).unwrap();
            assert_eq!(ok, json!(true), "{hash}");
            let bad = rsa_host("verify", &pub_b64, true, "", hash, b"y", &sig_bytes).unwrap();
            assert_eq!(bad, json!(false), "{hash}");
        }
    }

    #[test]
    fn selector_and_xpath_semantics() {
        let docs = vec![parse_doc(
            r#"<div class="list"><ul><li class="on"><a href="/v/1" title="甲">一</a></li><li><a href="/v/2">乙</a></li><li><a href="/v/3">丙</a></li></ul></div>"#,
        )];
        let root = vec![(0, docs[0].root)];
        assert_eq!(select_nodes(&docs, &root, "li").len(), 3);
        assert_eq!(select_nodes(&docs, &root, "li:eq(1) a").len(), 1);
        assert_eq!(docs[0].text(select_nodes(&docs, &root, "li:eq(-1) a")[0].1), "丙");
        assert_eq!(select_nodes(&docs, &root, "li:gt(0)").len(), 2);
        assert_eq!(select_nodes(&docs, &root, "a:contains(乙)").len(), 1);
        assert_eq!(select_nodes(&docs, &root, "li.on + li a").len(), 1);
        assert_eq!(docs[0].attr(select_nodes(&docs, &root, "li.on + li a")[0].1, "href").as_deref(), Some("/v/2"));
        match xpath_query(&docs, root[0], "//a/@href") {
            XpathOut::Strings(values) => assert_eq!(values, vec!["/v/1", "/v/2", "/v/3"]),
            _ => panic!("xpath strings expected"),
        }
        match xpath_query(&docs, root[0], "//li[2]/a/text()") {
            XpathOut::Strings(values) => assert_eq!(values, vec!["乙"]),
            _ => panic!("xpath text expected"),
        }
    }

    struct Fixture {
        dir: PathBuf,
        runtime: Arc<JsRuntime>,
        tokio: tokio::runtime::Runtime,
    }

    fn fixture(proxy_port: u16) -> Fixture {
        let dir = std::env::temp_dir().join(format!(
            "idj-js-test-{}-{}",
            std::process::id(),
            NEXT_WORKER_ID.fetch_add(1, Ordering::SeqCst)
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let tokio = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .unwrap();
        let runtime = Arc::new(JsRuntime::new(
            dir.clone(),
            proxy_port,
            None,
            tokio.handle().clone(),
        ));
        Fixture { dir, runtime, tokio }
    }

    fn file_url(path: &Path) -> String {
        let text = path.to_string_lossy().replace('\\', "/");
        if text.starts_with('/') {
            format!("file://{text}")
        } else {
            format!("file:///{text}")
        }
    }

    impl Fixture {
        fn spider(&self, source: &str, ext: &str) -> MacCmsSite {
            let path = self.dir.join("site.js");
            std::fs::write(&path, source).unwrap();
            site("js", &file_url(&path), ext)
        }
        fn call(&self, site: &MacCmsSite, method: &str, args: Value) -> Result<Value, String> {
            let text = self.tokio.block_on(self.runtime.call_string(site, method, args))?;
            Ok(parse_spider_json(&text))
        }
    }

    impl Drop for Fixture {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.dir);
        }
    }

    #[test]
    fn default_export_round_trip() {
        let fx = fixture(9978);
        let spider = fx.spider(
            r#"
            let cfg = {};
            export default {
              init: ext => { cfg = ext; local.set('r', 'k', 'v1'); localStorage.setItem('ls', 'lv'); },
              home: f => JSON.stringify({ class: [{ type_id: '1', type_name: cfg.name }], filter: f, saved: local.get('r', 'k'), def: local.get('r', 'none', 'd'), ls: localStorage.getItem('ls'), list: [{ vod_id: 'a1', vod_name: '片', vod_pic: 'proxy://do=js&x=1' }] }),
              homeVod: () => ({ list: [] }),
              category: (tid, pg, filter, ext) => ({ list: [{ vod_id: tid, vod_name: pg }], pagecount: 2 }),
              detail: id => ({ list: [{ vod_id: id, vod_name: '片', vod_play_from: '线路1', vod_play_url: '第1集$ep1' }] }),
              search: (k, quick, pg) => ({ list: [{ vod_id: 's1', vod_name: k }] }),
              play: (flag, id, flags) => ({ parse: 0, url: 'https://cdn.example.com/v.m3u8', header: { 'User-Agent': 'UA' } }),
              proxy: p => [206, 'video/mp2t', 'ab中', { 'X-A': p.a }],
            }
            "#,
            r#"{"name":"名称"}"#,
        );
        let home = fx.tokio.block_on(fx.runtime.home(&spider)).unwrap();
        assert_eq!(home.categories.len(), 2);
        assert_eq!(home.categories[1].name, "名称");
        assert_eq!(home.items.len(), 1);
        assert!(home.items[0].cover.contains("/proxy?do=js&x=1&siteKey="));
        let page = fx.tokio.block_on(fx.runtime.category(&spider, "1", 1)).unwrap();
        assert!(page.has_more);
        let detail = fx.tokio.block_on(fx.runtime.detail(&spider, "a1")).unwrap();
        assert_eq!(detail.lines[0].episodes[0].id, "ep1");
        let found = fx.tokio.block_on(fx.runtime.search(&spider, "测试", 1)).unwrap();
        assert_eq!(found.items[0].title, "测试");
        let (url, headers) = fx.tokio.block_on(fx.runtime.play(&spider, "线路1", "ep1")).unwrap();
        assert!(url.ends_with(".m3u8"));
        assert_eq!(headers.get("User-Agent").map(|s| s.as_str()), Some("UA"));
        let mut params = HashMap::new();
        params.insert("a".to_string(), "1".to_string());
        let reply = fx.tokio.block_on(fx.runtime.proxy(&spider, params)).unwrap();
        assert_eq!(reply.code, 206);
        assert_eq!(String::from_utf8_lossy(&reply.body), "ab中");
        assert_eq!(reply.headers[0].1, "1");
        // localStorage persisted through local.* on disk.
        let again = fx.call(&spider, "homeContent", json!([true])).unwrap();
        assert_eq!(again["ls"], json!("lv"));
        assert_eq!(again["saved"], json!("v1"));
    }

    #[test]
    fn drpy_toolbox() {
        let fx = fixture(9978);
        let spider = fx.spider(
            r#"
            import cheerio from 'assets://js/lib/cheerio.min.js';
            import 'assets://js/lib/crypto-js.js';
            import './json5.js';
            import 'pako.min.js';
            import { gbkTool } from 'assets://js/lib/gbk.js';
            import 模板 from 'assets://js/lib/模板.js';
            const html = `<div class="list"><ul><li class="on"><a href="/v/1" title="甲"><img data-original="/p/1.jpg"></a><span>备注<em>广告</em></span></li><li><a href="//o.example/2">乙</a></li><li><a href="http://x.example/3">丙</a></li></ul><div id="box" style="background:url('/b.png')">t</div></div>`;
            export function home() {
              return {
                a: pdfa(html, '.list&&li').length, t: pdfh(html, 'li:eq(1)&&a&&Text'), attr: pdfh(html, 'li&&a&&nope||title'), last: pdfh(html, 'li:eq(-1) a&&Text'),
                u: pd(html, 'li&&img&&data-original', 'https://h.example/x/'), u2: pd(html, 'li:eq(1)&&a&&href', 'https://h.example/x/'), ex: pdfh(html, 'li&&span--em&&Text'), style: pd(html, '#box&&style', 'https://h.example/'),
                inner: pdfh(html, '#box&&Html'), alt: pdfh(html, '.none&&Text||#box&&Text'), l: pdfl(html, '.list&&li', 'a&&Text', 'a&&href', 'https://h.example/'), gt: pdfa(html, 'li:gt(0)').length, join: joinUrl('https://h.example/a/b', '../c?d=1'),
                jp: cheerio.jp('$.data.list[*].name', { data: { list: [{ name: 'x' }, { name: 'y' }] } }),
                jinja: cheerio.jinja2("/list/{{fl.cateId or '1'}}{% if fl.area %}/{{fl.area}}{% else %}/all{% endif %}-{{ fl.year | default('2026') }}{% for x in [1,2] %}.{{x}}{% endfor %}", { fl: { area: 'cn' } }),
                j5: JSON5.parse("{a:'x',/*c*/b:[1,],}"), muban: Object.keys(模板.muban).length > 3 && 模板.getMubans().mxpro.一级.length > 0,
              };
            }
            export function search() {
              const aesKey = 'abcdefghabcdefgh', iv = '1234567812345678';
              const ct = aesX('AES/CBC/PKCS7', true, '明文', false, aesKey, iv, true);
              const same = CryptoJS.AES.encrypt('明文', CryptoJS.enc.Utf8.parse(aesKey), { iv: CryptoJS.enc.Utf8.parse(iv), mode: CryptoJS.mode.CBC, padding: CryptoJS.pad.Pkcs7 }).toString();
              const pass = CryptoJS.AES.decrypt(CryptoJS.AES.encrypt('pw', 'k').toString(), 'k').toString(CryptoJS.enc.Utf8);
              const g = gbkTool();
              return { ct, same, back: aesX('AES/CBC/PKCS7', false, ct, true, aesKey, iv, false), pass, md5: md5X('a'), gz: ungzip(gzip('压缩')), pako: pako.ungzip(pako.gzip('pk'), { to: 'string' }), gbk: g.encode('中 a'), ungbk: g.decode('%D6%D0'), des: desX('DESede/ECB/PKCS7', false, desX('DESede/ECB/PKCS7', true, 'd', false, 'k1k2k3k4k5k6k7k8k9k0k1k2', '', true), true, 'k1k2k3k4k5k6k7k8k9k0k1k2', '', false), proxy: getProxy(true) };
            }
            export function detail() {
              const $ = cheerio.load(html);
              const own = $('li').eq(0).find('span').clone().children().remove().end().text();
              return { own, kept: $('li').eq(0).find('span').text(), sib: $('li.on').next().find('a').attr('href'), up: $('img').closest('li').hasClass('on'), idx: $('li').last().index(), kids: $('ul').children('li').length, each: $('li a').toArray().map(e => e.attribs.href), html: $('#box').html(), not: $('li').not('.on').length, is: $('li').first().is('.on'), par: $('a').parent('li').length, all: $('li').slice(1).length, str: $('em') + '' };
            }
            "#,
            "",
        );
        let h = fx.call(&spider, "homeContent", json!([true])).unwrap();
        assert_eq!(h["a"], json!(3));
        assert_eq!(h["t"], json!("乙"));
        assert_eq!(h["attr"], json!("甲"));
        assert_eq!(h["last"], json!("丙"));
        assert_eq!(h["u"], json!("https://h.example/p/1.jpg"));
        assert_eq!(h["u2"], json!("https://o.example/2"));
        assert_eq!(h["ex"], json!("备注"));
        assert_eq!(h["style"], json!("https://h.example/b.png"));
        assert_eq!(h["inner"], json!("t"));
        assert_eq!(h["alt"], json!("t"));
        assert!(h["l"][0].as_str().unwrap().ends_with("$https://h.example/v/1"));
        assert_eq!(h["gt"], json!(2));
        assert_eq!(h["join"], json!("https://h.example/c?d=1"));
        assert_eq!(h["jp"], json!(["x", "y"]));
        assert_eq!(h["jinja"], json!("/list/1/cn-2026.1.2"));
        assert_eq!(h["j5"]["a"], json!("x"));
        assert_eq!(h["muban"], json!(true));
        let c = fx.call(&spider, "searchContent", json!(["", false, "1"])).unwrap();
        assert_eq!(c["ct"], c["same"]);
        assert_eq!(c["back"], json!("明文"));
        assert_eq!(c["pass"], json!("pw"));
        assert_eq!(c["md5"], json!("0cc175b9c0f1b6a831c399e269772661"));
        assert_eq!(c["gz"], json!("压缩"));
        assert_eq!(c["pako"], json!("pk"));
        assert_eq!(c["gbk"], json!("%D6%D0%20a"));
        assert_eq!(c["ungbk"], json!("中"));
        assert_eq!(c["des"], json!("d"));
        assert!(c["proxy"].as_str().unwrap().starts_with("http://127.0.0.1:9978/proxy?do=js&siteKey="));
        let d = fx.call(&spider, "detailContent", json!([["1"]])).unwrap();
        assert_eq!(d["own"], json!("备注"));
        assert_eq!(d["kept"], json!("备注广告"));
        assert_eq!(d["sib"], json!("//o.example/2"));
        assert_eq!(d["up"], json!(true));
        assert_eq!(d["idx"], json!(2));
        assert_eq!(d["kids"], json!(3));
        assert_eq!(d["each"], json!(["/v/1", "//o.example/2", "http://x.example/3"]));
        assert_eq!(d["html"], json!("t"));
        assert_eq!(d["not"], json!(2));
        assert_eq!(d["is"], json!(true));
        assert_eq!(d["par"], json!(3));
        assert_eq!(d["all"], json!(2));
        assert_eq!(d["str"], json!("<em>广告</em>"));
    }

    #[test]
    fn modules_resolve_and_failures_are_readable() {
        let fx = fixture(9978);
        std::fs::create_dir_all(fx.dir.join("lib")).unwrap();
        std::fs::write(fx.dir.join("lib/util.js"), "export const v = 'rel';").unwrap();
        let spider = fx.spider(
            "import { v } from './lib/util.js'; import m from './模板.js'; export default { home: () => ({ v, m: !!m.muban }) };",
            "",
        );
        let h = fx.call(&spider, "homeContent", json!([true])).unwrap();
        assert_eq!(h["v"], json!("rel"));
        assert_eq!(h["m"], json!(true));

        let fails = |source: &str| -> String {
            let fx2 = fixture(9978);
            let spider = fx2.spider(source, "");
            fx2.call(&spider, "homeContent", json!([true]))
                .err()
                .unwrap_or_default()
        };
        assert!(fails("//bb0123456").contains("字节码"));
        assert!(fails("import x from './missing.js'; export default {};").contains("missing.js"));
        assert!(fails("export const nothing = 1;").contains("没有导出"));
        assert!(fails("throw new Error('炸了')").contains("炸了"));
    }

    #[test]
    fn http_req_fetch_and_gbk() {
        use std::io::{Read as _, Write as _};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        std::thread::spawn(move || {
            for stream in listener.incoming() {
                let Ok(mut stream) = stream else { break };
                let mut buf = [0u8; 8192];
                let n = stream.read(&mut buf).unwrap_or(0);
                let request = String::from_utf8_lossy(&buf[..n]).into_owned();
                let (status, headers, body): (&str, String, Vec<u8>) =
                    if request.contains("/gbk") {
                        (
                            "200 OK",
                            "Content-Type: text/html; charset=gbk\r\n".to_string(),
                            vec![0xD6, 0xD0],
                        )
                    } else if request.contains("/redirect") {
                        ("302 Found", "Location: /page\r\n".to_string(), Vec::new())
                    } else if request.contains("/echo") {
                        let body = request.split("\r\n\r\n").nth(1).unwrap_or("").to_string();
                        (
                            "200 OK",
                            "Content-Type: application/json\r\nSet-Cookie: a=1\r\nSet-Cookie: b=2\r\n"
                                .to_string(),
                            body.into_bytes(),
                        )
                    } else {
                        (
                            "200 OK",
                            "Content-Type: text/html; charset=utf-8\r\n".to_string(),
                            "<html><body>page</body></html>".as_bytes().to_vec(),
                        )
                    };
                let response = format!(
                    "HTTP/1.1 {status}\r\n{headers}Content-Length: {}\r\nConnection: close\r\n\r\n",
                    body.len()
                );
                let _ = stream.write_all(response.as_bytes());
                let _ = stream.write_all(&body);
            }
        });
        // The fixture server doubles as the "own proxy port" so the
        // loopback guard lets spider requests through.
        let fx = fixture(port);
        let spider = fx.spider(
            &format!(
                r#"
                export async function home() {{
                  const page = req('http://127.0.0.1:{port}/redirect');
                  const gbk = req('http://127.0.0.1:{port}/gbk');
                  const echo = req('http://127.0.0.1:{port}/echo', {{ method: 'post', data: {{ a: 1 }} }});
                  const fetched = await (await fetch('http://127.0.0.1:{port}/page')).text();
                  const bad = req('http://127.0.0.1:1/nope', {{ timeout: 1000 }});
                  return {{ page: page.content.includes('page'), code: page.code, gbk: gbk.content, echo: echo.content, cookies: echo.headers['set-cookie'], fetched: fetched.includes('page'), badCode: bad.code }};
                }}
                "#
            ),
            "",
        );
        let h = fx.call(&spider, "homeContent", json!([true])).unwrap();
        assert_eq!(h["page"], json!(true));
        assert_eq!(h["code"], json!(200));
        assert_eq!(h["gbk"], json!("中"));
        assert_eq!(h["echo"], json!(r#"{"a":1}"#));
        assert_eq!(h["cookies"], json!(["a=1", "b=2"]));
        assert_eq!(h["fetched"], json!(true));
        assert_eq!(h["badCode"], json!(0));
    }
}
