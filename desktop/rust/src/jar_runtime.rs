//! TVBox JAR (`csp_*`) sites on desktop, via the bundled Java host
//! (`jarhost/`: `jre/bin/java`, `host.jar`, `lib/*.jar` beside the exe;
//! `IDJ_JARHOST_DIR` / `IDJ_JAVA` override for development).
//!
//! The host is a child process speaking one JSON object per line on
//! stdin/stdout: an `init` line (jar path, converted-cache path, sandbox
//! dir, local proxy port, site key/api/ext), then `call` lines for
//! home/homeVideo/category/detail/search/player/action/proxy, and
//! `shutdown`. One process is cached per site key (max 4, oldest evicted);
//! calls time out after 90s (process killed) and a dead process is
//! restarted once transparently.
//!
//! Spider JARs are downloaded only when a site is first used, verified
//! against the config md5 when present, and cached under
//! `data_dir/tvbox/jar/`; the sandbox handed to the host is
//! `data_dir/tvbox/jar-sandbox`. Subscription-derived URLs (the jar spec)
//! stay inside this module and error messages never echo them.

use crate::maccms_tvbox::{
    detail_from_vod, extract_maccms_items, parse_lenient_json, parse_pagecount, t4_categories,
};
use crate::models::{
    CategoryDef, EpisodeItem, HomeResult, MacCmsSite, MediaDetail, MediaItem, PageResult,
    PlayLine, PluginType,
};
use crate::plugin_runtime::LogSink;
use crate::script_cache::ScriptCacheGen;
use crate::security::is_blocked_private_host;
use base64::{engine::general_purpose::STANDARD as B64, Engine as _};
use futures_util::StreamExt;
use md5::{Digest as _, Md5};
use parking_lot::Mutex;
use serde_json::{json, Value};
use std::collections::{HashMap, VecDeque};
use std::io::{BufRead, BufReader, Read, Write};
use std::path::{Path, PathBuf};
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::mpsc::{channel, Receiver, RecvTimeoutError};
use std::sync::Arc;
use std::time::{Duration, Instant};
use url::Url;

const JAR_MAX_BYTES: usize = 48 * 1024 * 1024;
const CALL_TIMEOUT: Duration = Duration::from_secs(90);
const MAX_HOST_PROCS: usize = 4;
/// A cached JAR without a config md5 is refreshed at most daily
/// (Android `JarRuntime` FRESH_MS parity); a failed refresh keeps the cache.
const JAR_FRESH: Duration = Duration::from_secs(24 * 60 * 60);
const MISSING_RUNTIME: &str = "桌面端 JAR 运行时缺失（jarhost），请使用完整 Windows 包";
const MISSING_JAR: &str = "该站点缺少 JAR 地址，请刷新或重新导入配置";

// ---------------------------------------------------------------- jar spec

/// Parsed `spider` / site `jar` value: `[img+]url[;md5;hash-or-md5-url]`
/// (Android `SpiderRef.parse` parity).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct JarSpec {
    pub url: String,
    /// Lowercase hex md5, or an http(s) URL of a text file holding it.
    pub md5: String,
    /// `img+` prefix: the JAR bytes are base64-carried inside an image.
    pub image: bool,
}

pub fn parse_jar_spec(raw: &str) -> JarSpec {
    let t = raw.trim();
    let image = t.get(..4).is_some_and(|p| p.eq_ignore_ascii_case("img+"));
    let body = if image { &t[4..] } else { t };
    let (url, md5) = match body.split_once(";md5;") {
        Some((u, rest)) => {
            let sum = rest.split(';').next().unwrap_or("").trim();
            let md5 = if sum.get(..4).is_some_and(|p| p.eq_ignore_ascii_case("http")) {
                sum.to_string()
            } else {
                sum.to_ascii_lowercase()
            };
            (u.trim().to_string(), md5)
        }
        None => (body.trim().to_string(), String::new()),
    };
    JarSpec { url, md5, image }
}

impl JarSpec {
    /// Canonical stored form, so refresh comparisons are stable.
    pub fn canonical(&self) -> String {
        let mut out = String::new();
        if self.image {
            out.push_str("img+");
        }
        out.push_str(&self.url);
        if !self.md5.is_empty() {
            out.push_str(";md5;");
            out.push_str(&self.md5);
        }
        out
    }

    fn is_md5_hex(&self) -> bool {
        is_md5_hex(&self.md5)
    }
}

fn is_md5_hex(s: &str) -> bool {
    s.len() == 32 && s.bytes().all(|b| b.is_ascii_hexdigit())
}

fn is_windows_drive_path(s: &str) -> bool {
    let b = s.as_bytes();
    b.len() >= 3 && b[0].is_ascii_alphabetic() && b[1] == b':' && (b[2] == b'\\' || b[2] == b'/')
}

/// Resolves a possibly-relative jar / md5 address against the config URL.
/// Absolute http(s), `file://`, `clan://`, rooted and Windows-drive paths
/// pass through unchanged; anything else is joined onto `base_url` when
/// one is available.
fn resolve_maybe_relative(value: &str, base_url: Option<&str>) -> String {
    let v = value.trim();
    if v.is_empty() {
        return String::new();
    }
    let lower = v.to_ascii_lowercase();
    if lower.starts_with("http://")
        || lower.starts_with("https://")
        || lower.starts_with("file://")
        || lower.starts_with("clan://")
        || v.starts_with('\\')
        || is_windows_drive_path(v)
    {
        return v.to_string();
    }
    if let Some(base) = base_url.and_then(|b| Url::parse(b.trim()).ok()) {
        if let Ok(joined) = base.join(v) {
            if matches!(joined.scheme(), "http" | "https") {
                return joined.to_string();
            }
        }
    }
    v.to_string()
}

/// Canonical jar spec with relative addresses resolved against the config
/// URL; empty when the spec has no address at all.
pub fn resolve_jar_spec(raw: &str, base_url: Option<&str>) -> String {
    let mut spec = parse_jar_spec(raw);
    if spec.url.is_empty() {
        return String::new();
    }
    spec.url = resolve_maybe_relative(&spec.url, base_url);
    // A non-hex md5 part is the address of an md5 text file, which may
    // itself be relative to the config.
    if !spec.md5.is_empty() && !spec.is_md5_hex() {
        spec.md5 = resolve_maybe_relative(&spec.md5, base_url);
    }
    spec.canonical()
}

fn md5_hex(bytes: &[u8]) -> String {
    hex::encode(Md5::digest(bytes))
}

/// Bytes hidden in an image carrier: base64 behind an `[A-Za-z0-9]{8}**`
/// marker (Android `TVBoxDecoder.carried` parity, first marker wins).
pub fn extract_carried(bytes: &[u8]) -> Option<Vec<u8>> {
    let mut start = None;
    if bytes.len() >= 10 {
        for i in 8..bytes.len() - 1 {
            if bytes[i] == b'*'
                && bytes[i + 1] == b'*'
                && bytes[i - 8..i].iter().all(|b| b.is_ascii_alphanumeric())
            {
                start = Some(i + 2);
                break;
            }
        }
    }
    let start = start?;
    let mut b64 = String::new();
    for &b in &bytes[start..] {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'+' | b'/' => b64.push(b as char),
            b'-' => b64.push('+'),
            b'_' => b64.push('/'),
            b'=' => break,
            _ => {}
        }
    }
    while b64.len() % 4 != 0 {
        b64.push('=');
    }
    B64.decode(&b64).ok()
}

fn is_jar_bytes(b: &[u8]) -> bool {
    b.len() >= 4 && ((b[0] == b'P' && b[1] == b'K') || &b[..4] == b"dex\n")
}

/// `proxy://do=…` and hard-coded `127.0.0.1:9978` spider addresses →
/// this desktop core's local proxy (Android `VodModels.localProxy`
/// parity), with `siteKey` appended for `do=csp` when missing so the
/// `/proxy` route can find the owning site's host process.
pub fn rewrite_local_proxy_url(raw: &str, proxy_port: u16, site_key: &str) -> String {
    let u = raw.trim();
    let mut out = if let Some(rest) = u.strip_prefix("proxy://") {
        format!("http://127.0.0.1:{proxy_port}/proxy?{}", rest.trim_start_matches('?'))
    } else if let Some(rest) = u
        .strip_prefix("http://127.0.0.1:9978")
        .or_else(|| u.strip_prefix("http://localhost:9978"))
    {
        format!("http://127.0.0.1:{proxy_port}{rest}")
    } else {
        u.to_string()
    };
    if out.starts_with(&format!("http://127.0.0.1:{proxy_port}/proxy"))
        && (out.contains("do=csp") || out.contains("do%3Dcsp"))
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

/// True for this core's own `/proxy` route (the only loopback playback
/// address `run_play` may let through its SSRF guard).
pub fn is_local_proxy_url(raw: &str, proxy_port: u16) -> bool {
    let Ok(u) = Url::parse(raw.trim()) else {
        return false;
    };
    u.scheme() == "http"
        && matches!(u.host_str(), Some("127.0.0.1") | Some("localhost"))
        && u.port() == Some(proxy_port)
        && u.path().starts_with("/proxy")
}

// ---------------------------------------------------------------- host proc

/// Reply of the host `proxy` method, served by the `/proxy` route.
pub struct JarProxyReply {
    pub code: u16,
    pub content_type: String,
    pub body: Vec<u8>,
    pub headers: Vec<(String, String)>,
}

enum CallError {
    /// Process died / pipe broke: restart once and retry.
    Died(String),
    Failed(String),
}

struct HostProc {
    child: Child,
    stdin: ChildStdin,
    lines: Receiver<String>,
    next_id: u64,
}

impl HostProc {
    fn shutdown(&mut self) {
        let _ = writeln!(self.stdin, "{}", json!({ "op": "shutdown" }));
        let _ = self.stdin.flush();
        // Give the host a brief chance to exit cleanly, then kill.
        for _ in 0..20 {
            match self.child.try_wait() {
                Ok(Some(_)) => return,
                Ok(None) => std::thread::sleep(Duration::from_millis(25)),
                Err(_) => break,
            }
        }
        let _ = self.child.kill();
        let _ = self.child.wait();
    }

    fn call(&mut self, method: &str, args: &Value) -> Result<Value, CallError> {
        let id = self.next_id;
        self.next_id += 1;
        let line = json!({ "op": "call", "id": id, "method": method, "args": args }).to_string();
        writeln!(self.stdin, "{line}")
            .and_then(|_| self.stdin.flush())
            .map_err(|_| CallError::Died("JAR 宿主进程已退出".to_string()))?;
        let deadline = Instant::now() + CALL_TIMEOUT;
        loop {
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero() {
                let _ = self.child.kill();
                return Err(CallError::Failed(format!(
                    "JAR 站点调用超时（{} 秒），已终止宿主进程",
                    CALL_TIMEOUT.as_secs()
                )));
            }
            match self.lines.recv_timeout(remaining) {
                Ok(text) => {
                    let Ok(v) = serde_json::from_str::<Value>(text.trim()) else {
                        continue; // stray non-protocol line on stdout
                    };
                    if v.get("id").and_then(|x| x.as_u64()) != Some(id) {
                        continue;
                    }
                    if v.get("ok").and_then(|x| x.as_bool()) == Some(true) {
                        return Ok(v.get("result").cloned().unwrap_or_else(|| json!("")));
                    }
                    let err = v
                        .get("error")
                        .and_then(|x| x.as_str())
                        .unwrap_or("JAR 站点调用失败")
                        .to_string();
                    return Err(CallError::Failed(host_error_message(&err)));
                }
                Err(RecvTimeoutError::Timeout) => {
                    let _ = self.child.kill();
                    return Err(CallError::Failed(format!(
                        "JAR 站点调用超时（{} 秒），已终止宿主进程",
                        CALL_TIMEOUT.as_secs()
                    )));
                }
                Err(RecvTimeoutError::Disconnected) => {
                    return Err(CallError::Died("JAR 宿主进程已退出".to_string()));
                }
            }
        }
    }
}

/// Host errors are shown to the user; make the common native-library
/// failure explicit (`.so` JARs are not blocked up front, they fail at
/// load time inside the host).
fn host_error_message(err: &str) -> String {
    let trimmed: String = err.trim().chars().take(300).collect();
    if trimmed.contains("UnsatisfiedLinkError")
        || trimmed.contains(".so")
        || trimmed.contains("no implementation found for")
    {
        format!("JAR 加载失败：该 JAR 含安卓原生库（.so），桌面端无法加载（{trimmed}）")
    } else if trimmed.is_empty() {
        "JAR 站点调用失败".to_string()
    } else {
        trimmed
    }
}

struct ProcEntry {
    proc: Arc<Mutex<HostProc>>,
    fingerprint: String,
}

#[derive(Default)]
struct ProcPool {
    procs: HashMap<String, ProcEntry>,
    /// Least-recently-used first.
    order: VecDeque<String>,
}

impl ProcPool {
    fn touch(&mut self, key: &str) {
        self.order.retain(|k| k != key);
        self.order.push_back(key.to_string());
    }
}

/// List-item fields the UI already has when opening a detail.
/// 直接播放 (direct-play) XBPQ rules have no detail page at all —
/// the list link is the stream address — so the engine can only
/// synthesize a bare detail (generic title, no cover/desc) unless
/// the clicked item's title/cover/副标题 travel with the request.
/// The same backfill covers rule/spider details that come back
/// with empty vod_pic/vod_name/vod_content.
#[derive(Debug, Clone, Default)]
pub struct DetailHint {
    pub title: String,
    pub cover: String,
    pub remarks: String,
}

/// Fill only the fields the detail itself left empty (or generic:
/// the direct-play branch's 直播， the rule parser's 详情 fallback);
/// a real detail title/cover/desc always wins over the list item.
fn apply_detail_hint(detail: &mut MediaDetail, hint: &DetailHint) {
    let title = hint.title.trim();
    if !title.is_empty() && matches!(detail.title.trim(), "" | "直播" | "详情") {
        detail.title = title.to_string();
    }
    if detail.cover.trim().is_empty() && !hint.cover.trim().is_empty() {
        detail.cover = hint.cover.trim().to_string();
    }
    if detail.desc.trim().is_empty() && !hint.remarks.trim().is_empty() {
        detail.desc = hint.remarks.trim().to_string();
    }
}

pub struct JarRuntime {
    data_dir: PathBuf,
    proxy_port: u16,
    log: Option<LogSink>,
    pool: Mutex<ProcPool>,
    cache_gen: ScriptCacheGen,
}

impl JarRuntime {
    pub fn new(data_dir: PathBuf, proxy_port: u16, log: Option<LogSink>) -> Self {
        Self {
            data_dir,
            proxy_port,
            log,
            pool: Mutex::new(ProcPool::default()),
            cache_gen: ScriptCacheGen::new(),
        }
    }

    /// Config refresh / re-import: cached JARs without a pinned md5
    /// count as stale and are refetched on next use, so a revised
    /// spider takes effect instead of running the old copy for the
    /// rest of the day. (An md5-pinned cache is byte-identical by
    /// construction and needs no refetch.)
    pub fn invalidate_script_cache(&self) {
        self.cache_gen.invalidate();
    }

    pub fn proxy_port(&self) -> u16 {
        self.proxy_port
    }

    fn jar_dir(&self) -> PathBuf {
        self.data_dir.join("tvbox").join("jar")
    }

    fn sandbox_dir(&self) -> PathBuf {
        self.data_dir.join("tvbox").join("jar-sandbox")
    }

    // ------------------------------------------------------------ jar file

    async fn ensure_jar_file(&self, site: &MacCmsSite, force_refresh: bool) -> Result<PathBuf, String> {
        let spec = parse_jar_spec(&site.jar);
        if spec.url.is_empty() {
            return Err(MISSING_JAR.to_string());
        }
        let dir = self.jar_dir();
        std::fs::create_dir_all(&dir).map_err(|e| format!("无法创建 JAR 缓存目录：{e}"))?;
        std::fs::create_dir_all(self.sandbox_dir())
            .map_err(|e| format!("无法创建 JAR 沙盒目录：{e}"))?;
        // Android SpiderRef.id: identity of the downloaded file.
        let id = md5_hex(format!("{};{};{}", spec.url, spec.md5, spec.image).as_bytes());
        let cached = newest_cached_jar(&dir, &id);
        if spec.is_md5_hex() && !force_refresh {
            let pinned = dir.join(format!("{id}-{}.jar", spec.md5));
            if pinned.is_file() {
                return Ok(pinned);
            }
        } else if !force_refresh {
            if let Some((path, _age)) = &cached {
                if self.cache_gen.file_is_fresh(path, JAR_FRESH) {
                    return Ok(path.clone());
                }
            }
        }
        match self.download_and_store(&spec, &dir, &id, force_refresh).await {
            Ok(path) => Ok(path),
            // A stale cache beats a hard failure when the network is down,
            // unless the config pins an md5 the cache does not match.
            Err(e) => match cached {
                Some((path, _)) if !spec.is_md5_hex() => Ok(path),
                _ => Err(e),
            },
        }
    }

    async fn download_and_store(
        &self,
        spec: &JarSpec,
        dir: &Path,
        id: &str,
        force_refresh: bool,
    ) -> Result<PathBuf, String> {
        let expected = self.expected_md5(spec).await?;
        if !force_refresh {
            if let Some(md5) = &expected {
                let pinned = dir.join(format!("{id}-{md5}.jar"));
                if pinned.is_file() {
                    return Ok(pinned);
                }
            }
        }
        let raw = fetch_jar_bytes(&spec.url).await?;
        let body = if spec.image || !is_jar_bytes(&raw) {
            extract_carried(&raw).unwrap_or(raw)
        } else {
            raw
        };
        if !is_jar_bytes(&body) {
            return Err("JAR 下载失败：返回的不是 JAR 文件".to_string());
        }
        let sum = md5_hex(&body);
        if let Some(md5) = &expected {
            if *md5 != sum {
                return Err("JAR 校验失败：md5 与配置不一致，已拒绝加载".to_string());
            }
        }
        let target = dir.join(format!("{id}-{sum}.jar"));
        if target.is_file() {
            // Same content refetched (e.g. after a config refresh
            // invalidated the cache): bump mtime so the freshness
            // gate does not refetch on every call. Best effort — a
            // copy loaded by a running host may be locked.
            if let Ok(f) = std::fs::OpenOptions::new().write(true).open(&target) {
                let _ = f.set_modified(std::time::SystemTime::now());
            }
        } else {
            let tmp = dir.join(format!("{id}.{}.tmp", std::process::id()));
            std::fs::write(&tmp, &body).map_err(|e| format!("无法保存 JAR：{e}"))?;
            if std::fs::rename(&tmp, &target).is_err() {
                let _ = std::fs::remove_file(&tmp);
                if !target.is_file() {
                    return Err("无法保存 JAR".to_string());
                }
            }
        }
        // Drop superseded copies of this spider (best effort; a copy still
        // loaded by a running host may be locked on Windows).
        if let Ok(entries) = std::fs::read_dir(dir) {
            for entry in entries.flatten() {
                let name = entry.file_name().to_string_lossy().into_owned();
                if name.starts_with(&format!("{id}-"))
                    && name.ends_with(".jar")
                    && entry.path() != target
                    && !name.ends_with(".converted.jar")
                {
                    let _ = std::fs::remove_file(entry.path());
                }
            }
        }
        Ok(target)
    }

    async fn expected_md5(&self, spec: &JarSpec) -> Result<Option<String>, String> {
        if spec.md5.is_empty() {
            return Ok(None);
        }
        if spec.is_md5_hex() {
            return Ok(Some(spec.md5.clone()));
        }
        // md5 part is the address of a text file holding the hash.
        let bytes = fetch_jar_bytes_capped(&spec.md5, 64 * 1024).await?;
        let text = String::from_utf8_lossy(&bytes);
        let found = text
            .split(|c: char| !c.is_ascii_alphanumeric())
            .find(|tok| is_md5_hex(tok))
            .map(|tok| tok.to_ascii_lowercase());
        found
            .map(Some)
            .ok_or_else(|| "JAR 校验失败：md5 文件内容无法识别".to_string())
    }

    // ------------------------------------------------------------ host pool

    fn get_or_spawn(
        &self,
        site: &MacCmsSite,
        jar_path: &Path,
    ) -> Result<Arc<Mutex<HostProc>>, String> {
        // Proxy included: changing the app proxy must respawn the host,
        // whose proxy is fixed at process start via system properties.
        // Jar path included: the cache file is content-named, so a
        // refetched (revised) spider respawns the host that loaded
        // the old bytes at init.
        let fingerprint = format!(
            "{}|{}|{}|{}|{}",
            site.jar,
            site.api,
            site.ext,
            jar_path.display(),
            crate::net_proxy::effective_proxy_url().unwrap_or_default()
        );
        let mut stale: Vec<Arc<Mutex<HostProc>>> = Vec::new();
        {
            let mut pool = self.pool.lock();
            let hit = pool
                .procs
                .get(&site.key)
                .filter(|entry| entry.fingerprint == fingerprint)
                .map(|entry| entry.proc.clone());
            if let Some(proc) = hit {
                pool.touch(&site.key);
                return Ok(proc);
            }
            if let Some(old) = pool.procs.remove(&site.key) {
                pool.order.retain(|k| k != &site.key);
                stale.push(old.proc);
            }
        }
        for proc in stale {
            proc.lock().shutdown();
        }
        // Spawn outside the pool lock: init may take a while (dex
        // conversion) and must not block other sites' calls.
        let spawned = Arc::new(Mutex::new(self.spawn_host(site, jar_path)?));
        let mut evicted: Vec<Arc<Mutex<HostProc>>> = Vec::new();
        let chosen = {
            let mut pool = self.pool.lock();
            let winner = pool
                .procs
                .get(&site.key)
                .filter(|entry| entry.fingerprint == fingerprint)
                .map(|entry| entry.proc.clone());
            match winner {
                // Another thread won the race; use theirs.
                Some(proc) => {
                    pool.touch(&site.key);
                    evicted.push(spawned);
                    proc
                }
                None => {
                    let proc = spawned.clone();
                    if let Some(old) = pool.procs.insert(
                        site.key.clone(),
                        ProcEntry {
                            proc: spawned,
                            fingerprint,
                        },
                    ) {
                        evicted.push(old.proc);
                    }
                    pool.touch(&site.key);
                    proc
                }
            }
        };
        // Evict least-recently-used hosts beyond the cap (never the one
        // just chosen).
        loop {
            let victim = {
                let mut pool = self.pool.lock();
                if pool.procs.len() <= MAX_HOST_PROCS {
                    None
                } else {
                    match pool.order.iter().find(|k| *k != &site.key).cloned() {
                        Some(key) => {
                            pool.order.retain(|k| k != &key);
                            pool.procs.remove(&key).map(|e| e.proc)
                        }
                        None => None,
                    }
                }
            };
            match victim {
                Some(proc) => evicted.push(proc),
                None => break,
            }
        }
        for proc in evicted {
            if !Arc::ptr_eq(&proc, &chosen) {
                proc.lock().shutdown();
            }
        }
        Ok(chosen)
    }

    fn forget(&self, key: &str, proc: &Arc<Mutex<HostProc>>) {
        let mut pool = self.pool.lock();
        if pool
            .procs
            .get(key)
            .is_some_and(|e| Arc::ptr_eq(&e.proc, proc))
        {
            pool.procs.remove(key);
            pool.order.retain(|k| k != key);
        }
    }

    fn spawn_host(&self, site: &MacCmsSite, jar_path: &Path) -> Result<HostProc, String> {
        let (java, mut args) = locate_host()?;
        args.insert(0, "-Dfile.encoding=UTF-8".to_string());
        // Spider traffic must follow the app proxy policy like every other
        // request; OkHttp's default ProxySelector reads these properties.
        // (Proxy credentials are not passed: Java system properties have no
        // safe place for them, and credentialed proxies stay Rust-side.)
        for (i, prop) in java_proxy_props(crate::net_proxy::effective_proxy_url().as_deref())
            .into_iter()
            .enumerate()
        {
            args.insert(1 + i, prop);
        }
        let sandbox = self.sandbox_dir();
        std::fs::create_dir_all(&sandbox).map_err(|e| format!("无法创建 JAR 沙盒目录：{e}"))?;
        let mut cmd = Command::new(&java);
        cmd.args(&args)
            .current_dir(&sandbox)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
        }
        let mut child = cmd.spawn().map_err(|e| {
            if e.kind() == std::io::ErrorKind::NotFound {
                MISSING_RUNTIME.to_string()
            } else {
                format!("JAR 宿主启动失败：{e}")
            }
        })?;
        let stdin = child.stdin.take().expect("piped stdin");
        let stdout = child.stdout.take().expect("piped stdout");
        if let Some(stderr) = child.stderr.take() {
            let log = self.log.clone();
            std::thread::spawn(move || {
                let reader = BufReader::new(stderr);
                for line in reader.lines() {
                    let Ok(line) = line else { break };
                    if let Some(sink) = &log {
                        let msg: String = line.chars().take(500).collect();
                        if !msg.trim().is_empty() {
                            sink("jar", "WARN", &msg);
                        }
                    }
                }
            });
        }
        let (tx, lines) = channel::<String>();
        std::thread::spawn(move || {
            let reader = BufReader::new(stdout);
            for line in reader.lines() {
                match line {
                    Ok(line) => {
                        if tx.send(line).is_err() {
                            break;
                        }
                    }
                    Err(_) => break,
                }
            }
        });
        let converted = converted_path(jar_path);
        let init = json!({
            "op": "init",
            "jar": jar_path.to_string_lossy(),
            "converted": converted.to_string_lossy(),
            "sandbox": sandbox.to_string_lossy(),
            "proxyPort": self.proxy_port,
            "siteKey": site.key,
            "api": site.api,
            "ext": site.ext,
        });
        let mut proc = HostProc {
            child,
            stdin,
            lines,
            next_id: 1,
        };
        let init_result = (|| -> Result<(), String> {
            writeln!(proc.stdin, "{init}")
                .and_then(|_| proc.stdin.flush())
                .map_err(|_| "JAR 宿主进程已退出".to_string())?;
            match proc.lines.recv_timeout(CALL_TIMEOUT) {
                Ok(text) => {
                    let v: Value = serde_json::from_str(text.trim())
                        .map_err(|_| "JAR 宿主初始化响应无效".to_string())?;
                    if v.get("ok").and_then(|x| x.as_bool()) == Some(true) {
                        Ok(())
                    } else {
                        let err = v
                            .get("error")
                            .and_then(|x| x.as_str())
                            .unwrap_or("JAR 宿主初始化失败");
                        Err(host_error_message(err))
                    }
                }
                Err(RecvTimeoutError::Timeout) => Err(format!(
                    "JAR 宿主初始化超时（{} 秒）",
                    CALL_TIMEOUT.as_secs()
                )),
                Err(RecvTimeoutError::Disconnected) => {
                    Err("JAR 宿主进程已退出（初始化阶段）".to_string())
                }
            }
        })();
        if let Err(e) = init_result {
            proc.shutdown();
            return Err(e);
        }
        Ok(proc)
    }

    fn call_blocking(
        &self,
        site: &MacCmsSite,
        jar_path: &Path,
        method: &str,
        args: &Value,
    ) -> Result<Value, String> {
        let mut last_died = String::new();
        for attempt in 0..2 {
            let proc = self.get_or_spawn(site, jar_path)?;
            let result = proc.lock().call(method, args);
            match result {
                Ok(v) => return Ok(v),
                Err(CallError::Failed(e)) => {
                    // Timeout already killed the child; do not keep it.
                    if e.contains("超时") {
                        self.forget(&site.key, &proc);
                        proc.lock().shutdown();
                    }
                    return Err(e);
                }
                Err(CallError::Died(e)) => {
                    last_died = e;
                    self.forget(&site.key, &proc);
                    proc.lock().shutdown();
                    if attempt == 1 {
                        break;
                    }
                    // Restart once and retry the call.
                }
            }
        }
        Err(if last_died.is_empty() {
            "JAR 宿主进程已退出".to_string()
        } else {
            last_died
        })
    }

    async fn call_value(
        self: &Arc<Self>,
        site: &MacCmsSite,
        method: &str,
        args: Value,
    ) -> Result<Value, String> {
        let jar_path = self.ensure_jar_file(site, false).await?;
        let first = self.call_with_jar(site, &jar_path, method, &args).await;
        let err = match first {
            Ok(v) => return Ok(v),
            Err(e) => e,
        };
        if !is_missing_spider_class(&err) {
            return Err(err);
        }
        // The downloaded jar does not contain the site's spider class.
        // Android would fail the same way with this jar, so on desktop the
        // usual causes are a stale cached jar (the config's spider was
        // updated in place), a stale/partial dex conversion, or the site
        // record pointing at another config's jar. Recover in order:
        // 1) force re-download + reconvert, 2) another already-imported
        // config's cached jar that does contain the class.
        if let Some(log) = &self.log {
            log(
                "jar",
                "WARN",
                &format!("{} 缺失，强制刷新 JAR 后重试", site.api),
            );
        }
        remove_converted(&jar_path);
        let mut last_err = err;
        if let Ok(fresh) = self.ensure_jar_file(site, true).await {
            remove_converted(&fresh);
            match self.call_with_jar(site, &fresh, method, &args).await {
                Ok(v) => return Ok(v),
                Err(e) => last_err = e,
            }
        }
        if is_missing_spider_class(&last_err) {
            for candidate in self.cached_jars_with_class(site, &jar_path) {
                if let Some(log) = &self.log {
                    log(
                        "jar",
                        "WARN",
                        &format!("{} 改用其他已导入配置的 JAR 重试", site.api),
                    );
                }
                match self.call_with_jar(site, &candidate, method, &args).await {
                    Ok(v) => return Ok(v),
                    Err(e) => {
                        if !is_missing_spider_class(&e) {
                            return Err(e);
                        }
                        last_err = e;
                    }
                }
            }
        }
        Err(format!(
            "{last_err}。已强制重新下载 JAR 并尝试其他已导入配置的 JAR，仍缺失该类；请刷新该 TVBox 配置后重试，或确认配置的 spider 地址与安卓端一致"
        ))
    }

    async fn call_with_jar(
        self: &Arc<Self>,
        site: &MacCmsSite,
        jar_path: &Path,
        method: &str,
        args: &Value,
    ) -> Result<Value, String> {
        let runtime = self.clone();
        let site = site.clone();
        let jar_path = jar_path.to_path_buf();
        let method = method.to_string();
        let args = args.clone();
        tokio::task::spawn_blocking(move || {
            runtime.call_blocking(&site, &jar_path, &method, &args)
        })
        .await
        .map_err(|e| format!("JAR 调用任务失败：{e}"))?
    }

    /// Other cached jars (from configs the user already imported) whose
    /// bytes mention the site's spider class, newest first.
    fn cached_jars_with_class(&self, site: &MacCmsSite, exclude: &Path) -> Vec<PathBuf> {
        let class = site.api.strip_prefix("csp_").unwrap_or(&site.api);
        if class.is_empty() {
            return Vec::new();
        }
        let mut candidates: Vec<(std::time::SystemTime, PathBuf)> = Vec::new();
        if let Ok(entries) = std::fs::read_dir(self.jar_dir()) {
            for entry in entries.flatten() {
                let path = entry.path();
                let name = entry.file_name().to_string_lossy().into_owned();
                if !name.ends_with(".jar") || name.ends_with(".converted.jar") {
                    continue;
                }
                if path == exclude {
                    continue;
                }
                let Ok(meta) = entry.metadata() else { continue };
                if meta.len() > JAR_MAX_BYTES as u64 {
                    continue;
                }
                let Ok(bytes) = std::fs::read(&path) else {
                    continue;
                };
                if jar_bytes_mention_class(&bytes, class) {
                    candidates.push((
                        meta.modified().unwrap_or(std::time::SystemTime::UNIX_EPOCH),
                        path,
                    ));
                }
            }
        }
        candidates.sort_by(|a, b| b.0.cmp(&a.0));
        candidates.into_iter().take(3).map(|(_, p)| p).collect()
    }

    async fn call_string(
        self: &Arc<Self>,
        site: &MacCmsSite,
        method: &str,
        args: Value,
    ) -> Result<String, String> {
        let v = self.call_value(site, method, args).await?;
        Ok(match v {
            Value::String(s) => s,
            Value::Null => String::new(),
            other => other.to_string(),
        })
    }

    /// `proxyLocal`: forwards `/proxy?do=csp&siteKey=…` to the site's host.
    pub async fn proxy(
        self: &Arc<Self>,
        site: &MacCmsSite,
        params: HashMap<String, String>,
    ) -> Result<JarProxyReply, String> {
        let v = self
            .call_value(site, "proxy", json!({ "params": params }))
            .await?;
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
                .map_err(|_| "JAR 代理返回的数据无效".to_string())?,
            _ => Vec::new(),
        };
        let mut headers = Vec::new();
        match v.get("headers") {
            Some(Value::Object(map)) => {
                for (k, val) in map {
                    if let Some(s) = val.as_str() {
                        headers.push((k.clone(), s.to_string()));
                    }
                }
            }
            Some(Value::Array(arr)) => {
                for item in arr {
                    if let Some(pair) = item.as_array() {
                        if pair.len() >= 2 {
                            if let (Some(k), Some(val)) =
                                (pair[0].as_str(), pair[1].as_str())
                            {
                                headers.push((k.to_string(), val.to_string()));
                            }
                        }
                    }
                }
            }
            _ => {}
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

    /// One home round: `homeContent(filter=true)` for the classes plus
    /// `homeVideoContent` for the recommendation list (Android
    /// behaviour; either may be empty / fail without sinking the
    /// other). Raw returns and the home error are kept for the
    /// empty-result diagnostics in [`JarRuntime::home`].
    // ------------------------------------------------- native XBPQ engine
    //
    // XBPQ/HBPQ rule sites run on the host engine as the primary
    // path: the spider jar's own fetch returns empty on desktop
    // (its rule load / OkHttp path silently fails) while Android
    // works, and rounds of host fallback behind the spider never
    // produced content. The engine reads the same rule the spider
    // would (inline ext, or the remote rule fetched with the app
    // proxy policy / GBK decoding) and does home/category/search/
    // detail/player itself. The jar spider is only a fallback when
    // the engine fails or returns empty, and every empty result
    // carries a diagnostic (rule shape, fetch status/length, array
    // block count, rule fields — never an address).

    fn is_xbpq_site(site: &MacCmsSite) -> bool {
        let api = site.api.to_ascii_lowercase();
        if api.contains("xbpq") || api.contains("hbpq") {
            return true;
        }
        if is_inline_ext(&site.ext) {
            if let Some(obj) = rule_object(&site.ext) {
                return rule_home_url(&obj).is_some()
                    && (obj.contains_key("分类") || obj.contains_key("数组"));
            }
        }
        false
    }

    async fn engine_rule(
        &self,
        site: &MacCmsSite,
    ) -> Result<(serde_json::Map<String, Value>, String), String> {
        let (rule_text, diag) = self.rule_text(site).await;
        let Some(rule) = rule_text else {
            return Err(diag);
        };
        match rule_object(&rule) {
            Some(obj) => Ok((obj, diag)),
            None => Err(format!("{diag}；规则未解析出 JSON 对象")),
        }
    }

    async fn engine_home(self: &Arc<Self>, site: &MacCmsSite) -> Result<HomeResult, String> {
        let (obj, diag) = self.engine_rule(site).await?;
        let mut categories = vec![CategoryDef {
            id: "__latest__".to_string(),
            name: "推荐".to_string(),
            is_rank: false,
            group: None,
            is_home: true,
        }];
        for cat in parse_rule_categories(&Value::Object(obj.clone()).to_string()) {
            if !categories.iter().any(|c| c.id == cat.id) {
                categories.push(cat);
            }
        }
        let mut items = Vec::new();
        let mut scrape_diag = String::new();
        if rule_is_json_api(&obj) {
            if let Some(tid) = preferred_home_category(&obj) {
                match self.host_rule_category(site, &obj, &tid, 1).await {
                    Ok((found, _, d)) => {
                        items = found;
                        scrape_diag = d;
                    }
                    Err(d) => scrape_diag = d,
                }
            }
        } else if let Some(home_url) = rule_home_url(&obj) {
            match self
                .engine_scrape(
                    site,
                    &obj,
                    &substitute_page_placeholders(&home_url, 1),
                    1,
                    "首页",
                )
                .await
            {
                Ok((found, _, d)) => {
                    items = found;
                    scrape_diag = d;
                }
                Err(d) => scrape_diag = d,
            }
        }
        if categories.len() <= 1 && items.is_empty() {
            return Err(format!(
                "{diag}；宿主引擎主页抓取：{}",
                if scrape_diag.is_empty() {
                    "规则无主页url".to_string()
                } else {
                    scrape_diag
                }
            ));
        }
        Ok(HomeResult { categories, items })
    }

    async fn engine_scrape(
        &self,
        site: &MacCmsSite,
        obj: &serde_json::Map<String, Value>,
        url: &str,
        page: i32,
        prefix: &str,
    ) -> Result<(Vec<MediaItem>, i32, String), String> {
        let (html, final_url, fetch_diag) = fetch_rule_page(url, obj).await?;
        let (mut items, pagecount, _blocks, list_diag) =
            parse_rule_list_prefixed(obj, &html, &final_url, &site.key, page, prefix);
        let mut list_diag = list_diag;
        if items.is_empty() {
            // SPA shell: the list loads from a JSON API the page
            // script calls. Discover same-site list endpoints and
            // try them (GET, rule headers) before giving up.
            let (api_items, api_diag) =
                self.api_discovery_items(site, obj, &html, &final_url).await;
            list_diag = format!("{list_diag}，{api_diag}");
            items = api_items;
            if items.is_empty() {
                // List framed in an iframe, behind a meta refresh,
                // or in an external JS bundle / its API call.
                let (res_items, res_diag) = self
                    .page_resource_items(site, obj, &html, &final_url, page)
                    .await;
                list_diag = format!("{list_diag}，{res_diag}");
                items = res_items;
            }
        }
        for it in &mut items {
            it.cover = self.rewrite_cover(site, &it.cover);
        }
        Ok((items, pagecount, format!("{fetch_diag}，{list_diag}")))
    }

    async fn engine_category(
        self: &Arc<Self>,
        site: &MacCmsSite,
        type_id: &str,
        page: i32,
    ) -> Result<PageResult, String> {
        let (obj, diag) = self.engine_rule(site).await?;
        let result = if is_home_category_value(type_id) && rule_is_json_api(&obj) {
            match preferred_home_category(&obj) {
                Some(tid) => self.host_rule_category(site, &obj, &tid, page).await,
                None => Err("规则无分类，无法抓取推荐".to_string()),
            }
        } else if is_home_category_value(type_id) {
            let Some(home_url) = rule_home_url(&obj) else {
                return Err(format!("{diag}；规则无主页url，无法抓取推荐"));
            };
            self.engine_scrape(
                site,
                &obj,
                &substitute_page_placeholders(&home_url, page),
                page,
                "首页",
            )
            .await
        } else {
            self.host_rule_category(site, &obj, type_id, page).await
        };
        match result {
            Ok((items, pagecount, scrape_diag)) => {
                if items.is_empty() && page <= 1 {
                    return Err(format!("{diag}；宿主引擎抓取：{scrape_diag}，未解析出条目"));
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
            Err(scrape_diag) => Err(format!("{diag}；宿主引擎抓取：{scrape_diag}")),
        }
    }

    async fn engine_search(
        self: &Arc<Self>,
        site: &MacCmsSite,
        keyword: &str,
        page: i32,
    ) -> Result<PageResult, String> {
        let (obj, diag) = self.engine_rule(site).await?;
        let Some(template) = rule_field(&obj, &["搜索url", "搜索Url", "搜索URL", "searchUrl"])
        else {
            return Err(format!("{diag}；规则无搜索url"));
        };
        let encoded = percent_encode(keyword);
        let mut url = expand_rule_field_refs(&obj, template);
        for ph in ["{wd}", "{key}", "{keyword}", "{search}", "{name}"] {
            url = url.replace(ph, &encoded);
        }
        for ph in ["{catePg}", "{page}", "{pg}"] {
            url = url.replace(ph, &rule_page_value(&obj, page).to_string());
        }
        url = strip_placeholders(&url);
        let home = rule_home_url(&obj);
        let Some(url) = join_rule_url(home.as_deref(), &url) else {
            return Err(format!("{diag}；搜索url 无法解析"));
        };
        match self.engine_scrape(site, &obj, &url, page, "搜索").await {
            Ok((items, pagecount, scrape_diag)) => {
                if items.is_empty() && page <= 1 {
                    return Err(format!("{diag}；宿主引擎搜索抓取：{scrape_diag}，未解析出条目"));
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
            Err(scrape_diag) => Err(format!("{diag}；宿主引擎搜索抓取：{scrape_diag}")),
        }
    }

    async fn engine_detail(
        self: &Arc<Self>,
        site: &MacCmsSite,
        vod_id: &str,
    ) -> Result<MediaDetail, String> {
        let (obj, diag) = self.engine_rule(site).await?;
        // 直接播放 rules: the list link already is the stream
        // address — no detail page exists to fetch.
        let direct = rule_direct_play(&obj);
        if direct || is_direct_media_url(vod_id) {
            let home = rule_home_url(&obj);
            let Some(url) = join_rule_url(home.as_deref(), vod_id) else {
                return Err(format!("{diag}；详情链接无法解析"));
            };
            return Ok(MediaDetail {
                id: vod_id.to_string(),
                plugin_id: site.key.clone(),
                title: "直播".to_string(),
                total_eps: 1,
                lines: vec![PlayLine {
                    name: "默认线路".to_string(),
                    episodes: vec![EpisodeItem {
                        id: url,
                        name: "播放".to_string(),
                        duration: 0,
                    }],
                }],
                ..Default::default()
            });
        }
        let home = rule_home_url(&obj);
        let Some(url) = join_rule_url(home.as_deref(), vod_id) else {
            return Err(format!("{diag}；详情链接无法解析"));
        };
        let (html, final_url, fetch_diag) = fetch_rule_page(&url, &obj)
            .await
            .map_err(|d| format!("{diag}；宿主引擎详情抓取：{d}"))?;
        let detail = parse_rule_detail(site, &obj, &html, &final_url, vod_id);
        match detail {
            Some(mut detail) => {
                detail.cover = self.rewrite_cover(site, &detail.cover);
                Ok(detail)
            }
            None => Err(format!(
                "{diag}；宿主引擎详情抓取：{fetch_diag}，未解析出线路/剧集"
            )),
        }
    }

    async fn engine_play(
        self: &Arc<Self>,
        site: &MacCmsSite,
        episode_id: &str,
    ) -> Result<(String, HashMap<String, String>), String> {
        let (obj, diag) = self.engine_rule(site).await?;
        let mut headers: HashMap<String, String> =
            rule_play_headers(&obj).into_iter().collect();
        if let Some(home) = rule_home_url(&obj) {
            headers
                .entry("Referer".to_string())
                .or_insert(home);
        }
        if is_direct_media_url(episode_id) {
            return Ok((episode_id.to_string(), headers));
        }
        let home = rule_home_url(&obj);
        let Some(url) = join_rule_url(home.as_deref(), episode_id) else {
            return Err(format!("{diag}；播放链接无法解析"));
        };
        let (html, final_url, fetch_diag) = fetch_rule_page(&url, &obj)
            .await
            .map_err(|d| format!("{diag}；宿主引擎播放页抓取：{d}"))?;
        match sniff_media_url(&obj, &html, &final_url) {
            Some(found) => Ok((found, headers)),
            None => Err(format!(
                "{diag}；宿主引擎播放页抓取：{fetch_diag}，未嗅探到直链"
            )),
        }
    }

    async fn home_once(self: &Arc<Self>, site: &MacCmsSite) -> HomeAttempt {
        let home_raw = self.call_string(site, "home", json!({ "filter": true })).await;
        let video_raw = self.call_string(site, "homeVideo", json!({})).await;
        let spider_alive = home_raw.is_ok() || video_raw.is_ok();
        let home_err = home_raw.as_ref().err().cloned();
        let home = home_raw.as_deref().map(parse_spider_json).unwrap_or_else(|_| json!({}));
        let video = video_raw.as_deref().ok().map(parse_spider_json);
        let mut categories = vec![CategoryDef {
            id: "__latest__".to_string(),
            name: "推荐".to_string(),
            is_rank: false,
            group: None,
            is_home: true,
        }];
        categories.extend(t4_categories(&home));
        let mut items = extract_maccms_items(&home, &site.key);
        if let Some(video) = &video {
            let video_items = extract_maccms_items(video, &site.key);
            if !video_items.is_empty() {
                items = video_items;
            }
        }
        for it in &mut items {
            it.cover = self.rewrite_cover(site, &it.cover);
        }
        HomeAttempt {
            categories,
            items,
            home_raw: home_raw.unwrap_or_default(),
            video_raw: video_raw.unwrap_or_default(),
            home_err,
            spider_alive,
        }
    }

    pub async fn home(self: &Arc<Self>, site: &MacCmsSite) -> Result<HomeResult, String> {
        if Self::is_xbpq_site(site) {
            // Native engine primary; jar spider only as fallback.
            let engine = self.engine_home(site).await;
            match engine {
                Ok(result) if result.categories.len() > 1 || !result.items.is_empty() => {
                    return Ok(result);
                }
                Ok(result) => {
                    let attempt = self.home_once(site).await;
                    if attempt.categories.len() > 1 || !attempt.items.is_empty() {
                        return Ok(attempt.into_result());
                    }
                    return Ok(result);
                }
                Err(engine_diag) => {
                    let attempt = self.home_once(site).await;
                    if attempt.categories.len() > 1 || !attempt.items.is_empty() {
                        return Ok(attempt.into_result());
                    }
                    return Err(format!(
                        "站点没有返回分类和内容（宿主引擎：{engine_diag}；jar home 原始返回：{}）",
                        raw_summary(&attempt.home_raw)
                    ));
                }
            }
        }
        // Android parity: the spider is always inited with the site's
        // original `ext` as parsed from the config — the host never
        // pre-fetches a remote rule or rewrites `ext` for it.
        let attempt = self.home_once(site).await;
        if attempt.categories.len() > 1 {
            return Ok(attempt.into_result());
        }
        if !attempt.spider_alive {
            // Init / jar failures keep their actionable error; the ext
            // shape still helps tell a broken rule address apart.
            let err = attempt.home_err.clone().unwrap_or_else(|| "JAR 站点调用失败".to_string());
            return Err(format!("{err}（{}）", ext_shape(&site.ext)));
        }
        // The spider answered but produced no classes — the XBPQ/HBPQ
        // family does this when its rule never loaded (remote rule
        // fetch failed inside the spider, relative/clan ext, GBK rule
        // decoded as UTF-8) or when the rule has no 分类 field and the
        // homepage category scrape failed. Last resort only: the host
        // reads the same rule itself and synthesizes the categories
        // from 分类/分类值 so the site stays browsable via
        // categoryContent. The host-fetched rule is never fed back to
        // the spider, and a spider result is never overridden.
        let (rule_text, diag) = self.rule_text(site).await;
        let fallback = rule_text.as_deref().map(parse_rule_categories).unwrap_or_default();
        if !fallback.is_empty() {
            let mut categories = attempt.categories;
            categories.extend(fallback);
            return Ok(HomeResult { categories, items: attempt.items });
        }
        if !attempt.items.is_empty() {
            return Ok(attempt.into_result());
        }
        Err(empty_home_error(&attempt, &diag))
    }

    /// Rule text for `site` plus a UI-safe diagnostic line (ext shape,
    /// fetch status/length, rule fields present — never the ext
    /// address or rule values). Inline ext is the rule itself; a
    /// remote ext is fetched by the host with the app proxy policy.
    /// Host-side fallback/diagnostics only, after the spider came
    /// back empty: the fetched rule is never handed to the spider,
    /// which always runs on the original `ext` (Android parity).
    async fn rule_text(&self, site: &MacCmsSite) -> (Option<String>, String) {
        let shape = ext_shape(&site.ext);
        if is_inline_ext(&site.ext) {
            let rule = site.ext.trim().to_string();
            let fields = rule_fields_diag(&rule);
            return (Some(rule), format!("{shape}；{fields}"));
        }
        if is_remote_ext(&site.ext) {
            return match fetch_remote_rule(site.ext.trim()).await {
                Ok((rule, fetch_diag)) => {
                    let fields = rule_fields_diag(&rule);
                    (Some(rule), format!("{shape}；{fetch_diag}；{fields}"))
                }
                Err(fetch_diag) => (None, format!("{shape}；{fetch_diag}")),
            };
        }
        (None, shape)
    }

    pub async fn category(
        self: &Arc<Self>,
        site: &MacCmsSite,
        type_id: &str,
        page: i32,
    ) -> Result<PageResult, String> {
        if Self::is_xbpq_site(site) {
            match self.engine_category(site, type_id, page).await {
                Ok(result) => return Ok(result),
                Err(engine_diag) => {
                    // Engine empty/failed: one jar round as fallback,
                    // then a diagnostic error — never a silent empty
                    // state with generic copy.
                    if page > 1 {
                        return Ok(PageResult {
                            has_more: false,
                            items: Vec::new(),
                            page,
                            next_offset: None,
                            session_id: None,
                            next_cursor: None,
                        });
                    }
                    let tid = if type_id.is_empty() { "__latest__" } else { type_id };
                    match self.category_once(site, tid, page).await {
                        Ok(attempt) if !attempt.items.is_empty() => {
                            return Ok(attempt.into_result(page));
                        }
                        Ok(attempt) => {
                            return Err(format!(
                                "该分类下没有内容（宿主引擎：{engine_diag}；jar category 原始返回：{}）",
                                raw_summary(&attempt.raw)
                            ));
                        }
                        Err(jar_err) => {
                            return Err(format!(
                                "该分类下没有内容（宿主引擎：{engine_diag}；jar 调用失败：{}）",
                                raw_summary(&jar_err)
                            ));
                        }
                    }
                }
            }
        }
        if type_id.is_empty() || type_id == "__latest__" {
            let home = self.home(site).await?;
            if !home.items.is_empty() || page > 1 {
                return Ok(PageResult {
                    has_more: false,
                    items: home.items,
                    page,
                    next_offset: None,
                    session_id: None,
                    next_cursor: None,
                });
            }
            // 推荐 empty too (the usual XBPQ failure shape): scrape
            // the rule homepage with 首页数组/数组 so the first
            // screen is a poster wall, not an empty state. Failure
            // keeps the plain empty result — the synthesized
            // categories beside it still work via the path below.
            if is_inline_ext(&site.ext) || is_remote_ext(&site.ext) {
                let (rule_text, _) = self.rule_text(site).await;
                if let Some(obj) = rule_text.as_deref().and_then(rule_object) {
                    if let Some(home_url) = rule_home_url(&obj) {
                        let mut obj = obj;
                        if let Some(home_array) = obj.get("首页数组").cloned() {
                            obj.insert("数组".to_string(), home_array);
                        }
                        if let Ok((items, _, _)) =
                            self.host_rule_scrape(site, &obj, &home_url, page).await
                        {
                            if !items.is_empty() {
                                return Ok(PageResult {
                                    has_more: false,
                                    items,
                                    page,
                                    next_offset: None,
                                    session_id: None,
                                    next_cursor: None,
                                });
                            }
                        }
                    }
                }
            }
            return Ok(PageResult {
                has_more: false,
                items: Vec::new(),
                page,
                next_offset: None,
                session_id: None,
                next_cursor: None,
            });
        }
        let mut attempt = self.category_once(site, type_id, page).await?;
        if !attempt.items.is_empty() {
            return Ok(attempt.into_result(page));
        }
        // The spider answered with an empty list. For XBPQ/HBPQ rule
        // sites (inline or remote rule ext) the host can still get
        // the user a poster wall, in widening order — the spider,
        // always on the original `ext` (Android parity), goes first:
        // 1) tid variants: some spiders key categories by the full
        //    分类url address / its path / the 分类 name instead of
        //    the bare 分类值 the host synthesized as type_id;
        // 2) category parameter variants (extend/filter/page shape);
        // 3) host scrape, as a last resort: fetch the 分类url page
        //    and parse it with the rule's 数组/标题/图片/链接/副标题
        //    fields, entirely bypassing whatever inside the spider
        //    (its OkHttp UA/Referer/TLS/proxy path, GBK handling, …)
        //    made its own category fetch come back empty. The rule
        //    the host reads for this is never fed back to the spider.
        // Non-rule sites keep the plain empty result on later pages
        // and get a diagnostic error on page 1 instead of a silent
        // "该分类下没有内容".
        let mut diag = String::new();
        if is_inline_ext(&site.ext) || is_remote_ext(&site.ext) {
            let (rule_text, rule_diag) = self.rule_text(site).await;
            diag = rule_diag;
            if let Some(rule) = &rule_text {
                if let Some(obj) = rule_object(rule) {
                    for variant in tid_variants(&obj, type_id, page) {
                        if let Some(log) = &self.log {
                            log("jar", "WARN", "分类为空，换 tid 形态重试");
                        }
                        match self.category_once(site, &variant, page).await {
                            Ok(retry) if !retry.items.is_empty() => {
                                return Ok(retry.into_result(page));
                            }
                            Ok(retry) => attempt = retry,
                            Err(_) => {}
                        }
                    }
                    // Parameter-shape retries with the original tid,
                    // still spider-first: 筛选 defaults as `extend`
                    // (some spiders only substitute 分类url filter
                    // placeholders from extend and return empty when
                    // it is `{}`), `filter: false`, and a 0-based
                    // first page. Android's call is (tid, page, true,
                    // extend) — these only run after that exact call
                    // (and the tid variants) came back empty, and any
                    // spider result wins over the host scrape below.
                    for (pg, filter, extend) in category_param_variants(&obj, type_id, page) {
                        if let Some(log) = &self.log {
                            log("jar", "WARN", "分类为空，换 category 参数形态重试");
                        }
                        match self
                            .category_once_params(
                                site,
                                type_id,
                                &pg,
                                filter,
                                extend,
                            )
                            .await
                        {
                            Ok(retry) if !retry.items.is_empty() => {
                                return Ok(retry.into_result(page));
                            }
                            Ok(retry) => attempt = retry,
                            Err(_) => {}
                        }
                    }
                    match self.host_rule_category(site, &obj, type_id, page).await {
                        Ok((items, pagecount, fetch_diag)) => {
                            if !items.is_empty() {
                                if let Some(log) = &self.log {
                                    log("jar", "WARN", "分类为空，已用宿主按规则抓取分类页兜底");
                                }
                                return Ok(PageResult {
                                    has_more: page < pagecount,
                                    items,
                                    page,
                                    next_offset: None,
                                    session_id: None,
                                    next_cursor: None,
                                });
                            }
                            diag = format!("{diag}；宿主抓取分类页：{fetch_diag}，未解析出条目");
                        }
                        Err(fetch_diag) => {
                            diag = format!("{diag}；宿主抓取分类页：{fetch_diag}");
                        }
                    }
                }
            }
        }
        if page > 1 {
            // Past-the-end page of a working category: plain empty,
            // the UI just stops paging.
            return Ok(attempt.into_result(page));
        }
        Err(empty_category_error(&attempt.raw, &diag, &site.ext))
    }

    async fn category_once(
        self: &Arc<Self>,
        site: &MacCmsSite,
        type_id: &str,
        page: i32,
    ) -> Result<CategoryAttempt, String> {
        // Category filters (extend) are not wired up on desktop yet;
        // `filter: true` matches Android's TVBoxEngine call (some
        // spiders branch on it). `tid` is the spider's own type_id —
        // for host-synthesized categories that is the rule's 分类值,
        // exactly what categoryContent substitutes into 分类url's
        // {cateId}.
        self.category_once_params(site, type_id, &page.to_string(), true, json!({}))
            .await
    }

    async fn category_once_params(
        self: &Arc<Self>,
        site: &MacCmsSite,
        type_id: &str,
        pg: &str,
        filter: bool,
        extend: Value,
    ) -> Result<CategoryAttempt, String> {
        let text = self
            .call_string(
                site,
                "category",
                json!({ "tid": type_id, "pg": pg, "filter": filter, "extend": extend }),
            )
            .await?;
        let resp = parse_spider_json(&text);
        let mut items = extract_maccms_items(&resp, &site.key);
        if items.is_empty() {
            // The spider answered with a list the strict vod_* mapper
            // dropped (alias field names, list nested under data/…).
            // A spider result must never fall through to the host
            // scrape, so salvage it here.
            items = salvage_spider_items(&resp, &site.key);
        }
        for it in &mut items {
            it.cover = self.rewrite_cover(site, &it.cover);
        }
        Ok(CategoryAttempt {
            items,
            pagecount: parse_pagecount(&resp),
            raw: text,
        })
    }

    pub async fn search(
        self: &Arc<Self>,
        site: &MacCmsSite,
        keyword: &str,
        page: i32,
    ) -> Result<PageResult, String> {
        let engine_diag = if Self::is_xbpq_site(site) {
            match self.engine_search(site, keyword, page).await {
                Ok(result) => return Ok(result),
                Err(diag) => Some(diag),
            }
        } else {
            None
        };
        let text = self
            .call_string(
                site,
                "search",
                json!({ "key": keyword, "quick": false, "pg": page }),
            )
            .await?;
        let resp = parse_spider_json(&text);
        let mut items = extract_maccms_items(&resp, &site.key);
        for it in &mut items {
            it.cover = self.rewrite_cover(site, &it.cover);
        }
        let pagecount = parse_pagecount(&resp);
        if items.is_empty() && page <= 1 {
            if let Some(diag) = engine_diag {
                return Err(format!(
                    "搜索没有结果（宿主引擎：{diag}；jar search 原始返回：{}）",
                    raw_summary(&text)
                ));
            }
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

    pub async fn detail(
        self: &Arc<Self>,
        site: &MacCmsSite,
        vod_id: &str,
    ) -> Result<MediaDetail, String> {
        self.detail_with_hint(site, vod_id, &DetailHint::default())
            .await
    }

    pub async fn detail_with_hint(
        self: &Arc<Self>,
        site: &MacCmsSite,
        vod_id: &str,
        hint: &DetailHint,
    ) -> Result<MediaDetail, String> {
        let engine_diag = if Self::is_xbpq_site(site) {
            match self.engine_detail(site, vod_id).await {
                Ok(mut detail) => {
                    apply_detail_hint(&mut detail, hint);
                    return Ok(detail);
                }
                Err(diag) => Some(diag),
            }
        } else {
            None
        };
        // Host-scraped category items carry the full detail link as
        // id; XBPQ spiders variously expect that, the path+query, or
        // a 主页url-relative link (they concatenate 主页url + id).
        // Try the id as-is first, then the other shapes.
        let mut candidates = vec![vod_id.to_string()];
        if let Ok(u) = Url::parse(vod_id.trim()) {
            if matches!(u.scheme(), "http" | "https") {
                let path_query = match u.query() {
                    Some(q) => format!("{}?{q}", u.path()),
                    None => u.path().to_string(),
                };
                candidates.push(path_query);
                candidates.push(u.path().trim_start_matches('/').to_string());
            }
        }
        candidates.dedup();
        let mut last_raw = String::new();
        let mut found: Option<Value> = None;
        for candidate in &candidates {
            let text = self
                .call_string(site, "detail", json!({ "ids": [candidate] }))
                .await?;
            let resp = parse_spider_json(&text);
            last_raw = text;
            if let Some(first) = resp
                .get("list")
                .and_then(|v| v.as_array())
                .and_then(|a| a.first())
            {
                found = Some(first.clone());
                break;
            }
        }
        let first = found.ok_or_else(|| match &engine_diag {
            Some(diag) => format!(
                "未找到该剧集详情（宿主引擎：{diag}；jar 原始返回：{}）",
                raw_summary(&last_raw)
            ),
            None => format!("未找到该剧集详情（原始返回：{}）", raw_summary(&last_raw)),
        })?;
        let first = &first;
        // Episode ids are opaque spider tokens resolved via playerContent.
        let mut detail = detail_from_vod(site, vod_id, first, true);
        detail.cover = self.rewrite_cover(site, &detail.cover);
        apply_detail_hint(&mut detail, hint);
        Ok(detail)
    }

    /// `playerContent`: (stream url, headers), mirroring `t4_play` —
    /// `parse: 1` with a non-direct page URL is an explicit error, while
    /// local `/proxy` addresses count as direct.
    pub async fn play(
        self: &Arc<Self>,
        site: &MacCmsSite,
        flag: &str,
        episode_id: &str,
    ) -> Result<(String, HashMap<String, String>), String> {
        let engine_diag = if Self::is_xbpq_site(site) {
            match self.engine_play(site, episode_id).await {
                Ok(found) => return Ok(found),
                Err(diag) => Some(diag),
            }
        } else {
            None
        };
        let text = self
            .call_string(
                site,
                "player",
                json!({ "flag": flag, "id": episode_id, "vipFlags": [] }),
            )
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
                    l.starts_with("http://") || l.starts_with("https://") || l.starts_with("proxy://")
                })
                .unwrap_or_default(),
            _ => String::new(),
        };
        if raw_url.is_empty() {
            return Err(match &engine_diag {
                Some(diag) => format!("未返回播放地址（宿主引擎：{diag}；jar 未返回播放地址）"),
                None => "JAR 站点未返回播放地址".to_string(),
            });
        }
        let url = rewrite_local_proxy_url(&raw_url, self.proxy_port, &site.key);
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
        let needs_parse = matches!(resp.get("parse"), Some(Value::Number(n)) if n.as_i64() == Some(1))
            || resp.get("parse").and_then(|v| v.as_str()) == Some("1");
        let lower = url.to_ascii_lowercase();
        let direct = lower.contains(".m3u8")
            || lower.contains(".mp4")
            || lower.contains(".flv")
            || lower.contains(".mkv")
            || is_local_proxy_url(&url, self.proxy_port);
        if needs_parse && !direct {
            // parse=1: the spider handed back a play page, not a
            // stream. Host sniffing (the desktop stand-in for the
            // Android WebView sniffer): fetch the page with the
            // spider's headers and extract the direct media URL.
            if lower.starts_with("http://") || lower.starts_with("https://") {
                if let Some(found) = sniff_play_page(&url, &headers).await {
                    headers
                        .entry("Referer".to_string())
                        .or_insert_with(|| url.clone());
                    return Ok((found, headers));
                }
            }
            return Err(
                "该线路需要网页嗅探解析，宿主嗅探未找到直链；可换一条线路或在安卓端播放"
                    .to_string(),
            );
        }
        Ok((url, headers))
    }
}

/// Result of one home round, raw returns kept for diagnostics.
struct HomeAttempt {
    categories: Vec<CategoryDef>,
    items: Vec<crate::models::MediaItem>,
    home_raw: String,
    video_raw: String,
    home_err: Option<String>,
    spider_alive: bool,
}

impl HomeAttempt {
    fn into_result(self) -> HomeResult {
        HomeResult { categories: self.categories, items: self.items }
    }
}

/// Empty-home error: raw returns (URLs redacted) plus the ext/rule
/// diagnostic, so a screenshot pinpoints which link of the chain
/// broke — ext shape, rule fetch, or rule fields — without ever
/// exposing the ext (rule) address.
fn empty_home_error(attempt: &HomeAttempt, diag: &str) -> String {
    let home_part = match &attempt.home_err {
        Some(err) => format!("调用失败：{}", raw_summary(err)),
        None => raw_summary(&attempt.home_raw),
    };
    format!(
        "站点没有返回分类和内容（home 原始返回：{}；homeVideo 原始返回：{}；{}）。可刷新配置后重试，或换一个站点",
        home_part,
        raw_summary(&attempt.video_raw),
        diag
    )
}

/// One spider category round, raw return kept for diagnostics.
struct CategoryAttempt {
    items: Vec<MediaItem>,
    pagecount: i32,
    raw: String,
}

impl CategoryAttempt {
    fn into_result(self, page: i32) -> PageResult {
        PageResult {
            has_more: !self.items.is_empty() && page < self.pagecount,
            items: self.items,
            page,
            next_offset: None,
            session_id: None,
            next_cursor: None,
        }
    }
}

/// Empty-category error (page 1): spider raw return (URLs redacted)
/// plus the ext/rule/host-fetch diagnostic, so a screenshot shows
/// which link broke without exposing any rule/site address.
fn empty_category_error(raw: &str, diag: &str, ext: &str) -> String {
    let diag = if diag.is_empty() {
        ext_shape(ext)
    } else {
        diag.to_string()
    };
    format!(
        "该分类下没有内容（category 原始返回：{}；{}）。可刷新配置后重试，或换一个站点",
        raw_summary(raw),
        diag
    )
}

// ---------------------------------------------------------- XBPQ rule scrape
//
// Host-side category scrape for XBPQ/HBPQ rule sites whose spider
// returns an empty category list. The rule fields are the standard
// ones: 主页url / 分类url ({cateId}/{catePg} placeholders) / 数组 /
// 标题 / 图片 / 链接 / 副标题 / 页码. Extraction rules are the XBPQ
// "before&&after" literal form, with the common regex, CSS-selector
// and drpy-style `@attr` / `&&Text` spellings also accepted.

/// Rule field aliases, standard name first.
fn rule_field<'a>(obj: &'a serde_json::Map<String, Value>, names: &[&str]) -> Option<&'a str> {
    names.iter().find_map(|n| {
        obj.get(*n)
            .and_then(|v| v.as_str())
            .map(|s| s.trim())
            .filter(|s| !s.is_empty())
    })
}

fn rule_field_prefixed<'a>(
    obj: &'a serde_json::Map<String, Value>,
    prefix: &str,
    names: &[&str],
) -> Option<&'a str> {
    if !prefix.is_empty() {
        for name in names {
            let key = format!("{prefix}{name}");
            if let Some(v) = obj
                .get(&key)
                .and_then(|v| v.as_str())
                .map(|s| s.trim())
                .filter(|s| !s.is_empty())
            {
                return Some(v);
            }
        }
    }
    rule_field(obj, names)
}

fn rule_home_url(obj: &serde_json::Map<String, Value>) -> Option<String> {
    rule_field(obj, &["主页url", "主页Url", "主页URL", "homeUrl", "主页地址", "域名"])
        .map(|s| s.to_string())
}

fn rule_cate_url_template(obj: &serde_json::Map<String, Value>) -> Option<String> {
    rule_field(
        obj,
        &["分类url", "分类Url", "分类URL", "cateUrl", "分类地址", "分类链接"],
    )
    .map(|s| s.to_string())
}

/// JSON-API rule shape: 数组 is a `j:`/JSON path, so lists come
/// from the 分类url API — 主页url is just the site shell HTML and
/// scraping it yields nothing.
fn rule_is_json_api(obj: &serde_json::Map<String, Value>) -> bool {
    rule_field(obj, &["数组", "列表数组", "分类数组"])
        .is_some_and(is_json_path_rule)
        && rule_cate_url_template(obj).is_some()
}

/// 直接播放 rule: the list link already is the stream address.
fn rule_direct_play(obj: &serde_json::Map<String, Value>) -> bool {
    rule_field(obj, &["直接播放", "directPlay"])
        .is_some_and(|v| matches!(v.trim(), "1" | "true" | "yes"))
}

/// Category value serving the 推荐/home list: the rule's own 推荐
/// category when declared, else the first declared category.
fn preferred_home_category(obj: &serde_json::Map<String, Value>) -> Option<String> {
    let cats = parse_rule_categories(&Value::Object(obj.clone()).to_string());
    cats.iter()
        .find(|c| c.name == "推荐" && c.id != "__latest__")
        .or_else(|| cats.iter().find(|c| c.id != "__latest__"))
        .map(|c| c.id.clone())
}

/// Joins a possibly-relative rule address onto 主页url the way XBPQ
/// spiders do (concatenation), with slash handling so
/// `https://x.example` + `list/1.html` and `https://x.example/` +
/// `/list/1.html` both land right. Absolute addresses pass through.
fn join_rule_url(home: Option<&str>, addr: &str) -> Option<String> {
    let addr = addr.trim();
    if addr.is_empty() {
        return None;
    }
    let lower = addr.to_ascii_lowercase();
    if lower.starts_with("http://") || lower.starts_with("https://") {
        return Some(addr.to_string());
    }
    if let Some(rest) = addr.strip_prefix("//") {
        let scheme = home
            .and_then(|h| Url::parse(h.trim()).ok())
            .map(|u| u.scheme().to_string())
            .unwrap_or_else(|| "https".to_string());
        return Some(format!("{scheme}://{rest}"));
    }
    let home = home?.trim().trim_end_matches('/');
    if home.is_empty() {
        return None;
    }
    if addr.starts_with('/') {
        // Origin + rooted path.
        let origin = Url::parse(home).ok().map(|u| {
            let mut o = format!("{}://{}", u.scheme(), u.host_str().unwrap_or(""));
            if let Some(port) = u.port() {
                o.push_str(&format!(":{port}"));
            }
            o
        })?;
        Some(format!("{origin}{addr}"))
    } else {
        Some(format!("{home}/{addr}"))
    }
}

/// The category page address for `tid`/`page`: 分类url with
/// {cateId}/{catePg} (and common spelling variants) substituted,
/// resolved against 主页url. Without a 分类url the homepage itself
/// is the list page (some rules only carry 主页url + 数组).
/// 分类值 that mean "the homepage list" in XBPQ semantics: empty,
/// the synthesized 推荐 id, or a literal home/all marker. Fetching
/// 分类url with one of these substituted (`/cate/-1.html`,
/// `/cate/推荐-1.html`) lands on a shell/error page — the spider
/// serves these from 主页url instead.
fn is_home_category_value(tid: &str) -> bool {
    matches!(
        tid.trim(),
        "" | "__latest__" | "推荐" | "home" | "index" | "全部" | "all" | "latest" | "首页"
    )
}

fn substitute_page_placeholders(url: &str, page: i32) -> String {
    let mut url = url.to_string();
    for ph in ["{catePg}", "{catepg}", "{page}", "{pg}", "{fypage}"] {
        url = url.replace(ph, &page.to_string());
    }
    strip_placeholders(&url)
}

/// Expands `{{字段}}` / `{字段}` template references to other rule
/// fields — the JSON-API rule family writes 分类url as
/// `{{主页url}}/api/models?tag={cateId}&offset={catePg}`. Without
/// this the literal braces get joined onto 主页url and the fetch
/// lands on the homepage HTML shell instead of the API.
fn expand_rule_field_refs(obj: &serde_json::Map<String, Value>, url: &str) -> String {
    let mut out = url.to_string();
    for name in [
        "主页url", "主页Url", "主页URL", "域名", "分类url", "搜索url", "发布页",
    ] {
        if let Some(value) = rule_field(obj, &[name]) {
            let value = value.trim_end_matches('/');
            out = out
                .replace(&format!("{{{{{name}}}}}"), value)
                .replace(&format!("{{{name}}}"), value);
        }
    }
    out
}

/// The number substituted for {catePg}: 起始页 + (page-1) × 页码倍率.
/// Offset-style APIs declare 起始页 0 / 页码倍率 60 (limit=60&
/// offset={catePg}); plain rules keep 1-based pages.
fn rule_page_value(obj: &serde_json::Map<String, Value>, page: i32) -> i64 {
    let parse = |names: &[&str]| -> Option<i64> {
        rule_field(obj, names).and_then(|v| v.trim().parse::<i64>().ok())
    };
    let mult = parse(&["页码倍率", "倍率"]).filter(|m| *m > 0);
    let start = parse(&["起始页", "起始页码", "startPage"]);
    match (start, mult) {
        (None, None) => page as i64,
        (start, mult) => {
            let start = start.unwrap_or(0);
            let mult = mult.unwrap_or(1);
            start + (page.max(1) as i64 - 1) * mult
        }
    }
}

fn rule_has_page_offset(obj: &serde_json::Map<String, Value>) -> bool {
    rule_field(obj, &["起始页", "起始页码", "startPage", "页码倍率", "倍率"]).is_some()
}

/// UI-safe shape of the category address actually fetched: does
/// the template carry cate/page placeholders, how deep is the
/// path, which query keys — enough to tell "fetched the homepage
/// shell" from "fetched a real category page" without the address.
fn category_url_shape(
    obj: &serde_json::Map<String, Value>,
    tid: &str,
    fetched_url: &str,
) -> String {
    let template = rule_cate_url_template(obj).unwrap_or_default();
    let has_cate = ["{cateId}", "{cateid}", "{tid}", "{id}", "{fyclass}", "{cate_id}"]
        .iter()
        .any(|ph| template.contains(ph));
    let has_page = ["{catePg}", "{page}", "{pg}", "{fypage}"]
        .iter()
        .any(|ph| template.contains(ph));
    let (segments, query_keys) = match Url::parse(fetched_url) {
        Ok(u) => {
            let segments = u
                .path_segments()
                .map(|s| s.filter(|seg| !seg.is_empty()).count())
                .unwrap_or(0);
            let keys: Vec<String> = u
                .query_pairs()
                .map(|(k, _)| k.into_owned())
                .take(6)
                .collect();
            (segments, keys)
        }
        Err(_) => (0, Vec::new()),
    };
    format!(
        "分类url{}cate占位/{}page占位，{}，抓取路径 {segments} 段{}",
        if has_cate { "含" } else { "无" },
        if has_page { "含" } else { "无" },
        if is_home_category_value(tid) {
            "特殊分类值走主页"
        } else {
            "按分类值构造"
        },
        if query_keys.is_empty() {
            String::new()
        } else {
            format!("，query键 {}", query_keys.join("/"))
        }
    )
}

fn build_category_url(
    obj: &serde_json::Map<String, Value>,
    tid: &str,
    page: i32,
) -> Option<String> {
    let home = rule_home_url(obj);
    if is_home_category_value(tid) {
        // 推荐/empty/特殊值: the homepage is the list page.
        return home.map(|h| substitute_page_placeholders(&h, page));
    }
    let template = match rule_cate_url_template(obj) {
        Some(t) => t,
        None => return home.map(|h| substitute_page_placeholders(&h, page)),
    };
    let mut url = expand_rule_field_refs(obj, &template);
    // drpy first-page bracket: `list/{cateId}[_p{catePg}].html`
    // omits the bracketed segment on page 1.
    loop {
        let Some(open) = url.find('[') else { break };
        let Some(close) = url[open..].find(']').map(|i| open + i) else { break };
        let segment = &url[open + 1..close];
        if !segment.contains("{catePg}") && !segment.contains("{page}") && !segment.contains("{pg}") && !segment.contains("{fypage}")
        {
            break;
        }
        let replacement = if page <= 1 { String::new() } else { segment.to_string() };
        url = format!("{}{}{}", &url[..open], replacement, &url[close + 1..]);
    }
    let url = substitute_category_placeholders(obj, tid, page, &url);
    // A template that is only the placeholder, with tid already a
    // full address (spider-provided type_id), is that address.
    join_rule_url(home.as_deref(), &url)
}

/// Substitutes {cateId}/{catePg}/筛选 placeholders in a category
/// address template, including the `{class|default}` spelling
/// （特殊分类链接） where the part after `|` is the value used when
/// no filter default exists.
fn substitute_category_placeholders(
    obj: &serde_json::Map<String, Value>,
    tid: &str,
    page: i32,
    template: &str,
) -> String {
    let mut url = template.to_string();
    let cate_value = encode_cate_value(tid);
    let page_value = rule_page_value(obj, page).to_string();
    for (placeholder, value) in [
        ("{cateId}", cate_value.as_str()),
        ("{cateid}", cate_value.as_str()),
        ("{cate_id}", cate_value.as_str()),
        ("{tid}", cate_value.as_str()),
        ("{id}", cate_value.as_str()),
        ("{typeId}", cate_value.as_str()),
        ("{type_id}", cate_value.as_str()),
        ("{classId}", cate_value.as_str()),
        ("{fyclass}", cate_value.as_str()),
        ("{catePg}", page_value.as_str()),
        ("{catepg}", page_value.as_str()),
        ("{page}", page_value.as_str()),
        ("{pg}", page_value.as_str()),
        ("{fypage}", page_value.as_str()),
    ] {
        url = url.replace(placeholder, value);
    }
    // 筛选 placeholders ({class}/{area}/{year}/…) take the rule's
    // filter defaults, exactly what the spider substitutes when
    // extend is empty; any placeholder left over is dropped rather
    // than fetched literally (a literal `{area}` in the address
    // makes many sites answer with their homepage, footer logos
    // and all).
    let defaults = rule_filter_defaults(obj, tid);
    for (key, value) in &defaults {
        if let Some(v) = value.as_str() {
            url = url.replace(&format!("{{{key}}}"), &encode_cate_value(v));
        }
    }
    // `{key|default}`: filter default when present, else default.
    loop {
        let Some(open) = url.find('{') else { break };
        let Some(close) = url[open..].find('}').map(|i| open + i) else { break };
        let inner = url[open + 1..close].to_string();
        let Some((key, fallback)) = inner.split_once('|') else { break };
        if key.is_empty()
            || !key.chars().all(|c| c.is_ascii_alphanumeric() || c == '_')
        {
            break;
        }
        let value = defaults
            .get(key)
            .and_then(|v| v.as_str())
            .map(|v| encode_cate_value(v))
            .unwrap_or_else(|| encode_cate_value(fallback));
        url = format!("{}{}{}", &url[..open], value, &url[close + 1..]);
    }
    strip_placeholders(&url)
}

/// 特殊分类链接 entry for this category: `名称$url#名称$url`, keyed
/// by category display name. Some categories are not expressible
/// through 分类url at all (the value is a sort key, not a tag, and
/// the generic template answers HTTP 400); the rule carries a
/// bespoke address for them.
fn build_special_category_url(
    obj: &serde_json::Map<String, Value>,
    tid: &str,
    page: i32,
) -> Option<String> {
    let raw = rule_field(obj, &["特殊分类链接", "特殊分类url", "特殊分类"])?;
    let cat_name = parse_rule_categories(&Value::Object(obj.clone()).to_string())
        .into_iter()
        .find(|c| c.id == tid)
        .map(|c| c.name);
    for entry in raw.split('#') {
        let Some((name, template)) = entry.split_once('$') else {
            continue;
        };
        let name = name.trim();
        if name != tid && Some(name) != cat_name.as_deref() {
            continue;
        }
        let expanded = expand_rule_field_refs(obj, template.trim());
        let url = substitute_category_placeholders(obj, tid, page, &expanded);
        let home = rule_home_url(obj);
        return join_rule_url(home.as_deref(), &url);
    }
    None
}

/// Alternate `tid` shapes worth one spider retry each when the
/// synthesized 分类值 came back empty: the full 分类url address,
/// its path+query, and the 分类 display name for this value. Some
/// XBPQ variants key categoryContent by address or name instead of
/// substituting {cateId}. Never repeats `tid` itself.
fn tid_variants(obj: &serde_json::Map<String, Value>, tid: &str, page: i32) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    let mut push = |v: String| {
        let v = v.trim().to_string();
        if !v.is_empty() && v != tid && !out.contains(&v) {
            out.push(v);
        }
    };
    if let Some(url) = build_category_url(obj, tid, page) {
        if let Ok(u) = Url::parse(&url) {
            match u.query() {
                Some(q) => push(format!("{}?{q}", u.path())),
                None => push(u.path().to_string()),
            }
        }
        push(url);
    }
    // 分类 name whose value is this tid.
    for cat in parse_rule_categories(&Value::Object(obj.clone()).to_string()) {
        if cat.id == tid {
            push(cat.name);
        }
    }
    // Encoding shapes: a 分类值 with Chinese/specials may need to
    // reach the spider percent-encoded (it concatenates the tid
    // into 分类url verbatim), and an already-encoded value may
    // need decoding before the spider re-encodes it.
    push(percent_encode(tid));
    push(percent_decode(tid));
    out.truncate(5);
    out
}

/// Percent-encodes only the characters that would break the
/// 分类url a 分类值 is substituted into (space, `&`, `#`, `?`, …).
/// `/` and existing `%XX` pass through (path-like values stay
/// path-like); non-ASCII is left for the URL parser, which encodes
/// it the same way a browser would.
fn encode_cate_value(value: &str) -> String {
    let mut out = String::with_capacity(value.len());
    for c in value.chars() {
        if matches!(
            c,
            ' ' | '&' | '#' | '?' | '+' | '"' | '<' | '>' | '\\' | '^' | '`' | '{' | '}' | '|'
        ) || (c as u32) < 0x20
        {
            for b in c.to_string().bytes() {
                out.push_str(&format!("%{b:02X}"));
            }
        } else {
            out.push(c);
        }
    }
    out
}

/// Drops leftover `{placeholder}` segments from a 分类url template.
fn strip_placeholders(url: &str) -> String {
    let mut out = String::with_capacity(url.len());
    let mut rest = url;
    while let Some(open) = rest.find('{') {
        let Some(close) = rest[open..].find('}').map(|i| open + i) else { break };
        let inner = &rest[open + 1..close];
        if !inner.is_empty()
            && inner.chars().all(|c| c.is_ascii_alphanumeric() || c == '_')
        {
            out.push_str(&rest[..open]);
            rest = &rest[close + 1..];
        } else {
            out.push_str(&rest[..=open]);
            rest = &rest[open + 1..];
        }
    }
    out.push_str(rest);
    out
}

/// 筛选 defaults from the rule as an `extend` object: the first
/// value of each filter for this tid (or `*` / the only entry).
/// Forms: `筛选: {tid: [{key, name, value: [{n, v}, …]}]}` (XBPQ),
/// a bare filter array, or a plain `{key: value}` map.
fn rule_filter_defaults(
    obj: &serde_json::Map<String, Value>,
    tid: &str,
) -> serde_json::Map<String, Value> {
    let mut out = serde_json::Map::new();
    let Some(filters) = obj
        .get("筛选")
        .or_else(|| obj.get("分类筛选"))
        .or_else(|| obj.get("filter"))
        .or_else(|| obj.get("filters"))
    else {
        return out;
    };
    let entries: Vec<Value> = match filters {
        Value::Array(arr) => arr.clone(),
        Value::Object(map) => {
            let picked = map
                .get(tid)
                .or_else(|| map.get("*"))
                .or_else(|| map.values().next());
            match picked {
                Some(Value::Array(arr)) => arr.clone(),
                Some(Value::Object(simple)) => {
                    for (k, v) in simple {
                        if let Some(s) = v.as_str() {
                            out.insert(k.clone(), Value::String(s.to_string()));
                        }
                    }
                    return out;
                }
                _ => {
                    for (k, v) in map {
                        if let Some(s) = v.as_str() {
                            out.insert(k.clone(), Value::String(s.to_string()));
                        }
                    }
                    return out;
                }
            }
        }
        _ => return out,
    };
    for entry in &entries {
        let Some(map) = entry.as_object() else { continue };
        let Some(key) = ["key", "name", "字段"]
            .iter()
            .find_map(|k| map.get(*k).and_then(|v| v.as_str()))
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
        else {
            continue;
        };
        let value = match map.get("value").or_else(|| map.get("值")) {
            Some(Value::Array(values)) => values.first().and_then(|first| match first {
                Value::Object(v) => ["v", "value", "值"]
                    .iter()
                    .find_map(|k| v.get(*k).and_then(|x| x.as_str()))
                    .map(|s| s.to_string()),
                Value::String(s) => Some(s.clone()),
                _ => None,
            }),
            Some(Value::String(s)) => Some(s.clone()),
            _ => ["v", "default", "默认值"]
                .iter()
                .find_map(|k| map.get(*k).and_then(|x| x.as_str()))
                .map(|s| s.to_string()),
        };
        if let Some(value) = value {
            out.insert(key, Value::String(value));
        }
    }
    out
}

/// Alternate `categoryContent` parameter shapes worth one spider
/// retry each after the Android-shaped call (tid, page, true, `{}`)
/// came back empty: 筛选 defaults as extend, `filter: false`, and
/// a 0-based first page. Never repeats the original shape.
fn category_param_variants(
    obj: &serde_json::Map<String, Value>,
    tid: &str,
    page: i32,
) -> Vec<(String, bool, Value)> {
    let mut out: Vec<(String, bool, Value)> = Vec::new();
    let defaults = rule_filter_defaults(obj, tid);
    if !defaults.is_empty() {
        out.push((page.to_string(), true, Value::Object(defaults)));
    }
    out.push((page.to_string(), false, json!({})));
    if page == 1 {
        out.push(("0".to_string(), true, json!({})));
    }
    out
}

/// Salvages a spider category list the strict vod_* mapper dropped:
/// alias field names (`name`/`id`/`pic`/…) and a list nested under
/// `data`/`result`/`items` instead of `list`. Only runs when the
/// standard mapping found nothing, so a spider that did answer is
/// never replaced by the host scrape.
fn salvage_spider_items(resp: &Value, site_key: &str) -> Vec<MediaItem> {
    fn find_list(value: &Value, depth: usize) -> Option<&Vec<Value>> {
        let obj = value.as_object()?;
        for key in ["list", "data", "result", "items", "rows"] {
            match obj.get(key) {
                Some(Value::Array(arr)) if arr.iter().any(|v| v.is_object()) => {
                    return Some(arr);
                }
                Some(inner) if depth < 2 => {
                    if let Some(arr) = find_list(inner, depth + 1) {
                        return Some(arr);
                    }
                }
                _ => {}
            }
        }
        None
    }
    fn field<'a>(obj: &'a serde_json::Map<String, Value>, names: &[&str]) -> String {
        names
            .iter()
            .find_map(|n| match obj.get(*n) {
                Some(Value::String(s)) if !s.trim().is_empty() => Some(s.trim().to_string()),
                Some(Value::Number(n)) => Some(n.to_string()),
                _ => None,
            })
            .unwrap_or_default()
    }
    let Some(list) = find_list(resp, 0) else {
        return Vec::new();
    };
    let mut out = Vec::new();
    for entry in list {
        let Some(map) = entry.as_object() else { continue };
        let id = field(map, &["vod_id", "id", "url", "link", "href"]);
        let title = field(map, &["vod_name", "name", "title", "vod_title"]);
        if id.is_empty() || title.is_empty() {
            continue;
        }
        let cover = field(map, &["vod_pic", "pic", "img", "cover", "image", "thumb"]);
        let cover = cover
            .strip_prefix("//")
            .map(|rest| format!("https://{rest}"))
            .unwrap_or(cover);
        out.push(MediaItem {
            id,
            plugin_id: site_key.to_string(),
            title: clean_title(&title),
            cover,
            remarks: field(map, &["vod_remarks", "remarks", "note", "subtitle", "status"]),
            kind: Some(PluginType::Video),
            ..Default::default()
        });
        if out.len() >= RULE_LIST_MAX_ITEMS {
            break;
        }
    }
    out
}

const RULE_PAGE_MAX_BYTES: usize = 4 * 1024 * 1024;
const RULE_LIST_MAX_ITEMS: usize = 200;

/// Dev/demo escape hatch: `IDJ_TVBOX_ALLOW_PRIVATE=1` lets the host
/// rule/category fetch reach loopback/LAN addresses (local mock
/// pages, self-hosted rule servers). Off by default; only the
/// person launching the app can set it — subscription configs
/// cannot.
fn allow_private_tvbox() -> bool {
    std::env::var("IDJ_TVBOX_ALLOW_PRIVATE")
        .is_ok_and(|v| matches!(v.trim(), "1" | "true" | "yes"))
}

impl JarRuntime {
    /// Host scrape of one category page per the rule. Returns the
    /// items, the page count (rule 页码 when parseable, else
    /// page+1 while a {catePg} template keeps yielding items, else
    /// 1) and a UI-safe fetch diagnostic (status / bytes / block
    /// count — never the address). `Err` carries the diagnostic.
    /// API discovery for SPA-shell category pages: same-site list
    /// endpoints named in the page scripts, fetched GET with the
    /// rule headers and mined for a JSON item list. Failures are
    /// silent (diagnostic counts only, never an address).
    async fn api_discovery_items(
        &self,
        site: &MacCmsSite,
        obj: &serde_json::Map<String, Value>,
        html: &str,
        page_url: &str,
    ) -> (Vec<MediaItem>, String) {
        self.api_discovery_items_from_texts(site, obj, &script_texts(html), page_url)
            .await
    }

    /// API discovery over arbitrary script texts (inline scripts or
    /// fetched external JS files). The diagnostic always carries
    /// the attempt count — including 0, which is exactly the case
    /// that used to vanish from the error text and made the last
    /// screenshot unreadable （接口发现没触发还是没命中分不清）.
    async fn api_discovery_items_from_texts(
        &self,
        site: &MacCmsSite,
        obj: &serde_json::Map<String, Value>,
        texts: &[String],
        page_url: &str,
    ) -> (Vec<MediaItem>, String) {
        let urls = discover_api_urls_from_texts(texts, page_url);
        let mut tried = 0usize;
        for url in &urls {
            tried += 1;
            let Ok((body, final_url, _)) = fetch_rule_page(url, obj).await else {
                continue;
            };
            let (mut items, _) = match parse_json_page(&body) {
                Some(json) => json_items_from_value(&json, &final_url, &site.key, Some(obj)),
                None => embedded_json_items(&body, &final_url, &site.key, Some(obj)),
            };
            if !items.is_empty() {
                for it in &mut items {
                    it.cover = self.rewrite_cover(site, &it.cover);
                }
                return (
                    items,
                    format!("接口发现尝试 {tried} 个，命中列表"),
                );
            }
        }
        (Vec::new(), format!("接口发现尝试 {tried} 个，未命中"))
    }

    /// Last degradation layer for a page whose DOM/scripts carry no
    /// list: same-site `<iframe>` documents (the list is framed),
    /// a meta-refresh target (age-gate / redirect shells), and
    /// same-site external JS files (the SSR state or the API call
    /// lives in a bundle, not inline). Each fetched document goes
    /// through the same rule-list parse / embedded mining / API
    /// discovery as the main page. Caps keep a pathological page
    /// from fanning out; diagnostics carry attempt counts only.
    async fn page_resource_items(
        &self,
        site: &MacCmsSite,
        obj: &serde_json::Map<String, Value>,
        html: &str,
        page_url: &str,
        page: i32,
    ) -> (Vec<MediaItem>, String) {
        let (iframe_urls, script_urls, refresh_url) = page_resource_urls(html, page_url);
        let mut iframe_tried = 0usize;
        let mut js_tried = 0usize;
        let mut diag_parts: Vec<String> = Vec::new();

        // Meta refresh first: the fetched page is a shell that
        // immediately bounces to the real list page.
        if let Some(refresh) = refresh_url {
            if refresh != page_url {
                if let Ok((body, final_url, _)) = fetch_rule_page(&refresh, obj).await {
                    let (items, _, _, _) =
                        parse_rule_list(obj, &body, &final_url, &site.key, page);
                    if !items.is_empty() {
                        return (items, "meta刷新页命中列表".to_string());
                    }
                    let (api_items, _) = self
                        .api_discovery_items(site, obj, &body, &final_url)
                        .await;
                    if !api_items.is_empty() {
                        return (api_items, "meta刷新页接口命中列表".to_string());
                    }
                }
            }
            diag_parts.push("meta刷新页未命中".to_string());
        }

        for url in iframe_urls.iter().take(4) {
            iframe_tried += 1;
            let Ok((body, final_url, _)) = fetch_rule_page(url, obj).await else {
                continue;
            };
            let (mut items, _, _, _) =
                parse_rule_list(obj, &body, &final_url, &site.key, page);
            if items.is_empty() {
                let (api_items, _) = self
                    .api_discovery_items(site, obj, &body, &final_url)
                    .await;
                items = api_items;
            }
            if !items.is_empty() {
                for it in &mut items {
                    it.cover = self.rewrite_cover(site, &it.cover);
                }
                diag_parts.push(format!("iframe尝试 {iframe_tried} 个，命中列表"));
                return (items, diag_parts.join("，"));
            }
        }
        diag_parts.push(format!("iframe尝试 {iframe_tried} 个，未命中"));

        // External JS: mine the bundle text for embedded state
        // first, then run API discovery over all fetched bundles
        // (the fetch/axios call is usually in the app chunk).
        let mut js_texts: Vec<String> = Vec::new();
        for url in script_urls.iter().take(6) {
            js_tried += 1;
            let Ok((body, _final_url, _)) = fetch_rule_page(url, obj).await else {
                continue;
            };
            if body.len() > 2 * 1024 * 1024 {
                continue;
            }
            let (mut items, _) =
                embedded_json_items_from_texts(&[body.clone()], page_url, &site.key, Some(obj));
            if !items.is_empty() {
                for it in &mut items {
                    it.cover = self.rewrite_cover(site, &it.cover);
                }
                diag_parts.push(format!("外部JS尝试 {js_tried} 个，命中列表"));
                return (items, diag_parts.join("，"));
            }
            js_texts.push(body);
        }
        if !js_texts.is_empty() {
            let (api_items, api_diag) = self
                .api_discovery_items_from_texts(site, obj, &js_texts, page_url)
                .await;
            if !api_items.is_empty() {
                diag_parts.push(format!("外部JS尝试 {js_tried} 个，{api_diag}"));
                return (api_items, diag_parts.join("，"));
            }
            diag_parts.push(format!("外部JS尝试 {js_tried} 个，未命中，{api_diag}"));
        } else {
            diag_parts.push(format!("外部JS尝试 {js_tried} 个，未命中"));
        }
        (Vec::new(), diag_parts.join("，"))
    }

    async fn host_rule_category(
        &self,
        site: &MacCmsSite,
        obj: &serde_json::Map<String, Value>,
        tid: &str,
        page: i32,
    ) -> Result<(Vec<MediaItem>, i32, String), String> {
        let Some(url) = build_category_url(obj, tid, page) else {
            return Err("规则无分类url/主页url，无法抓取".to_string());
        };
        let shape = category_url_shape(obj, tid, &url);
        let scrape = self.host_rule_scrape(site, obj, &url, page).await;
        let (items, pagecount, diag) = match scrape {
            Ok((items, pagecount, diag)) => (items, pagecount, format!("{shape}，{diag}")),
            Err(err) => {
                // 分类url cannot express this category (HTTP 400
                // shape): the rule's 特殊分类链接 may carry a
                // bespoke address for it.
                if let Some(special) = build_special_category_url(obj, tid, page) {
                    if special != url {
                        if let Ok((items, pagecount, diag)) =
                            self.host_rule_scrape(site, obj, &special, page).await
                        {
                            if !items.is_empty() {
                                return Ok((
                                    items,
                                    pagecount,
                                    format!("{shape}，特殊分类链接命中，{diag}"),
                                ));
                            }
                        }
                    }
                }
                return Err(err);
            }
        };
        if !items.is_empty() || page != 1 {
            return Ok((items, pagecount, diag));
        }
        if let Some(special) = build_special_category_url(obj, tid, page) {
            if special != url {
                if let Ok((items, pagecount, diag)) =
                    self.host_rule_scrape(site, obj, &special, page).await
                {
                    if !items.is_empty() {
                        return Ok((
                            items,
                            pagecount,
                            format!("{shape}，特殊分类链接命中，{diag}"),
                        ));
                    }
                }
            }
        }
        // Some 分类url templates are 0-based ({catePg} starts at 0);
        // page 1 of those is an error/empty page. One retry with
        // pg=0 before giving up — only when the template actually
        // carries a page placeholder that changes the address.
        // Rules declaring 起始页/页码倍率 already encode the offset.
        if !rule_has_page_offset(obj) {
            if let Some(url0) = build_category_url(obj, tid, 0) {
                if url0 != url {
                    if let Ok((items0, pagecount0, diag0)) =
                        self.host_rule_scrape(site, obj, &url0, page).await
                    {
                        if !items0.is_empty() {
                            return Ok((items0, pagecount0, format!("{shape}，{diag0}")));
                        }
                    }
                }
            }
        }
        Ok((items, pagecount, diag))
    }

    /// Fetches `url` and parses it as a rule list page (category
    /// page or homepage). Same return contract as
    /// [`JarRuntime::host_rule_category`].
    async fn host_rule_scrape(
        &self,
        site: &MacCmsSite,
        obj: &serde_json::Map<String, Value>,
        url: &str,
        page: i32,
    ) -> Result<(Vec<MediaItem>, i32, String), String> {
        let (html, final_url, fetch_diag) = fetch_rule_page(url, obj).await?;
        let (mut items, pagecount, _blocks, list_diag) =
            parse_rule_list(obj, &html, &final_url, &site.key, page);
        let mut list_diag = list_diag;
        if items.is_empty() {
            let (api_items, api_diag) =
                self.api_discovery_items(site, obj, &html, &final_url).await;
            list_diag = format!("{list_diag}，{api_diag}");
            items = api_items;
            if items.is_empty() {
                // List framed in an iframe, behind a meta refresh,
                // or in an external JS bundle / its API call.
                let (res_items, res_diag) = self
                    .page_resource_items(site, obj, &html, &final_url, page)
                    .await;
                list_diag = format!("{list_diag}，{res_diag}");
                items = res_items;
            }
        }
        for it in &mut items {
            it.cover = self.rewrite_cover(site, &it.cover);
        }
        Ok((
            items,
            pagecount,
            format!("{fetch_diag}，{list_diag}"),
        ))
    }
}

/// Fetches a rule page the way the spider would see it: app proxy
/// policy, mobile browser UA (or the rule's own 请求头/UA), 主页url
/// as Referer, redirects followed, private hosts blocked before
/// and after redirects, body capped, charset from the rule's
/// 编码 field / Content-Type / <meta> / GB18030 fallback.
async fn fetch_rule_page(
    url: &str,
    obj: &serde_json::Map<String, Value>,
) -> Result<(String, String, String), String> {
    let parsed = Url::parse(url).map_err(|_| "分类页地址无效".to_string())?;
    if !matches!(parsed.scheme(), "http" | "https") {
        return Err("分类页地址无效".to_string());
    }
    if !allow_private_tvbox() && is_blocked_private_host(parsed.host_str().unwrap_or("")) {
        return Err("分类页为内网地址，已拦截".to_string());
    }
    let mut builder = reqwest::Client::builder()
        .timeout(Duration::from_secs(20))
        .user_agent("Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36");
    builder = crate::net_proxy::apply_proxy_policy(builder);
    let client = builder.build().map_err(|e| format!("抓取失败：{e}"))?;
    let mut req = client
        .get(url)
        .header(reqwest::header::ACCEPT, "text/html,application/xhtml+xml,*/*;q=0.8")
        .header(reqwest::header::ACCEPT_LANGUAGE, "zh-CN,zh;q=0.9");
    if let Some(home) = rule_home_url(obj) {
        if home.starts_with("http") {
            req = req.header(reqwest::header::REFERER, home);
        }
    }
    for (name, value) in rule_headers(obj) {
        if let (Ok(n), Ok(v)) = (
            reqwest::header::HeaderName::from_bytes(name.as_bytes()),
            reqwest::header::HeaderValue::from_str(&value),
        ) {
            req = req.header(n, v);
        }
    }
    let resp = req.send().await.map_err(|_| "网络请求出错".to_string())?;
    let final_url = resp.url().to_string();
    if !allow_private_tvbox() && is_blocked_private_host(resp.url().host_str().unwrap_or("")) {
        return Err("跳转到内网地址，已拦截".to_string());
    }
    let status = resp.status().as_u16();
    let charset = resp
        .headers()
        .get(reqwest::header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .and_then(|ct| {
            ct.split(';').skip(1).find_map(|part| {
                part.trim()
                    .strip_prefix("charset=")
                    .map(|c| c.trim_matches('"').to_string())
            })
        });
    let mut body: Vec<u8> = Vec::new();
    let mut stream = resp.bytes_stream();
    while let Some(chunk) = stream.next().await {
        let chunk = chunk.map_err(|_| "网络请求出错".to_string())?;
        if body.len() + chunk.len() > RULE_PAGE_MAX_BYTES {
            return Err(format!("HTTP {status}，页面过大"));
        }
        body.extend_from_slice(&chunk);
    }
    if !(200..300).contains(&status) {
        return Err(format!("HTTP {status}，长度 {} 字节", body.len()));
    }
    let rule_charset = rule_field(obj, &["编码", "charset", "encoding"]);
    let (text, decode_note) = decode_page_bytes(&body, rule_charset.or(charset.as_deref()));
    Ok((
        text,
        final_url,
        format!("HTTP {status}，长度 {} 字节{decode_note}", body.len()),
    ))
}

/// Extra request headers from the rule: 请求头 as an object or as
/// `Name: value` lines separated by `#`/newline, plus a bare
/// User-Agent/UA field. Host/Cookie/Content-Length are dropped.
fn rule_headers(obj: &serde_json::Map<String, Value>) -> Vec<(String, String)> {
    rule_headers_from(obj, &["请求头", "headers"])
}

/// Playback headers: 播放请求头 when the rule carries it, else 请求头.
fn rule_play_headers(obj: &serde_json::Map<String, Value>) -> Vec<(String, String)> {
    let play = rule_headers_from(obj, &["播放请求头", "playHeaders"]);
    if play.is_empty() {
        rule_headers(obj)
    } else {
        play
    }
}

fn rule_headers_from(
    obj: &serde_json::Map<String, Value>,
    keys: &[&str],
) -> Vec<(String, String)> {
    let mut out: Vec<(String, String)> = Vec::new();
    let mut push = |name: &str, value: &str| {
        let name = name.trim();
        // `Origin${{主页url}}#Referer${{主页url}}`: field refs in
        // header values expand like they do in URL templates; an
        // unresolved placeholder must never reach the player as a
        // literal Referer (non-ASCII, and the CDN answers 403).
        let expanded = expand_rule_field_refs(obj, value.trim());
        let value = expanded.trim();
        if name.is_empty()
            || value.is_empty()
            || value.contains("{{")
            || matches!(
                name.to_ascii_lowercase().as_str(),
                "host" | "cookie" | "content-length" | "connection"
            )
            || out.iter().any(|(n, _)| n.eq_ignore_ascii_case(name))
        {
            return;
        }
        out.push((name.to_string(), value.to_string()));
    };
    match keys.iter().find_map(|k| obj.get(*k)) {
        Some(Value::Object(map)) => {
            for (k, v) in map {
                if let Some(s) = v.as_str() {
                    push(k, s);
                }
            }
        }
        Some(Value::String(text)) => {
            // XBPQ spelling: `User-Agent$…#Origin$…#Referer$…`
            // (`$` separates name/value, `#` separates pairs; the
            // UA value itself carries `;`). Plain `Name: value`
            // lines are the other common form.
            for part in text.split(['#', '\n']) {
                let part = part.trim();
                if let Some((name, value)) = part.split_once('$') {
                    push(name, value);
                } else if let Some((name, value)) = part.split_once(':') {
                    push(name, value);
                }
            }
        }
        _ => {}
    }
    if let Some(ua) = rule_field(obj, &["User-Agent", "userAgent", "UA", "ua"]) {
        push("User-Agent", ua);
    }
    out.truncate(16);
    out
}

/// Page decoding: rule/Content-Type charset first, then a <meta
/// charset> sniff, then UTF-8 with GB18030 fallback (GBK category
/// pages are the norm for this rule family).
fn decode_page_bytes(bytes: &[u8], charset: Option<&str>) -> (String, &'static str) {
    if let Some(label) = charset {
        if let Some(encoding) = encoding_rs::Encoding::for_label(label.trim().as_bytes()) {
            let (text, _, _) = encoding.decode(bytes);
            return (text.into_owned(), "");
        }
    }
    let head = String::from_utf8_lossy(&bytes[..bytes.len().min(4096)]).to_ascii_lowercase();
    if let Some(pos) = head.find("charset") {
        let tail = &head[pos + "charset".len()..];
        let label: String = tail
            .trim_start_matches(['=', ' ', '"', '\''])
            .chars()
            .take_while(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '_'))
            .collect();
        if let Some(encoding) = encoding_rs::Encoding::for_label(label.as_bytes()) {
            if encoding != encoding_rs::UTF_8 {
                let (text, _, _) = encoding.decode(bytes);
                return (text.into_owned(), "（按页面声明编码解码）");
            }
        }
    }
    decode_rule_bytes(bytes, None)
}

/// Parses one category page with the rule fields into poster-wall
/// items. Item id is the resolved detail link (detail retries the
/// relative shapes); cover/remarks resolved/cleaned; duplicates by
/// link dropped. Also returns the page count and the 数组 block
/// count for diagnostics.
///
/// Strictness contract: when the rule carries an 数组 field and it
/// cuts at least one block, only those blocks become items — never
/// the generic anchor scrape. The generic heuristic runs only when
/// the 数组 field is missing or cuts zero blocks, and it filters
/// footer/nav/partner-logo regions (the failure that put
/// rta-logo/asacp-style cooperation logos on the poster wall).
fn parse_rule_list(
    obj: &serde_json::Map<String, Value>,
    html: &str,
    page_url: &str,
    site_key: &str,
    page: i32,
) -> (Vec<MediaItem>, i32, usize, String) {
    parse_rule_list_prefixed(obj, html, page_url, site_key, page, "")
}

/// UI-safe shape of an 数组 rule: spelling kind + length only,
/// never the rule text itself.
fn array_rule_shape(rule: Option<&str>) -> String {
    let Some(rule) = rule.map(str::trim).filter(|r| !r.is_empty()) else {
        return "无数组规则".to_string();
    };
    let len = rule.chars().count();
    let kind = if rule.contains("||") {
        "备选规则"
    } else if is_json_path_rule(rule) {
        "JSON路径"
    } else if rule.contains("&&") {
        let before = rule.split("&&").next().unwrap_or("").trim();
        if before.starts_with('<') {
            "字面标签切分"
        } else if is_selector_like(before) {
            "选择器配对"
        } else {
            "字面切分"
        }
    } else if rule.starts_with('<') && rule.contains('(') {
        "正则"
    } else if rule.starts_with('<') {
        "字面标签"
    } else if rule.contains('(') && rule.contains(')') {
        "正则/选择器伪类"
    } else {
        "选择器"
    };
    format!("数组规则{kind}（长度 {len}）")
}

/// Items from rule blocks (数组 blocks or inferred containers):
/// field rules first, common attribute/key shapes as fallback,
/// footer-logo junk filtered, duplicates by link dropped.
#[allow(clippy::too_many_arguments)]
fn items_from_blocks(
    blocks: &[String],
    title_rule: Option<&str>,
    pic_rule: Option<&str>,
    link_rule: Option<&str>,
    remarks_rule: Option<&str>,
    page_url: &str,
    site_key: &str,
    direct_play: bool,
) -> Vec<MediaItem> {
    let mut items: Vec<MediaItem> = Vec::new();
    let mut seen: Vec<String> = Vec::new();
    for block in blocks {
        if items.len() >= RULE_LIST_MAX_ITEMS {
            break;
        }
        let block_json = parse_json_page(block);
        let field = |rule: Option<&str>, keys: &[&str]| -> Option<String> {
            if let Some(json) = &block_json {
                if let Some(r) = rule {
                    if let Some(v) = eval_json_field_template(json, r) {
                        return Some(v);
                    }
                    if let Some(v) = json_field(json, r) {
                        return Some(v);
                    }
                }
                for key in keys {
                    if let Some(v) = json_field(json, key) {
                        return Some(v);
                    }
                }
            }
            rule.and_then(|r| extract_rule_first(block, r))
                .filter(|s| !s.trim().is_empty())
        };
        // 直接播放 JSON-API rules often synthesize the stream
        // address from a `+j:id+` template on a stale/protected
        // CDN host while the API item itself carries the playable
        // playlist (`hlsPlaylist`). Prefer the API-provided
        // playlist over the synthesized template; an explicit
        // `j:` link rule still wins.
        let api_playlist = if direct_play
            && link_rule.is_none_or(|r| r.contains("+j:") || r.contains("+J:"))
        {
            block_json.as_ref().and_then(|json| {
                [
                    "hlsPlaylist",
                    "hls_playlist",
                    "hlsUrl",
                    "playUrl",
                    "play_url",
                    "streamUrl",
                    "stream_url",
                    "playlist",
                    "m3u8",
                ]
                .iter()
                .find_map(|key| json_field(json, key))
                .filter(|v| {
                    let l = v.to_ascii_lowercase();
                    (l.starts_with("http://") || l.starts_with("https://"))
                        && l.contains(".m3u8")
                })
            })
        } else {
            None
        };
        let link_raw = api_playlist
            .or_else(|| field(link_rule, &["url", "link", "href", "vod_id", "id"]))
            .or_else(|| attr_value(block, "href"))
            .or_else(|| attr_value(block, "data-href"))
            .or_else(|| attr_value(block, "data-url"));
        let Some(link) = link_raw.and_then(|l| resolve_item_link(page_url, &l, block)) else {
            continue;
        };
        if seen.contains(&link) {
            continue;
        }
        let title = field(title_rule, &["name", "title", "vod_name"])
            .filter(|s| !clean_text(s).is_empty())
            .or_else(|| attr_value(block, "title"))
            .or_else(|| attr_value(block, "alt"))
            .unwrap_or_default();
        let title: String = clean_title(&title).chars().take(120).collect();
        if title.is_empty() {
            continue;
        }
        let rule_cover = field(pic_rule, &["pic", "img", "cover", "image", "vod_pic", "thumb"]);
        let cover = pick_cover(block, pic_rule, rule_cover.as_deref())
            .or_else(|| background_image_url(block))
            .and_then(|c| resolve_page_url(page_url, first_srcset_url(&c)))
            .unwrap_or_default();
        let mut remarks: String = clean_text(
            &field(remarks_rule, &["remarks", "note", "subtitle", "vod_remarks", "status"])
                .unwrap_or_default(),
        )
        .chars()
        .take(60)
        .collect();
        if remarks.is_empty() && block_json.is_none() {
            // Inferred containers / missing 副标题 rule: leftover
            // block text (status line) is the remarks.
            let rest = clean_text(block).replacen(&title, "", 1);
            let rest = clean_text(&rest);
            if !rest.is_empty() && rest.chars().count() <= 60 {
                remarks = rest;
            }
        }
        if is_junk_item(&title, &link, &cover, &remarks, page_url) {
            continue;
        }
        seen.push(link.clone());
        items.push(MediaItem {
            id: link,
            plugin_id: site_key.to_string(),
            title,
            cover,
            remarks,
            kind: Some(PluginType::Video),
            ..Default::default()
        });
    }
    items
}

/// `background-image:url(…)` cover from an inline style.
fn background_image_url(block: &str) -> Option<String> {
    let lower = block.to_ascii_lowercase();
    let pos = lower.find("background")?;
    let tail = &block[pos..];
    let url_pos = tail.to_ascii_lowercase().find("url(")?;
    let rest = tail[url_pos + 4..].trim_start_matches(['"', '\'', ' ']);
    let end = rest.find(['"', '\'', ')'])?;
    let value = rest[..end].trim();
    is_real_cover(value).then(|| value.to_string())
}

/// List parse with a field prefix （搜索/首页）: prefixed fields
/// （搜索数组/搜索标题/…) win, unprefixed 数组/标题/… are the fallback,
/// matching XBPQ/HBPQ rule conventions. Returns items, page count,
/// 数组 block count and a UI-safe diagnostic (rule shape, page
/// a/img counts, inferred/heuristic candidate counts — never an
/// address or the rule text).
fn parse_rule_list_prefixed(
    obj: &serde_json::Map<String, Value>,
    html: &str,
    page_url: &str,
    site_key: &str,
    page: i32,
    prefix: &str,
) -> (Vec<MediaItem>, i32, usize, String) {
    let array_rule = rule_field_prefixed(
        obj,
        prefix,
        &["数组", "列表数组", "分类数组", "列表", "首页数组"],
    );
    let json_page = parse_json_page(html);
    let blocks: Vec<String> = match (array_rule, &json_page) {
        (Some(rule), Some(json)) if is_json_path_rule(rule) => json_path_blocks(json, rule),
        (Some(rule), _) => extract_rule_all(html, rule),
        (None, _) => Vec::new(),
    };
    let block_count = blocks.len();
    let title_rule = rule_field_prefixed(obj, prefix, &["标题", "名称", "title", "name", "vod_name"]);
    let pic_rule = rule_field_prefixed(obj, prefix, &["图片", "封面", "pic", "img", "vod_pic", "图片链接"]);
    let link_rule = rule_field_prefixed(
        obj,
        prefix,
        &["链接", "地址", "url", "link", "vod_id", "详情链接", "播放链接"],
    );
    let remarks_rule = rule_field_prefixed(
        obj,
        prefix,
        &["副标题", "备注", "remarks", "vod_remarks", "状态", "更新"],
    );

    let mut items = items_from_blocks(
        &blocks, title_rule, pic_rule, link_rule, remarks_rule, page_url, site_key,
        rule_direct_play(obj),
    );
    let mut inferred_candidates = 0usize;
    let mut heuristic_candidates = 0usize;
    let mut embedded_candidates = 0usize;

    if items.is_empty() && (array_rule.is_none() || block_count == 0) {
        // 数组 cut nothing on a page that plainly has content:
        // degrade in steps instead of returning empty.
        // 1) Ancestor inference: repeated containers around the
        //    field rules' link/title/cover matches.
        if json_page.is_none() {
            let (inferred, candidates) = inferred_rule_blocks(html, page_url);
            inferred_candidates = candidates;
            if !inferred.is_empty() {
                items = items_from_blocks(
                    &inferred, title_rule, pic_rule, link_rule, remarks_rule, page_url, site_key,
                    rule_direct_play(obj),
                );
            }
        }
        // 2) Generic heuristic (footer/nav/partner filtered).
        if items.is_empty() {
            if let Some(json) = &json_page {
                let heuristic = json_heuristic_blocks(json);
                heuristic_candidates = heuristic.len();
                items = items_from_blocks(
                    &heuristic, title_rule, pic_rule, link_rule, remarks_rule, page_url, site_key,
                    rule_direct_play(obj),
                );
            } else {
                let (generic, candidates) = generic_anchor_items_diag(html, page_url);
                heuristic_candidates = candidates;
                let mut seen: Vec<String> = Vec::new();
                for (title, link, cover, remarks) in generic {
                    if items.len() >= RULE_LIST_MAX_ITEMS {
                        break;
                    }
                    let Some(link) = resolve_page_url(page_url, &link) else {
                        continue;
                    };
                    if seen.contains(&link) {
                        continue;
                    }
                    let cover = resolve_page_url(page_url, &cover).unwrap_or_default();
                    let title: String = clean_title(&title).chars().take(120).collect();
                    let remarks: String = clean_text(&remarks).chars().take(60).collect();
                    if title.is_empty()
                        || is_junk_item(&title, &link, &cover, &remarks, page_url)
                    {
                        continue;
                    }
                    seen.push(link.clone());
                    items.push(MediaItem {
                        id: link,
                        plugin_id: site_key.to_string(),
                        title,
                        cover,
                        remarks,
                        kind: Some(PluginType::Video),
                        ..Default::default()
                    });
                }
            }
        }
    }

    if items.is_empty() && (array_rule.is_none() || block_count == 0) && json_page.is_none() {
        // 3) Embedded JSON mining: a big page with few <img> keeps
        //    its list in SSR state (window.__NUXT__/__NEXT_DATA__,
        //    var list = [...]) instead of DOM cards.
        let (embedded, candidates) = embedded_json_items(html, page_url, site_key, Some(obj));
        embedded_candidates = candidates;
        items = embedded;
    }

    let pagecount = rule_pagecount(obj, html).unwrap_or_else(|| {
        let has_pg = rule_cate_url_template(obj)
            .is_some_and(|t| t.contains("{catePg}") || t.contains("{page}") || t.contains("{pg}"));
        if has_pg && !items.is_empty() {
            page + 1
        } else {
            page.max(1)
        }
    });
    let (a_count, img_count) = page_anchor_img_counts(html);
    let diag = format!(
        "{}，数组块 {block_count} 个，页面 a {a_count} 个/img {img_count} 个，推断候选 {inferred_candidates} 个，启发式候选 {heuristic_candidates} 个，内嵌JSON候选 {embedded_candidates} 个，{}",
        array_rule_shape(array_rule),
        page_shape_diag(html)
    );
    (items, pagecount.max(page), block_count, diag)
}

/// Anchor/image counts for diagnostics (DOM count, capped scan).
fn page_anchor_img_counts(html: &str) -> (usize, usize) {
    if html.trim_start().starts_with('{') || html.trim_start().starts_with('[') {
        return (0, 0);
    }
    let doc = scraper::Html::parse_document(html);
    let count = |sel: &str| {
        scraper::Selector::parse(sel)
            .map(|s| doc.select(&s).count())
            .unwrap_or(0)
    };
    (count("a[href]"), count("img"))
}

/// Detail page parse per XBPQ/HBPQ rule fields: 详情标题/二级标题，
/// 详情图片， 简介/详情， 线路数组/线路标题， 播放数组/播放标题/
/// 播放链接 (HBPQ 二级* aliases included). Episode id is the
/// resolved play-page link, resolved again by `engine_play`.
fn parse_rule_detail(
    site: &MacCmsSite,
    obj: &serde_json::Map<String, Value>,
    html: &str,
    page_url: &str,
    vod_id: &str,
) -> Option<MediaDetail> {
    let field = |names: &[&str]| -> Option<String> {
        rule_field(obj, names)
            .and_then(|rule| extract_rule_first(html, rule))
            .map(|v| clean_text(&v))
            .filter(|v| !v.is_empty())
    };
    let title = field(&["详情标题", "二级标题", "标题", "名称"])
        .or_else(|| {
            extract_rule_first(html, "<title>&&</title>").map(|v| clean_title(&v))
        })
        .filter(|v| !v.is_empty())
        .unwrap_or_else(|| "详情".to_string());
    let cover = field(&["详情图片", "二级图片", "图片", "封面"])
        .and_then(|c| resolve_page_url(page_url, first_srcset_url(&c)))
        .unwrap_or_default();
    let desc = field(&["简介", "详情简介", "二级详情", "详情", "内容", "描述"]).unwrap_or_default();

    let episodes_in = |block: &str| -> Vec<EpisodeItem> {
        let array_rule = rule_field(
            obj,
            &["播放数组", "二级播放数组", "剧集数组", "选集数组", "播放列表"],
        );
        let title_rule = rule_field(obj, &["播放标题", "二级播放标题", "剧集标题", "选集标题"]);
        let link_rule = rule_field(
            obj,
            &["播放链接", "二级播放链接", "剧集链接", "选集链接", "播放地址"],
        );
        let blocks: Vec<String> = match array_rule {
            Some(rule) => extract_rule_all(block, rule),
            None => Vec::new(),
        };
        let mut episodes = Vec::new();
        let mut seen: Vec<String> = Vec::new();
        for ep_block in &blocks {
            let link_raw = link_rule
                .and_then(|rule| extract_rule_first(ep_block, rule))
                .or_else(|| attr_value(ep_block, "href"));
            let Some(link) = link_raw.and_then(|l| resolve_page_url(page_url, &l)) else {
                continue;
            };
            if seen.contains(&link) {
                continue;
            }
            seen.push(link.clone());
            let name = title_rule
                .and_then(|rule| extract_rule_first(ep_block, rule))
                .map(|v| clean_text(&v))
                .filter(|v| !v.is_empty())
                .or_else(|| attr_value(ep_block, "title"))
                .unwrap_or_else(|| format!("第{}集", episodes.len() + 1));
            episodes.push(EpisodeItem {
                id: link,
                name: name.chars().take(60).collect(),
                duration: 0,
            });
            if episodes.len() >= RULE_LIST_MAX_ITEMS {
                break;
            }
        }
        episodes
    };

    let mut lines: Vec<PlayLine> = Vec::new();
    let line_array_rule = rule_field(obj, &["线路数组", "二级线路数组", "播放线路", "线路列表"]);
    let line_blocks: Vec<String> = match line_array_rule {
        Some(rule) => extract_rule_all(html, rule),
        None => Vec::new(),
    };
    if line_blocks.is_empty() {
        let episodes = episodes_in(html);
        if !episodes.is_empty() {
            lines.push(PlayLine {
                name: "默认线路".to_string(),
                episodes,
            });
        }
    } else {
        let line_title_rule = rule_field(obj, &["线路标题", "二级线路标题", "线路名称"]);
        for (i, block) in line_blocks.iter().enumerate() {
            let episodes = episodes_in(block);
            if episodes.is_empty() {
                continue;
            }
            let name = line_title_rule
                .and_then(|rule| extract_rule_first(block, rule))
                .map(|v| clean_text(&v))
                .filter(|v| !v.is_empty())
                .unwrap_or_else(|| format!("线路{}", i + 1));
            lines.push(PlayLine {
                name: name.chars().take(40).collect(),
                episodes,
            });
        }
    }
    if lines.is_empty() {
        return None;
    }
    let total_eps = lines.iter().map(|l| l.episodes.len()).max().unwrap_or(0);
    Some(MediaDetail {
        id: vod_id.to_string(),
        plugin_id: site.key.clone(),
        title,
        cover,
        desc,
        total_eps,
        lines,
        ..Default::default()
    })
}

fn is_direct_media_url(url: &str) -> bool {
    let lower = url.trim().to_ascii_lowercase();
    (lower.starts_with("http://") || lower.starts_with("https://"))
        && [".m3u8", ".mp4", ".flv", ".mkv", ".mpd"]
            .iter()
            .any(|ext| lower.contains(ext))
}

/// Host sniffing for a spider `parse: 1` play page: fetch it with
/// the spider's headers under the app proxy policy and extract the
/// direct media URL from the page source.
async fn sniff_play_page(
    url: &str,
    headers: &HashMap<String, String>,
) -> Option<String> {
    let parsed = Url::parse(url).ok()?;
    if !matches!(parsed.scheme(), "http" | "https") {
        return None;
    }
    if !allow_private_tvbox() && is_blocked_private_host(parsed.host_str().unwrap_or("")) {
        return None;
    }
    let builder = crate::net_proxy::apply_proxy_policy(
        reqwest::Client::builder()
            .timeout(Duration::from_secs(20))
            .user_agent("Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"),
    );
    let client = builder.build().ok()?;
    let mut req = client.get(url);
    for (name, value) in headers {
        if let (Ok(n), Ok(v)) = (
            reqwest::header::HeaderName::from_bytes(name.as_bytes()),
            reqwest::header::HeaderValue::from_str(value),
        ) {
            req = req.header(n, v);
        }
    }
    let resp = req.send().await.ok()?;
    let final_url = resp.url().to_string();
    if !allow_private_tvbox() && is_blocked_private_host(resp.url().host_str().unwrap_or("")) {
        return None;
    }
    if !resp.status().is_success() {
        return None;
    }
    let mut body: Vec<u8> = Vec::new();
    let mut stream = resp.bytes_stream();
    while let Some(chunk) = stream.next().await {
        let chunk = chunk.ok()?;
        if body.len() + chunk.len() > RULE_PAGE_MAX_BYTES {
            break;
        }
        body.extend_from_slice(&chunk);
    }
    let html = String::from_utf8_lossy(&body);
    sniff_media_url(&serde_json::Map::new(), &html, &final_url)
}

/// Play-page sniffing: the rule's 播放链接/嗅探词 extraction first,
/// then a scan for direct media URLs in the page (JSON-escaped and
/// entity-escaped forms unescaped), m3u8 preferred.
fn sniff_media_url(
    obj: &serde_json::Map<String, Value>,
    html: &str,
    page_url: &str,
) -> Option<String> {
    for names in [
        &["播放链接", "二级播放链接", "播放地址"][..],
        &["嗅探词", "嗅探", "直链"][..],
    ] {
        if let Some(rule) = rule_field(obj, names) {
            if let Some(found) = extract_rule_first(html, rule) {
                if let Some(resolved) = resolve_page_url(page_url, found.trim()) {
                    if is_direct_media_url(&resolved) {
                        return Some(resolved);
                    }
                }
            }
        }
    }
    let unescaped = html
        .replace("\\/", "/")
        .replace("&amp;", "&")
        .replace("\\u0026", "&");
    // 嗅探词: `#`-separated keywords the sniffed address must carry.
    let sniff_words: Vec<String> = rule_field(obj, &["嗅探词", "嗅探"])
        .map(|v| {
            v.split('#')
                .map(|w| w.trim().to_ascii_lowercase())
                .filter(|w| !w.is_empty() && !w.contains("&&"))
                .collect()
        })
        .unwrap_or_default();
    let mut candidates: Vec<String> = Vec::new();
    for token in unescaped.split(['"', '\'', '<', '>', ' ', '\n', '\r', '\t']) {
        let candidate = token.trim().trim_end_matches(['\\', ',', ';']);
        if is_direct_media_url(candidate) && !candidates.iter().any(|c| c == candidate) {
            candidates.push(candidate.to_string());
        }
    }
    if !sniff_words.is_empty() {
        if let Some(hit) = candidates.iter().find(|c| {
            let lower = c.to_ascii_lowercase();
            sniff_words.iter().any(|w| lower.contains(w))
        }) {
            return Some(hit.clone());
        }
    }
    candidates
        .iter()
        .find(|c| c.to_ascii_lowercase().contains(".m3u8"))
        .cloned()
        .or_else(|| candidates.into_iter().next())
}

/// A scraped link as an item id: absolute/relative addresses resolve
/// against the page; a bare token (numeric id, slug) stays a token
/// when the block carries no real href — resolving it against the
/// page directory would invent an address the spider never issued.
fn resolve_item_link(page_url: &str, raw: &str, block: &str) -> Option<String> {
    let raw = decode_entities(raw.trim());
    let raw = raw.trim();
    if raw.is_empty() || raw == "#" {
        return None;
    }
    let is_token = !raw.contains('/')
        && !raw.contains('.')
        && !raw.contains('?')
        && !raw.contains(':');
    if is_token {
        if let Some(href) = attr_value(block, "href") {
            if href.trim() != raw {
                if let Some(resolved) = resolve_page_url(page_url, &href) {
                    return Some(resolved);
                }
            }
        }
        return Some(raw.to_string());
    }
    resolve_page_url(page_url, raw)
}

/// Lazy-load image attributes, most specific first. `src` is last:
/// on lazy pages it holds a placeholder while the real cover sits
/// in one of these.
const LAZY_COVER_ATTRS: &[&str] = &[
    "data-original",
    "data-src",
    "data-lazy-src",
    "data-lazy",
    "data-echo",
    "data-url",
    "data-thumb",
    "data-cover",
    "data-pic",
    "data-image",
    "lazy-src",
];

/// Picks the cover for one block: the rule's value when it is a real
/// image, but a lazy-load attribute wins over a plain-`src` rule
/// (that src is usually the placeholder) and over any placeholder
/// value. `srcset` is the last resort.
fn pick_cover(block: &str, pic_rule: Option<&str>, rule_cover: Option<&str>) -> Option<String> {
    let lazy = LAZY_COVER_ATTRS
        .iter()
        .find_map(|a| attr_value(block, a).filter(|s| is_real_cover(s)));
    let rule_cover = rule_cover.map(|s| s.trim()).filter(|s| is_usable_cover(s));
    let rule_is_plain_src = pic_rule.is_some_and(|r| {
        let lower = r.to_ascii_lowercase();
        lower.contains("src") && !lower.contains("data-")
    });
    if rule_is_plain_src {
        if let Some(lazy) = lazy {
            return Some(lazy);
        }
    }
    if let Some(cover) = rule_cover {
        if is_real_cover(cover) {
            return Some(cover.to_string());
        }
        if let Some(lazy) = lazy {
            return Some(lazy);
        }
        return Some(cover.to_string());
    }
    lazy.or_else(|| {
        attr_value(block, "src")
            .filter(|s| is_real_cover(s))
            .or_else(|| attr_value(block, "data-srcset").map(|s| first_srcset_url(&s).to_string()))
            .or_else(|| attr_value(block, "srcset").map(|s| first_srcset_url(&s).to_string()))
    })
}

/// A cover value that is an actual image, not a lazy-load
/// placeholder (`data:` URI, blank/loading/default graphic, …).
fn is_real_cover(raw: &str) -> bool {
    if !is_usable_cover(raw) {
        return false;
    }
    let lower = raw.trim().to_ascii_lowercase();
    let file = lower
        .split(['?', '#'])
        .next()
        .unwrap_or("")
        .rsplit('/')
        .next()
        .unwrap_or("");
    !matches!(
        file,
        "blank.gif"
            | "blank.png"
            | "loading.gif"
            | "loading.png"
            | "placeholder.png"
            | "placeholder.jpg"
            | "default.png"
            | "default.jpg"
            | "nopic.png"
            | "nopic.jpg"
            | "no_pic.png"
            | "no-pic.png"
            | "spacer.gif"
            | "transparent.gif"
            | "transparent.png"
            | "1x1.gif"
            | "1x1.png"
            | "grey.gif"
            | "gray.gif"
            | "lazy.gif"
            | "lazy.png"
    ) && !file.starts_with("placeholder")
        && !file.starts_with("loading")
}

/// Title cleanup: tag-stripped text with a filename-style suffix
/// removed (`rta-logo.png` → `rta-logo`, `cover.jpg?v=2` → `cover`).
fn clean_title(raw: &str) -> String {
    let text = clean_text(raw);
    let trimmed = text.trim();
    let stem = trimmed.split(['?', '#']).next().unwrap_or(trimmed);
    for ext in [".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".bmp", ".avif"] {
        if stem.len() > ext.len()
            && stem.to_ascii_lowercase().ends_with(ext)
            && !stem[..stem.len() - ext.len()].contains(' ')
        {
            return stem[..stem.len() - ext.len()].trim().to_string();
        }
    }
    text
}

/// A title that looks like an image filename / slug rather than a
/// programme name: ASCII letters/digits/`-`/`_` only, with a hyphen
/// or underscore (`rta-logo`, `pineapple-support-v2`, `stop-ncii-v2`)
/// or a `logo`/`icon`/`badge` word in it.
fn is_slug_title(title: &str) -> bool {
    let t = title.trim();
    if t.is_empty() || t.contains(char::is_whitespace) {
        return false;
    }
    if !t.chars().all(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '_' | '.')) {
        return false;
    }
    let lower = t.to_ascii_lowercase();
    lower.contains('-')
        || lower.contains('_')
        || lower.contains("logo")
        || lower.contains("icon")
        || lower.contains("badge")
}

/// Whether a scraped item is footer/partner junk rather than
/// content: a filename/logo-style title combined with an off-site
/// link or a logo cover, or a logo cover with no subtitle. Applied
/// on both the rule and generic paths; a real item (programme
/// title, same-site detail link, remarks) never trips it.
fn is_junk_item(title: &str, link: &str, cover: &str, remarks: &str, page_url: &str) -> bool {
    // A direct stream link is a real item even when the title is a
    // slug-like username and the CDN host differs from the API
    // host (live-room rules: username + cross-host m3u8).
    if is_direct_media_url(link) {
        return false;
    }
    let slug = is_slug_title(title);
    let logo_word = {
        let lower = title.to_ascii_lowercase();
        lower.contains("logo") || lower.contains("partner") || lower.contains("sponsor")
    };
    let cover_logo = {
        let lower = cover.to_ascii_lowercase();
        let file = lower.rsplit('/').next().unwrap_or("");
        file.contains("logo") || file.contains("partner") || file.contains("badge")
    };
    let external = match (Url::parse(link), Url::parse(page_url)) {
        (Ok(l), Ok(p)) => {
            matches!(l.scheme(), "http" | "https")
                && l.host_str().is_some()
                && l.host_str() != p.host_str()
        }
        _ => false,
    };
    (slug && (external || cover_logo || logo_word))
        || (logo_word && external)
        || (cover_logo && external && remarks.is_empty())
}

// ---------------------------------------------------------- JSON rule pages

/// The page as JSON when it actually is one (API-style 分类url),
/// leniently parsed like the rule itself.
fn parse_json_page(text: &str) -> Option<Value> {
    let t = text.trim_start_matches('\u{FEFF}').trim();
    if !(t.starts_with('{') || t.starts_with('[')) {
        return None;
    }
    parse_lenient_json(t).ok()
}

/// An 数组/field rule written as a JSON path or bare key:
/// `$.data.list[*]`, `data.list`, `list`, `name`, … — as opposed to
/// the HTML forms (literal `&&`, selector, regex, attribute name).
fn is_json_path_rule(rule: &str) -> bool {
    let r = rule.trim();
    if r.is_empty() {
        return false;
    }
    // `j:models||分类1二级--…`: any untagged alternative written
    // as a JSON path makes the rule a JSON-API rule.
    if split_rule_alternatives(r).is_some() {
        return ordered_rule_alternatives(r)
            .iter()
            .any(|alt| is_json_path_rule(alt));
    }
    if r.contains("&&") || r.contains('<') || r.contains('@') {
        return false;
    }
    // XBPQ JSON-API spelling: `j:models`, `j:username`,
    // `j:stream.urls.480p`.
    if let Some(rest) = r.strip_prefix("j:").or_else(|| r.strip_prefix("J:")) {
        return !rest.is_empty()
            && rest
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || matches!(c, '_' | '.' | '[' | ']' | '*' | '-'));
    }
    if r.starts_with('$') {
        return true;
    }
    // Dotted/bracketed path of identifier segments.
    r.chars().all(|c| c.is_ascii_alphanumeric() || matches!(c, '_' | '.' | '[' | ']' | '*' | '-'))
        && r.chars().next().is_some_and(|c| c.is_ascii_alphabetic() || c == '_')
        && !is_attr_name(r)
}

/// Navigates a JSON path (`$.data.list[*]`, `data[0].items`,
/// `$..list` for a recursive key search). `[*]`/`[]` flatten arrays.
fn json_path_values<'a>(root: &'a Value, rule: &str) -> Vec<&'a Value> {
    let mut path = rule.trim();
    if let Some(rest) = path.strip_prefix("j:").or_else(|| path.strip_prefix("J:")) {
        path = rest;
    }
    if let Some(rest) = path.strip_prefix('$') {
        path = rest;
    }
    let mut current: Vec<&Value> = vec![root];
    let mut rest = path;
    while !rest.is_empty() {
        if let Some(after) = rest.strip_prefix("..") {
            // Recursive descent: first value under this key anywhere.
            let key: String = after
                .chars()
                .take_while(|c| c.is_ascii_alphanumeric() || *c == '_' || *c == '-')
                .collect();
            if key.is_empty() {
                return Vec::new();
            }
            fn find_key<'a>(value: &'a Value, key: &str, out: &mut Vec<&'a Value>) {
                match value {
                    Value::Object(map) => {
                        if let Some(v) = map.get(key) {
                            out.push(v);
                        }
                        for v in map.values() {
                            find_key(v, key, out);
                        }
                    }
                    Value::Array(arr) => {
                        for v in arr {
                            find_key(v, key, out);
                        }
                    }
                    _ => {}
                }
            }
            let mut next = Vec::new();
            for value in &current {
                find_key(value, &key, &mut next);
            }
            current = next;
            rest = &after[key.len()..];
            continue;
        }
        if let Some(after) = rest.strip_prefix('.') {
            rest = after;
            continue;
        }
        if let Some(after) = rest.strip_prefix('[') {
            let Some(close) = after.find(']') else { return Vec::new() };
            let inside = after[..close].trim().trim_matches(['"', '\'']);
            let mut next = Vec::new();
            for value in &current {
                match value {
                    Value::Array(arr) => {
                        if inside == "*" || inside.is_empty() {
                            next.extend(arr.iter());
                        } else if let Ok(i) = inside.parse::<usize>() {
                            if let Some(v) = arr.get(i) {
                                next.push(v);
                            }
                        }
                    }
                    Value::Object(map) => {
                        if let Some(v) = map.get(inside) {
                            next.push(v);
                        }
                    }
                    _ => {}
                }
            }
            current = next;
            rest = &after[close + 1..];
            continue;
        }
        let key: String = rest
            .chars()
            .take_while(|c| c.is_ascii_alphanumeric() || *c == '_' || *c == '-')
            .collect();
        if key.is_empty() {
            return Vec::new();
        }
        let mut next = Vec::new();
        for value in &current {
            match value {
                Value::Object(map) => {
                    if let Some(v) = map.get(&key) {
                        next.push(v);
                    }
                }
                Value::Array(arr) => {
                    for entry in arr {
                        if let Some(v) = entry.as_object().and_then(|m| m.get(&key)) {
                            next.push(v);
                        }
                    }
                }
                _ => {}
            }
        }
        current = next;
        rest = &rest[key.len()..];
        if current.is_empty() {
            return Vec::new();
        }
    }
    current
}

/// Blocks for a JSON-path 数组 rule: the array elements at the path
/// (or the single object there), serialized for field extraction.
fn json_path_blocks(root: &Value, rule: &str) -> Vec<String> {
    if split_rule_alternatives(rule).is_some() {
        for alt in ordered_rule_alternatives(rule) {
            if is_json_path_rule(&alt) {
                let blocks = json_path_blocks(root, &alt);
                if !blocks.is_empty() {
                    return blocks;
                }
            }
        }
        return Vec::new();
    }
    let mut out = Vec::new();
    for value in json_path_values(root, rule) {
        match value {
            Value::Array(arr) => {
                for entry in arr {
                    out.push(entry.to_string());
                }
            }
            Value::Object(_) => out.push(value.to_string()),
            _ => {}
        }
        if out.len() >= RULE_LIST_MAX_ITEMS * 2 {
            break;
        }
    }
    out
}

/// Heuristic blocks for a JSON page whose 数组 rule is missing or
/// cut nothing: the first array of objects under the usual keys,
/// searched a few levels deep.
fn json_heuristic_blocks(root: &Value) -> Vec<String> {
    fn find(value: &Value, depth: usize) -> Option<Vec<String>> {
        match value {
            Value::Array(arr) if arr.iter().any(|v| v.is_object()) => {
                Some(arr.iter().map(|v| v.to_string()).collect())
            }
            Value::Object(map) => {
                for key in ["list", "data", "result", "items", "rows", "videos", "rooms"] {
                    if let Some(inner) = map.get(key) {
                        if let Some(found) = find(inner, depth + 1) {
                            return Some(found);
                        }
                    }
                }
                if depth < 3 {
                    for inner in map.values() {
                        if let Some(found) = find(inner, depth + 1) {
                            return Some(found);
                        }
                    }
                }
                None
            }
            _ => None,
        }
    }
    find(root, 0).unwrap_or_default()
}

/// Same-site subresources that may carry the list when the main
/// document does not: `<iframe src>`, external `<script src>`
/// (app/data chunks first, libraries last), and a meta-refresh
/// target. Cross-site frames/scripts are never fetched — the rule
/// only authorizes the site itself (subdomains included).
fn page_resource_urls(
    html: &str,
    page_url: &str,
) -> (Vec<String>, Vec<String>, Option<String>) {
    let page_host = Url::parse(page_url)
        .ok()
        .and_then(|u| u.host_str().map(|h| h.to_ascii_lowercase()));
    let same_site = |url: &str| -> bool {
        let (Some(page_host), Some(host)) = (
            page_host.as_deref(),
            Url::parse(url)
                .ok()
                .and_then(|u| u.host_str().map(|h| h.to_ascii_lowercase())),
        ) else {
            return false;
        };
        host == page_host
            || host.ends_with(&format!(".{page_host}"))
            || page_host.ends_with(&format!(".{host}"))
    };
    let doc = scraper::Html::parse_document(html);
    let collect = |selector: &str, attr: &str| -> Vec<String> {
        let Ok(sel) = scraper::Selector::parse(selector) else {
            return Vec::new();
        };
        let mut out: Vec<String> = Vec::new();
        for el in doc.select(&sel) {
            let Some(raw) = el.value().attr(attr) else { continue };
            let Some(resolved) = resolve_page_url(page_url, raw) else {
                continue;
            };
            if same_site(&resolved) && !out.contains(&resolved) {
                out.push(resolved);
            }
        }
        out
    };
    let iframes = collect("iframe[src]", "src");
    let mut scripts = collect("script[src]", "src");
    // App/data chunks carry state and API calls; libraries don't.
    let script_score = |url: &str| -> i32 {
        let lower = url.to_ascii_lowercase();
        let mut score = 0i32;
        for word in ["app", "main", "index", "chunk", "list", "room", "live", "data", "home"] {
            if lower.contains(word) {
                score += 2;
            }
        }
        for word in [
            "jquery", "bootstrap", "analytics", "gtag", "baidu", "hm.js", "swiper", "vue",
            "react", "polyfill", "modernizr",
        ] {
            if lower.contains(word) {
                score -= 3;
            }
        }
        score
    };
    scripts.sort_by(|a, b| script_score(b).cmp(&script_score(a)));
    // <meta http-equiv="refresh" content="0;url=/real-list">
    let mut refresh = None;
    if let Ok(sel) = scraper::Selector::parse("meta[http-equiv]") {
        for el in doc.select(&sel) {
            let equiv = el.value().attr("http-equiv").unwrap_or("");
            if !equiv.eq_ignore_ascii_case("refresh") {
                continue;
            }
            let content = el.value().attr("content").unwrap_or("");
            if let Some((_, target)) = content.split_once(';') {
                let target = target.trim();
                let target = target
                    .strip_prefix("url=")
                    .or_else(|| target.strip_prefix("URL="))
                    .unwrap_or(target)
                    .trim_matches(['"', '\'']);
                if let Some(resolved) = resolve_page_url(page_url, target) {
                    if same_site(&resolved) {
                        refresh = Some(resolved);
                    }
                }
            }
            break;
        }
    }
    (iframes, scripts, refresh)
}

/// UI-safe page-shape diagnostic for an empty list: what kind of
/// document actually came back. Title text (short), iframe/script
/// counts, meta refresh, long base64/encrypted-string features,
/// and age-gate/login/captcha keywords — the difference between
/// "wrong page fetched", "JS shell", "framed list" and "gate
/// page" is visible from this alone, without any address.
fn page_shape_diag(html: &str) -> String {
    if html.trim_start().starts_with('{') || html.trim_start().starts_with('[') {
        return "页面形态 JSON".to_string();
    }
    let doc = scraper::Html::parse_document(html);
    let count = |selector: &str| -> usize {
        scraper::Selector::parse(selector)
            .map(|sel| doc.select(&sel).count())
            .unwrap_or(0)
    };
    let title: String = scraper::Selector::parse("title")
        .ok()
        .and_then(|sel| doc.select(&sel).next())
        .map(|el| clean_text(&el.text().collect::<String>()))
        .unwrap_or_default()
        .chars()
        .take(40)
        .collect();
    let iframe_count = count("iframe");
    let script_src_count = count("script[src]");
    let script_count = count("script");
    let has_refresh = scraper::Selector::parse("meta[http-equiv]")
        .map(|sel| {
            doc.select(&sel).any(|el| {
                el.value()
                    .attr("http-equiv")
                    .is_some_and(|v| v.eq_ignore_ascii_case("refresh"))
            })
        })
        .unwrap_or(false);
    // Long base64 runs / crypto markers: the list may be encrypted
    // state that only the page's own JS can open.
    let mut base64_runs = 0usize;
    let mut run = 0usize;
    for ch in html.chars() {
        if ch.is_ascii_alphanumeric() || matches!(ch, '+' | '/' | '=') {
            run += 1;
        } else {
            if run >= 200 {
                base64_runs += 1;
            }
            run = 0;
        }
    }
    if run >= 200 {
        base64_runs += 1;
    }
    let lower = html.to_ascii_lowercase();
    let crypto = ["cryptojs", "aes.decrypt", "atob(", "decrypt(", "jsencrypt"]
        .iter()
        .any(|marker| lower.contains(marker));
    let mut gates: Vec<&str> = Vec::new();
    if ["年龄", "成年", "18+", "age verification", "are you 18"]
        .iter()
        .any(|word| lower.contains(word))
    {
        gates.push("年龄门");
    }
    if ["登录", "login", "sign in"].iter().any(|word| lower.contains(word)) {
        gates.push("登录");
    }
    if ["验证码", "captcha", "人机验证"]
        .iter()
        .any(|word| lower.contains(word))
    {
        gates.push("验证码");
    }
    let mut parts = vec![format!(
        "页面形态 标题「{}」iframe {iframe_count} 个，script {script_count} 个（外链 {script_src_count} 个）",
        if title.is_empty() { "无" } else { &title }
    )];
    if has_refresh {
        parts.push("meta刷新".to_string());
    }
    if base64_runs > 0 || crypto {
        parts.push(format!(
            "疑似加密数据（长base64 {base64_runs} 段{}）",
            if crypto { "，含解密代码" } else { "" }
        ));
    }
    if !gates.is_empty() {
        parts.push(format!("含{}关键词", gates.join("/")));
    }
    parts.join("，")
}

/// Script bodies of a page (SSR state lives here), capped so a
/// pathological page cannot blow the scan budget.
fn script_texts(html: &str) -> Vec<String> {
    let Ok(sel) = scraper::Selector::parse("script") else {
        return Vec::new();
    };
    let doc = scraper::Html::parse_document(html);
    let mut out = Vec::new();
    let mut total = 0usize;
    for el in doc.select(&sel) {
        let text: String = el.text().collect();
        if text.trim().len() < 20 {
            continue;
        }
        total += text.len();
        if total > 4 * 1024 * 1024 {
            break;
        }
        out.push(text);
        if out.len() >= 64 {
            break;
        }
    }
    out
}

/// End offset (exclusive) of the balanced `{…}`/`[…]` starting at
/// `start`, string- and escape-aware (both quote kinds, so JS
/// object literals with single-quoted strings scan correctly).
fn balanced_json_end(bytes: &[u8], start: usize) -> Option<usize> {
    let mut depth = 0i32;
    let mut quote: Option<u8> = None;
    let mut escaped = false;
    let mut i = start;
    while i < bytes.len() {
        let b = bytes[i];
        if let Some(q) = quote {
            if escaped {
                escaped = false;
            } else if b == b'\\' {
                escaped = true;
            } else if b == q {
                quote = None;
            }
        } else {
            match b {
                b'"' | b'\'' => quote = Some(b),
                b'{' | b'[' => depth += 1,
                b'}' | b']' => {
                    depth -= 1;
                    if depth == 0 {
                        return Some(i + 1);
                    }
                    if depth < 0 {
                        return None;
                    }
                }
                _ => {}
            }
        }
        i += 1;
    }
    None
}

/// JSON values embedded in page scripts: `window.__NUXT__ = {…}`,
/// `__NEXT_DATA__`, `var list = […]`, `return {…}` (Nuxt factory),
/// stringified JSON. Balanced-bracket extraction at assignment /
/// argument positions, leniently parsed (unquoted keys, single
/// quotes), attempts and values capped.
/// Same mining over arbitrary script texts (inline scripts or a
/// fetched external JS bundle — SSR state often ships in the app
/// chunk rather than the HTML).
fn embedded_json_values_from_texts(scripts: &[String]) -> Vec<Value> {
    let mut values: Vec<Value> = Vec::new();
    for script in scripts {
        let script = script.clone();
        let variants: Vec<String> = if script.contains("\\\"") {
            vec![
                script.clone(),
                script.replace("\\\"", "\"").replace("\\/", "/"),
            ]
        } else {
            vec![script]
        };
        for text in variants {
            let trimmed = text.trim();
            if (trimmed.starts_with('{') || trimmed.starts_with('[')) && trimmed.len() > 20 {
                if let Some(v) = parse_json_page(trimmed) {
                    values.push(v);
                    continue;
                }
            }
            let bytes = text.as_bytes();
            let mut i = 0usize;
            let mut attempts = 0usize;
            while i < bytes.len() && attempts < 300 && values.len() < 64 {
                let b = bytes[i];
                if b != b'{' && b != b'[' {
                    i += 1;
                    continue;
                }
                // Only value positions: after = : ( , [ ! & | ? or
                // the `return` keyword — not block braces.
                let mut j = i;
                while j > 0 && (bytes[j - 1] as char).is_whitespace() {
                    j -= 1;
                }
                let prev_ok = j == 0
                    || matches!(bytes[j - 1], b'=' | b':' | b'(' | b',' | b'[' | b'!' | b'&' | b'|' | b'?')
                    || text[..j].trim_end().ends_with("return");
                if !prev_ok {
                    i += 1;
                    continue;
                }
                attempts += 1;
                let Some(end) = balanced_json_end(bytes, i) else {
                    break;
                };
                let slice = &text[i..end];
                if slice.len() > 30 && slice.contains(':') {
                    if let Ok(v) = parse_lenient_json(slice) {
                        if v.is_object() || v.is_array() {
                            values.push(v);
                            i = end;
                            continue;
                        }
                    }
                }
                i += 1;
            }
        }
    }
    values
}

const JSON_TITLE_KEYS: &[&str] = &[
    "title", "name", "vod_name", "room_name", "roomname", "nickname", "anchor_name",
    "anchorname", "username", "user_name", "主播", "标题", "名称", "房间名",
];
const JSON_COVER_KEYS: &[&str] = &[
    "pic", "cover", "img", "image", "vod_pic", "thumb", "thumbnail", "poster", "avatar",
    "head", "room_pic", "cover_url", "coverurl", "pic_url", "picurl", "img_url", "imgurl",
    "image_url", "imageurl", "snapshot", "screenshot", "preview", "封面", "图片", "头像",
];
const JSON_LINK_KEYS: &[&str] = &[
    "url", "link", "href", "detail_url", "detailurl", "room_url", "roomurl", "path", "链接",
    "地址",
];
const JSON_ID_KEYS: &[&str] = &[
    "id", "room_id", "roomid", "vod_id", "anchor_id", "anchorid", "uid",
];
const JSON_REMARKS_KEYS: &[&str] = &[
    "remarks", "note", "subtitle", "vod_remarks", "status", "副标题", "备注", "状态", "online",
    "viewers", "heat", "hot", "popularity", "观众", "热度", "category", "type_name", "area",
];

fn normalize_json_key(key: &str) -> String {
    key.chars()
        .filter(|c| c.is_ascii_alphanumeric() || !c.is_ascii())
        .flat_map(|c| c.to_lowercase())
        .collect()
}

/// One entry field by variant names (key match ignores case and
/// `_`/`-`), looking into one level of nested objects
/// (`{room: {title: …}}`, `{vod: {…}}`).
fn json_entry_field(obj: &serde_json::Map<String, Value>, names: &[&str]) -> Option<String> {
    let wanted: Vec<String> = names.iter().map(|n| normalize_json_key(n)).collect();
    let lookup = |map: &serde_json::Map<String, Value>| -> Option<String> {
        for (k, v) in map {
            if wanted.contains(&normalize_json_key(k)) {
                if let Some(s) = json_scalar(v) {
                    return Some(s);
                }
            }
        }
        None
    };
    lookup(obj).or_else(|| {
        obj.values()
            .filter_map(|v| v.as_object())
            .find_map(|nested| lookup(nested))
    })
}

/// Poster-wall items from the best item array inside a JSON value:
/// every array of objects is scored by titled-entry count and
/// field completeness (cover/link/id/remarks), the winner becomes
/// items. Returns items plus the candidate-array count.
fn json_items_from_value(
    root: &Value,
    page_url: &str,
    site_key: &str,
    obj: Option<&serde_json::Map<String, Value>>,
) -> (Vec<MediaItem>, usize) {
    fn entry_item(
        entry: &Value,
        page_url: &str,
        site_key: &str,
        obj: Option<&serde_json::Map<String, Value>>,
    ) -> Option<(MediaItem, i32)> {
        let map = entry.as_object()?;
        let title = clean_title(&json_entry_field(map, JSON_TITLE_KEYS)?);
        let title: String = title.chars().take(120).collect();
        if title.is_empty() || is_slug_title(&title) {
            return None;
        }
        let cover = json_entry_field(map, JSON_COVER_KEYS)
            .filter(|c| is_usable_cover(c))
            .and_then(|c| resolve_page_url(page_url, first_srcset_url(&c)))
            .unwrap_or_default();
        let link = json_entry_field(map, JSON_LINK_KEYS)
            .and_then(|l| resolve_page_url(page_url, &l));
        let id_value = json_entry_field(map, JSON_ID_KEYS);
        let id = match (link, id_value) {
            (Some(link), _) => link,
            (None, Some(id_value)) => {
                // Rule 详情url template wins; else the bare id token
                // (the jar detail path knows ids, and engine detail
                // failure falls back to it).
                let template = obj.and_then(|o| {
                    rule_field(o, &["详情url", "详情URL", "detailUrl", "详情地址"])
                });
                match template {
                    Some(t) if t.contains("{id}") => {
                        let joined = join_rule_url(
                            obj.and_then(|o| rule_home_url(o)).as_deref(),
                            &t.replace("{id}", &id_value),
                        );
                        joined.unwrap_or(id_value)
                    }
                    _ => id_value,
                }
            }
            (None, None) => return None,
        };
        if cover.is_empty() && !id.starts_with("http") {
            // Title + bare id with no cover is too weak to trust
            // (config/menu arrays look exactly like that).
            return None;
        }
        let remarks: String = clean_text(
            &json_entry_field(map, JSON_REMARKS_KEYS).unwrap_or_default(),
        )
        .chars()
        .take(60)
        .collect();
        if is_junk_item(&title, &id, &cover, &remarks, page_url) {
            return None;
        }
        let mut completeness = 1;
        if !cover.is_empty() {
            completeness += 2;
        }
        if id.starts_with("http") {
            completeness += 2;
        } else {
            completeness += 1;
        }
        if !remarks.is_empty() {
            completeness += 1;
        }
        Some((
            MediaItem {
                id,
                plugin_id: site_key.to_string(),
                title,
                cover,
                remarks,
                kind: Some(PluginType::Video),
                ..Default::default()
            },
            completeness,
        ))
    }

    fn walk(
        value: &Value,
        depth: usize,
        budget: &mut usize,
        page_url: &str,
        site_key: &str,
        obj: Option<&serde_json::Map<String, Value>>,
        best: &mut Option<(i32, Vec<MediaItem>)>,
        candidates: &mut usize,
    ) {
        if depth > 12 || *budget == 0 {
            return;
        }
        *budget -= 1;
        match value {
            Value::Array(arr) => {
                if arr.iter().filter(|v| v.is_object()).count() >= 2 {
                    let mut items: Vec<MediaItem> = Vec::new();
                    let mut seen: Vec<String> = Vec::new();
                    let mut completeness = 0i32;
                    for entry in arr.iter().take(RULE_LIST_MAX_ITEMS * 2) {
                        if let Some((item, score)) = entry_item(entry, page_url, site_key, obj) {
                            if seen.contains(&item.id) {
                                continue;
                            }
                            seen.push(item.id.clone());
                            completeness += score;
                            items.push(item);
                            if items.len() >= RULE_LIST_MAX_ITEMS {
                                break;
                            }
                        }
                    }
                    if items.len() >= 2 {
                        *candidates += 1;
                        // Count first (a real list is long), then
                        // completeness; a short rich array must not
                        // beat the actual category list.
                        let score = (items.len().min(60) as i32) * 10 + completeness;
                        if best.as_ref().is_none_or(|(s, _)| score > *s) {
                            *best = Some((score, items));
                        }
                    }
                }
                for entry in arr {
                    walk(entry, depth + 1, budget, page_url, site_key, obj, best, candidates);
                }
            }
            Value::Object(map) => {
                for inner in map.values() {
                    walk(inner, depth + 1, budget, page_url, site_key, obj, best, candidates);
                }
            }
            _ => {}
        }
    }

    let mut best: Option<(i32, Vec<MediaItem>)> = None;
    let mut candidates = 0usize;
    let mut budget = 200_000usize;
    walk(root, 0, &mut budget, page_url, site_key, obj, &mut best, &mut candidates);
    (best.map(|(_, items)| items).unwrap_or_default(), candidates)
}

/// Embedded-JSON mining over a whole page: best item array across
/// all script-embedded JSON values.
fn embedded_json_items(
    html: &str,
    page_url: &str,
    site_key: &str,
    obj: Option<&serde_json::Map<String, Value>>,
) -> (Vec<MediaItem>, usize) {
    embedded_json_items_from_texts(&script_texts(html), page_url, site_key, obj)
}

fn embedded_json_items_from_texts(
    scripts: &[String],
    page_url: &str,
    site_key: &str,
    obj: Option<&serde_json::Map<String, Value>>,
) -> (Vec<MediaItem>, usize) {
    let mut best: Vec<MediaItem> = Vec::new();
    let mut candidates = 0usize;
    for value in embedded_json_values_from_texts(scripts) {
        let (items, found) = json_items_from_value(&value, page_url, site_key, obj);
        candidates += found;
        if items.len() > best.len() {
            best = items;
        }
    }
    (best, candidates)
}

/// Same-site list API endpoints named in page scripts
/// (`fetch("/api/room/list?…")`, `url: '/api/live/list'`, …),
/// best first, capped. Template placeholders and off-site hosts
/// are dropped; addresses never reach diagnostics.
/// Widened discovery over arbitrary script texts (inline or
/// external bundles). Real pages rarely spell the endpoint as one
/// `/api/…` literal: it is concatenated (`'/api/' + 'room/list'`,
/// `base + '/room/list'`, `'/api/room/list?page=' + pg`), built in
/// a template string (`` `/api/room/list?page=${pg}` ``), relative
/// without the `/api` prefix (`fetch('room/list')`,
/// `axios.get('/live/list.php')`), or on an `api.` subdomain.
/// All of those are normalized/scored here; a bare route string
/// with no fetch context, `/api/`, `.json`/`.php` or query is not
/// an endpoint and stays out.
fn discover_api_urls_from_texts(texts: &[String], page_url: &str) -> Vec<String> {
    let page_host = Url::parse(page_url)
        .ok()
        .and_then(|u| u.host_str().map(|h| h.to_ascii_lowercase()));
    let same_site = |host: &str| -> bool {
        let Some(page_host) = page_host.as_deref() else {
            return false;
        };
        host == page_host
            || host.ends_with(&format!(".{page_host}"))
            || page_host.ends_with(&format!(".{host}"))
    };
    let mut scored: Vec<(i32, String)> = Vec::new();
    let consider = |candidate: &str, context: &str, scored: &mut Vec<(i32, String)>| {
        let candidate = candidate.trim();
        let lower = candidate.to_ascii_lowercase();
        if candidate.len() < 4
            || candidate.len() > 300
            || candidate.contains(' ')
            || candidate.contains('<')
            || candidate.contains('>')
            || lower.starts_with("javascript:")
            || lower.starts_with("data:")
            || lower.starts_with("mailto:")
            || [".css", ".png", ".jpg", ".jpeg", ".gif", ".svg", ".ico", ".woff", ".mp4", ".m3u8"]
                .iter()
                .any(|ext| lower.split('?').next().unwrap_or("").ends_with(ext))
            || [
                "config", "version", "setting", "auth", "login", "register", "captcha",
                "analytics", "beacon", "/track", "pay", "order",
            ]
            .iter()
            .any(|word| lower.contains(word))
        {
            return;
        }
        // Normalize leftover placeholders to a first-page value.
        let mut normalized = candidate.replace("\\/", "/");
        for ph in ["{page}", "{pg}", "{catePg}", "{catepg}", "{cateId}", "{tid}", "{id}"] {
            normalized = normalized.replace(ph, "1");
        }
        if normalized.contains('{') || normalized.contains('}') {
            return;
        }
        let lower = normalized.to_ascii_lowercase();
        let mut score = 0i32;
        for (word, points) in [
            ("list", 4),
            ("room", 3),
            ("live", 3),
            ("anchor", 3),
            ("streamer", 3),
            ("video", 2),
            ("vod", 2),
            ("cate", 2),
            ("recommend", 2),
            ("channel", 2),
            ("hot", 1),
            ("rank", 1),
            ("home", 1),
            ("index", 1),
            ("feed", 1),
        ] {
            if lower.contains(word) {
                score += points;
            }
        }
        if score == 0 {
            return;
        }
        let fetch_context = [
            "fetch", "axios", "ajax", "getjson", "xmlhttprequest", "$.get", "$.post",
            "url:", "url =", "request", ".get(", ".post(",
        ]
        .iter()
        .any(|marker| context.contains(marker));
        let endpoint_shaped = lower.contains("/api/")
            || lower.contains(".json")
            || lower.contains(".php")
            || lower.contains('?');
        if !fetch_context && !endpoint_shaped {
            return;
        }
        if lower.contains("/api/") {
            score += 3;
        }
        if fetch_context {
            score += 3;
        }
        if lower.contains(".json") {
            score += 2;
        }
        // Relative candidates also get a root-relative variant:
        // `fetch('room/list')` on /cate/nv.html usually means the
        // site root, not /cate/room/list.
        let mut variants = vec![normalized.clone()];
        if !normalized.starts_with('/')
            && !normalized.to_ascii_lowercase().starts_with("http")
            && normalized.contains('/')
        {
            variants.push(format!("/{normalized}"));
        }
        for (i, variant) in variants.iter().enumerate() {
            let Some(resolved) = resolve_page_url(page_url, variant) else {
                continue;
            };
            let host = Url::parse(&resolved)
                .ok()
                .and_then(|u| u.host_str().map(|h| h.to_ascii_lowercase()));
            let Some(host) = host else { continue };
            if !same_site(&host) {
                continue;
            }
            if !scored.iter().any(|(_, u)| u == &resolved) {
                scored.push((score - i as i32, resolved));
            }
        }
    };
    for text in texts {
        let prepared = prepare_script_for_discovery(text);
        for (candidate, context) in quoted_literals_with_context(&prepared) {
            consider(&candidate, &context, &mut scored);
        }
    }
    scored.sort_by(|a, b| b.0.cmp(&a.0));
    scored.into_iter().take(4).map(|(_, u)| u).collect()
}

/// Quoted string literals of a script with a short lowercased
/// look-back context (for fetch/axios/ajax detection). Escaped
/// quotes inside a literal do not end it.
fn quoted_literals_with_context(text: &str) -> Vec<(String, String)> {
    let bytes = text.as_bytes();
    let mut out = Vec::new();
    let mut i = 0usize;
    while i < bytes.len() {
        let quote = bytes[i];
        if !matches!(quote, b'"' | b'\'' | b'`') {
            i += 1;
            continue;
        }
        let mut j = i + 1;
        let mut value = String::new();
        let mut closed = false;
        while j < bytes.len() {
            let b = bytes[j];
            if b == b'\\' && j + 1 < bytes.len() {
                // Keep the escaped char (\/ -> /, \' -> ').
                value.push(bytes[j + 1] as char);
                j += 2;
                continue;
            }
            if b == quote {
                closed = true;
                break;
            }
            if b == b'\n' && quote != b'`' {
                break;
            }
            // Copy the full UTF-8 char, not single bytes.
            let ch_len = utf8_len(b);
            let end = (j + ch_len).min(bytes.len());
            value.push_str(&text[j..end]);
            j = end;
        }
        if closed && value.len() >= 4 && value.len() <= 300 {
            let ctx_start = i.saturating_sub(90);
            let mut ctx_start = ctx_start;
            while ctx_start < i && !text.is_char_boundary(ctx_start) {
                ctx_start += 1;
            }
            out.push((
                value,
                text[ctx_start..i].to_ascii_lowercase(),
            ));
        }
        i = if closed { j + 1 } else { i + 1 };
        if out.len() >= 4000 {
            break;
        }
    }
    out
}

fn utf8_len(first: u8) -> usize {
    if first < 0x80 {
        1
    } else if first >> 5 == 0b110 {
        2
    } else if first >> 4 == 0b1110 {
        3
    } else {
        4
    }
}

/// Normalizes a script so endpoint strings become single literals:
/// template `${…}` becomes `1`, simple `name = '…'` string
/// variables are remembered, and `'…' + '…'`, `'…' + name`,
/// `name + '…'` concatenations are folded (unknown variables
/// become `1`, e.g. a page number). Bounded iterations; anything
/// unrecognized is left as-is for the literal scan.
fn prepare_script_for_discovery(text: &str) -> String {
    let mut text = text.replace("\\/", "/");
    // Template placeholders: ${expr} -> 1 (balanced, shallow).
    loop {
        let Some(start) = text.find("${") else { break };
        let mut depth = 0i32;
        let mut end = None;
        for (off, ch) in text[start..].char_indices() {
            match ch {
                '{' => depth += 1,
                '}' => {
                    depth -= 1;
                    if depth == 0 {
                        end = Some(start + off + 1);
                        break;
                    }
                }
                _ => {}
            }
        }
        let Some(end) = end else { break };
        text = format!("{}1{}", &text[..start], &text[end..]);
    }
    // String variables: name = '…' / name: '…' (path-like only).
    let mut vars: HashMap<String, String> = HashMap::new();
    for (literal, context) in quoted_literals_with_context(&text) {
        if !literal.contains('/') {
            continue;
        }
        let ctx = context.trim_end();
        let Some(ctx) = ctx.strip_suffix('=').or_else(|| ctx.strip_suffix(':')) else {
            continue;
        };
        let name: String = ctx
            .trim_end()
            .chars()
            .rev()
            .take_while(|c| c.is_ascii_alphanumeric() || *c == '_' || *c == '$')
            .collect::<String>()
            .chars()
            .rev()
            .collect();
        if !name.is_empty() && name.len() <= 40 {
            vars.entry(name).or_insert(literal);
        }
        if vars.len() >= 64 {
            break;
        }
    }
    // Fold concatenations until stable (bounded).
    for _ in 0..8 {
        let folded = fold_string_concat(&text, &vars);
        if folded == text {
            break;
        }
        text = folded;
    }
    text
}

/// One pass folding `'a' + 'b'` / `'a' + name` / `name + 'b'`
/// into a single literal. Unknown names fold to `1`.
fn fold_string_concat(text: &str, vars: &HashMap<String, String>) -> String {
    let bytes = text.as_bytes();
    let mut out = String::with_capacity(text.len());
    let mut i = 0usize;
    let read_literal = |start: usize| -> Option<(String, usize)> {
        let quote = *bytes.get(start)?;
        if !matches!(quote, b'"' | b'\'' | b'`') {
            return None;
        }
        let mut j = start + 1;
        let mut value = String::new();
        while j < bytes.len() {
            let b = bytes[j];
            if b == b'\\' && j + 1 < bytes.len() {
                value.push(bytes[j + 1] as char);
                j += 2;
                continue;
            }
            if b == quote {
                return Some((value, j + 1));
            }
            if b == b'\n' && quote != b'`' {
                return None;
            }
            let end = (j + utf8_len(b)).min(bytes.len());
            value.push_str(&text[j..end]);
            j = end;
        }
        None
    };
    let read_ident = |start: usize| -> Option<(String, usize)> {
        let mut j = start;
        while j < bytes.len()
            && (bytes[j].is_ascii_alphanumeric() || bytes[j] == b'_' || bytes[j] == b'$')
        {
            j += 1;
        }
        (j > start).then(|| (text[start..j].to_string(), j))
    };
    let skip_ws = |mut j: usize| -> usize {
        while j < bytes.len() && (bytes[j] as char).is_whitespace() {
            j += 1;
        }
        j
    };
    while i < bytes.len() {
        // Operand starting at i: literal or known/unknown ident,
        // only interesting when followed by `+` and a literal.
        let left = read_literal(i)
            .map(|(v, end)| (v, end, true))
            .or_else(|| read_ident(i).map(|(n, end)| (n, end, false)));
        if let Some((left_value, left_end, left_is_literal)) = left {
            let plus = skip_ws(left_end);
            if bytes.get(plus) == Some(&b'+') {
                let right_start = skip_ws(plus + 1);
                let right = read_literal(right_start)
                    .map(|(v, end)| (v, end, true))
                    .or_else(|| read_ident(right_start).map(|(n, end)| (n, end, false)));
                if let Some((right_value, right_end, right_is_literal)) = right {
                    if left_is_literal || right_is_literal {
                        let resolve = |value: &str, is_literal: bool| -> String {
                            if is_literal {
                                value.to_string()
                            } else {
                                vars.get(value).cloned().unwrap_or_else(|| "1".to_string())
                            }
                        };
                        let merged = format!(
                            "{}{}",
                            resolve(&left_value, left_is_literal),
                            resolve(&right_value, right_is_literal)
                        );
                        // Only fold path-like results; arithmetic and
                        // label building stay untouched.
                        if merged.contains('/') {
                            out.push('\'');
                            out.push_str(&merged.replace('\'', ""));
                            out.push('\'');
                            i = right_end;
                            continue;
                        }
                    }
                }
            }
        }
        let end = (i + utf8_len(bytes[i])).min(bytes.len());
        out.push_str(&text[i..end]);
        i = end;
    }
    out
}

/// One field from a JSON block by key/path rule. Non-string scalars
/// stringify (numeric ids); objects/arrays yield nothing.
fn json_field(block: &Value, rule: &str) -> Option<String> {
    if split_rule_alternatives(rule).is_some() {
        return ordered_rule_alternatives(rule)
            .iter()
            .find_map(|alt| json_field(block, alt));
    }
    if !is_json_path_rule(rule) && !rule.trim().starts_with('$') {
        // A bare key with characters is_json_path_rule rejects
        // (e.g. Chinese keys) still reads directly.
        if let Some(v) = block.as_object().and_then(|m| m.get(rule.trim())) {
            return json_scalar(v);
        }
        return None;
    }
    json_path_values(block, rule)
        .into_iter()
        .find_map(json_scalar)
        .filter(|s| !s.trim().is_empty())
}

/// XBPQ field template over a JSON block: `+`-joined segments,
/// each a literal or a `j:path` read, with an optional
/// `[替换:old>>new#old2>>new2]` table on a segment. Covers the
/// JSON-API spellings `https://cdn.example/hls/+j:id+/master.m3u8`
/// （链接） and `j:gender[替换:female>>♀]+观众:+j:viewersCount`
/// （副标题）. Returns None when the rule is not such a template.
fn eval_json_field_template(block: &Value, rule: &str) -> Option<String> {
    let rule = rule.trim();
    if split_rule_alternatives(rule).is_some() {
        // `<m3u8 template>||分类1二级--<folder api>`: the untagged
        // template is the playable link; the tagged alternative is
        // only a folder listing address.
        return ordered_rule_alternatives(rule)
            .iter()
            .find_map(|alt| eval_json_field_template(block, alt));
    }
    if !rule.contains("j:") && !rule.contains("J:") {
        return None;
    }
    let mut out = String::new();
    let mut any_read = false;
    for segment in rule.split('+') {
        let segment = segment.trim();
        if segment.is_empty() {
            continue;
        }
        // Peel a trailing [替换:…] table (many #-joined pairs).
        let (base, ops) = match segment.rfind("[替换") {
            Some(open) if segment.ends_with(']') => {
                let inner = segment[open + 1..segment.len() - 1]
                    .trim()
                    .strip_prefix("替换:")
                    .or_else(|| segment[open + 1..segment.len() - 1].trim().strip_prefix("替换："))
                    .unwrap_or("");
                let ops: Vec<(String, String)> = inner
                    .split('#')
                    .filter_map(|pair| {
                        pair.split_once(">>")
                            .map(|(a, b)| (a.trim().to_string(), b.trim().to_string()))
                    })
                    .filter(|(a, _)| !a.is_empty())
                    .collect();
                (segment[..open].trim(), ops)
            }
            _ => (segment, Vec::new()),
        };
        let mut value = if base.starts_with("j:") || base.starts_with("J:") {
            any_read = true;
            json_field(block, base).unwrap_or_default()
        } else {
            base.to_string()
        };
        for (from, to) in &ops {
            value = value.replace(from.as_str(), to.as_str());
        }
        out.push_str(&value);
    }
    (any_read && !out.trim().is_empty()).then(|| out.trim().to_string())
}

fn json_scalar(value: &Value) -> Option<String> {
    match value {
        Value::String(s) if !s.trim().is_empty() => Some(s.trim().to_string()),
        Value::Number(n) => Some(n.to_string()),
        _ => None,
    }
}

/// Total pages from the rule's 页码/总页数 extraction, when it is an
/// extraction rule rather than a URL template. "1/12" and "共12页"
/// both read as 12 (largest number present).
fn rule_pagecount(obj: &serde_json::Map<String, Value>, html: &str) -> Option<i32> {
    let rule = rule_field(obj, &["总页数", "页码", "pagecount", "分页"])?;
    if rule.contains("{catePg}") || rule.contains("{page}") {
        return None;
    }
    let text = extract_rule_first(html, rule)?;
    let mut best: Option<i32> = None;
    let mut cur = String::new();
    for c in text.chars().chain(std::iter::once(' ')) {
        if c.is_ascii_digit() {
            cur.push(c);
        } else if !cur.is_empty() {
            if let Ok(n) = cur.parse::<i32>() {
                if (1..=100_000).contains(&n) {
                    best = Some(best.map_or(n, |b: i32| b.max(n)));
                }
            }
            cur.clear();
        }
    }
    best
}

/// Resolves a scraped link/cover against the page address;
/// javascript:/data:/# placeholders are not links.
fn resolve_page_url(page_url: &str, raw: &str) -> Option<String> {
    let raw = decode_entities(raw.trim());
    let raw = raw.trim();
    if raw.is_empty() || raw == "#" {
        return None;
    }
    let lower = raw.to_ascii_lowercase();
    if lower.starts_with("javascript:") || lower.starts_with("data:") || lower.starts_with("mailto:") {
        return None;
    }
    if lower.starts_with("http://") || lower.starts_with("https://") {
        return Some(raw.to_string());
    }
    let base = Url::parse(page_url).ok()?;
    let joined = base.join(raw).ok()?;
    matches!(joined.scheme(), "http" | "https").then(|| joined.to_string())
}

fn is_usable_cover(raw: &str) -> bool {
    let t = raw.trim();
    !t.is_empty()
        && !t.to_ascii_lowercase().starts_with("data:")
        && (t.contains('/') || t.contains('.'))
}

fn first_srcset_url(raw: &str) -> &str {
    raw.split(',').next().unwrap_or(raw).split_whitespace().next().unwrap_or(raw)
}

/// Chrome region test shared by inference/heuristic: header/nav/
/// footer/aside/form tags or chrome class/id markers on the element
/// or any ancestor.
fn is_chrome_element(el: &scraper::ElementRef) -> bool {
    const CHROME_MARKERS: &[&str] = &[
        "footer", "header", "nav", "menu", "sidebar", "partner", "copyright", "social",
        "share", "friendlink", "friend-link", "breadcrumb", "pagination", "toolbar",
        "topbar", "bottombar", "sponsor", "advert", "banner-ad",
    ];
    let check = |e: &scraper::ElementRef| -> bool {
        let value = e.value();
        if matches!(value.name(), "footer" | "header" | "nav" | "aside" | "form") {
            return true;
        }
        let marker = format!(
            "{} {}",
            value.attr("class").unwrap_or(""),
            value.attr("id").unwrap_or("")
        )
        .to_ascii_lowercase();
        CHROME_MARKERS.iter().any(|m| marker.contains(m))
    };
    check(el)
        || el
            .ancestors()
            .filter_map(scraper::ElementRef::wrap)
            .any(|a| check(&a))
}

/// Ancestor inference for 数组块 0: repeated containers around
/// same-site anchors are the list items the 数组 rule meant to cut.
/// Groups anchors' ancestors (depth 0..=5) by tag+class signature,
/// scores each repeated group by cover/title presence, and returns
/// the best group's outer HTML plus the candidate count for
/// diagnostics. Chrome regions never participate.
fn inferred_rule_blocks(html: &str, page_url: &str) -> (Vec<String>, usize) {
    let Ok(anchor_sel) = scraper::Selector::parse("a[href]") else {
        return (Vec::new(), 0);
    };
    let doc = scraper::Html::parse_document(html);
    let page_host = Url::parse(page_url)
        .ok()
        .and_then(|u| u.host_str().map(|h| h.to_string()));
    // (depth, signature) -> distinct container blocks in page order
    let mut groups: HashMap<(usize, String), Vec<String>> = HashMap::new();
    let mut seen_nodes: HashMap<(usize, String), Vec<String>> = HashMap::new();
    for anchor in doc.select(&anchor_sel) {
        let Some(href) = anchor.value().attr("href").map(|s| s.trim().to_string()) else {
            continue;
        };
        if href.is_empty() || href == "#" || href == "/" {
            continue;
        }
        let lower = href.to_ascii_lowercase();
        if lower.starts_with("javascript:")
            || lower.starts_with("mailto:")
            || lower.contains("/login")
            || lower.contains("/register")
        {
            continue;
        }
        let host = Url::parse(page_url)
            .ok()
            .and_then(|base| base.join(&href).ok())
            .and_then(|u| u.host_str().map(|h| h.to_string()));
        if host.is_some() && page_host.is_some() && host != page_host {
            continue; // off-site: partner/ad, not a list item
        }
        if is_chrome_element(&anchor) {
            continue;
        }
        let mut chain: Vec<scraper::ElementRef> = vec![anchor];
        chain.extend(
            anchor
                .ancestors()
                .filter_map(scraper::ElementRef::wrap)
                .take(5),
        );
        for (depth, el) in chain.into_iter().enumerate() {
            let name = el.value().name();
            if matches!(name, "html" | "body" | "main" | "ul" | "ol" | "table" | "tbody") {
                continue;
            }
            if is_chrome_element(&el) {
                continue;
            }
            let classes: Vec<&str> = el
                .value()
                .attr("class")
                .unwrap_or("")
                .split_whitespace()
                .filter(|t| t.len() <= 40 && !t.chars().filter(|c| c.is_ascii_digit()).count().gt(&4))
                .take(4)
                .collect();
            let signature = format!("{name}.{}", classes.join("."));
            let key = (depth, signature);
            let nodes = seen_nodes.entry(key.clone()).or_default();
            let node_key = format!("{:?}", el.id());
            if nodes.contains(&node_key) {
                continue;
            }
            nodes.push(node_key);
            groups.entry(key).or_default().push(el.html());
        }
    }
    let mut best: Option<(f64, Vec<String>)> = None;
    let mut largest = 0usize;
    for ((depth, _sig), blocks) in groups {
        largest = largest.max(blocks.len());
        if blocks.len() < 2 {
            continue;
        }
        let sample = &blocks[..blocks.len().min(24)];
        let with_cover = sample
            .iter()
            .filter(|b| {
                b.to_ascii_lowercase().contains("<img")
                    || background_image_url(b).is_some()
            })
            .count() as f64
            / sample.len() as f64;
        let with_title = sample
            .iter()
            .filter(|b| {
                attr_value(b, "title").is_some_and(|t| !clean_text(&t).is_empty())
                    || attr_value(b, "alt").is_some_and(|t| !clean_text(&t).is_empty())
                    || clean_text(b).chars().count() >= 2
            })
            .count() as f64
            / sample.len() as f64;
        if with_cover < 0.34 && with_title < 0.5 {
            continue;
        }
        // Repeated + cover/title-rich wins; shallower containers
        // (the item itself) beat wrappers holding several items,
        // which the distinct-count already penalizes.
        let score = (blocks.len().min(80) as f64) * (0.4 + with_cover + with_title)
            - depth as f64 * 1.5;
        if best.as_ref().is_none_or(|(s, _)| score > *s) {
            best = Some((score, blocks));
        }
    }
    match best {
        Some((_, blocks)) => {
            let candidates = blocks.len();
            (blocks, candidates)
        }
        None => (Vec::new(), largest),
    }
}

/// Generic heuristic items: anchors wrapping an image, scored so
/// footer/nav/partner-logo anchors stay out. Returns (title, href,
/// cover, remarks) — remarks is any anchor text beyond the title
/// (a subtitle/status line is a strong content signal; partner
/// logos never carry one). Only used when the rule's 数组 field is
/// missing or cut zero blocks.
fn generic_anchor_items_diag(
    html: &str,
    page_url: &str,
) -> (Vec<(String, String, String, String)>, usize) {
    let Ok(anchor_sel) = scraper::Selector::parse("a[href]") else {
        return (Vec::new(), 0);
    };
    let Ok(img_sel) = scraper::Selector::parse("img") else {
        return (Vec::new(), 0);
    };
    let mut candidates = 0usize;
    let doc = scraper::Html::parse_document(html);
    let page_host = Url::parse(page_url)
        .ok()
        .and_then(|u| u.host_str().map(|h| h.to_string()));
    let mut out = Vec::new();
    for anchor in doc.select(&anchor_sel) {
        if out.len() >= RULE_LIST_MAX_ITEMS {
            break;
        }
        let Some(href) = anchor.value().attr("href").map(|s| s.trim().to_string()) else {
            continue;
        };
        if href.is_empty() || href == "#" || href == "/" {
            continue;
        }
        let href_lower = href.to_ascii_lowercase();
        if href_lower.starts_with("javascript:")
            || href_lower.starts_with("mailto:")
            || href_lower.contains("/login")
            || href_lower.contains("/register")
            || href_lower.contains("/search")
        {
            continue;
        }
        if is_chrome_element(&anchor) {
            continue;
        }
        // Cover inside the anchor, else a sibling image / inline
        // background / data-cover in the parent container (card
        // layouts where the anchor only wraps the title).
        let parent = anchor.parent().and_then(scraper::ElementRef::wrap);
        let img = anchor
            .select(&img_sel)
            .next()
            .or_else(|| parent.and_then(|par| par.select(&img_sel).next()));
        let cover = img.and_then(|img| {
            LAZY_COVER_ATTRS
                .iter()
                .find_map(|a| img.value().attr(a).filter(|s| is_real_cover(s)))
                .or_else(|| img.value().attr("src").filter(|s| is_real_cover(s)))
                .or_else(|| {
                    img.value()
                        .attr("data-srcset")
                        .or_else(|| img.value().attr("srcset"))
                        .map(first_srcset_url)
                        .filter(|s| is_real_cover(s))
                })
                .map(|s| s.to_string())
        })
        .or_else(|| background_image_url(&anchor.html()))
        .or_else(|| parent.and_then(|par| background_image_url(&par.html())))
        .or_else(|| {
            LAZY_COVER_ATTRS.iter().find_map(|a| {
                anchor
                    .value()
                    .attr(a)
                    .filter(|v| is_real_cover(v))
                    .map(|v| v.to_string())
                    .or_else(|| {
                        parent.and_then(|par| {
                            par.value()
                                .attr(a)
                                .filter(|v| is_real_cover(v))
                                .map(|v| v.to_string())
                        })
                    })
            })
        });
        let Some(cover) = cover else {
            continue;
        };
        candidates += 1;
        // Title: anchor title, img alt, else the anchor's first
        // text line; remaining text is the subtitle/remarks.
        let anchor_text = clean_text(&anchor.text().collect::<Vec<_>>().join(" "));
        let title = anchor
            .value()
            .attr("title")
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .or_else(|| {
                img.and_then(|img| {
                    img.value()
                        .attr("alt")
                        .map(|s| s.trim().to_string())
                        .filter(|s| !s.is_empty())
                })
            })
            .or_else(|| {
                img.and_then(|img| {
                    img.value()
                        .attr("title")
                        .map(|s| s.trim().to_string())
                        .filter(|s| !s.is_empty())
                })
            })
            .unwrap_or_else(|| anchor_text.clone());
        let title = clean_title(&title);
        if title.is_empty() {
            continue;
        }
        let remarks = if anchor_text.len() > title.len() && anchor_text.contains(&title) {
            clean_text(&anchor_text.replacen(&title, "", 1))
        } else if anchor_text != title {
            anchor_text.clone()
        } else {
            String::new()
        };
        // Scoring: content signals up, partner/logo signals down.
        // Threshold keeps same-site programme items and drops
        // off-site logo links even outside a marked footer.
        let mut score: i32 = 0;
        let resolved_host = Url::parse(page_url)
            .ok()
            .and_then(|base| base.join(&href).ok())
            .and_then(|u| u.host_str().map(|h| h.to_string()));
        if resolved_host.is_some() && resolved_host == page_host {
            score += 2;
        } else {
            score -= 3; // off-site: partner/ad link until proven otherwise
        }
        if title.chars().any(|c| ('\u{4e00}'..='\u{9fff}').contains(&c))
            || title.contains(char::is_whitespace)
        {
            score += 2;
        }
        if !remarks.is_empty() {
            score += 1;
        }
        if is_slug_title(&title) {
            score -= 3;
        }
        let junk_words = format!(
            "{} {} {} {}",
            title.to_ascii_lowercase(),
            cover.to_ascii_lowercase(),
            anchor.value().attr("class").unwrap_or("").to_ascii_lowercase(),
            img.and_then(|i| i.value().attr("class")).unwrap_or("").to_ascii_lowercase()
        );
        if ["logo", "partner", "sponsor", "badge", "icon-"]
            .iter()
            .any(|w| junk_words.contains(w))
        {
            score -= 4;
        }
        // Declared tiny dimensions are icons/logos, not posters.
        let dim = |name: &str| {
            img.and_then(|img| img.value().attr(name))
                .and_then(|v| v.trim().trim_end_matches("px").parse::<i32>().ok())
        };
        if let (Some(w), Some(h)) = (dim("width"), dim("height")) {
            if w <= 200 && h <= 80 {
                score -= 2;
            }
        }
        if score < 3 {
            continue;
        }
        out.push((title, href, cover, remarks));
    }
    // Text anchors without any cover (a many, img few — the list
    // is text rows, covers lazy-loaded by JS): repeated same-site
    // detail-shaped links with real titles become items, cover
    // from background/data attributes when present, else empty.
    if out.is_empty() {
        const NAV_WORDS: &[&str] = &[
            "首页", "登录", "注册", "搜索", "分类", "排行", "我的", "更多", "上一页", "下一页",
            "home", "login", "register", "search", "more",
        ];
        let mut rows: Vec<(String, String, String, String, String)> = Vec::new();
        for anchor in doc.select(&anchor_sel) {
            let Some(href) = anchor.value().attr("href").map(|s| s.trim().to_string()) else {
                continue;
            };
            if href.is_empty() || href == "#" || href == "/" {
                continue;
            }
            let href_lower = href.to_ascii_lowercase();
            if href_lower.starts_with("javascript:")
                || href_lower.starts_with("mailto:")
                || ["/login", "/register", "/search", "/user", "/member"]
                    .iter()
                    .any(|w| href_lower.contains(w))
            {
                continue;
            }
            if is_chrome_element(&anchor) {
                continue;
            }
            let resolved_host = Url::parse(page_url)
                .ok()
                .and_then(|base| base.join(&href).ok())
                .and_then(|u| u.host_str().map(|h| h.to_string()));
            if resolved_host.is_none() || resolved_host != page_host {
                continue;
            }
            let title = anchor
                .value()
                .attr("title")
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| clean_text(&anchor.text().collect::<Vec<_>>().join(" ")));
            let title = clean_title(&title);
            if title.chars().count() < 2
                || title.chars().count() > 60
                || is_slug_title(&title)
                || NAV_WORDS.iter().any(|w| title.eq_ignore_ascii_case(w))
            {
                continue;
            }
            // Detail-shaped: a digit in the path or a known detail
            // segment; group key is the first path segment so only
            // repeated patterns (a real list) survive below.
            let path = href.split(['?', '#']).next().unwrap_or("");
            let detail_shaped = path.chars().any(|c| c.is_ascii_digit())
                || ["room", "live", "detail", "vod", "video", "play", "anchor", "show"]
                    .iter()
                    .any(|w| href_lower.contains(w));
            if !detail_shaped {
                continue;
            }
            let group = path
                .trim_start_matches('/')
                .split('/')
                .next()
                .unwrap_or("")
                .to_ascii_lowercase();
            let parent = anchor.parent().and_then(scraper::ElementRef::wrap);
            let cover = background_image_url(&anchor.html())
                .or_else(|| parent.and_then(|par| background_image_url(&par.html())))
                .or_else(|| {
                    LAZY_COVER_ATTRS.iter().find_map(|a| {
                        anchor
                            .value()
                            .attr(a)
                            .filter(|v| is_real_cover(v))
                            .map(|v| v.to_string())
                    })
                })
                .unwrap_or_default();
            rows.push((title, href, cover, String::new(), group));
        }
        let mut group_counts: HashMap<String, usize> = HashMap::new();
        for (_, _, _, _, group) in &rows {
            *group_counts.entry(group.clone()).or_default() += 1;
        }
        let mut seen: Vec<String> = Vec::new();
        for (title, href, cover, remarks, group) in rows {
            if out.len() >= RULE_LIST_MAX_ITEMS {
                break;
            }
            if group_counts.get(&group).copied().unwrap_or(0) < 3 {
                continue;
            }
            if seen.contains(&href) {
                continue;
            }
            seen.push(href.clone());
            candidates += 1;
            out.push((title, href, cover, remarks));
        }
    }
    // Card layouts without anchors: data-href/data-url containers
    // wrapping an image and a title.
    if out.is_empty() {
        if let Ok(sel) = scraper::Selector::parse("[data-href], [data-url]") {
            for el in doc.select(&sel) {
                if out.len() >= RULE_LIST_MAX_ITEMS {
                    break;
                }
                if is_chrome_element(&el) {
                    continue;
                }
                let Some(href) = el
                    .value()
                    .attr("data-href")
                    .or_else(|| el.value().attr("data-url"))
                    .map(|s| s.trim().to_string())
                    .filter(|s| !s.is_empty() && s != "#")
                else {
                    continue;
                };
                let host = Url::parse(page_url)
                    .ok()
                    .and_then(|base| base.join(&href).ok())
                    .and_then(|u| u.host_str().map(|h| h.to_string()));
                if host.is_some() && page_host.is_some() && host != page_host {
                    continue;
                }
                let cover = el
                    .select(&img_sel)
                    .next()
                    .and_then(|img| {
                        LAZY_COVER_ATTRS
                            .iter()
                            .find_map(|a| img.value().attr(a).filter(|v| is_real_cover(v)))
                            .or_else(|| img.value().attr("src").filter(|v| is_real_cover(v)))
                            .map(|v| v.to_string())
                    })
                    .or_else(|| background_image_url(&el.html()));
                let Some(cover) = cover else { continue };
                candidates += 1;
                let title = el
                    .value()
                    .attr("title")
                    .map(|s| s.trim().to_string())
                    .filter(|s| !s.is_empty())
                    .unwrap_or_else(|| clean_text(&el.text().collect::<Vec<_>>().join(" ")));
                let title = clean_title(&title);
                if title.is_empty() || is_slug_title(&title) {
                    continue;
                }
                out.push((title, href, cover, String::new()));
            }
        }
    }
    (out, candidates)
}

/// First `name="…"` / `name='…'` / `name=…` attribute value in a
/// fragment (attribute name matched case-insensitively, on a word
/// boundary so `src` does not match `data-src` first when asked
/// plainly — data-* variants are queried explicitly).
fn attr_value(fragment: &str, name: &str) -> Option<String> {
    let lower = fragment.to_ascii_lowercase();
    let needle = name.to_ascii_lowercase();
    let mut from = 0;
    while let Some(pos) = lower[from..].find(&needle) {
        let start = from + pos;
        let before_ok = start == 0
            || !matches!(lower.as_bytes()[start - 1], b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_');
        let rest = &fragment[start + needle.len()..];
        let rest_trim = rest.trim_start();
        if before_ok {
            if let Some(after_eq) = rest_trim.strip_prefix('=') {
                let after_eq = after_eq.trim_start();
                if let Some(quoted) = after_eq.strip_prefix('"') {
                    if let Some(end) = quoted.find('"') {
                        return Some(decode_entities(&quoted[..end]));
                    }
                } else if let Some(quoted) = after_eq.strip_prefix('\'') {
                    if let Some(end) = quoted.find('\'') {
                        return Some(decode_entities(&quoted[..end]));
                    }
                } else {
                    let end = after_eq
                        .find(|c: char| c.is_whitespace() || c == '>')
                        .unwrap_or(after_eq.len());
                    if end > 0 {
                        return Some(decode_entities(&after_eq[..end]));
                    }
                }
            }
        }
        from = start + needle.len();
    }
    None
}

/// Strips tags, decodes entities, collapses whitespace.
fn clean_text(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut in_tag = false;
    for c in raw.chars() {
        match c {
            '<' => in_tag = true,
            '>' => {
                in_tag = false;
                out.push(' ');
            }
            _ if !in_tag => out.push(c),
            _ => {}
        }
    }
    decode_entities(&out)
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
}

fn decode_entities(raw: &str) -> String {
    if !raw.contains('&') {
        return raw.to_string();
    }
    let mut out = String::with_capacity(raw.len());
    let mut rest = raw;
    while let Some(pos) = rest.find('&') {
        out.push_str(&rest[..pos]);
        let tail = &rest[pos..];
        let Some(semi) = tail[..tail.len().min(12)].find(';') else {
            out.push('&');
            rest = &tail[1..];
            continue;
        };
        let entity = &tail[1..semi];
        let decoded: Option<String> = match entity {
            "amp" => Some("&".to_string()),
            "lt" => Some("<".to_string()),
            "gt" => Some(">".to_string()),
            "quot" => Some("\"".to_string()),
            "apos" | "#39" => Some("'".to_string()),
            "nbsp" => Some(" ".to_string()),
            _ if entity.starts_with("#x") || entity.starts_with("#X") => {
                u32::from_str_radix(&entity[2..], 16)
                    .ok()
                    .and_then(char::from_u32)
                    .map(|c| c.to_string())
            }
            _ if entity.starts_with('#') => entity[1..]
                .parse::<u32>()
                .ok()
                .and_then(char::from_u32)
                .map(|c| c.to_string()),
            _ => None,
        };
        match decoded {
            Some(s) => {
                out.push_str(&s);
                rest = &tail[semi + 1..];
            }
            None => {
                out.push('&');
                rest = &tail[1..];
            }
        }
    }
    out.push_str(rest);
    out
}

// ---------------------------------------------------------- extraction rules

/// All values an extraction rule yields on a fragment (数组 blocks,
/// or a field rule applied page-wide). Forms, in order:
/// - `before&&after` literal cut (XBPQ standard; `after` may be
///   `Text` for tag-stripped text, `before` may be a selector);
/// - regex with a capture group (`<li>(.*?)</li>`);
/// - CSS selector, optionally `@attr` / `@Text` (drpy spelling);
/// - a bare attribute name (`href`, `data-original`, …);
/// - `Text` for the fragment's text.
fn extract_rule_all(fragment: &str, rule: &str) -> Vec<String> {
    // Double-escaped rules (rule JSON nested in another JSON string)
    // arrive with literal \" / \' sequences; the page has plain quotes.
    let unescaped;
    let rule = if rule.contains("\\\"") || rule.contains("\\'") {
        unescaped = rule.replace("\\\"", "\"").replace("\\'", "'");
        unescaped.trim()
    } else {
        rule.trim()
    };
    if rule.is_empty() {
        return Vec::new();
    }
    // `||` alternatives: first spelling that yields anything wins
    // (XBPQ 备选规则). A regex alternation inside a capture group
    // is not an alternative separator.
    if split_rule_alternatives(rule).is_some() {
        for alt in ordered_rule_alternatives(rule) {
            let out = extract_rule_all(fragment, &alt);
            if !out.is_empty() {
                return out;
            }
        }
        return Vec::new();
    }
    // Trailing replacement ops: `[替换:old#new]`, `[replace:old#new]`,
    // `[old#new]`, `[old>>new]` (several may stack).
    if let Some((base, ops)) = split_rule_replacements(rule) {
        let mut out = extract_rule_all(fragment, &base);
        for (from, to) in ops {
            if from.is_empty() {
                continue;
            }
            out = out.iter().map(|v| v.replace(&from, &to)).collect();
        }
        return out.into_iter().filter(|v| !v.trim().is_empty()).collect();
    }
    extract_rule_all_inner(fragment, rule)
}

/// One `||` alternative tagged for the folder （二级） listing:
/// `分类1二级--ageCategories:&&,preModeration`. Returns the rule
/// with the tag stripped when the alternative carries one.
fn strip_second_level_marker(alt: &str) -> Option<&str> {
    let alt = alt.trim();
    let (head, rest) = alt.split_once("二级--")?;
    let head = head.trim();
    let tagged = head.is_empty()
        || head == "分类"
        || (head.starts_with("分类")
            && head["分类".len()..].chars().all(|c| c.is_ascii_digit()));
    tagged.then(|| rest.trim()).filter(|r| !r.is_empty())
}

/// `||` alternatives in evaluation order: untagged spellings first
/// (the normal category listing), then 二级-tagged ones with the
/// tag stripped (folder listings). A rule without alternatives
/// yields itself. Real XBPQ JSON-API rules pair every field this
/// way (`j:models||分类1二级--…`, `j:username||分类1二级--'…'`,
/// `<m3u8 template>||分类1二级--<folder api>`), so evaluating the
/// raw string as one rule cuts nothing.
fn ordered_rule_alternatives(rule: &str) -> Vec<String> {
    let Some(alts) = split_rule_alternatives(rule) else {
        return vec![rule.trim().to_string()];
    };
    let mut plain: Vec<String> = Vec::new();
    let mut tagged: Vec<String> = Vec::new();
    for alt in alts {
        match strip_second_level_marker(alt) {
            Some(stripped) => tagged.push(stripped.to_string()),
            None => plain.push(alt.trim().to_string()),
        }
    }
    plain.extend(tagged);
    plain
}

/// Splits `a||b||c` alternatives; `None` when there is no top-level
/// `||` (inside parentheses/brackets it is regex/selector syntax).
fn split_rule_alternatives(rule: &str) -> Option<Vec<&str>> {
    let bytes = rule.as_bytes();
    let mut depth = 0i32;
    let mut parts = Vec::new();
    let mut start = 0usize;
    let mut i = 0usize;
    while i + 1 < bytes.len() {
        match bytes[i] {
            b'(' | b'[' => depth += 1,
            b')' | b']' => depth -= 1,
            b'|' if depth <= 0 && bytes[i + 1] == b'|' => {
                parts.push(rule[start..i].trim());
                start = i + 2;
                i += 2;
                continue;
            }
            _ => {}
        }
        i += 1;
    }
    if parts.is_empty() {
        return None;
    }
    parts.push(rule[start..].trim());
    let parts: Vec<&str> = parts.into_iter().filter(|p| !p.is_empty()).collect();
    (parts.len() > 1).then_some(parts)
}

/// Peels trailing `[…#…]` / `[…>>…]` replacement ops off a rule.
/// Attribute selectors (`a[href]`, `$.list[*]`) carry neither `#`
/// nor `>>` in the bracket, so they are left alone.
fn split_rule_replacements(rule: &str) -> Option<(String, Vec<(String, String)>)> {
    let mut base = rule.trim().to_string();
    let mut ops: Vec<(String, String)> = Vec::new();
    loop {
        if !base.ends_with(']') {
            break;
        }
        let Some(open) = base.rfind('[') else { break };
        if open == 0 {
            break;
        }
        let inner = base[open + 1..base.len() - 1].trim();
        let inner = inner
            .strip_prefix("替换:")
            .or_else(|| inner.strip_prefix("替换："))
            .or_else(|| inner.strip_prefix("replace:"))
            .unwrap_or(inner);
        let pair = inner
            .split_once('#')
            .or_else(|| inner.split_once(">>"))
            .map(|(a, b)| (a.trim().to_string(), b.trim().to_string()));
        let Some(pair) = pair else { break };
        ops.push(pair);
        base.truncate(open);
        base = base.trim_end().to_string();
    }
    if ops.is_empty() || base.is_empty() {
        return None;
    }
    ops.reverse();
    Some((base, ops))
}

fn extract_rule_all_inner(fragment: &str, rule: &str) -> Vec<String> {
    let rule = rule.trim();
    if rule.is_empty() {
        return Vec::new();
    }
    if let Some((before, after)) = rule.split_once("&&") {
        let (before, after) = (before.trim(), after.trim());
        if after.eq_ignore_ascii_case("text") {
            // drpy `selector&&Text`: text of the selected elements,
            // or of the whole fragment when no selector matches.
            let selected = extract_selector_all(fragment, before, None);
            if !selected.is_empty() {
                return selected;
            }
            let text = clean_text(fragment);
            return if text.is_empty() { Vec::new() } else { vec![text] };
        }
        // drpy pair form: `selector&&attr`, `selector&&Text`,
        // `selector&&selector` (数组: ".list&&li"). The selector
        // side carries no `<`/`=`/quote, which is what separates it
        // from the XBPQ literal form (`title="&&"`, `<li>&&</li>`).
        if is_selector_like(before) {
            let paired = extract_selector_pair_all(fragment, before, after);
            if !paired.is_empty() {
                return paired;
            }
        }
        let literal = extract_literal_all(fragment, before, after);
        if !literal.is_empty() {
            return literal;
        }
        // Tolerant tag match: the rule's opening tag spelled with a
        // different attribute order, single/no quotes, or missing
        // the extra attributes the page carries (the reported
        // 数组块 0 shape: rule and page both fine, spelling apart).
        let tolerant = extract_tolerant_tag_all(fragment, before, after);
        if !tolerant.is_empty() {
            return tolerant;
        }
        // `before` may be a selector whose elements' inner HTML is
        // then cut by `after`; or a regex.
        let mut out = Vec::new();
        for block in extract_selector_all(fragment, before, Some("html")) {
            out.extend(extract_literal_all(&block, "", after));
        }
        if !out.is_empty() {
            return out;
        }
        return extract_regex_all(fragment, rule);
    }
    if rule.eq_ignore_ascii_case("text") || rule == "*" {
        let text = clean_text(fragment);
        return if text.is_empty() { Vec::new() } else { vec![text] };
    }
    // A bare opening-tag 数组 rule (`<li class="item">`): blocks are
    // the matching elements' inner HTML.
    if rule.starts_with('<') && !rule.contains('(') {
        if let Some(tag) = literal_tag_name(rule) {
            let out = extract_tolerant_tag_all(fragment, rule, &format!("</{tag}>"));
            if !out.is_empty() {
                return out;
            }
        }
    }
    if let Some((selector, attr)) = rule.rsplit_once('@') {
        if !selector.trim().is_empty() && !attr.trim().is_empty() && !selector.contains('<') {
            let out = extract_selector_all(fragment, selector.trim(), Some(attr.trim()));
            if !out.is_empty() {
                return out;
            }
        }
    }
    if is_attr_name(rule) {
        return attr_value(fragment, rule).into_iter().collect();
    }
    let regex_out = extract_regex_all(fragment, rule);
    if !regex_out.is_empty() {
        return regex_out;
    }
    let selector_out = extract_selector_all(fragment, rule, Some("outer"));
    if !selector_out.is_empty() {
        return selector_out;
    }
    // Last resort: the rule as a literal "before" marker, value up
    // to the next quote or tag open.
    extract_literal_all(fragment, rule, "\"")
        .into_iter()
        .chain(extract_literal_all(fragment, rule, "<"))
        .take(1)
        .collect()
}

fn extract_rule_first(fragment: &str, rule: &str) -> Option<String> {
    extract_rule_all(fragment, rule)
        .into_iter()
        .find(|s| !s.trim().is_empty())
}

/// Tag name of a literal opening-tag rule side (`<li class=…>` → li).
fn literal_tag_name(side: &str) -> Option<String> {
    let s = side.trim_start().strip_prefix('<')?;
    if s.starts_with('/') {
        return None;
    }
    let tag: String = s
        .chars()
        .take_while(|c| c.is_ascii_alphanumeric() || *c == '-')
        .collect();
    (!tag.is_empty()).then(|| tag.to_ascii_lowercase())
}

/// Attributes spelled in a literal opening tag, any quote style
/// (`class="item"`, `class='item'`, `class=item`, bare `hidden`).
/// Values may carry `*` wildcards.
fn literal_tag_attrs(side: &str) -> Vec<(String, String)> {
    let Some(tag) = literal_tag_name(side) else {
        return Vec::new();
    };
    let rest = side.trim_start()[1 + tag.len()..].trim_end_matches('>').trim();
    let mut out = Vec::new();
    let bytes = rest.as_bytes();
    let mut i = 0usize;
    while i < bytes.len() {
        while i < bytes.len() && (bytes[i] as char).is_whitespace() {
            i += 1;
        }
        let name_start = i;
        while i < bytes.len()
            && ((bytes[i] as char).is_ascii_alphanumeric() || matches!(bytes[i], b'-' | b'_' | b':'))
        {
            i += 1;
        }
        if i == name_start {
            break;
        }
        let name = rest[name_start..i].to_ascii_lowercase();
        while i < bytes.len() && (bytes[i] as char).is_whitespace() {
            i += 1;
        }
        let mut value = String::new();
        if i < bytes.len() && bytes[i] == b'=' {
            i += 1;
            while i < bytes.len() && (bytes[i] as char).is_whitespace() {
                i += 1;
            }
            if i < bytes.len() && matches!(bytes[i], b'"' | b'\'') {
                let quote = bytes[i];
                i += 1;
                let vstart = i;
                while i < bytes.len() && bytes[i] != quote {
                    i += 1;
                }
                value = rest[vstart..i].to_string();
                i = (i + 1).min(bytes.len());
            } else {
                let vstart = i;
                while i < bytes.len()
                    && !(bytes[i] as char).is_whitespace()
                    && bytes[i] != b'>'
                {
                    i += 1;
                }
                value = rest[vstart..i].to_string();
            }
        }
        out.push((name, value));
    }
    out
}

/// Does a page attribute value satisfy a rule value? `*` is a
/// wildcard; class values match by token subset (page may carry
/// extra classes); other values match exactly or by containment
/// when the rule value is a distinctive substring.
fn attr_value_matches(name: &str, rule_value: &str, page_value: &str) -> bool {
    if rule_value.is_empty() {
        return true;
    }
    if rule_value.contains('*') {
        // Wildcard segments must appear in order.
        let mut pos = 0usize;
        for part in rule_value.split('*').filter(|p| !p.is_empty()) {
            match page_value[pos..].find(part) {
                Some(found) => pos += found + part.len(),
                None => return false,
            }
        }
        return true;
    }
    if name == "class" {
        let page_tokens: Vec<&str> = page_value.split_whitespace().collect();
        return rule_value
            .split_whitespace()
            .all(|t| page_tokens.contains(&t));
    }
    page_value == rule_value || page_value.contains(rule_value)
}

/// Tolerant form of `<tag attrs…>&&after`: DOM elements with the
/// rule's tag whose attributes satisfy the rule's (any order, any
/// quote style, extra page attributes allowed). When `after` is
/// the matching close tag the block is the element's inner HTML;
/// otherwise the literal `after` cut runs inside the outer HTML.
fn extract_tolerant_tag_all(fragment: &str, before: &str, after: &str) -> Vec<String> {
    let Some(tag) = literal_tag_name(before) else {
        return Vec::new();
    };
    if !before.trim_start().starts_with('<') {
        return Vec::new();
    }
    let attrs = literal_tag_attrs(before);
    let Ok(sel) = scraper::Selector::parse(&tag) else {
        return Vec::new();
    };
    let doc = scraper::Html::parse_fragment(fragment);
    let after_norm = after.trim().to_ascii_lowercase().replace(' ', "");
    let is_close = after_norm == format!("</{tag}>");
    let mut out = Vec::new();
    for el in doc.select(&sel) {
        if out.len() >= RULE_LIST_MAX_ITEMS * 2 {
            break;
        }
        let matched = attrs.iter().all(|(name, value)| {
            el.value()
                .attr(name)
                .is_some_and(|page| attr_value_matches(name, value, page))
        });
        if !matched {
            continue;
        }
        if is_close || after.trim().is_empty() {
            out.push(el.inner_html());
        } else {
            out.extend(extract_literal_all(&el.html(), "", after));
        }
    }
    out
}

/// jsoup/drpy positional pseudo-classes scraper does not know:
/// `:eq(n)`, `:lt(n)`, `:gt(n)`, `:first`, `:last`, `:even`,
/// `:odd`, `:contains(text)`, `:containsOwn(text)`. Stripped from
/// the selector and applied to the result list.
#[derive(Debug, Clone, PartialEq)]
enum SelectorFilter {
    Eq(i32),
    Lt(i32),
    Gt(i32),
    First,
    Last,
    Even,
    Odd,
    Contains(String),
}

fn split_selector_pseudo(selector: &str) -> Option<(String, SelectorFilter, String)> {
    let s = selector.trim();
    for name in [":eq(", ":lt(", ":gt(", ":containsOwn(", ":contains("] {
        if let Some(pos) = s.find(name) {
            let arg_start = pos + name.len();
            let close = s[arg_start..].find(')').map(|i| arg_start + i)?;
            let arg = s[arg_start..close].trim().trim_matches(['"', '\'']);
            let filter = match name {
                ":eq(" => arg.parse().ok().map(SelectorFilter::Eq)?,
                ":lt(" => arg.parse().ok().map(SelectorFilter::Lt)?,
                ":gt(" => arg.parse().ok().map(SelectorFilter::Gt)?,
                _ => SelectorFilter::Contains(arg.to_string()),
            };
            return Some((
                s[..pos].trim().to_string(),
                filter,
                s[close + 1..].trim().to_string(),
            ));
        }
    }
    for (name, filter) in [
        (":first", SelectorFilter::First),
        (":last", SelectorFilter::Last),
        (":even", SelectorFilter::Even),
        (":odd", SelectorFilter::Odd),
    ] {
        if let Some(pos) = s.find(name) {
            let rest = s[pos + name.len()..].trim();
            // `:first-child` etc. are real CSS, not jsoup `:first`.
            if rest.starts_with('-') {
                continue;
            }
            return Some((s[..pos].trim().to_string(), filter, rest.to_string()));
        }
    }
    None
}

/// Elements matching a selector that may carry a jsoup
/// pseudo-class in the middle, as outer HTML + text pairs is not
/// enough for pair extraction, so this returns element HTML and
/// callers re-parse. Used by selector extraction; pair extraction
fn select_elements<'a>(
    doc: &'a scraper::Html,
    selector: &str,
) -> Vec<scraper::ElementRef<'a>> {
    if let Some((head, filter, rest)) = split_selector_pseudo(selector) {
        if head.is_empty() {
            return Vec::new();
        }
        let Ok(sel) = scraper::Selector::parse(&head) else {
            return Vec::new();
        };
        let heads: Vec<scraper::ElementRef> = doc.select(&sel).collect();
        let heads = apply_selector_filter(heads, &Some(filter), |el| {
            clean_text(&el.text().collect::<Vec<_>>().join(" "))
        });
        if rest.is_empty() {
            return heads;
        }
        // Rest may itself carry a pseudo-class or a combinator.
        let rest = rest.trim_start_matches(['>', '+', '~']).trim();
        if rest.is_empty() {
            return heads;
        }
        let mut out = Vec::new();
        for head_el in heads {
            out.extend(select_descendants(head_el, rest));
        }
        return out;
    }
    match scraper::Selector::parse(selector.trim()) {
        Ok(sel) => doc.select(&sel).collect(),
        Err(_) => Vec::new(),
    }
}

fn select_descendants<'a>(
    parent: scraper::ElementRef<'a>,
    selector: &str,
) -> Vec<scraper::ElementRef<'a>> {
    if let Some((head, filter, rest)) = split_selector_pseudo(selector) {
        if head.is_empty() {
            return Vec::new();
        }
        let Ok(sel) = scraper::Selector::parse(&head) else {
            return Vec::new();
        };
        let heads: Vec<scraper::ElementRef> = parent.select(&sel).collect();
        let heads = apply_selector_filter(heads, &Some(filter), |el| {
            clean_text(&el.text().collect::<Vec<_>>().join(" "))
        });
        if rest.is_empty() {
            return heads;
        }
        let rest = rest.trim_start_matches(['>', '+', '~']).trim();
        let mut out = Vec::new();
        for head_el in heads {
            out.extend(select_descendants(head_el, rest));
        }
        return out;
    }
    match scraper::Selector::parse(selector.trim()) {
        Ok(sel) => parent.select(&sel).collect(),
        Err(_) => Vec::new(),
    }
}

fn apply_selector_filter<T>(items: Vec<T>, filter: &Option<SelectorFilter>, text_of: impl Fn(&T) -> String) -> Vec<T> {
    let Some(filter) = filter else { return items };
    let len = items.len() as i32;
    let idx = |n: i32| if n < 0 { len + n } else { n };
    items
        .into_iter()
        .enumerate()
        .filter(|(i, item)| {
            let i = *i as i32;
            match filter {
                SelectorFilter::Eq(n) => i == idx(*n),
                SelectorFilter::Lt(n) => i < idx(*n),
                SelectorFilter::Gt(n) => i > idx(*n),
                SelectorFilter::First => i == 0,
                SelectorFilter::Last => i == len - 1,
                SelectorFilter::Even => i % 2 == 0,
                SelectorFilter::Odd => i % 2 == 1,
                SelectorFilter::Contains(text) => text_of(item).contains(text.as_str()),
            }
        })
        .map(|(_, item)| item)
        .collect()
}

/// Literal `before … after` cuts, non-overlapping. An empty
/// `before` cuts from the fragment start; an empty `after` takes
/// the rest. `*` in either side is a wildcard (XBPQ rules use it
/// for variable attribute middles): the fixed head must match,
/// then the tail is searched after it.
fn extract_literal_all(fragment: &str, before: &str, after: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut rest = fragment;
    loop {
        if out.len() >= RULE_LIST_MAX_ITEMS * 2 {
            break;
        }
        let start = if before.is_empty() {
            0
        } else {
            match find_wildcard(rest, before) {
                Some(end) => end,
                None => break,
            }
        };
        let tail = &rest[start..];
        if after.is_empty() {
            out.push(tail.to_string());
            break;
        }
        // Tag-balanced cut: 数组 `<div class="item">&&</div>` whose
        // items nest further divs must end at the matching close,
        // not the first inner `</div>` (which can truncate the
        // block before its link/cover and empty the whole list).
        if let Some((value_end, next)) = balanced_tag_cut(before, after, tail) {
            out.push(tail[..value_end].to_string());
            if next == 0 || next >= tail.len() {
                break;
            }
            rest = &tail[next..];
            continue;
        }
        match find_wildcard_start(tail, after) {
            Some((value_end, next)) => {
                out.push(tail[..value_end].to_string());
                if next == 0 {
                    break;
                }
                rest = &tail[next..];
            }
            None => break,
        }
    }
    out
}

/// When `before` ends with an opening tag and `after` is exactly
/// its closing tag, finds the matching close in `tail` counting
/// nested same-tag opens. Returns (value end, offset past the
/// closing tag). `None` for any other rule shape.
fn balanced_tag_cut(before: &str, after: &str, tail: &str) -> Option<(usize, usize)> {
    let before = before.trim_end();
    if !before.ends_with('>') || before.ends_with("/>") {
        return None;
    }
    let open_start = before.rfind('<')?;
    let tag: String = before[open_start + 1..]
        .chars()
        .take_while(|c| c.is_ascii_alphanumeric() || *c == '-')
        .collect();
    if tag.is_empty() || before[open_start..].starts_with("</") {
        return None;
    }
    let after = after.trim();
    if !after.eq_ignore_ascii_case(&format!("</{tag}>")) {
        return None;
    }
    let lower = tail.to_ascii_lowercase();
    let open_pat = format!("<{}", tag.to_ascii_lowercase());
    let close_pat = format!("</{}>", tag.to_ascii_lowercase());
    let mut depth = 1usize;
    let mut pos = 0usize;
    loop {
        let next_open = lower[pos..].find(&open_pat).map(|i| pos + i);
        let next_close = lower[pos..].find(&close_pat).map(|i| pos + i);
        match (next_open, next_close) {
            (_, None) => return None,
            (Some(open), Some(close)) if open < close => {
                // Only a real tag open counts (`<divx` does not),
                // and a self-closing `<div/>` does not nest.
                let after_name = lower.as_bytes().get(open + open_pat.len());
                let boundary = matches!(
                    after_name,
                    Some(b' ') | Some(b'\t') | Some(b'\n') | Some(b'\r') | Some(b'>')
                        | Some(b'/')
                );
                if boundary {
                    let tag_end = lower[open..].find('>').map(|i| open + i);
                    let self_closing = tag_end
                        .is_some_and(|end| lower[open..end].trim_end().ends_with('/'));
                    if !self_closing {
                        depth += 1;
                    }
                    pos = tag_end.map(|end| end + 1).unwrap_or(open + open_pat.len());
                } else {
                    pos = open + open_pat.len();
                }
            }
            (_, Some(close)) => {
                depth -= 1;
                if depth == 0 {
                    return Some((close, close + close_pat.len()));
                }
                pos = close + close_pat.len();
            }
        }
    }
}

/// Finds `pattern` (with `*` wildcards) in `text`; returns the end
/// offset of the match.
fn find_wildcard(text: &str, pattern: &str) -> Option<usize> {
    find_wildcard_span(text, pattern).map(|(_, end)| end)
}

/// Finds `pattern` in `text`; returns (match start, match end).
fn find_wildcard_start(text: &str, pattern: &str) -> Option<(usize, usize)> {
    find_wildcard_span(text, pattern)
}

fn find_wildcard_span(text: &str, pattern: &str) -> Option<(usize, usize)> {
    if !pattern.contains('*') {
        return text.find(pattern).map(|i| (i, i + pattern.len()));
    }
    // `*` covers a variable attribute middle, not half the page:
    // each gap is bounded, and a head whose tail only matches far
    // away retries at the next head occurrence instead of swallowing
    // the items in between into one block.
    const MAX_WILDCARD_GAP: usize = 1024;
    let parts: Vec<&str> = pattern.split('*').filter(|p| !p.is_empty()).collect();
    let (first, rest_parts) = parts.split_first()?;
    let mut search_from = 0usize;
    loop {
        let start = text[search_from..].find(first).map(|i| search_from + i)?;
        let mut pos = start + first.len();
        let mut matched = true;
        for part in rest_parts {
            match text[pos..].find(part).map(|i| pos + i) {
                Some(found) if found - pos <= MAX_WILDCARD_GAP => {
                    pos = found + part.len();
                }
                _ => {
                    matched = false;
                    break;
                }
            }
        }
        if matched {
            return Some((start, pos));
        }
        search_from = start + first.len();
        if search_from >= text.len() {
            return None;
        }
    }
}

/// Regex extraction: capture group 1 when present, else the whole
/// match. Only attempted when the rule actually looks like a regex
/// (a capture group or regex metacharacters beyond plain HTML).
fn extract_regex_all(fragment: &str, rule: &str) -> Vec<String> {
    let looks_regex = rule.contains("(.*")
        || rule.contains("(.+")
        || rule.contains("([")
        || rule.contains("(?")
        || rule.contains("[^")
        || rule.contains("\\d")
        || rule.contains("\\s")
        || rule.contains("\\w")
        || rule.contains("\\.")
        || rule.contains(".*")
        || rule.contains(".+")
        || rule.contains(".*?")
        || (rule.contains('(') && rule.contains('|') && rule.contains(')'));
    if !looks_regex {
        return Vec::new();
    }
    let Ok(re) = regex::Regex::new(&format!("(?s){rule}")) else {
        return Vec::new();
    };
    re.captures_iter(fragment)
        .filter_map(|cap| {
            // First non-empty capture group, else the whole match.
            (1..cap.len())
                .find_map(|i| cap.get(i).filter(|m| !m.as_str().is_empty()))
                .or_else(|| cap.get(0))
                .map(|m| m.as_str().to_string())
        })
        .take(RULE_LIST_MAX_ITEMS * 2)
        .collect()
}

/// CSS-selector extraction via scraper: element text by default,
/// inner HTML for `html`, or the named attribute. Invalid
/// selectors (most literal XBPQ rules) yield nothing.
fn extract_selector_all(fragment: &str, selector: &str, attr: Option<&str>) -> Vec<String> {
    let selector = selector.trim();
    if selector.is_empty() || selector.contains('<') || selector.contains("&&") {
        return Vec::new();
    }
    let doc = scraper::Html::parse_fragment(fragment);
    let elements = select_elements(&doc, selector);
    elements
        .into_iter()
        .filter_map(|el| match attr {
            None | Some("text") | Some("Text") => {
                let text = el.text().collect::<Vec<_>>().join(" ");
                let text = clean_text(&text);
                (!text.is_empty()).then_some(text)
            }
            Some("html") | Some("Html") => Some(el.inner_html()),
            Some("outer") | Some("outerHtml") => Some(el.html()),
            Some(name) => el.value().attr(name).map(|s| s.to_string()),
        })
        .take(RULE_LIST_MAX_ITEMS * 2)
        .collect()
}

fn is_attr_name(rule: &str) -> bool {
    matches!(
        rule,
        "href" | "src" | "title" | "alt" | "poster" | "data-original" | "data-src"
            | "data-lazy-src" | "data-url"
    ) || (rule.starts_with("data-")
        && rule.len() > 5
        && rule.chars().all(|c| c.is_ascii_alphanumeric() || c == '-'))
}

/// A rule side written as a CSS selector rather than a literal HTML
/// fragment: starts with a tag/class/id/attribute marker, contains
/// no `<`, `=`-quoted attribute or `&&`, and parses as a selector.
fn is_selector_like(side: &str) -> bool {
    let s = side.trim();
    if s.is_empty()
        || s.contains('<')
        || s.contains("&&")
        || s.contains('"')
        || s.contains('=')
            && !s.contains('[')
    {
        return false;
    }
    let first = s.chars().next().unwrap_or(' ');
    if !(first.is_ascii_alphabetic() || matches!(first, '.' | '#' | '[' | '*')) {
        return false;
    }
    // A bare word is a tag selector only when it is a plausible tag;
    // otherwise it is a literal marker (`title&&"` style rules are
    // already excluded by the quote check, bare `href&&x` is not a
    // selector pair).
    if s.chars().all(|c| c.is_ascii_alphanumeric() || c == '-') && is_attr_name(s) {
        return false;
    }
    if let Some((head, _, rest)) = split_selector_pseudo(s) {
        return !head.is_empty()
            && scraper::Selector::parse(&head).is_ok()
            && (rest.is_empty() || is_selector_like(rest.trim_start_matches(['>', '+', '~']).trim()));
    }
    scraper::Selector::parse(s).is_ok()
}

/// drpy `selector&&after` extraction: elements matching `before`,
/// then per element the attribute named by `after`, its text
/// (`Text`), or the outer HTML of descendants matching `after` as
/// a selector (the 数组 form, e.g. `.list&&li`).
fn extract_selector_pair_all(fragment: &str, before: &str, after: &str) -> Vec<String> {
    let doc = scraper::Html::parse_fragment(fragment);
    let after = after.trim();
    let mut out = Vec::new();
    let elements = select_elements(&doc, before.trim());
    for el in elements {
        if out.len() >= RULE_LIST_MAX_ITEMS * 2 {
            break;
        }
        if after.eq_ignore_ascii_case("text") {
            let text = clean_text(&el.text().collect::<Vec<_>>().join(" "));
            if !text.is_empty() {
                out.push(text);
            }
        } else if is_attr_name(after) {
            // The element itself first (`a&&href`, `img&&data-src`),
            // then a descendant carrying the attribute.
            let value = el.value().attr(after).map(|s| s.to_string()).or_else(|| {
                let inner = scraper::Selector::parse(&format!("[{after}]")).ok()?;
                el.select(&inner)
                    .next()
                    .and_then(|d| d.value().attr(after).map(|s| s.to_string()))
            });
            if let Some(value) = value {
                if !value.trim().is_empty() {
                    out.push(value);
                }
            }
        } else if after.eq_ignore_ascii_case("html") {
            out.push(el.inner_html());
        } else if is_selector_like(after) {
            {
                let inners = select_descendants(el, after);
                for inner in inners {
                    out.push(inner.html());
                    if out.len() >= RULE_LIST_MAX_ITEMS * 2 {
                        break;
                    }
                }
            }
        }
    }
    out
}

fn is_inline_ext(ext: &str) -> bool {
    let t = ext.trim_start();
    t.starts_with('{') || t.starts_with('[')
}

fn is_remote_ext(ext: &str) -> bool {
    let lower = ext.trim().to_ascii_lowercase();
    lower.starts_with("http://") || lower.starts_with("https://")
}

/// UI-safe ext description: shape and length only, never the address.
/// A relative path means the stored site predates relative-ext
/// resolution at import (or the config had no base URL) — refreshing
/// the config rewrites it; `clan://` is an Android-local rule file
/// the desktop cannot read.
fn ext_shape(ext: &str) -> String {
    let t = ext.trim();
    let len = t.chars().count();
    if t.is_empty() {
        return "ext 为空".to_string();
    }
    let lower = t.to_ascii_lowercase();
    if is_inline_ext(t) {
        format!("ext 为内嵌规则（长度 {len}）")
    } else if is_remote_ext(t) {
        format!("ext 为远程规则地址（长度 {len}）")
    } else if lower.starts_with("clan://") {
        format!("ext 为 clan 本地规则地址（长度 {len}，桌面端无法读取）")
    } else if lower.starts_with("file://") {
        format!("ext 为本地文件地址（长度 {len}）")
    } else if t.starts_with("./")
        || t.starts_with("../")
        || t.starts_with('/')
        || (t.contains('/')
            && [".json", ".txt", ".js"]
                .iter()
                .any(|suf| lower.split(['?', '#']).next().unwrap_or("").ends_with(suf)))
    {
        format!("ext 为相对路径（长度 {len}，未按配置地址解析，刷新或重新导入配置可修复）")
    } else {
        format!("ext 为普通文本（长度 {len}）")
    }
}

/// Which known XBPQ rule fields the rule carries (names only). A rule
/// without 分类 relies on the spider scraping categories off the
/// homepage; one with 分类 but no synthesized categories has an
/// empty/unrecognized 分类 value.
fn rule_fields_diag(rule: &str) -> String {
    let Some(obj) = rule_object(rule) else {
        return "规则未解析出 JSON 对象".to_string();
    };
    let known = ["分类", "分类值", "主页url", "分类url", "数组", "首页数组", "标题", "图片", "链接", "副标题", "页码", "搜索url", "搜索数组", "详情", "简介", "线路数组", "线路标题", "播放数组", "播放标题", "播放链接", "嗅探词", "请求头", "编码"];
    let present: Vec<&str> = known.iter().copied().filter(|k| obj.contains_key(*k)).collect();
    if present.is_empty() {
        return format!("规则不含已知 XBPQ 字段（共 {} 个字段）", obj.len());
    }
    let mut out = format!("规则含字段：{}", present.join("、"));
    if let Some(cate) = obj.get("分类") {
        let cate_len = match cate {
            Value::String(s) => s.trim().chars().count(),
            Value::Array(a) => a.len(),
            _ => 0,
        };
        out.push_str(&format!("（分类长度 {cate_len}）"));
    }
    out
}

/// The rule object inside rule text: the top-level object when it
/// carries rule fields, else a nested object that does (some rules
/// wrap), else the top-level object itself. Lenient parse: real
/// rules carry comments / single quotes / trailing commas the
/// spider's own parser tolerates.
fn rule_object(rule: &str) -> Option<serde_json::Map<String, Value>> {
    let t = rule.trim_start_matches('\u{FEFF}').trim();
    let value = parse_lenient_json(t).ok().or_else(|| {
        let (start, end) = (t.find('{')?, t.rfind('}')?);
        (end > start).then(|| parse_lenient_json(&t[start..=end]).ok()).flatten()
    })?;
    let obj = match value {
        Value::Object(map) => map,
        Value::Array(arr) => arr.into_iter().find_map(|v| match v {
            Value::Object(map) => Some(map),
            _ => None,
        })?,
        _ => return None,
    };
    let is_rule = |m: &serde_json::Map<String, Value>| {
        ["分类", "分类值", "主页url", "分类url"].iter().any(|k| m.contains_key(*k))
    };
    if is_rule(&obj) {
        return Some(obj);
    }
    for v in obj.values() {
        if let Value::Object(inner) = v {
            if is_rule(inner) {
                return Some(inner.clone());
            }
        }
    }
    Some(obj)
}

/// Categories synthesized from an XBPQ rule's 分类/分类值, for when
/// the spider's home returns an empty `class`. `id` is the 分类值 —
/// exactly the `tid` categoryContent substitutes into 分类url's
/// `{cateId}` — and `name` is the display name. Forms covered:
/// `分类: "电影$1#电视剧$2"` (name$value pairs), the 海阔 form
/// `分类: "电影&电视剧"` + `分类值: "1&2"`, `#`-separated name/value
/// lists, bare names (name doubles as the value), and array forms.
fn parse_rule_categories(rule: &str) -> Vec<CategoryDef> {
    let Some(obj) = rule_object(rule) else {
        return Vec::new();
    };
    let values = rule_value_list(obj.get("分类值"));
    let mut pairs: Vec<(String, String)> = Vec::new();
    match obj.get("分类") {
        Some(Value::String(text)) => {
            let text = text.trim();
            // `#` separates pairs in the standard form; a lone
            // `&`-joined list is the 海阔 form. `&` inside a pair
            // list only appears when every entry carries `$`.
            let entries: Vec<&str> = if text.contains('#') {
                text.split('#').collect()
            } else if text.contains('&') {
                text.split('&').collect()
            } else if text.is_empty() {
                Vec::new()
            } else {
                vec![text]
            };
            for (i, entry) in entries.iter().enumerate() {
                let entry = entry.trim();
                if entry.is_empty() {
                    continue;
                }
                match entry.split_once('$') {
                    Some((name, value)) => {
                        pairs.push((name.trim().to_string(), value.trim().to_string()));
                    }
                    None => {
                        let value = values.get(i).cloned().unwrap_or_else(|| entry.to_string());
                        pairs.push((entry.to_string(), value));
                    }
                }
            }
        }
        Some(Value::Array(arr)) => {
            for (i, item) in arr.iter().enumerate() {
                match item {
                    Value::String(text) => match text.trim().split_once('$') {
                        Some((name, value)) => {
                            pairs.push((name.trim().to_string(), value.trim().to_string()));
                        }
                        None if !text.trim().is_empty() => {
                            let name = text.trim().to_string();
                            let value = values.get(i).cloned().unwrap_or_else(|| name.clone());
                            pairs.push((name, value));
                        }
                        _ => {}
                    },
                    Value::Object(map) => {
                        let name = ["type_name", "name", "标题", "分类"]
                            .iter()
                            .find_map(|k| map.get(*k).and_then(|v| v.as_str()))
                            .unwrap_or("")
                            .trim()
                            .to_string();
                        let value = ["type_id", "id", "值", "分类值"]
                            .iter()
                            .find_map(|k| map.get(*k))
                            .map(|v| match v {
                                Value::String(s) => s.trim().to_string(),
                                other => other.to_string(),
                            })
                            .filter(|v| !v.is_empty())
                            .or_else(|| values.get(i).cloned())
                            .unwrap_or_else(|| name.clone());
                        if !name.is_empty() {
                            pairs.push((name, value));
                        }
                    }
                    _ => {}
                }
            }
        }
        _ => {}
    }
    if pairs.is_empty() {
        // No 分类 field: the spider normally scrapes categories off
        // the homepage. A 分类url without a {cateId} placeholder is a
        // fixed list page, so one 全部 category still gets the user
        // into categoryContent (tid is not substituted anywhere).
        let cate_url = obj.get("分类url").and_then(|v| v.as_str()).unwrap_or("");
        if !cate_url.trim().is_empty() && !cate_url.contains("{cateId}") {
            pairs.push(("全部".to_string(), "全部".to_string()));
        }
    }
    let mut out: Vec<CategoryDef> = Vec::new();
    for (name, id) in pairs {
        let name: String = name.chars().take(60).collect();
        // Empty 分类值 is the homepage category in XBPQ semantics,
        // not a category to drop.
        let id: String = if id.trim().is_empty() {
            "__latest__".to_string()
        } else {
            id.chars().take(200).collect()
        };
        if name.is_empty() || out.iter().any(|c: &CategoryDef| c.id == id) {
            continue;
        }
        out.push(CategoryDef { id, name, is_rank: false, group: None, is_home: false });
        if out.len() >= 200 {
            break;
        }
    }
    out
}

/// 分类值 as a list: `&`- or `#`-separated text, or a JSON array.
fn rule_value_list(value: Option<&Value>) -> Vec<String> {
    match value {
        Some(Value::String(text)) => {
            let text = text.trim();
            if text.is_empty() {
                Vec::new()
            } else if text.contains('&') {
                text.split('&').map(|v| v.trim().to_string()).collect()
            } else {
                text.split('#').map(|v| v.trim().to_string()).collect()
            }
        }
        Some(Value::Array(arr)) => arr
            .iter()
            .map(|v| match v {
                Value::String(s) => s.trim().to_string(),
                other => other.to_string(),
            })
            .collect(),
        _ => Vec::new(),
    }
}

const RULE_MAX_BYTES: usize = 2 * 1024 * 1024;

/// Host-side fetch of a remote rule `ext`: app proxy policy, the same
/// mobile UA the jarhost sends, redirects followed, private hosts
/// blocked before and after redirects, body capped. Returns the
/// rule text plus a UI-safe diagnostic (status / length / decode
/// note, never the address). Decoding honours the Content-Type
/// charset; a body that is not valid UTF-8 and declares no charset
/// is decoded as GB18030 — GBK rule files served as bare text/plain
/// otherwise reach the spider (and this parser) with their Chinese
/// field names mojibake'd, which reads as "no 分类 field".
async fn fetch_remote_rule(url: &str) -> Result<(String, String), String> {
    let parsed = Url::parse(url).map_err(|_| "规则抓取失败：地址无效".to_string())?;
    if !allow_private_tvbox() && is_blocked_private_host(parsed.host_str().unwrap_or("")) {
        return Err("规则抓取失败：地址为内网地址，已拦截".to_string());
    }
    let client = crate::net_proxy::apply_proxy_policy(
        reqwest::Client::builder()
            .timeout(Duration::from_secs(20))
            .user_agent("Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"),
    )
    .build()
    .map_err(|e| format!("规则抓取失败：{e}"))?;
    let resp = client
        .get(url)
        .send()
        .await
        .map_err(|_| "规则抓取失败：网络请求出错".to_string())?;
    if !allow_private_tvbox() && is_blocked_private_host(resp.url().host_str().unwrap_or("")) {
        return Err("规则抓取失败：跳转到内网地址，已拦截".to_string());
    }
    let status = resp.status().as_u16();
    let charset = resp
        .headers()
        .get(reqwest::header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .and_then(|ct| {
            ct.split(';').skip(1).find_map(|part| {
                part.trim().strip_prefix("charset=").map(|c| c.trim_matches('"').to_string())
            })
        });
    let mut body: Vec<u8> = Vec::new();
    let mut stream = resp.bytes_stream();
    while let Some(chunk) = stream.next().await {
        let chunk = chunk.map_err(|_| "规则抓取失败：网络请求出错".to_string())?;
        if body.len() + chunk.len() > RULE_MAX_BYTES {
            return Err(format!("规则抓取失败：HTTP {status}，规则文件过大"));
        }
        body.extend_from_slice(&chunk);
    }
    if !(200..300).contains(&status) {
        return Err(format!("规则抓取失败：HTTP {status}，长度 {} 字节", body.len()));
    }
    let (text, decode_note) = decode_rule_bytes(&body, charset.as_deref());
    Ok((text, format!("规则抓取 HTTP {status}，长度 {} 字节{decode_note}", body.len())))
}

fn decode_rule_bytes(bytes: &[u8], charset: Option<&str>) -> (String, &'static str) {
    if let Some(label) = charset {
        if let Some(encoding) = encoding_rs::Encoding::for_label(label.as_bytes()) {
            let (text, _, _) = encoding.decode(bytes);
            return (text.into_owned(), "");
        }
    }
    match std::str::from_utf8(bytes) {
        Ok(text) => (text.trim_start_matches('\u{FEFF}').to_string(), ""),
        Err(_) => {
            let (text, _, _) = encoding_rs::GB18030.decode(bytes);
            (text.into_owned(), "（按 GB18030 解码）")
        }
    }
}

/// Java system properties routing the host's OkHttp through `proxy_url`
/// (http/https → http(s).proxyHost, socks → socksProxyHost), with
/// loopback/LAN bypass matching the Rust policy. Empty when direct or
/// the URL carries no host/port.
fn java_proxy_props(proxy_url: Option<&str>) -> Vec<String> {
    let Some(raw) = proxy_url.map(str::trim).filter(|s| !s.is_empty()) else {
        return Vec::new();
    };
    let Ok(u) = Url::parse(raw) else {
        return Vec::new();
    };
    let (Some(host), Some(port)) = (u.host_str(), u.port()) else {
        return Vec::new();
    };
    let non_proxy = "-Dhttp.nonProxyHosts=localhost|127.0.0.1|10.*|172.16.*|172.17.*|172.18.*|172.19.*|172.2*|172.30.*|172.31.*|192.168.*|*.local".to_string();
    match u.scheme() {
        "socks5" | "socks5h" | "socks4" | "socks4a" => vec![
            format!("-DsocksProxyHost={host}"),
            format!("-DsocksProxyPort={port}"),
            non_proxy,
        ],
        "http" | "https" => vec![
            format!("-Dhttp.proxyHost={host}"),
            format!("-Dhttp.proxyPort={port}"),
            format!("-Dhttps.proxyHost={host}"),
            format!("-Dhttps.proxyPort={port}"),
            non_proxy,
        ],
        _ => Vec::new(),
    }
}

/// One-line summary of a spider's raw return for empty-result errors:
/// whitespace-collapsed, truncated to 200 chars, with every http(s) URL
/// redacted so the site `ext` (rule) address never leaks into the UI.
fn raw_summary(raw: &str) -> String {
    let collapsed: String = raw.split_whitespace().collect::<Vec<_>>().join(" ");
    let mut out = String::new();
    let mut rest = collapsed.as_str();
    loop {
        let next = ["http://", "https://"]
            .iter()
            .filter_map(|p| rest.find(p).map(|i| (i, p.len())))
            .min_by_key(|(i, _)| *i);
        match next {
            None => {
                out.push_str(rest);
                break;
            }
            Some((i, scheme_len)) => {
                out.push_str(&rest[..i + scheme_len]);
                out.push('…');
                let tail = &rest[i + scheme_len..];
                let end = tail
                    .find(|c: char| c.is_whitespace() || matches!(c, '"' | '\'' | '<' | '>' | ')' | ']' | '}'))
                    .unwrap_or(tail.len());
                rest = &tail[end..];
            }
        }
    }
    let trimmed: String = out.chars().take(200).collect();
    if trimmed.is_empty() {
        "（空字符串）".to_string()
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

fn newest_cached_jar(dir: &Path, id: &str) -> Option<(PathBuf, Duration)> {
    let mut best: Option<(PathBuf, std::time::SystemTime)> = None;
    for entry in std::fs::read_dir(dir).ok()?.flatten() {
        let name = entry.file_name().to_string_lossy().into_owned();
        if name.starts_with(&format!("{id}-"))
            && name.ends_with(".jar")
            && !name.ends_with(".converted.jar")
        {
            if let Ok(meta) = entry.metadata() {
                if let Ok(modified) = meta.modified() {
                    if best.as_ref().is_none_or(|(_, t)| modified > *t) {
                        best = Some((entry.path(), modified));
                    }
                }
            }
        }
    }
    best.map(|(path, modified)| {
        let age = modified.elapsed().unwrap_or(Duration::ZERO);
        (path, age)
    })
}

// ---------------------------------------------------------------- downloading

async fn fetch_jar_bytes(url: &str) -> Result<Vec<u8>, String> {
    fetch_jar_bytes_capped(url, JAR_MAX_BYTES).await
}

async fn fetch_jar_bytes_capped(url: &str, cap: usize) -> Result<Vec<u8>, String> {
    let lower = url.to_ascii_lowercase();
    if lower.starts_with("http://") || lower.starts_with("https://") {
        let parsed = Url::parse(url).map_err(|_| "JAR 地址无效".to_string())?;
        if !allow_private_tvbox() && is_blocked_private_host(parsed.host_str().unwrap_or("")) {
            return Err("JAR 地址为内网地址，已拦截".to_string());
        }
        let client = crate::net_proxy::apply_proxy_policy(
            reqwest::Client::builder()
                .timeout(Duration::from_secs(60))
                .user_agent("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"),
        )
        .build()
        .map_err(|e| e.to_string())?;
        let resp = client
            .get(url)
            .send()
            .await
            .map_err(|_| "JAR 下载失败：网络请求出错".to_string())?;
        if !allow_private_tvbox() && is_blocked_private_host(resp.url().host_str().unwrap_or("")) {
            return Err("JAR 地址为内网地址，已拦截".to_string());
        }
        if !resp.status().is_success() {
            return Err(format!("JAR 下载失败：HTTP {}", resp.status().as_u16()));
        }
        let mut body: Vec<u8> = Vec::new();
        let mut stream = resp.bytes_stream();
        while let Some(chunk) = stream.next().await {
            let chunk = chunk.map_err(|_| "JAR 下载失败：网络请求出错".to_string())?;
            if body.len() + chunk.len() > cap {
                return Err(format!(
                    "JAR 文件过大（超过 {}MB），已拒绝加载",
                    cap / (1024 * 1024)
                ));
            }
            body.extend_from_slice(&chunk);
        }
        return Ok(body);
    }
    if lower.starts_with("clan://") {
        return Err("clan:// 本地 JAR 地址桌面端暂不支持，请改用文件路径或 http(s) 地址".to_string());
    }
    // Local file path (plain or file://), as in configs shared for desktop use.
    let path = local_file_path(url);
    let meta = std::fs::metadata(&path).map_err(|_| "JAR 本地文件不存在或无法读取".to_string())?;
    if meta.len() > cap as u64 {
        return Err(format!(
            "JAR 文件过大（超过 {}MB），已拒绝加载",
            cap / (1024 * 1024)
        ));
    }
    std::fs::read(&path).map_err(|_| "JAR 本地文件不存在或无法读取".to_string())
}

fn local_file_path(url: &str) -> PathBuf {
    let raw = url.trim();
    let stripped = if raw.get(..7).is_some_and(|p| p.eq_ignore_ascii_case("file://")) {
        &raw[7..]
    } else {
        raw
    };
    let decoded = percent_decode(stripped);
    // file:///C:/… → C:/…
    let path = if decoded.len() >= 3
        && decoded.starts_with('/')
        && is_windows_drive_path(&decoded[1..])
    {
        decoded[1..].to_string()
    } else {
        decoded
    };
    PathBuf::from(path)
}

fn percent_decode(s: &str) -> String {
    let bytes = s.as_bytes();
    let mut out: Vec<u8> = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%'
            && i + 2 < bytes.len()
            && (bytes[i + 1] as char).is_ascii_hexdigit()
            && (bytes[i + 2] as char).is_ascii_hexdigit()
        {
            let hex = std::str::from_utf8(&bytes[i + 1..i + 3]).unwrap_or("00");
            out.push(u8::from_str_radix(hex, 16).unwrap_or(b'%'));
            i += 3;
        } else {
            out.push(bytes[i]);
            i += 1;
        }
    }
    String::from_utf8_lossy(&out).into_owned()
}


/// Init failed because the spider class is absent from the jar.
fn is_missing_spider_class(err: &str) -> bool {
    err.contains("JAR 里没有") || err.contains("ClassNotFoundException")
}

fn converted_path(jar_path: &Path) -> PathBuf {
    jar_path.with_file_name(format!(
        "{}.converted.jar",
        jar_path
            .file_stem()
            .map(|s| s.to_string_lossy().into_owned())
            .unwrap_or_else(|| "spider".to_string())
    ))
}

fn remove_converted(jar_path: &Path) {
    let _ = std::fs::remove_file(converted_path(jar_path));
}

/// True when jar bytes mention `com.github.catvod.spider.<class>`: as a
/// `.class` zip entry name, or as a dex type descriptor inside classes*.dex
/// (stored uncompressed in the zip, so the descriptor bytes are visible).
/// A mention can be a mere reference; the spawn attempt is the real check.
fn jar_bytes_mention_class(bytes: &[u8], class: &str) -> bool {
    let entry = format!("com/github/catvod/spider/{class}.class");
    let descriptor = format!("Lcom/github/catvod/spider/{class};");
    contains_bytes(bytes, entry.as_bytes()) || contains_bytes(bytes, descriptor.as_bytes())
}

fn contains_bytes(haystack: &[u8], needle: &[u8]) -> bool {
    !needle.is_empty()
        && haystack
            .windows(needle.len())
            .any(|window| window == needle)
}

// ---------------------------------------------------------------- host lookup

/// Locates the Java host: `IDJ_JARHOST_DIR` (dev) or `jarhost/` beside
/// the exe (packaged). Returns (java, args) where args launch `host.jar`
/// with `lib/*` on the classpath when the manifest names a main class,
/// else `java -jar host.jar`.
fn locate_host() -> Result<(PathBuf, Vec<String>), String> {
    let (dir, bundled_java) = match std::env::var("IDJ_JARHOST_DIR") {
        Ok(v) if !v.trim().is_empty() => (PathBuf::from(v.trim()), None),
        _ => {
            let exe = std::env::current_exe().map_err(|_| MISSING_RUNTIME.to_string())?;
            let dir = exe
                .parent()
                .map(|p| p.join("jarhost"))
                .ok_or_else(|| MISSING_RUNTIME.to_string())?;
            let java_name = if cfg!(windows) { "java.exe" } else { "java" };
            let bundled = dir.join("jre").join("bin").join(java_name);
            (dir, bundled.is_file().then_some(bundled))
        }
    };
    let host_jar = dir.join("host.jar");
    if !host_jar.is_file() {
        return Err(MISSING_RUNTIME.to_string());
    }
    let java = bundled_java
        .or_else(|| {
            std::env::var("IDJ_JAVA")
                .ok()
                .filter(|v| !v.trim().is_empty())
                .map(|v| PathBuf::from(v.trim()))
        })
        .unwrap_or_else(|| PathBuf::from("java"));
    let args = match jar_main_class(&host_jar) {
        Some(main) => {
            let sep = if cfg!(windows) { ";" } else { ":" };
            let lib_glob = dir.join("lib").join("*");
            let classpath = if dir.join("lib").is_dir() {
                format!(
                    "{}{}{}",
                    host_jar.to_string_lossy(),
                    sep,
                    lib_glob.to_string_lossy()
                )
            } else {
                host_jar.to_string_lossy().into_owned()
            };
            vec!["-cp".to_string(), classpath, main]
        }
        None => vec!["-jar".to_string(), host_jar.to_string_lossy().into_owned()],
    };
    Ok((java, args))
}

/// Reads `Main-Class` from a jar's manifest (stored or deflated), so the
/// host can be launched with `lib/*` on the classpath even when its
/// manifest has no `Class-Path`. `None` → caller falls back to `-jar`.
fn jar_main_class(path: &Path) -> Option<String> {
    let bytes = std::fs::read(path).ok()?;
    let manifest = zip_entry(&bytes, "META-INF/MANIFEST.MF")?;
    let text = String::from_utf8_lossy(&manifest);
    // Unfold continuation lines (leading space).
    let mut logical: Vec<String> = Vec::new();
    for line in text.lines() {
        if let Some(rest) = line.strip_prefix(' ') {
            if let Some(last) = logical.last_mut() {
                last.push_str(rest);
                continue;
            }
        }
        logical.push(line.to_string());
    }
    for line in logical {
        if let Some((key, value)) = line.split_once(':') {
            if key.trim().eq_ignore_ascii_case("Main-Class") {
                let value = value.trim().to_string();
                if !value.is_empty() {
                    return Some(value);
                }
            }
        }
    }
    None
}

fn zip_entry(bytes: &[u8], wanted: &str) -> Option<Vec<u8>> {
    // End of central directory record.
    if bytes.len() < 22 {
        return None;
    }
    let scan_start = bytes.len().saturating_sub(22 + 65536);
    let mut eocd = None;
    for i in (scan_start..=bytes.len() - 22).rev() {
        if &bytes[i..i + 4] == b"PK\x05\x06" {
            eocd = Some(i);
            break;
        }
    }
    let eocd = eocd?;
    let u16_at = |off: usize| -> Option<usize> {
        bytes
            .get(off..off + 2)
            .map(|b| u16::from_le_bytes([b[0], b[1]]) as usize)
    };
    let u32_at = |off: usize| -> Option<usize> {
        bytes
            .get(off..off + 4)
            .map(|b| u32::from_le_bytes([b[0], b[1], b[2], b[3]]) as usize)
    };
    let count = u16_at(eocd + 10)?;
    let mut pos = u32_at(eocd + 16)?;
    for _ in 0..count {
        if bytes.get(pos..pos + 4)? != b"PK\x01\x02" {
            return None;
        }
        let method = u16_at(pos + 10)?;
        let comp_size = u32_at(pos + 20)?;
        let name_len = u16_at(pos + 28)?;
        let extra_len = u16_at(pos + 30)?;
        let comment_len = u16_at(pos + 32)?;
        let local_off = u32_at(pos + 42)?;
        let name = bytes.get(pos + 46..pos + 46 + name_len)?;
        if name.eq_ignore_ascii_case(wanted.as_bytes()) {
            if bytes.get(local_off..local_off + 4)? != b"PK\x03\x04" {
                return None;
            }
            let l_name = u16_at(local_off + 26)?;
            let l_extra = u16_at(local_off + 28)?;
            let data_start = local_off + 30 + l_name + l_extra;
            let data = bytes.get(data_start..data_start + comp_size)?;
            return match method {
                0 => Some(data.to_vec()),
                8 => {
                    let mut out = Vec::new();
                    flate2::read::DeflateDecoder::new(data)
                        .read_to_end(&mut out)
                        .ok()?;
                    Some(out)
                }
                _ => None,
            };
        }
        pos += 46 + name_len + extra_len + comment_len;
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn jar_spec_parses_md5_forms_and_image_prefix() {
        let spec = parse_jar_spec("https://x.example.com/spider.jar;md5;ABCDEF0123456789ABCDEF0123456789;extra");
        assert_eq!(spec.url, "https://x.example.com/spider.jar");
        assert_eq!(spec.md5, "abcdef0123456789abcdef0123456789");
        assert!(!spec.image);
        assert_eq!(
            spec.canonical(),
            "https://x.example.com/spider.jar;md5;abcdef0123456789abcdef0123456789"
        );

        let spec = parse_jar_spec("img+https://x.example.com/pic.jpg;md5;https://x.example.com/spider.md5");
        assert!(spec.image);
        assert_eq!(spec.md5, "https://x.example.com/spider.md5");
        assert_eq!(
            spec.canonical(),
            "img+https://x.example.com/pic.jpg;md5;https://x.example.com/spider.md5"
        );

        let spec = parse_jar_spec("  https://x.example.com/spider.jar  ");
        assert_eq!(spec.md5, "");
        assert_eq!(spec.canonical(), "https://x.example.com/spider.jar");
    }

    #[test]
    fn jar_spec_resolves_relative_addresses_against_config() {
        let base = Some("https://cfg.example.com/box/config.json");
        assert_eq!(
            resolve_jar_spec("./spider.jar;md5;0123456789abcdef0123456789abcdef", base),
            "https://cfg.example.com/box/spider.jar;md5;0123456789abcdef0123456789abcdef"
        );
        assert_eq!(
            resolve_jar_spec("../jar/spider.jar;md5;./spider.md5", base),
            "https://cfg.example.com/jar/spider.jar;md5;https://cfg.example.com/box/spider.md5"
        );
        assert_eq!(
            resolve_jar_spec("img+./pic.jpg", base),
            "img+https://cfg.example.com/box/pic.jpg"
        );
        // Absolute and local addresses pass through; no base keeps relative.
        assert_eq!(
            resolve_jar_spec("https://x.example.com/s.jar", base),
            "https://x.example.com/s.jar"
        );
        assert_eq!(resolve_jar_spec("C:\\jars\\s.jar", base), "C:\\jars\\s.jar");
        assert_eq!(resolve_jar_spec("./s.jar", None), "./s.jar");
        // Rooted and protocol-relative addresses resolve against the
        // config origin, not the local filesystem.
        assert_eq!(
            resolve_jar_spec("/jar/spider.jar", base),
            "https://cfg.example.com/jar/spider.jar"
        );
        assert_eq!(
            resolve_jar_spec("//cdn.example.com/spider.jar", base),
            "https://cdn.example.com/spider.jar"
        );
        assert_eq!(resolve_jar_spec("", base), "");
        assert_eq!(resolve_jar_spec("img+", base), "");
    }

    #[test]
    fn carried_extraction_finds_base64_behind_marker() {
        let jar = b"PK\x03\x04fake-jar-bytes".to_vec();
        let mut carrier = vec![0xFF, 0xD8, 0xFF, 0xE0];
        carrier.extend_from_slice(b"jpegdataAbC12345**");
        carrier.extend_from_slice(B64.encode(&jar).as_bytes());
        assert_eq!(extract_carried(&carrier), Some(jar));
        assert_eq!(extract_carried(b"no marker here"), None);
        assert_eq!(extract_carried(b"short**"), None);
    }

    #[test]
    fn local_proxy_urls_rewrite_and_gate() {
        assert_eq!(
            rewrite_local_proxy_url("proxy://do=csp&x=1", 12345, "tv_abc"),
            "http://127.0.0.1:12345/proxy?do=csp&x=1&siteKey=tv_abc"
        );
        assert_eq!(
            rewrite_local_proxy_url("http://127.0.0.1:9978/proxy?do=csp&siteKey=tv_abc", 12345, "tv_abc"),
            "http://127.0.0.1:12345/proxy?do=csp&siteKey=tv_abc"
        );
        assert_eq!(
            rewrite_local_proxy_url("https://cdn.example.com/a.m3u8", 12345, "tv_abc"),
            "https://cdn.example.com/a.m3u8"
        );
        assert!(is_local_proxy_url("http://127.0.0.1:12345/proxy?do=csp", 12345));
        assert!(!is_local_proxy_url("http://127.0.0.1:9978/proxy?do=csp", 12345));
        assert!(!is_local_proxy_url("http://127.0.0.1:12345/other", 12345));
    }

    #[test]
    fn jar_bytes_mention_spider_class_in_dex_and_class_forms() {
        let dex = b"PK\x03\x04classes.dex....Lcom/github/catvod/spider/XBPQ;....";
        assert!(jar_bytes_mention_class(dex, "XBPQ"));
        let class_jar = b"PK\x03\x04com/github/catvod/spider/XBPQ.class....";
        assert!(jar_bytes_mention_class(class_jar, "XBPQ"));
        assert!(!jar_bytes_mention_class(dex, "Other"));
        assert!(is_missing_spider_class(
            "java.lang.ClassNotFoundException: 缺失类 JAR 里没有 csp_XBPQ"
        ));
        assert!(!is_missing_spider_class("JAR 下载失败：HTTP 404"));
    }

    #[test]
    fn raw_summary_redacts_urls_and_truncates() {
        assert_eq!(raw_summary(""), "（空字符串）");
        assert_eq!(raw_summary("  {\"class\":[],\"list\":[]}  "), "{\"class\":[],\"list\":[]}");
        let s = raw_summary("{\"msg\":\"fetch https://rules.example.com/lib/chat.json failed\"}");
        assert!(!s.contains("rules.example.com"), "{s}");
        assert!(s.contains("https://…"), "{s}");
        assert_eq!(raw_summary(&"x".repeat(500)).chars().count(), 200);
    }

    #[test]
    fn java_proxy_props_follow_scheme() {
        assert!(java_proxy_props(None).is_empty());
        assert!(java_proxy_props(Some("")).is_empty());
        let http = java_proxy_props(Some("http://127.0.0.1:7890"));
        assert!(http.contains(&"-Dhttps.proxyHost=127.0.0.1".to_string()));
        assert!(http.contains(&"-Dhttps.proxyPort=7890".to_string()));
        let socks = java_proxy_props(Some("socks5://127.0.0.1:10808"));
        assert!(socks.contains(&"-DsocksProxyHost=127.0.0.1".to_string()));
        assert!(!socks.iter().any(|p| p.contains("https.proxyHost")));
    }

    #[test]
    fn rule_categories_parse_xbpq_forms() {
        let pairs = |rule: &str| {
            parse_rule_categories(rule)
                .into_iter()
                .map(|c| (c.name, c.id))
                .collect::<Vec<_>>()
        };
        // Standard form: name$value pairs separated by #.
        assert_eq!(
            pairs(r#"{"主页url":"https://x.example.com","分类url":"https://x.example.com/list/{cateId}-{catePg}.html","分类":"电影$1#电视剧$2#韩剧$22"}"#),
            vec![
                ("电影".to_string(), "1".to_string()),
                ("电视剧".to_string(), "2".to_string()),
                ("韩剧".to_string(), "22".to_string()),
            ]
        );
        // 海阔 form: names and values in parallel &-lists.
        assert_eq!(
            pairs(r#"{"分类":"电影&电视剧&动漫","分类值":"dianying&dianshiju&dongman","分类url":"https://x.example.com/{cateId}/{catePg}"}"#),
            vec![
                ("电影".to_string(), "dianying".to_string()),
                ("电视剧".to_string(), "dianshiju".to_string()),
                ("动漫".to_string(), "dongman".to_string()),
            ]
        );
        // #-separated parallel lists, and bare names doubling as values.
        assert_eq!(
            pairs(r#"{"分类":"电影#电视剧","分类值":"1#2"}"#),
            vec![("电影".to_string(), "1".to_string()), ("电视剧".to_string(), "2".to_string())]
        );
        assert_eq!(
            pairs(r#"{"分类":"直播#回放"}"#),
            vec![("直播".to_string(), "直播".to_string()), ("回放".to_string(), "回放".to_string())]
        );
        // Lenient rule text (comments, single quotes, trailing comma)
        // and a wrapped rule object.
        assert_eq!(
            pairs("{// rule\n'分类':'电影$1#电视剧$2',}"),
            vec![("电影".to_string(), "1".to_string()), ("电视剧".to_string(), "2".to_string())]
        );
        assert_eq!(
            pairs(r#"{"规则":{"分类":"电影$1"}}"#),
            vec![("电影".to_string(), "1".to_string())]
        );
        // Array forms.
        assert_eq!(
            pairs(r#"{"分类":["电影$1",{"type_name":"电视剧","type_id":2}]}"#),
            vec![("电影".to_string(), "1".to_string()), ("电视剧".to_string(), "2".to_string())]
        );
        // No 分类 but a fixed 分类url: one 全部 category.
        assert_eq!(
            pairs(r#"{"主页url":"https://x.example.com","分类url":"https://x.example.com/list/{catePg}.html"}"#),
            vec![("全部".to_string(), "全部".to_string())]
        );
        // No 分类 and a {cateId} placeholder: nothing to synthesize.
        assert!(pairs(r#"{"分类url":"https://x.example.com/{cateId}-{catePg}.html"}"#).is_empty());
        assert!(pairs("not json").is_empty());
        assert!(pairs(r#"{"分类":""}"#).is_empty());
    }

    #[test]
    fn ext_shape_and_rule_diag_hide_addresses() {
        assert_eq!(ext_shape(""), "ext 为空");
        assert!(ext_shape(r#"{"分类":"电影$1"}"#).starts_with("ext 为内嵌规则"));
        let remote = ext_shape("https://rules.example.com/lib/chat.json");
        assert!(remote.starts_with("ext 为远程规则地址"), "{remote}");
        assert!(!remote.contains("rules.example.com"), "{remote}");
        assert!(ext_shape("./lib/chat.json").contains("相对路径"));
        assert!(ext_shape("clan://localhost/lib/chat.json").contains("clan"));
        let diag = rule_fields_diag(r#"{"主页url":"https://x.example.com","分类url":"https://x.example.com/{cateId}","分类":""}"#);
        assert!(diag.contains("主页url") && diag.contains("分类长度 0"), "{diag}");
        assert!(!diag.contains("x.example.com"), "{diag}");
        assert!(rule_fields_diag("garbage").contains("未解析出 JSON"));
    }

    #[test]
    fn rule_bytes_decode_gbk_without_charset() {
        // "分类" in GBK, served without a charset.
        let gbk = [0xB7u8, 0xD6, 0xC0, 0xE0];
        let (text, note) = decode_rule_bytes(&gbk, None);
        assert_eq!(text, "分类");
        assert!(note.contains("GB18030"), "{note}");
        let (text, note) = decode_rule_bytes("分类".as_bytes(), None);
        assert_eq!(text, "分类");
        assert!(note.is_empty());
        let (text, _) = decode_rule_bytes(&gbk, Some("gbk"));
        assert_eq!(text, "分类");
    }

    #[test]
    fn jar_site_supported_only_with_jar_address() {
        let mut site = MacCmsSite {
            kind: "jar".to_string(),
            ..Default::default()
        };
        assert!(!site.supported());
        site.jar = "https://x.example.com/spider.jar".to_string();
        assert!(site.supported());
        // JS/drpy sites are supported via the embedded QuickJS runtime.
        site.kind = "js".to_string();
        assert!(site.supported());
        site.kind = "unsupported".to_string();
        assert!(!site.supported());
    }

    #[test]
    fn rule_list_parses_xbpq_literal_rules_and_resolves_relative_urls() {
        let rule = r#"{
            "主页url": "https://live.example.com",
            "分类url": "/list/{cateId}-{catePg}.html",
            "分类": "推荐$tj#女主播$nv#男主播$nan",
            "数组": "<li class=\"item\">&&</li>",
            "标题": "title=\"&&\"",
            "图片": "data-original=\"&&\"",
            "链接": "href=\"&&\"",
            "副标题": "<span class=\"rm\">&&</span>",
            "页码": "共&&页"
        }"#;
        let obj = rule_object(rule).unwrap();
        assert_eq!(
            build_category_url(&obj, "nv", 2).as_deref(),
            Some("https://live.example.com/list/nv-2.html")
        );
        let html = r#"<ul>
            <li class="item"><a href="/room/101.html" title="主播甲 &amp; 乙"><img data-original="//img.example.com/a.jpg" src="data:image/gif;base64,x"><span class="rm">直播中</span></a></li>
            <li class="item"><a href="room/102.html" title="主播丙"><img data-original="pic/b.jpg"><span class="rm">回放</span></a></li>
            <li class="item"><a href="/room/101.html" title="重复"><img data-original="/x.jpg"></a></li>
        </ul><div>共12页</div>"#;
        let (items, pagecount, blocks, _diag) =
            parse_rule_list(&obj, html, "https://live.example.com/list/nv-1.html", "tv_x", 1);
        assert_eq!(blocks, 3);
        assert_eq!(pagecount, 12);
        assert_eq!(items.len(), 2);
        assert_eq!(items[0].title, "主播甲 & 乙");
        assert_eq!(items[0].id, "https://live.example.com/room/101.html");
        assert_eq!(items[0].cover, "https://img.example.com/a.jpg");
        assert_eq!(items[0].remarks, "直播中");
        assert_eq!(items[1].id, "https://live.example.com/list/room/102.html");
        assert_eq!(items[1].cover, "https://live.example.com/list/pic/b.jpg");
        // tid variants: path, full address, category name.
        assert_eq!(
            tid_variants(&obj, "nv", 1),
            vec![
                "/list/nv-1.html".to_string(),
                "https://live.example.com/list/nv-1.html".to_string(),
                "女主播".to_string(),
            ]
        );
    }

    #[test]
    fn rule_list_parses_selector_regex_and_attr_forms() {
        // CSS selector 数组 + drpy @attr fields.
        let rule = r#"{"主页url":"https://x.example.com/","分类url":"list/{cateId}/{catePg}",
            "数组":".vod-item","标题":".name&&Text","图片":"img@data-src","链接":"a@href","副标题":".note&&Text"}"#;
        let obj = rule_object(rule).unwrap();
        assert_eq!(
            build_category_url(&obj, "1", 3).as_deref(),
            Some("https://x.example.com/list/1/3")
        );
        let html = r#"<div class="vod-item"><a href="/v/1"><img data-src="/p1.jpg"><span class="name">片一</span><span class="note">更新至9集</span></a></div>
                      <div class="vod-item"><a href="/v/2"><img data-src="/p2.jpg"><span class="name">片二</span></a></div>"#;
        let (items, pagecount, _, _diag) =
            parse_rule_list(&obj, html, "https://x.example.com/list/1/1", "tv_x", 1);
        assert_eq!(items.len(), 2);
        assert_eq!(items[0].title, "片一");
        assert_eq!(items[0].cover, "https://x.example.com/p1.jpg");
        assert_eq!(items[0].remarks, "更新至9集");
        // {catePg} template with items and no 页码 rule: assume more.
        assert_eq!(pagecount, 2);

        // Regex 数组 + bare attribute-name fields.
        let rule = r#"{"主页url":"https://x.example.com","分类url":"https://x.example.com/c/{cateId}.html",
            "数组":"<li>(.*?)</li>","标题":"alt","图片":"src","链接":"href"}"#;
        let obj = rule_object(rule).unwrap();
        let html = r#"<li><a href="/v/9"><img src="/p9.jpg" alt="片九"></a></li>"#;
        let (items, pagecount, _, _diag) =
            parse_rule_list(&obj, html, "https://x.example.com/c/1.html", "tv_x", 1);
        assert_eq!(items.len(), 1);
        assert_eq!(items[0].title, "片九");
        assert_eq!(pagecount, 1);
    }

    #[test]
    fn rule_list_generic_fallback_and_gbk_page_decode() {
        // No 数组/field rules at all: anchor+image scrape.
        let obj = rule_object(r#"{"主页url":"https://x.example.com","分类url":"/c/{cateId}-{catePg}"}"#).unwrap();
        let html = r#"<nav><a href="/">首页</a></nav>
            <a href="/room/7" title="房间七"><img data-original="/c7.jpg"></a>"#;
        let (items, _, blocks, _diag) =
            parse_rule_list(&obj, html, "https://x.example.com/c/nv-1", "tv_x", 1);
        assert_eq!(blocks, 0);
        assert_eq!(items.len(), 1);
        assert_eq!(items[0].title, "房间七");
        assert_eq!(items[0].id, "https://x.example.com/room/7");

        // GBK page without charset declaration decodes via GB18030,
        // and a meta charset is honoured.
        let gbk_title = [0xC5u8, 0xAE, 0xD6, 0xF7, 0xB2, 0xA5]; // 女主播
        let mut page = b"<html><body>".to_vec();
        page.extend_from_slice(&gbk_title);
        page.extend_from_slice(b"</body></html>");
        let (text, note) = decode_page_bytes(&page, None);
        assert!(text.contains("女主播"), "{text}");
        assert!(note.contains("GB18030"), "{note}");
        let mut page = b"<meta charset=\"gbk\">".to_vec();
        page.extend_from_slice(&gbk_title);
        let (text, _) = decode_page_bytes(&page, None);
        assert!(text.contains("女主播"), "{text}");
        let (text, _) = decode_page_bytes(&page, Some("gb2312"));
        assert!(text.contains("女主播"), "{text}");
    }

    #[test]
    fn rule_headers_and_category_url_joining() {
        let obj = rule_object(
            r#"{"主页url":"https://x.example.com/sub","分类url":"list/{cateId}.html",
                "请求头":"Referer: https://ref.example.com/#X-Token: abc;Host: evil.example.com",
                "UA":"CustomUA/1.0"}"#,
        )
        .unwrap();
        assert_eq!(
            build_category_url(&obj, "nv", 1).as_deref(),
            Some("https://x.example.com/sub/list/nv.html")
        );
        let headers = rule_headers(&obj);
        assert!(headers.contains(&("Referer".to_string(), "https://ref.example.com/".to_string())));
        assert!(headers.contains(&("User-Agent".to_string(), "CustomUA/1.0".to_string())));
        assert!(!headers.iter().any(|(n, _)| n.eq_ignore_ascii_case("host")));
        // No 分类url: homepage is the list page.
        let obj = rule_object(r#"{"主页url":"https://x.example.com","数组":"<li>&&</li>"}"#).unwrap();
        assert_eq!(
            build_category_url(&obj, "nv", 1).as_deref(),
            Some("https://x.example.com")
        );
        // Empty-category diagnostic redacts addresses.
        let err = empty_category_error(
            "{\"list\":[],\"msg\":\"https://live.example.com/list/nv\"}",
            "ext 为内嵌规则（长度 10）",
            "{}",
        );
        assert!(!err.contains("live.example.com"), "{err}");
        assert!(err.contains("category 原始返回"), "{err}");
    }

    /// Demo page shaped like the reported failure: a real poster
    /// wall plus a footer strip of cooperation-partner logos
    /// (rta-logo / asacp / pineapple-support-v2 / stop-ncii-v2,
    /// off-site links, filename titles, no subtitles).
    const DEMO_PAGE_WITH_FOOTER_LOGOS: &str = r#"<html><body>
        <header class="site-header"><a href="/"><img src="/img/site-logo.png" alt="site-logo"></a>
        <nav><a href="/cate/nv">女主播</a><a href="/login"><img src="/img/login-icon.png" alt="login"></a></nav></header>
        <main><ul class="rooms">
        <li class="item"><a href="/room/101.html" title="主播甲的直播间"><img data-src="/cover/101.jpg" src="/img/loading.gif"><span class="rm">直播中 · 1.2万人</span></a></li>
        <li class="item"><a href="/room/102.html" title="主播乙的直播间"><img data-src="/cover/102.jpg" src="/img/loading.gif"><span class="rm">直播中 · 8000人</span></a></li>
        </ul></main>
        <footer class="site-footer"><div class="partners">
        <a href="https://rta.example.org/"><img src="/img/rta-logo.png" alt="rta-logo"></a>
        <a href="https://asacp.example.org/"><img src="/img/asacp.png" alt="asacp"></a>
        <a href="https://pineapple.example.org/"><img src="/img/pineapple-support-v2.png" alt="pineapple-support-v2"></a>
        <a href="https://stopncii.example.org/"><img src="/img/stop-ncii-v2.png" alt="stop-ncii-v2"></a>
        </div><p>Copyright</p></footer>
        </body></html>"#;

    #[test]
    fn rule_array_cuts_exactly_and_never_grabs_footer_logos() {
        // Strict 数组切分: only the two rule blocks, footer logos
        // on the same page never enter the wall.
        let rule = r#"{"主页url":"https://live.example.com","分类url":"/cate/{cateId}-{catePg}.html",
            "数组":"<li class=\"item\">&&</li>","标题":"title=\"&&\"",
            "图片":"src=\"&&\"","链接":"href=\"&&\"","副标题":"<span class=\"rm\">&&</span>"}"#;
        let obj = rule_object(rule).unwrap();
        let (items, _, blocks, _diag) = parse_rule_list(
            &obj,
            DEMO_PAGE_WITH_FOOTER_LOGOS,
            "https://live.example.com/cate/nv-1.html",
            "tv_x",
            1,
        );
        assert_eq!(blocks, 2);
        assert_eq!(items.len(), 2);
        assert_eq!(items[0].title, "主播甲的直播间");
        // Plain-src rule, but src is the loading placeholder: the
        // lazy data-src cover wins.
        assert_eq!(items[0].cover, "https://live.example.com/cover/101.jpg");
        assert_eq!(items[0].remarks, "直播中 · 1.2万人");
        assert!(items.iter().all(|i| !i.title.contains("logo")));

        // 数组 blocks exist but field rules match nothing inside
        // them: still no generic scrape — an empty result with a
        // diagnostic beats a footer-logo wall.
        let rule = r#"{"主页url":"https://live.example.com","分类url":"/cate/{cateId}-{catePg}.html",
            "数组":"<span class=\"rm\">&&</span>","标题":"data-nope=\"&&\"","链接":"data-nope2=\"&&\""}"#;
        let obj = rule_object(rule).unwrap();
        let (items, _, blocks, _diag) = parse_rule_list(
            &obj,
            DEMO_PAGE_WITH_FOOTER_LOGOS,
            "https://live.example.com/cate/nv-1.html",
            "tv_x",
            1,
        );
        assert_eq!(blocks, 2);
        assert!(items.is_empty(), "{items:?}");
    }

    #[test]
    fn generic_heuristic_filters_footer_partner_logos() {
        // No 数组 field at all: heuristic runs, but header/nav/
        // footer regions, off-site partner links and slug titles
        // are filtered; the real rooms survive with subtitles.
        let obj = rule_object(
            r#"{"主页url":"https://live.example.com","分类url":"/cate/{cateId}-{catePg}.html"}"#,
        )
        .unwrap();
        let (items, _, blocks, _diag) = parse_rule_list(
            &obj,
            DEMO_PAGE_WITH_FOOTER_LOGOS,
            "https://live.example.com/cate/nv-1.html",
            "tv_x",
            1,
        );
        assert_eq!(blocks, 0);
        assert_eq!(items.len(), 2, "{items:?}");
        assert_eq!(items[0].title, "主播甲的直播间");
        assert_eq!(items[0].cover, "https://live.example.com/cover/101.jpg");
        assert!(items[0].remarks.contains("直播中"));

        // 数组 present but cutting zero blocks: same heuristic.
        let obj = rule_object(
            r#"{"主页url":"https://live.example.com","分类url":"/cate/{cateId}-{catePg}.html",
                "数组":"<li class=\"no-such-class\">&&</li>"}"#,
        )
        .unwrap();
        let (items, _, blocks, _diag) = parse_rule_list(
            &obj,
            DEMO_PAGE_WITH_FOOTER_LOGOS,
            "https://live.example.com/cate/nv-1.html",
            "tv_x",
            1,
        );
        assert_eq!(blocks, 0);
        assert_eq!(items.len(), 2, "{items:?}");

        // A page that is only footer logos yields nothing, not a
        // logo wall (unmarked footer, off-site slug links).
        let only_logos = r#"<div class="bottom"><a href="https://rta.example.org/"><img src="/rta-logo.png" alt="rta-logo.png"></a>
            <a href="https://asacp.example.org/"><img src="/asacp.png" alt="asacp"></a></div>"#;
        let obj = rule_object(r#"{"主页url":"https://live.example.com"}"#).unwrap();
        let (items, _, _, _diag) =
            parse_rule_list(&obj, only_logos, "https://live.example.com/cate/nv-1.html", "tv_x", 1);
        assert!(items.is_empty(), "{items:?}");
    }

    #[test]
    fn rule_list_json_path_array_and_fields() {
        // API-style 分类url: 数组 is a JSON path, fields are keys.
        let rule = r#"{"主页url":"https://api.example.com","分类url":"/api/list?cate={cateId}&pg={catePg}",
            "数组":"$.data.list[*]","标题":"name","图片":"cover","链接":"url","副标题":"status"}"#;
        let obj = rule_object(rule).unwrap();
        let page = r#"{"code":0,"data":{"list":[
            {"name":"主播甲","cover":"//img.example.com/1.jpg","url":"/room/1","status":"直播中"},
            {"name":"主播乙","cover":"/img/2.jpg","url":"/room/2","status":"回放"}]}}"#;
        let (items, _, blocks, _diag) =
            parse_rule_list(&obj, page, "https://api.example.com/api/list?cate=nv&pg=1", "tv_x", 1);
        assert_eq!(blocks, 2);
        assert_eq!(items.len(), 2);
        assert_eq!(items[0].title, "主播甲");
        assert_eq!(items[0].id, "https://api.example.com/room/1");
        assert_eq!(items[0].cover, "https://img.example.com/1.jpg");
        assert_eq!(items[0].remarks, "直播中");

        // Dotted path without $, numeric id stays a bare token.
        let rule = r#"{"主页url":"https://api.example.com","数组":"data.items",
            "标题":"title","图片":"pic","链接":"id"}"#;
        let obj = rule_object(rule).unwrap();
        let page = r#"{"data":{"items":[{"title":"片一","pic":"/p1.jpg","id":12345}]}}"#;
        let (items, _, _, _diag) =
            parse_rule_list(&obj, page, "https://api.example.com/list", "tv_x", 1);
        assert_eq!(items.len(), 1);
        assert_eq!(items[0].id, "12345");
    }

    #[test]
    fn rule_list_drpy_selector_pairs_and_nested_div_array() {
        // drpy 数组 selector&&selector + selector&&attr fields.
        let rule = r#"{"主页url":"https://x.example.com","分类url":"/c/{cateId}-{catePg}",
            "数组":".rooms&&li","标题":"a&&title","图片":"img&&data-src","链接":"a&&href",
            "副标题":".rm&&Text"}"#;
        let obj = rule_object(rule).unwrap();
        let (items, _, blocks, _diag) = parse_rule_list(
            &obj,
            DEMO_PAGE_WITH_FOOTER_LOGOS,
            "https://x.example.com/c/nv-1",
            "tv_x",
            1,
        );
        assert_eq!(blocks, 2);
        assert_eq!(items.len(), 2);
        assert_eq!(items[0].title, "主播甲的直播间");
        assert_eq!(items[0].cover, "https://x.example.com/cover/101.jpg");
        assert_eq!(items[0].id, "https://x.example.com/room/101.html");

        // Literal 数组 over nested same-tag items: balanced cut
        // keeps the whole item (link/cover after inner divs).
        let rule = r#"{"主页url":"https://x.example.com","分类url":"/c/{cateId}-{catePg}",
            "数组":"<div class=\"card\">&&</div>","标题":"title=\"&&\"",
            "图片":"data-src=\"&&\"","链接":"href=\"&&\""}"#;
        let obj = rule_object(rule).unwrap();
        let html = r#"<div class="card"><div class="thumb"><div class="badge">HD</div></div>
            <a href="/v/1" title="片一"><img data-src="/p1.jpg"></a></div>
            <div class="card"><div class="thumb"></div>
            <a href="/v/2" title="片二"><img data-src="/p2.jpg"></a></div>"#;
        let (items, _, blocks, _diag) =
            parse_rule_list(&obj, html, "https://x.example.com/c/1-1", "tv_x", 1);
        assert_eq!(blocks, 2);
        assert_eq!(items.len(), 2, "{items:?}");
        assert_eq!(items[0].title, "片一");
        assert_eq!(items[1].cover, "https://x.example.com/p2.jpg");
    }

    #[test]
    fn title_filename_suffix_and_junk_item_filter() {
        assert_eq!(clean_title("rta-logo.png"), "rta-logo");
        assert_eq!(clean_title("cover.jpg?v=2"), "cover");
        assert_eq!(clean_title("主播甲的直播间"), "主播甲的直播间");
        assert_eq!(clean_title("My Movie 2024.jpg"), "My Movie 2024.jpg");
        assert!(is_slug_title("pineapple-support-v2"));
        assert!(!is_slug_title("主播甲"));
        assert!(is_junk_item(
            "rta-logo",
            "https://rta.example.org/",
            "https://live.example.com/rta-logo.png",
            "",
            "https://live.example.com/cate/nv-1.html"
        ));
        assert!(!is_junk_item(
            "主播甲的直播间",
            "https://live.example.com/room/101.html",
            "https://live.example.com/cover/101.jpg",
            "直播中",
            "https://live.example.com/cate/nv-1.html"
        ));
    }

    #[test]
    fn category_url_filter_placeholders_bracket_and_encoding() {
        // 筛选 defaults fill {class}/{area}; leftover placeholders
        // drop; first-page bracket omits on page 1; a 分类值 with
        // `&`/space is encoded so it cannot break the query.
        let rule = r#"{"主页url":"https://x.example.com","分类url":"/list/{cateId}-{class}-{area}-{year}[_p{catePg}].html",
            "筛选":{"nv":[{"key":"class","name":"类型","value":[{"n":"全部","v":"all"},{"n":"歌舞","v":"dance"}]},
                          {"key":"area","name":"地区","value":[{"n":"全部","v":""}]}]}}"#;
        let obj = rule_object(rule).unwrap();
        assert_eq!(
            build_category_url(&obj, "nv", 1).as_deref(),
            Some("https://x.example.com/list/nv-all--.html")
        );
        assert_eq!(
            build_category_url(&obj, "nv", 3).as_deref(),
            Some("https://x.example.com/list/nv-all--_p3.html")
        );
        let obj = rule_object(
            r#"{"主页url":"https://x.example.com","分类url":"/list?cate={cateId}&pg={catePg}"}"#,
        )
        .unwrap();
        assert_eq!(
            build_category_url(&obj, "a&b c", 1).as_deref(),
            Some("https://x.example.com/list?cate=a%26b%20c&pg=1")
        );
        // extend defaults + param variants (spider-first retries).
        let obj = rule_object(rule).unwrap();
        let defaults = rule_filter_defaults(&obj, "nv");
        assert_eq!(defaults.get("class").and_then(|v| v.as_str()), Some("all"));
        let variants = category_param_variants(&obj, "nv", 1);
        assert_eq!(variants.len(), 3);
        assert_eq!(variants[0].1, true);
        assert_eq!(variants[1].1, false);
        assert_eq!(variants[2].0, "0");
        // tid encoding variants.
        let variants = tid_variants(&obj, "女主播", 1);
        assert!(variants.iter().any(|v| v.contains("%E5%A5%B3")), "{variants:?}");
    }

    #[test]
    fn salvage_spider_items_alias_fields_and_nested_list() {
        // Spider answered, strict vod_* mapping would drop it: the
        // salvage keeps it so the host scrape never replaces it.
        let resp = json!({"data": {"list": [
            {"name": "主播甲", "id": 101, "pic": "//img.example.com/1.jpg", "status": "直播中"},
            {"title": "主播乙", "url": "/room/2", "cover": "/2.jpg"}
        ]}});
        let items = salvage_spider_items(&resp, "tv_x");
        assert_eq!(items.len(), 2);
        assert_eq!(items[0].id, "101");
        assert_eq!(items[0].cover, "https://img.example.com/1.jpg");
        assert_eq!(items[1].title, "主播乙");
        assert!(salvage_spider_items(&json!({"list": []}), "tv_x").is_empty());
    }


    #[test]
    fn extract_rule_spelling_variants() {
        // Attribute order / extra attrs / single quotes / no quotes:
        // rule spelled one way, page another.
        let page = r#"<ul>
            <li data-id="1" class='item hot'><a title='主播甲' href=/room/1><img data-src='/c1.jpg'></a></li>
            <li class="hot item" data-id="2"><a href="/room/2" title="主播乙"><img src="/c2.jpg"></a></li>
        </ul>"#;
        assert_eq!(extract_rule_all(page, r#"<li class="item">&&</li>"#).len(), 2);
        assert_eq!(extract_rule_all(page, "<li class='item'>&&</li>").len(), 2);
        assert_eq!(extract_rule_all(page, "<li class=item>&&</li>").len(), 2);
        // Bare opening-tag 数组.
        assert_eq!(extract_rule_all(page, r#"<li class="item">"#).len(), 2);
        // Double-escaped quotes in the rule.
        assert_eq!(
            extract_rule_all(page, r#"<li class=\"item\">&&</li>"#).len(),
            2
        );
        // Wildcard attribute middle.
        assert_eq!(
            extract_rule_all(page, r#"<li *class="item*">&&</li>"#).len(),
            2
        );
        // || alternatives: first spelling that yields wins.
        assert_eq!(
            extract_rule_all(page, r#"<li class="nope">&&</li>||<li class="item">&&</li>"#).len(),
            2
        );
        // Replacement ops, stacked.
        assert_eq!(
            extract_rule_first(page, r#"title="&&"[替换:主播#房间]"#).as_deref(),
            Some("房间乙")
        );
        assert_eq!(
            extract_rule_first(page, r#"title='&&'[主播>>房间][甲#乙]"#).as_deref(),
            Some("房间乙")
        );
        // drpy/jsoup positional pseudo-classes.
        assert_eq!(extract_rule_first(page, "li.item:eq(1) a&&title").as_deref(), Some("主播乙"));
        assert_eq!(extract_rule_first(page, "li.item:first a@title").as_deref(), Some("主播甲"));
        assert_eq!(extract_rule_first(page, "li.item:last a@title").as_deref(), Some("主播乙"));
        assert_eq!(extract_rule_all(page, "li.item:gt(0)").len(), 1);
        assert_eq!(extract_rule_all(page, "li.item:lt(1)").len(), 1);
        assert_eq!(extract_rule_all(page, "li.item:even").len(), 1);
        assert_eq!(extract_rule_all(page, "li.item:odd").len(), 1);
        // Selector && selector with pseudo on the inner side.
        assert_eq!(extract_rule_all(page, "ul&&li:eq(0)").len(), 1);
        // Regex with alternation group / named-ish shapes.
        let html = r#"<div class="vod"><a href="/v/1">片一</a></div><div class="other"><a href="/v/2">片二</a></div>"#;
        assert_eq!(
            extract_rule_all(html, r#"<div class="(?:vod|other)">(.*?)</div>"#).len(),
            2
        );
        assert_eq!(
            extract_rule_first(html, r#"href="(/v/\d+)""#).as_deref(),
            Some("/v/1")
        );
        // * placeholder field = fragment text.
        assert_eq!(
            extract_rule_first("<span>直播中</span>", "*").as_deref(),
            Some("直播中")
        );
    }

    #[test]
    fn array_zero_degrades_to_ancestor_inference_and_heuristic() {
        // 数组 rule matches nothing (site renamed its classes), but
        // the page has repeated cards: ancestor inference recovers
        // them, footer logos stay out, diagnostic carries counts
        // without the rule text or any address.
        let rule = r#"{"主页url":"https://live.example.com","分类url":"/cate/{cateId}-{catePg}.html",
            "数组":"<section class=\"old-list\">&&</section>","标题":"title=\"&&\"",
            "图片":"data-src=\"&&\"","链接":"href=\"&&\""}"#;
        let obj = rule_object(rule).unwrap();
        let page = r#"<html><body><main>
            <article class="room-card"><a href="/room/1" title="主播甲"><img data-src="/c1.jpg"></a><p>直播中</p></article>
            <article class="room-card"><a href="/room/2" title="主播乙"><img data-src="/c2.jpg"></a><p>回放</p></article>
            <article class="room-card"><a href="/room/3" title="主播丙"><img data-src="/c3.jpg"></a><p>直播中</p></article>
            </main><footer><a href="https://rta.example.org/"><img src="/rta-logo.png" alt="rta-logo"></a></footer>
            </body></html>"#;
        let (items, _, blocks, diag) =
            parse_rule_list(&obj, page, "https://live.example.com/cate/nv-1.html", "tv_x", 1);
        assert_eq!(blocks, 0);
        assert_eq!(items.len(), 3, "{items:?} diag={diag}");
        assert_eq!(items[0].title, "主播甲");
        assert_eq!(items[0].cover, "https://live.example.com/c1.jpg");
        assert!(diag.contains("数组规则字面标签切分"), "{diag}");
        assert!(diag.contains("数组块 0 个"), "{diag}");
        assert!(diag.contains("页面 a 4 个/img 4 个"), "{diag}");
        assert!(diag.contains("推断候选"), "{diag}");
        assert!(!diag.contains("live.example.com"), "{diag}");
        assert!(!diag.contains("old-list"), "{diag}");

        // Sibling-image / background-image cards + data-href cards:
        // heuristic territory when inference cannot group.
        let obj = rule_object(r#"{"主页url":"https://x.example.com"}"#).unwrap();
        let page = r#"<div class="wrap">
            <div class="cell"><img data-src="/p1.jpg"><a href="/v/1" title="片一">片一</a><span>更新至9集</span></div>
            <div class="cell"><span style="background-image:url(/p2.jpg)"></span><a href="/v/2" title="片二">片二</a></div>
            </div>"#;
        let (items, _, _, diag) =
            parse_rule_list(&obj, page, "https://x.example.com/c/1", "tv_x", 1);
        assert_eq!(items.len(), 2, "{items:?} diag={diag}");
        assert_eq!(items[1].cover, "https://x.example.com/p2.jpg");

        let page = r#"<div data-href="/room/9" title="房间九"><img data-src="/c9.jpg"><span>房间九</span></div>
                      <div data-url="/room/10" title="房间十"><img src="/c10.jpg"><span>房间十</span></div>"#;
        let (items, _, _, _) =
            parse_rule_list(&obj, page, "https://x.example.com/c/1", "tv_x", 1);
        assert_eq!(items.len(), 2, "{items:?}");
        assert_eq!(items[0].id, "https://x.example.com/room/9");
    }

    #[test]
    fn array_rule_shape_diag_kinds() {
        assert_eq!(array_rule_shape(None), "无数组规则");
        assert!(array_rule_shape(Some(".list&&li")).starts_with("数组规则选择器配对"));
        assert!(array_rule_shape(Some("$.data.list[*]")).starts_with("数组规则JSON路径"));
        assert!(array_rule_shape(Some(".a||.b")).starts_with("数组规则备选规则"));
        assert!(array_rule_shape(Some("<li>(.*?)</li>")).starts_with("数组规则正则"));
    }

    #[test]
    fn embedded_json_mining_ssr_state_and_text_anchors() {
        // Big page, few img, short 数组 selector matches nothing:
        // the list lives in SSR state. Nav/config arrays and footer
        // logos must not win over the real room list.
        let rule = r#"{"主页url":"https://live.example.com","分类url":"/cate/{cateId}-{catePg}.html",
            "数组":".room-it","标题":"title=\"&&\"","图片":"data-src=\"&&\"","链接":"href=\"&&\""}"#;
        let obj = rule_object(rule).unwrap();
        let page = r#"<html><head><script>window.__NUXT__=(function(a){return {state:{nav:[{title:"首页",url:"/"},{title:"分类",url:"/cate"}],rooms:[{room_id:101,nickname:"主播甲",avatar:"/a1.jpg",online:1234},{room_id:102,nickname:"主播乙",cover:"https://img.example.com/b2.jpg",status:"直播中"},{roomId:103,roomName:"主播丙",pic:"//img.example.com/c3.jpg",remarks:"回放"}]}}})("x")</script>
            <script id="__NEXT_DATA__" type="application/json">{"props":{"pageProps":{"list":[{"title":"片一","vod_pic":"/p1.jpg","url":"/detail/1"},{"title":"片二","vod_pic":"/p2.jpg","url":"/detail/2"}]}}}</script></head>
            <body><nav><a href="/">首页</a><a href="/cate">分类</a></nav>
            <footer><a href="https://rta.example.org/"><img src="/rta-logo.png" alt="rta-logo"></a></footer>
            </body></html>"#;
        let (items, _, blocks, diag) =
            parse_rule_list(&obj, page, "https://live.example.com/cate/nv-1.html", "tv_x", 1);
        assert_eq!(blocks, 0);
        assert_eq!(items.len(), 3, "{items:?} diag={diag}");
        assert_eq!(items[0].title, "主播甲");
        assert_eq!(items[0].cover, "https://live.example.com/a1.jpg");
        assert_eq!(items[0].id, "101");
        assert_eq!(items[2].cover, "https://img.example.com/c3.jpg");
        assert!(diag.contains("数组规则选择器（长度 8）"), "{diag}");
        assert!(diag.contains("内嵌JSON候选"), "{diag}");
        assert!(!diag.contains("live.example.com"), "{diag}");

        // JS object literal (unquoted keys, single quotes) + var list.
        let page = r#"<html><body><script>var list=[{title:'房间一',img:'/r1.jpg',url:'/room/1',note:'直播中'},{title:'房间二',img:'/r2.jpg',url:'/room/2'}];</script></body></html>"#;
        let (items, _, _, diag) =
            parse_rule_list(&obj, page, "https://live.example.com/cate/nv-1.html", "tv_x", 1);
        assert_eq!(items.len(), 2, "{items:?} diag={diag}");
        assert_eq!(items[0].id, "https://live.example.com/room/1");

        // Text rows, no covers at all: repeated detail-shaped
        // anchors become items; nav words stay out.
        let page = r#"<html><body><nav><a href="/">首页</a><a href="/login">登录</a></nav><main>
            <a href="/room/11">主播甲的房间</a><a href="/room/12">主播乙的房间</a>
            <a href="/room/13">主播丙的房间</a><a href="/about">关于我们</a>
            </main></body></html>"#;
        let (items, _, _, diag) =
            parse_rule_list(&obj, page, "https://live.example.com/cate/nv-1.html", "tv_x", 1);
        assert_eq!(items.len(), 3, "{items:?} diag={diag}");
        assert_eq!(items[0].title, "主播甲的房间");
    }

    #[tokio::test]
    async fn api_discovery_mock_spa_shell() {
        std::env::set_var("IDJ_TVBOX_ALLOW_PRIVATE", "1");
        use std::io::{Read as _, Write as _};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let base = format!("http://127.0.0.1:{port}");
        let shell = "<html><head><script>fetch('/api/room/list?page=1').then(r=>r.json());\
            var other='/api/config/version';</script></head><body><div id=\"app\"></div></body></html>";
        let api = r#"{"code":0,"data":{"list":[
            {"room_id":201,"nickname":"接口主播甲","avatar":"/i1.jpg","online":88},
            {"room_id":202,"nickname":"接口主播乙","avatar":"/i2.jpg","status":"直播中"}]}}"#;
        let pages: std::collections::HashMap<String, String> = [
            ("/".to_string(), shell.to_string()),
            ("/cate/nv-1.html".to_string(), shell.to_string()),
            ("/api/room/list".to_string(), api.to_string()),
        ]
        .into_iter()
        .collect();
        std::thread::spawn(move || {
            for stream in listener.incoming() {
                let Ok(mut stream) = stream else { break };
                let mut buf = [0u8; 4096];
                let n = stream.read(&mut buf).unwrap_or(0);
                let req = String::from_utf8_lossy(&buf[..n]).to_string();
                let path = req
                    .split_whitespace()
                    .nth(1)
                    .unwrap_or("/")
                    .split('?')
                    .next()
                    .unwrap_or("/")
                    .to_string();
                let (status, body) = match pages.get(&path) {
                    Some(body) => ("200 OK", body.clone()),
                    None => ("404 Not Found", "nope".to_string()),
                };
                let resp = format!(
                    "HTTP/1.1 {status}\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len()
                );
                let _ = stream.write_all(resp.as_bytes());
            }
        });
        let rule = json!({
            "主页url": base,
            "分类": "女主播$nv",
            "分类url": "/cate/{cateId}-{catePg}.html",
            "数组": ".room-it",
            "标题": "title=\"&&\"",
            "图片": "data-src=\"&&\"",
            "链接": "href=\"&&\""
        })
        .to_string();
        let site = MacCmsSite {
            key: "tv_xbpq_api".to_string(),
            name: "Chat直播(XBPQ)".to_string(),
            api: "csp_XBPQ".to_string(),
            kind: "jar".to_string(),
            ext: rule,
            ..Default::default()
        };
        let runtime = Arc::new(JarRuntime::new(
            std::env::temp_dir().join("idj-xbpq-api-test"),
            0,
            None,
        ));
        let category = runtime
            .category(&site, "nv", 1)
            .await
            .expect("api discovery category");
        assert_eq!(category.items.len(), 2, "{:?}", category.items);
        assert_eq!(category.items[0].title, "接口主播甲");
        assert!(category.items[0].cover.ends_with("/i1.jpg"));
    }

    #[tokio::test]
    async fn direct_play_detail_carries_list_item_hint() {
        // 直接播放 rule: no detail page exists, the list link is the
        // stream. Without the clicked item's fields the synthesized
        // detail was title=直播 with empty cover/desc.
        let rule = json!({
            "主页url": "https://example.com",
            "分类": "女主播$girls",
            "分类url": "{{主页url}}/api/models?tag={cateId}&offset={catePg}",
            "数组": "j:models",
            "标题": "j:username",
            "图片": "j:snapshotUrl",
            "副标题": "j:gender",
            "直接播放": "1"
        })
        .to_string();
        let site = MacCmsSite {
            key: "tv_xbpq_direct".to_string(),
            name: "Chat直播(XBPQ)".to_string(),
            api: "csp_XBPQ".to_string(),
            kind: "jar".to_string(),
            ext: rule,
            ..Default::default()
        };
        let runtime = Arc::new(JarRuntime::new(
            std::env::temp_dir().join("idj-xbpq-direct-test"),
            0,
            None,
        ));
        let hint = DetailHint {
            title: "主播甲".to_string(),
            cover: "https://example.com/cover/1.webp".to_string(),
            remarks: "♀️女性 ...👀观众:538".to_string(),
        };
        let detail = runtime
            .detail_with_hint(&site, "https://example.com/live/1.m3u8", &hint)
            .await
            .expect("direct detail");
        assert_eq!(detail.title, "主播甲");
        assert_eq!(detail.cover, "https://example.com/cover/1.webp");
        assert_eq!(detail.desc, "♀️女性 ...👀观众:538");
        assert_eq!(detail.lines.len(), 1);
        assert_eq!(detail.lines[0].episodes[0].id, "https://example.com/live/1.m3u8");

        // No hint keeps the old generic shape; a real detail's own
        // fields are never overridden by the hint.
        let bare = runtime
            .detail(&site, "https://example.com/live/1.m3u8")
            .await
            .expect("direct detail without hint");
        assert_eq!(bare.title, "直播");
        assert!(bare.cover.is_empty() && bare.desc.is_empty());
        let mut real = MediaDetail {
            title: "详情页标题".to_string(),
            cover: "https://example.com/real.jpg".to_string(),
            desc: "详情页简介".to_string(),
            ..Default::default()
        };
        apply_detail_hint(&mut real, &hint);
        assert_eq!(real.title, "详情页标题");
        assert_eq!(real.cover, "https://example.com/real.jpg");
        assert_eq!(real.desc, "详情页简介");
    }

    #[tokio::test]
    async fn native_xbpq_engine_end_to_end_mock_site() {
        std::env::set_var("IDJ_TVBOX_ALLOW_PRIVATE", "1");
        use std::io::{Read as _, Write as _};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let base = format!("http://127.0.0.1:{port}");
        let list_page = "<html><body>\
            <div class=\"item\"><a href=\"/detail/1.html\" title=\"主播甲\"><img data-src=\"/cover/1.jpg\"></a><span class=\"note\">直播中</span></div>\
            <div class=\"item\"><a href=\"/detail/2.html\" title=\"主播乙\"><img data-src=\"/cover/2.jpg\"></a><span class=\"note\">回放</span></div>\
            </body></html>";
        let detail_page = "<html><head><title>主播甲详情</title></head><body>\
            <h1 class=\"name\">主播甲</h1><img class=\"poster\" src=\"/cover/1.jpg\">\
            <p class=\"desc\">简介文本</p>\
            <div class=\"line\"><span class=\"line-name\">线路一</span>\
            <a class=\"ep\" href=\"/play/1-1.html\">第1集</a><a class=\"ep\" href=\"/play/1-2.html\">第2集</a></div>\
            <div class=\"line\"><span class=\"line-name\">线路二</span>\
            <a class=\"ep\" href=\"/play/2-1.html\">第1集</a></div>\
            </body></html>";
        let play_page = "<html><body><script>var u=\"https:\\/\\/cdn.example.com\\/live\\/1.m3u8?token=abc\";</script></body></html>";
        let pages: std::collections::HashMap<String, String> = [
            ("/".to_string(), list_page.to_string()),
            ("/cate/nv-1.html".to_string(), list_page.to_string()),
            ("/search".to_string(), list_page.to_string()),
            ("/detail/1.html".to_string(), detail_page.to_string()),
            ("/play/1-1.html".to_string(), play_page.to_string()),
        ]
        .into_iter()
        .collect();
        std::thread::spawn(move || {
            for stream in listener.incoming() {
                let Ok(mut stream) = stream else { break };
                let mut buf = [0u8; 4096];
                let n = stream.read(&mut buf).unwrap_or(0);
                let req = String::from_utf8_lossy(&buf[..n]).to_string();
                let path = req
                    .split_whitespace()
                    .nth(1)
                    .unwrap_or("/")
                    .split('?')
                    .next()
                    .unwrap_or("/")
                    .to_string();
                let (status, body) = match pages.get(&path) {
                    Some(body) => ("200 OK", body.clone()),
                    None => ("404 Not Found", "nope".to_string()),
                };
                let resp = format!(
                    "HTTP/1.1 {status}\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len()
                );
                let _ = stream.write_all(resp.as_bytes());
            }
        });
        let rule = json!({
            "主页url": base,
            "分类": "女主播$nv#男主播$nan",
            "分类url": "/cate/{cateId}-{catePg}.html",
            "数组": "<div class=\"item\">&&</div>",
            "标题": "title=\"&&\"",
            "图片": "data-src=\"&&\"",
            "链接": "href=\"&&\"",
            "副标题": "<span class=\"note\">&&</span>",
            "搜索url": "/search?wd={wd}&pg={pg}",
            "详情标题": "<h1 class=\"name\">&&</h1>",
            "详情图片": "<img class=\"poster\" src=\"&&\"",
            "简介": "<p class=\"desc\">&&</p>",
            "线路数组": "<div class=\"line\">&&</div>",
            "线路标题": "<span class=\"line-name\">&&</span>",
            "播放数组": "<a class=\"ep\"&&</a>",
            "播放标题": ">&&<",
            "播放链接": "href=\"&&\""
        })
        .to_string();
        let site = MacCmsSite {
            key: "tv_xbpq".to_string(),
            name: "Chat直播(XBPQ)".to_string(),
            api: "csp_XBPQ".to_string(),
            kind: "jar".to_string(),
            ext: rule,
            ..Default::default()
        };
        let runtime = Arc::new(JarRuntime::new(
            std::env::temp_dir().join("idj-xbpq-test"),
            0,
            None,
        ));
        let home = runtime.home(&site).await.expect("engine home");
        assert_eq!(home.categories.len(), 3, "推荐+2分类");
        assert_eq!(home.items.len(), 2);
        assert_eq!(home.items[0].title, "主播甲");

        let category = runtime.category(&site, "nv", 1).await.expect("engine category");
        assert_eq!(category.items.len(), 2);
        assert!(category.items[0].id.ends_with("/detail/1.html"));

        let latest = runtime
            .category(&site, "__latest__", 1)
            .await
            .expect("engine latest");
        assert_eq!(latest.items.len(), 2);

        let search = runtime.search(&site, "主播", 1).await.expect("engine search");
        assert_eq!(search.items.len(), 2);

        let detail = runtime
            .detail(&site, &category.items[0].id)
            .await
            .expect("engine detail");
        assert_eq!(detail.title, "主播甲");
        assert_eq!(detail.lines.len(), 2);
        assert_eq!(detail.lines[0].name, "线路一");
        assert_eq!(detail.lines[0].episodes.len(), 2);

        let (url, headers) = runtime
            .play(&site, "线路一", &detail.lines[0].episodes[0].id)
            .await
            .expect("engine play sniff");
        assert_eq!(url, "https://cdn.example.com/live/1.m3u8?token=abc");
        assert!(headers.contains_key("Referer"));

        // Same mock site, other 数组 spellings: selector pair,
        // tolerant tag (extra class on the page side is the item
        // class itself), || alternative, regex.
        for array_rule in [
            "body&&div.item",
            "<div class='item'>&&</div>",
            "<div class=\"nope\">&&</div>||<div class=\"item\">&&</div>",
            "<div class=\"item\">(.*?)</div>",
            "div.item:eq(0)||div.item",
        ] {
            let mut variant = site.clone();
            let mut rule_obj: Value = serde_json::from_str(&variant.ext).unwrap();
            rule_obj["数组"] = json!(array_rule);
            variant.ext = rule_obj.to_string();
            variant.key = format!("tv_xbpq_{}", array_rule.len());
            let category = runtime
                .category(&variant, "nv", 1)
                .await
                .unwrap_or_else(|e| panic!("array spelling {array_rule}: {e}"));
            assert!(!category.items.is_empty(), "array spelling {array_rule}");
            assert_eq!(category.items[0].title, "主播甲", "array spelling {array_rule}");
        }

        // Empty category carries diagnostics, never generic copy.
        let err = runtime
            .category(&site, "missing", 1)
            .await
            .expect_err("empty category must error with diag");
        assert!(err.contains("宿主引擎"), "{err}");
        assert!(err.contains("规则含字段"), "{err}");
        assert!(!err.contains("127.0.0.1"), "diag must not leak address: {err}");
    }
    #[test]
    fn home_category_values_fetch_homepage() {
        // Empty/推荐/特殊分类值走主页，不把特殊值代入分类url；
        // 空分类值解析为推荐分类而不是丢弃。
        let obj = rule_object(
            r#"{"主页url":"https://x.example.com/home-{catePg}.html","分类url":"/cate/{cateId}-{catePg}.html","分类":"推荐$#女主播$nv"}"#,
        )
        .unwrap();
        for tid in ["", "__latest__", "推荐", "全部"] {
            assert_eq!(
                build_category_url(&obj, tid, 1).as_deref(),
                Some("https://x.example.com/home-1.html"),
                "tid={tid}"
            );
        }
        assert_eq!(
            build_category_url(&obj, "nv", 2).as_deref(),
            Some("https://x.example.com/cate/nv-2.html")
        );
        let cats = parse_rule_categories(
            r#"{"主页url":"https://x.example.com","分类":"推荐$#女主播$nv"}"#,
        );
        assert_eq!(cats[0].id, "__latest__");
        assert_eq!(cats[1].id, "nv");
    }

    #[test]
    fn api_discovery_widened_spellings() {
        // Concatenation, base variable, template string, relative
        // fetch without /api, api subdomain — all discovered.
        let script = r#"
            const base = '/api';
            fetch(base + '/room/list?page=' + pg);
            fetch('/api/' + 'live/list');
            axios.get(`https://api.example.com/room/list?page=${pg}`);
            fetch('anchor/list.php?page=1');
            var route = '/live/room/123';
            var cfg = '/api/config/version';
            fetch('https://other.example.net/api/room/list');
        "#;
        let urls = discover_api_urls_from_texts(
            &[script.to_string()],
            "https://example.com/cate/nv-1.html",
        );
        assert!(urls.iter().any(|u| u == "https://example.com/api/room/list?page=1"), "{urls:?}");
        assert!(urls.iter().any(|u| u == "https://example.com/api/live/list"), "{urls:?}");
        assert!(urls.iter().any(|u| u.starts_with("https://api.example.com/room/list")), "{urls:?}");
        assert!(urls.iter().any(|u| u.contains("anchor/list.php")), "{urls:?}");
        assert!(!urls.iter().any(|u| u.contains("config")), "{urls:?}");
        assert!(!urls.iter().any(|u| u.contains("other.example.net")), "{urls:?}");
        assert!(!urls.iter().any(|u| u.ends_with("/live/room/123")), "{urls:?}");
    }

    #[tokio::test]
    async fn external_js_and_iframe_mock_lists() {
        std::env::set_var("IDJ_TVBOX_ALLOW_PRIVATE", "1");
        use std::io::{Read as _, Write as _};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let base = format!("http://127.0.0.1:{port}");
        // nv: shell + external JS carrying the list as SSR state.
        // nan: shell + external JS whose concatenated fetch hits
        //      the JSON API.
        // frame: shell framing the real list page.
        // missing: age-gate shell, nothing anywhere -> full diag.
        let pages: std::collections::HashMap<String, String> = [
            ("/".to_string(), "<html><body>home</body></html>".to_string()),
            (
                "/cate/nv-1.html".to_string(),
                "<html><head><title>女主播</title><script src=\"/static/app.js\"></script></head><body><div id=\"app\"></div></body></html>".to_string(),
            ),
            (
                "/static/app.js".to_string(),
                "var list=[{title:'外部主播甲',img:'/e1.jpg',url:'/room/1',note:'直播中'},{title:'外部主播乙',img:'/e2.jpg',url:'/room/2'}];".to_string(),
            ),
            (
                "/cate/nan-1.html".to_string(),
                "<html><head><script src=\"/static/api.js\"></script></head><body><div id=\"app\"></div></body></html>".to_string(),
            ),
            (
                "/static/api.js".to_string(),
                "const base='/api';fetch(base+'/room/list?page='+pg).then(r=>r.json());".to_string(),
            ),
            (
                "/api/room/list".to_string(),
                r#"{"code":0,"data":{"list":[{"room_id":301,"nickname":"接口男主播","avatar":"/m1.jpg"},{"room_id":302,"nickname":"接口男主播乙","avatar":"/m2.jpg"}]}}"#.to_string(),
            ),
            (
                "/cate/frame-1.html".to_string(),
                "<html><head><title>框架页</title></head><body><iframe src=\"/frame/list.html\"></iframe></body></html>".to_string(),
            ),
            (
                "/frame/list.html".to_string(),
                "<html><body><div class=\"item\"><a href=\"/detail/1.html\" title=\"框架主播甲\"><img data-src=\"/cover/1.jpg\"></a></div><div class=\"item\"><a href=\"/detail/2.html\" title=\"框架主播乙\"><img data-src=\"/cover/2.jpg\"></a></div></body></html>".to_string(),
            ),
            (
                "/cate/missing-1.html".to_string(),
                "<html><head><title>年龄验证</title></head><body>请确认已成年后登录</body></html>".to_string(),
            ),
        ]
        .into_iter()
        .collect();
        std::thread::spawn(move || {
            for stream in listener.incoming() {
                let Ok(mut stream) = stream else { break };
                let mut buf = [0u8; 4096];
                let n = stream.read(&mut buf).unwrap_or(0);
                let req = String::from_utf8_lossy(&buf[..n]).to_string();
                let path = req
                    .split_whitespace()
                    .nth(1)
                    .unwrap_or("/")
                    .split('?')
                    .next()
                    .unwrap_or("/")
                    .to_string();
                let (status, body) = match pages.get(&path) {
                    Some(body) => ("200 OK", body.clone()),
                    None => ("404 Not Found", "nope".to_string()),
                };
                let resp = format!(
                    "HTTP/1.1 {status}\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len()
                );
                let _ = stream.write_all(resp.as_bytes());
            }
        });
        let rule = json!({
            "主页url": base,
            "分类": "女主播$nv#男主播$nan#框架$frame",
            "分类url": "/cate/{cateId}-{catePg}.html",
            "数组": "<div class=\"item\">&&</div>",
            "标题": "title=\"&&\"",
            "图片": "data-src=\"&&\"",
            "链接": "href=\"&&\""
        })
        .to_string();
        let site = MacCmsSite {
            key: "tv_xbpq_res".to_string(),
            name: "Chat直播(XBPQ)".to_string(),
            api: "csp_XBPQ".to_string(),
            kind: "jar".to_string(),
            ext: rule,
            ..Default::default()
        };
        let runtime = Arc::new(JarRuntime::new(
            std::env::temp_dir().join("idj-xbpq-res-test"),
            0,
            None,
        ));
        let nv = runtime.category(&site, "nv", 1).await.expect("external js list");
        assert_eq!(nv.items.len(), 2, "{:?}", nv.items);
        assert_eq!(nv.items[0].title, "外部主播甲");

        let nan = runtime.category(&site, "nan", 1).await.expect("external js api");
        assert_eq!(nan.items.len(), 2, "{:?}", nan.items);
        assert_eq!(nan.items[0].title, "接口男主播");

        let frame = runtime.category(&site, "frame", 1).await.expect("iframe list");
        assert_eq!(frame.items.len(), 2, "{:?}", frame.items);
        assert_eq!(frame.items[0].title, "框架主播甲");

        // Empty everywhere: diagnostic carries every layer's
        // attempt count and the page shape, never an address.
        let err = runtime
            .category(&site, "missing", 1)
            .await
            .expect_err("empty category must error with diag");
        assert!(err.contains("接口发现尝试 0 个"), "{err}");
        assert!(err.contains("iframe尝试 0 个"), "{err}");
        assert!(err.contains("外部JS尝试 0 个"), "{err}");
        assert!(err.contains("页面形态"), "{err}");
        assert!(err.contains("年龄验证"), "{err}");
        assert!(err.contains("分类url含cate占位"), "{err}");
        assert!(!err.contains("127.0.0.1"), "diag must not leak address: {err}");
    }

    #[test]
    fn json_api_rule_j_paths_templates_and_offset() {
        // JSON-API XBPQ shape: {{主页url}} template, {cateId}/
        // {catePg} offset paging （起始页/页码倍率）, j: paths,
        // +-joined field templates with a [替换:…] table,
        // $-separated 请求头.
        let obj = rule_object(
            r#"{
              "主页url": "https://api.example.com",
              "分类url": "{{主页url}}/api/models?tag={cateId}&limit=60&offset={catePg}",
              "数组": "j:models",
              "标题": "j:username",
              "图片": "j:snapshotUrl",
              "副标题": "j:gender[替换:females>>多女#female>>女性#male>>男性]+观众:+j:viewersCount",
              "链接": "https://cdn.example.com/hls/+j:id+/master/+j:id+_auto.m3u8",
              "直接播放": "1",
              "起始页": "0",
              "页码倍率": "60",
              "分类": "女主播&男主播&推荐",
              "分类值": "girls/chinese&men/popular&girls/recommended",
              "请求头": "User-Agent$Mozilla/5.0 (Linux; Android 15) Chrome/128 Mobile#Cookie$c-#Origin$https://www.example.com/#Referer$https://www.example.com/"
            }"#,
        )
        .unwrap();
        assert_eq!(
            build_category_url(&obj, "girls/chinese", 1).as_deref(),
            Some("https://api.example.com/api/models?tag=girls/chinese&limit=60&offset=0")
        );
        assert_eq!(
            build_category_url(&obj, "girls/chinese", 2).as_deref(),
            Some("https://api.example.com/api/models?tag=girls/chinese&limit=60&offset=60")
        );
        assert!(rule_is_json_api(&obj));
        assert_eq!(preferred_home_category(&obj).as_deref(), Some("girls/recommended"));

        let page = r#"{"count":2,"models":[
          {"id":101,"username":"anchor-a","snapshotUrl":"https://img.example.com/101.jpg","gender":"female","viewersCount":212},
          {"id":102,"username":"anchor-b","snapshotUrl":"https://img.example.com/102.jpg","gender":"females","viewersCount":9}
        ]}"#;
        let (items, _, blocks, _) =
            parse_rule_list(&obj, page, "https://api.example.com/api/models", "tv_xbpq", 1);
        assert_eq!(blocks, 2);
        assert_eq!(items.len(), 2, "{items:?}");
        assert_eq!(items[0].title, "anchor-a");
        assert_eq!(items[0].cover, "https://img.example.com/101.jpg");
        assert_eq!(items[0].remarks, "女性观众:212");
        assert_eq!(
            items[0].id,
            "https://cdn.example.com/hls/101/master/101_auto.m3u8"
        );
        assert_eq!(items[1].remarks, "多女观众:9");

        let headers = rule_headers(&obj);
        assert!(headers
            .iter()
            .any(|(n, v)| n == "User-Agent" && v.contains("Android 15")));
        assert!(headers
            .iter()
            .any(|(n, v)| n == "Origin" && v == "https://www.example.com/"));
        assert!(headers.iter().any(|(n, _)| n == "Referer"));
        assert!(!headers.iter().any(|(n, _)| n.eq_ignore_ascii_case("cookie")));
    }

    #[test]
    fn json_api_rule_second_level_alternatives_and_play_headers() {
        // Real-world XBPQ JSON-API spelling: every field pairs the
        // normal rule with a `分类1二级--…` folder alternative, the
        // link is a synthesized `+j:id+` template while the API
        // item carries its own playable `hlsPlaylist`, and the
        // play headers reference `{{主页url}}`.
        let obj = rule_object(
            r#"{
              "主页url": "https://www.example.com",
              "分类url": "{{主页url}}/api/models?tag={cateId}&offset={catePg}",
              "数组": "j:models||分类1二级--ageCategories:&&,preModeration",
              "标题": "j:username||分类1二级--'&&'",
              "图片": "https://img.example.com/+j:username+/+j:id",
              "链接": "https://stale.example.com/hls/+j:id+/master/+j:id+_auto.m3u8||分类1二级--{{主页url}}/api/models?filter=[[\"+,&&:'+\"]]",
              "直接播放": "1",
              "起始页": "0",
              "页码倍率": "60",
              "分类": "女主播&推荐",
              "分类值": "girls&recommended",
              "播放请求头": "User-Agent$Mozilla/5.0 (Linux; Android 15) Chrome/128 Mobile#Origin${{主页url}}#Referer${{主页url}}"
            }"#,
        )
        .unwrap();
        assert!(rule_is_json_api(&obj), "j: alternative makes it a JSON-API rule");
        assert!(is_json_path_rule("j:models||分类1二级--ageCategories:&&,x"));

        let page = r#"{"models":[
          {"id":101,"username":"anchor-a","hlsPlaylist":"https://cdn.example.com/hls/101/101_240p.m3u8"},
          {"id":102,"username":"anchor-b"}
        ]}"#;
        let (items, _, blocks, _) =
            parse_rule_list(&obj, page, "https://www.example.com/api/models", "tv_xbpq", 1);
        assert_eq!(blocks, 2);
        assert_eq!(items.len(), 2, "{items:?}");
        assert_eq!(items[0].title, "anchor-a");
        // API-provided playlist beats the synthesized template.
        assert_eq!(items[0].id, "https://cdn.example.com/hls/101/101_240p.m3u8");
        // Without one, the template still synthesizes the link.
        assert_eq!(
            items[1].id,
            "https://stale.example.com/hls/102/master/102_auto.m3u8"
        );

        let headers = rule_play_headers(&obj);
        assert!(headers
            .iter()
            .any(|(n, v)| n == "Origin" && v == "https://www.example.com"));
        assert!(headers
            .iter()
            .any(|(n, v)| n == "Referer" && v == "https://www.example.com"));
        assert!(!headers.iter().any(|(_, v)| v.contains("{{")));

        // 特殊分类链接: bespoke address keyed by category name,
        // {cateId} is the sort value, {class|default} falls back.
        let obj = rule_object(
            r#"{
              "主页url": "https://www.example.com",
              "分类url": "{{主页url}}/api/models?tag={cateId}&offset={catePg}",
              "分类": "女主播&最受欢迎",
              "分类值": "girls&viewersRating",
              "起始页": "0",
              "页码倍率": "60",
              "特殊分类链接": "最受欢迎${{主页url}}/api/models?tag=girls&sortBy={cateId}&offset={catePg}&filter=[[\"{class|all}\"]]"
            }"#,
        )
        .unwrap();
        assert_eq!(
            build_special_category_url(&obj, "viewersRating", 2).as_deref(),
            Some("https://www.example.com/api/models?tag=girls&sortBy=viewersRating&offset=60&filter=[[\"all\"]]")
        );
        assert!(build_special_category_url(&obj, "girls", 1).is_none());
    }
}
