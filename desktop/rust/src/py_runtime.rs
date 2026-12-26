//! TVBox Python (`type: 3`, `.py` api / `py_*` / `csp_*` with a `.py`
//! ext) sites on desktop, via the bundled Python host (`pyhost/`:
//! `python/python.exe` embeddable runtime, `host.py`, `lib/` shared
//! spider library, `site-packages/` pinned wheels beside the exe;
//! `IDJ_PYHOST_DIR` / `IDJ_PYTHON` override for development, where a
//! system Python runs the same host).
//!
//! Mirrors the JAR host: one child process per site key (max 4, LRU
//! eviction) speaking one JSON object per line on stdin/stdout — an
//! `init` line (cached script path, sandbox dir, local proxy port,
//! site key/api/ext), then `call` lines for
//! home/homeVideo/category/detail/search/player/action/proxy, and
//! `shutdown`. Calls time out after 90s (process killed) and a dead
//! process is restarted once transparently. The spider protocol itself
//! (base `Spider`, `homeContent` … `playerContent`, `localProxy`) is
//! the shared `idj_runner` Android runs under Chaquopy, so result
//! parsing reuses the same MacCMS mappers as JAR/T4 sites.
//!
//! Scripts are downloaded only when a site is first used and cached
//! under `data_dir/tvbox/py/` (refreshed at most daily, stale cache
//! kept on network failure); the sandbox handed to the host is
//! `data_dir/tvbox/py-sandbox`. Subscription-derived URLs (the script
//! address, the ext parameter) stay inside this module and error
//! messages never echo them.

use crate::jar_runtime::JarProxyReply;
use crate::maccms_tvbox::{
    detail_from_vod, extract_maccms_items, parse_pagecount, t4_categories,
};
use crate::models::{CategoryDef, HomeResult, MacCmsSite, MediaDetail, PageResult};
use crate::plugin_runtime::LogSink;
use crate::script_cache::ScriptCacheGen;
use crate::security::is_blocked_private_host;
use base64::{engine::general_purpose::STANDARD as B64, Engine as _};
use futures_util::StreamExt;
use md5::{Digest as _, Md5};
use parking_lot::Mutex;
use serde_json::{json, Value};
use std::collections::{HashMap, VecDeque};
use std::io::{BufRead, BufReader, Write};
use std::path::{Path, PathBuf};
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::mpsc::{channel, Receiver, RecvTimeoutError};
use std::sync::Arc;
use std::time::{Duration, Instant};
use url::Url;

const SCRIPT_MAX_BYTES: usize = 4 * 1024 * 1024;
const CALL_TIMEOUT: Duration = Duration::from_secs(90);
const MAX_HOST_PROCS: usize = 4;
/// A cached script is refreshed at most daily (JAR cache parity); a
/// failed refresh keeps the cache.
const SCRIPT_FRESH: Duration = Duration::from_secs(24 * 60 * 60);
const MISSING_RUNTIME: &str =
    "桌面端 Python 运行时缺失（pyhost），请使用完整 Windows 包，或设置 IDJ_PYHOST_DIR / IDJ_PYTHON";
const MISSING_SCRIPT: &str = "该 Python 站点缺少脚本地址，请刷新或重新导入配置";

// ------------------------------------------------------------ script spec

/// Where a Python site's script lives and what `init(extend)` receives.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PyScriptSpec {
    pub url: String,
    pub param: String,
}

/// True for a plain `.py` address (http(s), local path, or an endpoint
/// whose query ends in `.py` — the Android `SiteKind.of` shapes).
/// Inline JSON / rule text that merely mentions `.py` is not one.
pub fn is_py_address(raw: &str) -> bool {
    let t = raw.trim();
    if t.is_empty()
        || t.starts_with('{')
        || t.starts_with('[')
        || t.chars().any(char::is_whitespace)
    {
        return false;
    }
    let path = t.split(['?', '#']).next().unwrap_or("").to_ascii_lowercase();
    if path.ends_with(".py") {
        return true;
    }
    // Endpoint form: `https://host/get?file=spider.py`.
    t.split_once('?')
        .is_some_and(|(_, q)| q.trim_end_matches('/').to_ascii_lowercase().ends_with(".py"))
}

/// Script address + init parameter for the three Python site shapes:
/// - api is the `.py` address, ext is the parameter (Android parity);
/// - api is `py_xxx`, ext carries the script address (Android parity);
/// - api is `csp_*` and ext is a `.py` address: on Android a JAR
///   spider would load the script, on desktop it runs directly.
pub fn py_script_spec(site: &MacCmsSite) -> Option<PyScriptSpec> {
    let api = site.api.trim();
    let ext = site.ext.trim();
    if api.starts_with("py_") && !api.contains('/') {
        // Android `PySpider.script`: the whole ext is the address.
        return ext.contains(".py").then(|| PyScriptSpec {
            url: ext.to_string(),
            param: String::new(),
        });
    }
    if is_py_address(api) {
        return Some(PyScriptSpec {
            url: api.to_string(),
            param: site.ext.clone(),
        });
    }
    if api.starts_with("csp_") && is_py_address(ext) {
        return Some(PyScriptSpec {
            url: ext.to_string(),
            param: String::new(),
        });
    }
    None
}

/// Sites the Python runtime should serve, including records imported
/// before `csp_*` + `.py` ext was classified as `py` (stored as `jar`).
pub fn is_py_site(site: &MacCmsSite) -> bool {
    site.kind == "py" || (site.kind == "jar" && py_script_spec(site).is_some())
}

/// `proxy://do=py…` and hard-coded `127.0.0.1:9978` spider addresses →
/// this desktop core's local proxy, with `siteKey` appended when
/// missing so the `/proxy` route can find the owning site's host.
/// (The JAR variant lives in `jar_runtime`; Python spiders use
/// `do=py`, which that rewrite does not tag.)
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
        && (out.contains("do=py") || out.contains("do=csp"))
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

/// Host errors are shown to the user; strip any address a spider (or
/// its exception text) embedded, then cap the length.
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
        "Python 站点调用失败".to_string()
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

// ---------------------------------------------------------------- host proc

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
            .map_err(|_| CallError::Died("Python 宿主进程已退出".to_string()))?;
        let deadline = Instant::now() + CALL_TIMEOUT;
        loop {
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero() {
                let _ = self.child.kill();
                return Err(CallError::Failed(format!(
                    "Python 站点调用超时（{} 秒），已终止宿主进程",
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
                        .unwrap_or("Python 站点调用失败")
                        .to_string();
                    return Err(CallError::Failed(host_error_message(&err)));
                }
                Err(RecvTimeoutError::Timeout) => {
                    let _ = self.child.kill();
                    return Err(CallError::Failed(format!(
                        "Python 站点调用超时（{} 秒），已终止宿主进程",
                        CALL_TIMEOUT.as_secs()
                    )));
                }
                Err(RecvTimeoutError::Disconnected) => {
                    return Err(CallError::Died("Python 宿主进程已退出".to_string()));
                }
            }
        }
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

pub struct PyRuntime {
    data_dir: PathBuf,
    proxy_port: u16,
    log: Option<LogSink>,
    pool: Mutex<ProcPool>,
    cache_gen: ScriptCacheGen,
}

impl PyRuntime {
    pub fn new(data_dir: PathBuf, proxy_port: u16, log: Option<LogSink>) -> Self {
        Self {
            data_dir,
            proxy_port,
            log,
            pool: Mutex::new(ProcPool::default()),
            cache_gen: ScriptCacheGen::new(),
        }
    }

    /// Config refresh / re-import: cached scripts count as stale and
    /// are refetched on next use, so a revised script takes effect
    /// instead of running the old copy for the rest of the day.
    pub fn invalidate_script_cache(&self) {
        self.cache_gen.invalidate();
    }

    fn script_dir(&self) -> PathBuf {
        self.data_dir.join("tvbox").join("py")
    }

    fn sandbox_dir(&self) -> PathBuf {
        self.data_dir.join("tvbox").join("py-sandbox")
    }

    // ------------------------------------------------------------ script file

    async fn ensure_script_file(&self, spec: &PyScriptSpec) -> Result<PathBuf, String> {
        let dir = self.script_dir();
        std::fs::create_dir_all(&dir).map_err(|e| format!("无法创建 Python 脚本缓存目录：{e}"))?;
        std::fs::create_dir_all(self.sandbox_dir())
            .map_err(|e| format!("无法创建 Python 沙盒目录：{e}"))?;
        let id = hex::encode(Md5::digest(spec.url.as_bytes()));
        let cached = dir.join(format!("{id}.py"));
        let fresh = self.cache_gen.file_is_fresh(&cached, SCRIPT_FRESH);
        // A web page cached by an older build (script address that
        // answered HTML) is not a script: refetch instead of serving
        // it for the rest of the freshness window.
        let cached_is_html = std::fs::read(&cached)
            .map(|b| looks_like_html(&b))
            .unwrap_or(false);
        if fresh && cached.is_file() && !cached_is_html {
            return Ok(cached);
        }
        match fetch_script(&spec.url).await {
            Ok(bytes) => {
                let tmp = dir.join(format!("{id}.{}.tmp", std::process::id()));
                std::fs::write(&tmp, &bytes).map_err(|e| format!("无法保存 Python 脚本：{e}"))?;
                if std::fs::rename(&tmp, &cached).is_err() {
                    let _ = std::fs::remove_file(&tmp);
                    if !cached.is_file() {
                        return Err("无法保存 Python 脚本".to_string());
                    }
                }
                Ok(cached)
            }
            // A stale cache beats a hard failure when the network is
            // down — unless the cache is a web page, which can never
            // load as a script.
            Err(e) => {
                if cached.is_file() && !cached_is_html {
                    Ok(cached)
                } else {
                    Err(e)
                }
            }
        }
    }

    // ------------------------------------------------------------ host pool

    fn get_or_spawn(
        &self,
        site: &MacCmsSite,
        spec: &PyScriptSpec,
        script_path: &Path,
    ) -> Result<Arc<Mutex<HostProc>>, String> {
        // Script mtime included: a refreshed script must respawn the
        // host, which loaded the old source at init. Proxy included
        // for the same reason (fixed in the child env at spawn).
        let mtime = script_path
            .metadata()
            .and_then(|m| m.modified())
            .ok()
            .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
            .map(|d| d.as_millis())
            .unwrap_or(0);
        let fingerprint = format!(
            "{}|{}|{}|{}|{}",
            spec.url,
            spec.param,
            site.api,
            mtime,
            format!("{:?}", crate::net_proxy::effective_proxy_pair())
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
        // Spawn outside the pool lock: init runs spider code and must
        // not block other sites' calls.
        let spawned = Arc::new(Mutex::new(self.spawn_host(site, spec, script_path)?));
        let mut evicted: Vec<Arc<Mutex<HostProc>>> = Vec::new();
        let chosen = {
            let mut pool = self.pool.lock();
            let winner = pool
                .procs
                .get(&site.key)
                .filter(|entry| entry.fingerprint == fingerprint)
                .map(|entry| entry.proc.clone());
            match winner {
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

    fn spawn_host(
        &self,
        site: &MacCmsSite,
        spec: &PyScriptSpec,
        script_path: &Path,
    ) -> Result<HostProc, String> {
        let (pythons, host_py) = locate_host()?;
        let sandbox = self.sandbox_dir();
        std::fs::create_dir_all(&sandbox).map_err(|e| format!("无法创建 Python 沙盒目录：{e}"))?;
        let mut last_err = MISSING_RUNTIME.to_string();
        for python in &pythons {
            match self.try_spawn(python, &host_py, site, spec, script_path, &sandbox) {
                Ok(proc) => return Ok(proc),
                Err(SpawnError::NotFound) => continue,
                Err(SpawnError::Failed(e)) => {
                    last_err = e;
                    break;
                }
            }
        }
        Err(last_err)
    }

    fn try_spawn(
        &self,
        python: &Path,
        host_py: &Path,
        site: &MacCmsSite,
        spec: &PyScriptSpec,
        script_path: &Path,
        sandbox: &Path,
    ) -> Result<HostProc, SpawnError> {
        let mut cmd = Command::new(python);
        cmd.arg(host_py)
            .current_dir(sandbox)
            .env("PYTHONUTF8", "1")
            .env("PYTHONDONTWRITEBYTECODE", "1")
            .env("PYTHONNOUSERSITE", "1")
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        // Spider traffic follows the app proxy policy like every other
        // request; requests/urllib read these from the environment.
        // Credentials are stripped (same stance as the JAR host: no
        // safe place for them in a child process).
        for var in ["HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy", "ALL_PROXY", "all_proxy"] {
            cmd.env_remove(var);
        }
        // Per-scheme pair, matching the Rust proxy policy that later
        // fetches playlists/segments: IP-bound play tokens must be
        // issued and redeemed from the same egress.
        let (http_proxy, https_proxy) = crate::net_proxy::effective_proxy_pair();
        if let Some(proxy) = http_proxy {
            let proxy = strip_url_userinfo(&proxy);
            cmd.env("HTTP_PROXY", &proxy).env("http_proxy", &proxy);
        }
        if let Some(proxy) = https_proxy {
            let proxy = strip_url_userinfo(&proxy);
            cmd.env("HTTPS_PROXY", &proxy).env("https_proxy", &proxy);
        }
        cmd.env("NO_PROXY", "127.0.0.1,localhost")
            .env("no_proxy", "127.0.0.1,localhost");
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
        }
        let mut child = cmd.spawn().map_err(|e| {
            if e.kind() == std::io::ErrorKind::NotFound {
                SpawnError::NotFound
            } else {
                SpawnError::Failed(format!("Python 宿主启动失败：{e}"))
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
                            sink("py", "WARN", &msg);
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
        let init = json!({
            "op": "init",
            "script": script_path.to_string_lossy(),
            "sandbox": sandbox.to_string_lossy(),
            "proxyPort": self.proxy_port,
            "siteKey": site.key,
            "api": site.api,
            "ext": spec.param,
            "scriptUrl": spec.url,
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
                .map_err(|_| "Python 宿主进程已退出".to_string())?;
            match proc.lines.recv_timeout(CALL_TIMEOUT) {
                Ok(text) => {
                    let v: Value = serde_json::from_str(text.trim())
                        .map_err(|_| "Python 宿主初始化响应无效".to_string())?;
                    if v.get("ok").and_then(|x| x.as_bool()) == Some(true) {
                        Ok(())
                    } else {
                        let err = v
                            .get("error")
                            .and_then(|x| x.as_str())
                            .unwrap_or("Python 宿主初始化失败");
                        Err(host_error_message(err))
                    }
                }
                Err(RecvTimeoutError::Timeout) => Err(format!(
                    "Python 宿主初始化超时（{} 秒）",
                    CALL_TIMEOUT.as_secs()
                )),
                Err(RecvTimeoutError::Disconnected) => {
                    Err("Python 宿主进程已退出（初始化阶段）".to_string())
                }
            }
        })();
        if let Err(e) = init_result {
            proc.shutdown();
            return Err(SpawnError::Failed(e));
        }
        Ok(proc)
    }

    fn call_blocking(
        &self,
        site: &MacCmsSite,
        spec: &PyScriptSpec,
        script_path: &Path,
        method: &str,
        args: &Value,
    ) -> Result<Value, String> {
        let mut last_died = String::new();
        for attempt in 0..2 {
            let proc = self.get_or_spawn(site, spec, script_path)?;
            let result = proc.lock().call(method, args);
            match result {
                Ok(v) => return Ok(v),
                Err(CallError::Failed(e)) => {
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
            "Python 宿主进程已退出".to_string()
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
        let spec = py_script_spec(site).ok_or_else(|| MISSING_SCRIPT.to_string())?;
        let script_path = self.ensure_script_file(&spec).await?;
        let runtime = self.clone();
        let site = site.clone();
        let method = method.to_string();
        tokio::task::spawn_blocking(move || {
            runtime.call_blocking(&site, &spec, &script_path, &method, &args)
        })
        .await
        .map_err(|e| format!("Python 调用任务失败：{e}"))?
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

    /// `localProxy`: forwards `/proxy?do=py&siteKey=…` to the site's host.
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
                .map_err(|_| "Python 代理返回的数据无效".to_string())?,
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
        let home_raw = self.call_string(site, "home", json!({ "filter": true })).await;
        let video_raw = self.call_string(site, "homeVideo", json!({})).await;
        if let (Err(e), Err(_)) = (&home_raw, &video_raw) {
            return Err(e.clone());
        }
        let home = home_raw.as_deref().map(parse_spider_json).unwrap_or_else(|_| json!({}));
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
        // same as the JAR path; `filter: true` matches Android.
        let text = self
            .call_string(
                site,
                "category",
                json!({ "tid": type_id, "pg": page.to_string(), "filter": true, "extend": {} }),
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
        let text = self
            .call_string(site, "detail", json!({ "ids": [vod_id] }))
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
    /// proxy by the caller exactly like JAR/T4 streams. `parse: 1`
    /// with a non-direct page URL is an explicit error, while local
    /// `/proxy` addresses count as direct.
    pub async fn play(
        self: &Arc<Self>,
        site: &MacCmsSite,
        flag: &str,
        episode_id: &str,
    ) -> Result<(String, HashMap<String, String>), String> {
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
                    l.starts_with("http://")
                        || l.starts_with("https://")
                        || l.starts_with("proxy://")
                })
                .unwrap_or_default(),
            _ => String::new(),
        };
        if raw_url.is_empty() {
            return Err("Python 站点未返回播放地址".to_string());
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
            || crate::jar_runtime::is_local_proxy_url(&url, self.proxy_port);
        if needs_parse && !direct {
            return Err(
                "该线路需要网页嗅探解析，桌面端暂不支持；可换一条线路或在安卓端播放".to_string(),
            );
        }
        Ok((url, headers))
    }
}

enum SpawnError {
    NotFound,
    Failed(String),
}

/// Locates the Python host: `IDJ_PYHOST_DIR` (dev) or `pyhost/` beside
/// the exe (packaged). Returns interpreter candidates in preference
/// order — `IDJ_PYTHON`, the bundled embeddable runtime, then a system
/// Python — plus the `host.py` path. A missing host directory is the
/// explicit missing-runtime error; a host without any interpreter
/// surfaces the same error after spawn attempts fail.
fn locate_host() -> Result<(Vec<PathBuf>, PathBuf), String> {
    let dir = match std::env::var("IDJ_PYHOST_DIR") {
        Ok(v) if !v.trim().is_empty() => PathBuf::from(v.trim()),
        _ => {
            let exe = std::env::current_exe().map_err(|_| MISSING_RUNTIME.to_string())?;
            exe.parent()
                .map(|p| p.join("pyhost"))
                .ok_or_else(|| MISSING_RUNTIME.to_string())?
        }
    };
    let host_py = dir.join("host.py");
    if !host_py.is_file() {
        return Err(MISSING_RUNTIME.to_string());
    }
    let mut pythons: Vec<PathBuf> = Vec::new();
    if let Ok(v) = std::env::var("IDJ_PYTHON") {
        if !v.trim().is_empty() {
            pythons.push(PathBuf::from(v.trim()));
        }
    }
    let bundled_name = if cfg!(windows) { "python.exe" } else { "python" };
    let bundled = dir.join("python").join(bundled_name);
    if bundled.is_file() {
        pythons.push(bundled);
    }
    pythons.push(PathBuf::from("python3"));
    pythons.push(PathBuf::from("python"));
    Ok((pythons, host_py))
}

fn strip_url_userinfo(raw: &str) -> String {
    match Url::parse(raw.trim()) {
        Ok(mut u) => {
            let _ = u.set_username("");
            let _ = u.set_password(None);
            u.to_string()
        }
        Err(_) => raw.trim().to_string(),
    }
}

fn allow_private_tvbox() -> bool {
    std::env::var("IDJ_TVBOX_ALLOW_PRIVATE")
        .is_ok_and(|v| matches!(v.trim(), "1" | "true" | "yes"))
}

// ------------------------------------------------------------ downloading

/// True when a downloaded body is a web page, not Python source
/// (Android `ScriptCache` parity): a repository blob page answers
/// 200 HTML, which must not be cached as the script.
fn looks_like_html(body: &[u8]) -> bool {
    let head = &body[..body.len().min(512)];
    let text = String::from_utf8_lossy(head);
    let t = text.trim_start_matches('\u{feff}').trim_start().to_ascii_lowercase();
    t.starts_with("<!doctype") || t.starts_with("<html")
}

/// Alternate spellings of a script address, tried only after the
/// address as written fails. Mirror prefixes (`https://mirror/
/// https://github.com/…`) break when the file name is non-ASCII:
/// the percent-encoded request is redirected to a mangled
/// `https%3A/…` inner address that 404s, while the single-slash
/// inner scheme (`https:/github.com/…`) is served directly. A
/// GitHub `blob` page is HTML, so its `raw` form (through the same
/// mirror prefix when present, then direct) is tried as well.
fn script_url_variants(url: &str) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    let mut push = |s: String| {
        if s != url && !out.contains(&s) {
            out.push(s);
        }
    };
    // Embedded inner scheme after the outer authority.
    let after_scheme = url.split_once("://").map(|(_, r)| r).unwrap_or("");
    if let Some(pos) = after_scheme.find("://") {
        let head_len = url.len() - after_scheme.len();
        let inner = head_len + pos;
        push(format!("{}/{}", &url[..inner + 1], &url[inner + 3..]));
    }
    // github.com/<owner>/<repo>/blob/<ref>/<path> -> raw form.
    if let Some(pos) = url.find("github.com/") {
        let rest = &url[pos + "github.com/".len()..];
        let mut parts = rest.splitn(4, '/');
        if let (Some(owner), Some(repo), Some("blob"), Some(tail)) =
            (parts.next(), parts.next(), parts.next(), parts.next())
        {
            if !owner.is_empty() && !repo.is_empty() && !tail.is_empty() {
                let raw = format!("raw.githubusercontent.com/{owner}/{repo}/{tail}");
                if pos > 0 {
                    // Keep the mirror prefix, single-slash inner scheme.
                    let prefix = &url[..pos];
                    let prefix = prefix
                        .strip_suffix("https://")
                        .or_else(|| prefix.strip_suffix("http://"))
                        .unwrap_or(prefix);
                    if !prefix.is_empty() {
                        push(format!("{prefix}https:/{raw}"));
                    }
                }
                push(format!("https://{raw}"));
            }
        }
    }
    out
}

async fn fetch_script(url: &str) -> Result<Vec<u8>, String> {
    let lower = url.to_ascii_lowercase();
    if lower.starts_with("http://") || lower.starts_with("https://") {
        let mut last_err = String::new();
        for candidate in std::iter::once(url.to_string()).chain(script_url_variants(url)) {
            match fetch_script_http(&candidate).await {
                Ok(body) if !looks_like_html(&body) => return Ok(body),
                Ok(_) => last_err = "Python 脚本地址返回的是网页，不是脚本".to_string(),
                Err(e) => last_err = e,
            }
        }
        return Err(last_err);
    }
    fetch_script_local(url)
}

async fn fetch_script_http(url: &str) -> Result<Vec<u8>, String> {
    // Url::parse percent-encodes non-ASCII path characters, which
    // script addresses in the wild routinely contain.
    let parsed = Url::parse(url).map_err(|_| "Python 脚本地址无效".to_string())?;
    if !allow_private_tvbox() && is_blocked_private_host(parsed.host_str().unwrap_or("")) {
        return Err("Python 脚本地址为内网地址，已拦截".to_string());
    }
    let client = crate::net_proxy::apply_proxy_policy(
        reqwest::Client::builder()
            .timeout(Duration::from_secs(60))
            .user_agent("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"),
    )
    .build()
    .map_err(|e| e.to_string())?;
    let resp = client
        .get(parsed)
        .send()
        .await
        .map_err(|_| "Python 脚本下载失败：网络请求出错".to_string())?;
    if !allow_private_tvbox() && is_blocked_private_host(resp.url().host_str().unwrap_or("")) {
        return Err("Python 脚本地址为内网地址，已拦截".to_string());
    }
    if !resp.status().is_success() {
        return Err(format!("Python 脚本下载失败：HTTP {}", resp.status().as_u16()));
    }
    let mut body: Vec<u8> = Vec::new();
    let mut stream = resp.bytes_stream();
    while let Some(chunk) = stream.next().await {
        let chunk = chunk.map_err(|_| "Python 脚本下载失败：网络请求出错".to_string())?;
        if body.len() + chunk.len() > SCRIPT_MAX_BYTES {
            return Err(format!(
                "Python 脚本过大（超过 {}MB），已拒绝加载",
                SCRIPT_MAX_BYTES / (1024 * 1024)
            ));
        }
        body.extend_from_slice(&chunk);
    }
    if body.is_empty() {
        return Err("Python 脚本下载失败：返回为空".to_string());
    }
    Ok(body)
}

fn fetch_script_local(url: &str) -> Result<Vec<u8>, String> {
    if url.to_ascii_lowercase().starts_with("clan://") {
        return Err("clan:// 本地 Python 脚本地址桌面端暂不支持，请改用文件路径或 http(s) 地址".to_string());
    }
    // Local file path (plain or file://), as in configs shared for desktop use.
    let path = local_file_path(url);
    let meta = std::fs::metadata(&path).map_err(|_| "Python 本地脚本不存在或无法读取".to_string())?;
    if meta.len() > SCRIPT_MAX_BYTES as u64 {
        return Err(format!(
            "Python 脚本过大（超过 {}MB），已拒绝加载",
            SCRIPT_MAX_BYTES / (1024 * 1024)
        ));
    }
    std::fs::read(&path).map_err(|_| "Python 本地脚本不存在或无法读取".to_string())
}

fn local_file_path(url: &str) -> PathBuf {
    let raw = url.trim();
    let stripped = if raw.get(..7).is_some_and(|p| p.eq_ignore_ascii_case("file://")) {
        &raw[7..]
    } else {
        raw
    };
    // file:///C:/… → C:/…
    let path = if stripped.len() >= 3
        && stripped.starts_with('/')
        && stripped[1..].len() >= 3
        && stripped.as_bytes()[1].is_ascii_alphabetic()
        && stripped.as_bytes()[2] == b':'
    {
        stripped[1..].to_string()
    } else {
        stripped.to_string()
    };
    PathBuf::from(path)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn site(kind: &str, api: &str, ext: &str) -> MacCmsSite {
        MacCmsSite {
            key: "k".to_string(),
            name: "PY站".to_string(),
            api: api.to_string(),
            kind: kind.to_string(),
            ext: ext.to_string(),
            ..Default::default()
        }
    }

    #[test]
    fn script_spec_covers_the_three_shapes() {
        // api is the script, ext is the init parameter.
        let spec = py_script_spec(&site("py", "https://x.example.com/a.py", "token")).unwrap();
        assert_eq!(spec.url, "https://x.example.com/a.py");
        assert_eq!(spec.param, "token");
        // Query-endpoint form.
        assert!(py_script_spec(&site("py", "https://x.example.com/get?f=a.py", "")).is_some());
        // py_xxx carries the script in ext.
        let spec = py_script_spec(&site("py", "py_demo", "https://x.example.com/a.py")).unwrap();
        assert_eq!(spec.url, "https://x.example.com/a.py");
        assert_eq!(spec.param, "");
        assert!(py_script_spec(&site("py", "py_demo", "")).is_none());
        // csp_* with a .py ext runs the script directly, even on a
        // record imported as jar before this classification existed.
        let legacy = site("jar", "csp_Demo", "https://x.example.com/a.py");
        assert!(is_py_site(&legacy));
        assert_eq!(py_script_spec(&legacy).unwrap().param, "");
        // A JAR rule ext that merely mentions .py stays a JAR site.
        let jar = site("jar", "csp_XBPQ", "{\"主页url\":\"https://x.example.com/a.py\"}");
        assert!(!is_py_site(&jar));
        assert!(py_script_spec(&jar).is_none());
    }

    #[test]
    fn local_proxy_rewrite_tags_py_and_csp() {
        assert_eq!(
            rewrite_local_proxy_url("proxy://do=py&url=x", 1234, "k 1"),
            "http://127.0.0.1:1234/proxy?do=py&url=x&siteKey=k%201"
        );
        assert_eq!(
            rewrite_local_proxy_url("http://127.0.0.1:9978/proxy?do=py&siteKey=k", 1234, "k"),
            "http://127.0.0.1:1234/proxy?do=py&siteKey=k"
        );
        assert_eq!(
            rewrite_local_proxy_url("https://cdn.example.com/a.jpg", 1234, "k"),
            "https://cdn.example.com/a.jpg"
        );
    }

    #[test]
    fn host_errors_never_echo_addresses() {
        let msg = host_error_message("ConnectionError: https://secret.example.com/x.py?token=1 failed");
        assert!(!msg.contains("secret.example.com"));
        assert!(!msg.contains("token"));
    }

    /// End-to-end host protocol against a local script file, using a
    /// system Python. Skipped where no interpreter is available.
    #[test]
    fn host_protocol_round_trip() {
        let pyhost = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../pyhost");
        if !pyhost.join("host.py").is_file() {
            return;
        }
        let dir = std::env::temp_dir().join(format!("idj-py-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let script = dir.join("spider.py");
        std::fs::write(
            &script,
            r#"
import sys
sys.path.append('..')
from base.spider import Spider as BaseSpider

class Spider(BaseSpider):
    def init(self, extend=""):
        self.ext = extend
    def homeContent(self, filter):
        return {"class": [{"type_id": "1", "type_name": "电影"}],
                "list": [{"vod_id": "a1", "vod_name": "片"}]}
    def categoryContent(self, tid, pg, filter, extend):
        return {"list": [{"vod_id": tid, "vod_name": "分类"}], "pagecount": 2}
    def detailContent(self, ids):
        return {"list": [{"vod_id": ids[0], "vod_name": "片",
                          "vod_play_from": "线路1", "vod_play_url": "第1集$ep1"}]}
    def searchContent(self, key, quick, pg='1'):
        return {"list": [{"vod_id": "s1", "vod_name": key}]}
    def playerContent(self, flag, id, vipFlags):
        return {"parse": 0, "url": "https://cdn.example.com/v.m3u8",
                "header": {"User-Agent": "UA"}}
    def localProxy(self, param):
        return [200, "text/plain", "ok:" + param.get("x", "")]
"#,
        )
        .unwrap();
        std::env::set_var("IDJ_PYHOST_DIR", &pyhost);
        let runtime = Arc::new(PyRuntime::new(dir.clone(), 12345, None));
        let site = site("py", &script.to_string_lossy(), "param");
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        let result = rt.block_on(async {
            let home = runtime.home(&site).await?;
            assert_eq!(home.categories.len(), 2);
            assert_eq!(home.items.len(), 1);
            let page = runtime.category(&site, "1", 1).await?;
            assert_eq!(page.items.len(), 1);
            assert!(page.has_more);
            let detail = runtime.detail(&site, "a1").await?;
            assert_eq!(detail.lines[0].episodes[0].id, "ep1");
            let found = runtime.search(&site, "测试", 1).await?;
            assert_eq!(found.items[0].title, "测试");
            let (url, headers) = runtime.play(&site, "线路1", "ep1").await?;
            assert!(url.ends_with(".m3u8"));
            assert_eq!(headers.get("User-Agent").map(|s| s.as_str()), Some("UA"));
            let mut params = HashMap::new();
            params.insert("x".to_string(), "hi".to_string());
            let reply = runtime.proxy(&site, params).await?;
            assert_eq!(reply.code, 200);
            assert_eq!(String::from_utf8_lossy(&reply.body), "ok:hi");
            Ok::<(), String>(())
        });
        std::env::remove_var("IDJ_PYHOST_DIR");
        match result {
            Ok(()) => {}
            // No system Python on this machine: the missing-runtime
            // error is the contract, not a test failure.
            Err(e) if e.contains("Python 运行时缺失") || e.contains("宿主进程已退出") => {
                eprintln!("skipping host round trip: {e}");
            }
            Err(e) => panic!("host round trip failed: {e}"),
        }
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn script_url_variants_repair_mirror_and_blob_addresses() {
        // Mirror prefix + non-ASCII file name: single-slash inner
        // scheme first, then the raw form through the same mirror,
        // then raw direct.
        let v = script_url_variants(
            "https://mirror.example/https://github.com/o/r/blob/main/py/中文.py",
        );
        assert_eq!(
            v,
            vec![
                "https://mirror.example/https:/github.com/o/r/blob/main/py/中文.py",
                "https://mirror.example/https:/raw.githubusercontent.com/o/r/main/py/中文.py",
                "https://raw.githubusercontent.com/o/r/main/py/中文.py",
            ]
        );
        // Direct blob page: only the raw form.
        assert_eq!(
            script_url_variants("https://github.com/o/r/blob/main/a.py"),
            vec!["https://raw.githubusercontent.com/o/r/main/a.py"]
        );
        // Plain script address: nothing to repair.
        assert!(script_url_variants("https://cdn.example.com/a.py").is_empty());
    }

    #[test]
    fn html_bodies_are_not_scripts() {
        assert!(looks_like_html(b"<!DOCTYPE html><html></html>"));
        assert!(looks_like_html(b"  <HTML lang=\"en\">"));
        assert!(!looks_like_html(b"# coding: utf-8\nfrom base.spider import Spider\n"));
        assert!(!looks_like_html(b""));
    }
}
