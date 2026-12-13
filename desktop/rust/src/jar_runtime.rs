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
use crate::models::{CategoryDef, HomeResult, MacCmsSite, MediaDetail, PageResult};
use crate::plugin_runtime::LogSink;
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

pub struct JarRuntime {
    data_dir: PathBuf,
    proxy_port: u16,
    log: Option<LogSink>,
    pool: Mutex<ProcPool>,
    /// Site key → rule text fetched by the host for a remote-`ext` site
    /// whose spider returned no categories. Once installed, every call
    /// for the site re-inits the spider with the rule inline (the other
    /// standard XBPQ `ext` form), bypassing whatever made the spider's
    /// own rule fetch fail (UA / proxy / TLS / encoding / relative
    /// address). In-memory only: `home` re-installs it after a restart.
    ext_overrides: Mutex<HashMap<String, String>>,
}

impl JarRuntime {
    pub fn new(data_dir: PathBuf, proxy_port: u16, log: Option<LogSink>) -> Self {
        Self {
            data_dir,
            proxy_port,
            log,
            pool: Mutex::new(ProcPool::default()),
            ext_overrides: Mutex::new(HashMap::new()),
        }
    }

    /// The site as calls should see it: with the host-fetched rule
    /// inline when an override was installed for it.
    fn effective_site(&self, site: &MacCmsSite) -> MacCmsSite {
        let mut effective = site.clone();
        if let Some(rule) = self.ext_overrides.lock().get(&site.key) {
            effective.ext = rule.clone();
        }
        effective
    }

    fn has_ext_override(&self, site: &MacCmsSite) -> bool {
        self.ext_overrides.lock().contains_key(&site.key)
    }

    fn ext_override(&self, site: &MacCmsSite) -> Option<String> {
        self.ext_overrides.lock().get(&site.key).cloned()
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
            if let Some((path, age)) = &cached {
                if *age < JAR_FRESH {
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
        if !target.is_file() {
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
        let fingerprint = format!(
            "{}|{}|{}|{}",
            site.jar,
            site.api,
            site.ext,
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
        let effective = self.effective_site(site);
        let v = self
            .call_value(&effective, "proxy", json!({ "params": params }))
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
        let effective = self.effective_site(site);
        let attempt = self.home_once(&effective).await;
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
        // homepage category scrape failed. The host can read the same
        // rule itself: synthesize the categories from 分类/分类值 so
        // the site stays browsable via categoryContent, and for a
        // remote ext first retry with the fetched rule inline, which
        // also repairs category/detail/search when the spider's own
        // fetch was the problem.
        let (rule_text, diag) = match self.ext_override(site) {
            // Already running on the host-fetched rule: reuse it
            // instead of fetching the remote rule on every home.
            Some(rule) => {
                let diag = format!(
                    "{}；已内嵌宿主抓取的规则；{}",
                    ext_shape(&site.ext),
                    rule_fields_diag(&rule)
                );
                (Some(rule), diag)
            }
            None => self.rule_text(site).await,
        };
        let fallback = rule_text.as_deref().map(parse_rule_categories).unwrap_or_default();
        if is_remote_ext(&site.ext) && !self.has_ext_override(site) {
            if let Some(rule) = &rule_text {
                self.ext_overrides.lock().insert(site.key.clone(), rule.clone());
                if let Some(log) = &self.log {
                    log("jar", "WARN", "站点未返回分类，已改用宿主抓取的规则内嵌重试");
                }
                let retry = self.home_once(&self.effective_site(site)).await;
                if retry.categories.len() > 1 {
                    return Ok(retry.into_result());
                }
                if !fallback.is_empty() {
                    let mut categories = retry.categories;
                    categories.extend(fallback);
                    return Ok(HomeResult { categories, items: retry.items });
                }
                if !retry.items.is_empty() {
                    return Ok(retry.into_result());
                }
                // Inline retry was empty too; report against the retry
                // (the rule the spider now definitely holds).
                return Err(empty_home_error(&retry, &diag));
            }
        }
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
        if type_id.is_empty() || type_id == "__latest__" {
            let home = self.home(site).await?;
            return Ok(PageResult {
                has_more: false,
                items: home.items,
                page,
                next_offset: None,
                session_id: None,
                next_cursor: None,
            });
        }
        let mut result = self.category_once(&self.effective_site(site), type_id, page).await?;
        if result.items.is_empty() && is_remote_ext(&site.ext) && !self.has_ext_override(site) {
            // Entered without a prior home round (restart / restored
            // page): the spider may hold no rule because its own
            // remote fetch failed. Install the host-fetched rule
            // inline and retry once, mirroring `home`.
            if let (Some(rule), _) = self.rule_text(site).await {
                self.ext_overrides.lock().insert(site.key.clone(), rule);
                result = self.category_once(&self.effective_site(site), type_id, page).await?;
            }
        }
        Ok(result)
    }

    async fn category_once(
        self: &Arc<Self>,
        site: &MacCmsSite,
        type_id: &str,
        page: i32,
    ) -> Result<PageResult, String> {
        // Category filters (extend) are not wired up on desktop yet.
        // `tid` is the spider's own type_id — for host-synthesized
        // categories that is the rule's 分类值, exactly what
        // categoryContent substitutes into 分类url's {cateId}.
        let text = self
            .call_string(
                site,
                "category",
                json!({ "tid": type_id, "pg": page, "filter": false, "extend": {} }),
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

    pub async fn search(
        self: &Arc<Self>,
        site: &MacCmsSite,
        keyword: &str,
        page: i32,
    ) -> Result<PageResult, String> {
        let effective = self.effective_site(site);
        let text = self
            .call_string(
                &effective,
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
        let effective = self.effective_site(site);
        let text = self
            .call_string(&effective, "detail", json!({ "ids": [vod_id] }))
            .await?;
        let resp = parse_spider_json(&text);
        let first = resp
            .get("list")
            .and_then(|v| v.as_array())
            .and_then(|a| a.first())
            .ok_or_else(|| format!("未找到该剧集详情（原始返回：{}）", raw_summary(&text)))?;
        // Episode ids are opaque spider tokens resolved via playerContent.
        let mut detail = detail_from_vod(site, vod_id, first, true);
        detail.cover = self.rewrite_cover(site, &detail.cover);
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
        let effective = self.effective_site(site);
        let text = self
            .call_string(
                &effective,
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
            return Err("JAR 站点未返回播放地址".to_string());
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
            return Err(
                "该线路需要网页嗅探解析，桌面端暂不支持；可换一条线路或在安卓端播放".to_string(),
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
    let known = ["分类", "分类值", "主页url", "分类url", "数组", "搜索url"];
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
        let id: String = id.chars().take(200).collect();
        if name.is_empty() || id.is_empty() || out.iter().any(|c: &CategoryDef| c.id == id) {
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
    if is_blocked_private_host(parsed.host_str().unwrap_or("")) {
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
    if is_blocked_private_host(resp.url().host_str().unwrap_or("")) {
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
        if is_blocked_private_host(parsed.host_str().unwrap_or("")) {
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
        if is_blocked_private_host(resp.url().host_str().unwrap_or("")) {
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
        site.kind = "py".to_string();
        assert!(!site.supported());
    }
}
