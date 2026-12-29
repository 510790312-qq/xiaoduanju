use crate::jar_runtime::{DetailHint, JarProxyReply, JarRuntime};
use crate::library::{read_file_bytes, LibraryStore};
use crate::maccms_tvbox::{
    clear_tvbox_content_caches, cms_site_key, extract_tvbox_depot_urls, normalize_maccms_api,
    parse_live_channels, parse_tvbox_json_with_base, probe_stream_latency,
};
use crate::models::{
    CoreLogEntry, FavoriteMedia, LivePlaylistSource, MacCmsSite, MusicPluginConfig, MusicTrack,
    NasMusicConfig, NovelShelfEntry, PluginType, RpcResponse, TvboxConfigRecord, WatchProgress,
    WebDavConfig, APP_VERSION,
    PLUGIN_COMPAT_VERSION,
};
use crate::music_runtime::nas_fetch_tracks;
use crate::plugin_runtime::{clear_plugin_cookies, LogSink};
use crate::js_runtime::{is_js_site, JsRuntime};
use crate::py_runtime::{is_py_site, PyRuntime};
use crate::proxy::{JarProxyHandler, ProxyServer};
use crate::security::is_blocked_private_host;
use crate::settings_patch::apply_settings_patch;
use crate::sync::base::delete_base;
use crate::sync::flow::{run_webdav_pull, run_webdav_push, run_webdav_sync, run_webdav_test};
use crate::sync::music::canonical_track_key;
use crate::telegram::mtproto::TgMtprotoManager;
use crate::updater::{
    download_and_launch_windows_installer, fetch_newer_release, fetch_release_list,
    is_installed_windows_build, normalize_mirror_prefix, should_auto_check, UpdateCheckOutcome,
    AUTO_CHECK_INTERVAL_MS,
};
use parking_lot::RwLock;
use serde_json::{json, Value};
use std::collections::VecDeque;
use std::path::PathBuf;
use std::sync::Arc;
use url::Url;

mod accounts;
mod helpers;
mod media;
mod music;
mod plugins;
mod resources;
mod telegram;

use self::helpers::str_vec;

pub struct CoreEngine {
    pub rt: tokio::runtime::Runtime,
    pub store: Arc<RwLock<LibraryStore>>,
    pub plugins_dir: PathBuf,
    pub proxy: ProxyServer,
    pub logs: Arc<RwLock<VecDeque<CoreLogEntry>>>,
    pub tg: Arc<TgMtprotoManager>,
    /// TVBox JAR sites via the bundled Java host (lazy: no process or
    /// download until a JAR site is actually used).
    pub jar: Arc<JarRuntime>,
    /// TVBox Python sites via the bundled Python host (lazy, same as JAR).
    pub py: Arc<PyRuntime>,
    /// TVBox JS/drpy sites via the embedded QuickJS runtime (lazy, same as JAR).
    pub js: Arc<JsRuntime>,
    pub rss: crate::rss::RssStore,
    pub tools: crate::tool::ToolStore,
}

/// Bridges the proxy server's `/proxy?do=csp|py|js` route to the JAR /
/// Python / JS runtimes, resolving the site (and the adult gate) from
/// the store per request.
struct JarProxyBridge {
    store: Arc<RwLock<LibraryStore>>,
    jar: Arc<JarRuntime>,
    py: Arc<PyRuntime>,
    js: Arc<JsRuntime>,
}

impl JarProxyHandler for JarProxyBridge {
    fn proxy(
        &self,
        site_key: String,
        params: std::collections::HashMap<String, String>,
    ) -> std::pin::Pin<
        Box<dyn std::future::Future<Output = Result<JarProxyReply, String>> + Send>,
    > {
        let store = self.store.clone();
        let jar = self.jar.clone();
        let py = self.py.clone();
        let js = self.js.clone();
        Box::pin(async move {
            let (site, show_adult) = {
                let s = store.read();
                (
                    s.state
                        .maccms_sites
                        .iter()
                        .find(|x| x.key == site_key)
                        .cloned(),
                    s.state.settings.show_adult,
                )
            };
            let site = site.ok_or_else(|| "没有找到该站点".to_string())?;
            if site.adult && !show_adult {
                return Err("成人站点已隐藏".to_string());
            }
            if is_py_site(&site) {
                return py.proxy(&site, params).await;
            }
            if is_js_site(&site) {
                return js.proxy(&site, params).await;
            }
            if site.kind != "jar" {
                return Err("该站点不是 JAR/Python/JS 站点".to_string());
            }
            if site.jar.trim().is_empty() {
                return Err("该站点缺少 JAR 地址，请刷新或重新导入配置".to_string());
            }
            jar.proxy(&site, params).await
        })
    }
}

impl CoreEngine {
    pub fn init(data_dir: PathBuf) -> Result<Self, String> {
        let rt = tokio::runtime::Builder::new_multi_thread()
            .enable_all()
            .worker_threads(6)
            .build()
            .map_err(|e| format!("Tokio 启动失败：{}", e))?;
        let store = LibraryStore::open(data_dir)?;
        let _ = crate::net_proxy::set_global_proxy(
            &store.state.settings.proxy_mode,
            &store.state.settings.proxy_url,
            true,
        );
        let plugins_dir = store.plugins_dir.clone();
        let logs = Arc::new(RwLock::new(VecDeque::with_capacity(400)));
        let proxy_log_sink: LogSink = {
            let logs_c = logs.clone();
            Arc::new(move |scope: &str, level: &str, msg: &str| {
                let mut q = logs_c.write();
                if q.len() >= 400 {
                    q.pop_front();
                }
                q.push_back(CoreLogEntry {
                    ts_ms: chrono::Utc::now().timestamp_millis(),
                    scope: scope.to_string(),
                    level: level.to_string(),
                    message: msg.to_string(),
                });
            })
        };
        let proxy = rt.block_on(ProxyServer::start_with_logs(Some(proxy_log_sink.clone())))?;
        proxy.set_hls_ad_filter(store.state.settings.hls_ad_filter);
        let tg = TgMtprotoManager::new(store.data_dir.clone(), proxy.port, Some(proxy_log_sink.clone()));
        let rss = crate::rss::RssStore::open(&store.data_dir)?;
        let tools = crate::tool::ToolStore::open(&store.data_dir)?;
        proxy.set_tg_handler(tg.clone());
        tg.maybe_auto_restore(&rt);
        let jar = Arc::new(JarRuntime::new(
            store.data_dir.clone(),
            proxy.port,
            Some(proxy_log_sink.clone()),
        ));
        let py = Arc::new(PyRuntime::new(
            store.data_dir.clone(),
            proxy.port,
            Some(proxy_log_sink.clone()),
        ));
        let js = Arc::new(JsRuntime::new(
            store.data_dir.clone(),
            proxy.port,
            Some(proxy_log_sink),
            rt.handle().clone(),
        ));
        let store = Arc::new(RwLock::new(store));
        proxy.set_jar_handler(Arc::new(JarProxyBridge {
            store: store.clone(),
            jar: jar.clone(),
            py: py.clone(),
            js: js.clone(),
        }));
        let engine = Self {
            rt,
            store,
            plugins_dir,
            proxy,
            logs,
            tg,
            jar,
            py,
            js,
            rss,
            tools,
        };
        engine.push_log(
            "core",
            "OK",
            &format!(
                "iDuanJu Desktop Core v{} 启动完成，本地流媒体/图片代理监听 127.0.0.1:{}",
                APP_VERSION, engine.proxy.port
            ),
        );
        Ok(engine)
    }

    pub fn push_log(&self, scope: &str, level: &str, msg: &str) {
        let mut q = self.logs.write();
        if q.len() >= 400 {
            q.pop_front();
        }
        q.push_back(CoreLogEntry {
            ts_ms: chrono::Utc::now().timestamp_millis(),
            scope: scope.to_string(),
            level: level.to_string(),
            message: msg.to_string(),
        });
    }

    pub(crate) fn log_sink(&self) -> LogSink {
        let logs = self.logs.clone();
        Arc::new(move |scope: &str, level: &str, msg: &str| {
            let mut q = logs.write();
            if q.len() >= 400 {
                q.pop_front();
            }
            q.push_back(CoreLogEntry {
                ts_ms: chrono::Utc::now().timestamp_millis(),
                scope: scope.to_string(),
                level: level.to_string(),
                message: msg.to_string(),
            });
        })
    }

    pub fn invoke(&self, method: &str, params: Value) -> RpcResponse {
        match self.rt.block_on(self.dispatch(method, params)) {
            Ok(v) => RpcResponse::success(v),
            Err((code, msg)) => {
                self.push_log("rpc", "ERR", &format!("{} -> [{}] {}", method, code, msg));
                RpcResponse::fail(code, msg)
            }
        }
    }

    async fn dispatch(&self, method: &str, p: Value) -> Result<Value, (String, String)> {
        let str_p =
            |k: &str| -> String { p.get(k).and_then(|v| v.as_str()).unwrap_or("").trim().to_string() };

        match method {
            "core.status" => {
                let s = self.store.read();
                let idj_music = s
                    .state
                    .plugins
                    .iter()
                    .filter(|x| x.manifest.kind == PluginType::Music)
                    .count();
                Ok(json!({
                    "appVersion": APP_VERSION,
                    "pluginCompatVersion": PLUGIN_COMPAT_VERSION,
                    "proxyPort": self.proxy.port,
                    "pluginCount": s.state.plugins.len(),
                    "musicPluginCount": s.state.music_plugins.len() + idj_music,
                    "maccmsCount": s.state.maccms_sites.len(),
                    "liveSourceCount": s.state.live_sources.len(),
                    "proxyStatus": crate::net_proxy::proxy_status_json(),
                    "settings": s.state.settings
                }))
            }
            "rss.reload" => {
                self.rss.reload().map_err(|e| ("E_INTERNAL".into(), e))?;
                Ok(json!(true))
            }
            "rss.list" => Ok(self.rss.list(&p)),
            "rss.add" => {
                let groups = str_vec(p.get("groups"));
                self.rss_add(&str_p("url"), &str_p("name"), groups).await
            }
            "rss.plugin_add" => self.rss_plugin_add(&str_p("pluginId")).await,
            "rss.refresh" => self.rss_refresh(&str_p("feedId")).await,
            "rss.open" => self.rss_open(&str_p("id")).await,
            "rss.remove" => Ok(
                json!({"removed": self.rss.remove_feed(&str_p("id")).map_err(|e| ("E_INTERNAL".into(), e))?}),
            ),
            "rss.state" => Ok(json!(self
                .rss
                .set_state(
                    &str_p("id"),
                    &str_p("field"),
                    p.get("value").and_then(|v| v.as_bool()).unwrap_or(false)
                )
                .map_err(|e| ("E_INTERNAL".into(), e))?)),
            "rss.mark_read" => {
                Ok(json!({"count": self.rss.mark_read(&p).map_err(|e| ("E_INTERNAL".into(), e))?}))
            }
            "tool.state" => Ok(self.tools.snapshot()),
            "tool.catalog" => self.tool_catalog(&str_p("pluginId")).await,
            "tool.execute" => {
                let values = p
                    .get("values")
                    .and_then(|v| v.as_object())
                    .cloned()
                    .unwrap_or_default();
                self.tool_execute(&str_p("pluginId"), &str_p("toolId"), values)
                    .await
            }
            "tool.favorite" => self
                .tools
                .favorite(
                    &str_p("key"),
                    p.get("enabled").and_then(|v| v.as_bool()).unwrap_or(false),
                )
                .map_err(|e| ("E_INTERNAL".into(), e)),
            "tool.open" => self
                .tools
                .record_open(&str_p("key"))
                .map_err(|e| ("E_INTERNAL".into(), e)),
            "tool.clear" => self
                .tools
                .clear(
                    p.get("history").and_then(|v| v.as_bool()).unwrap_or(false),
                    p.get("recent").and_then(|v| v.as_bool()).unwrap_or(false),
                )
                .map_err(|e| ("E_INTERNAL".into(), e)),
            "logs.list" => {
                let scope = str_p("scope");
                let list: Vec<CoreLogEntry> = self
                    .logs
                    .read()
                    .iter()
                    .filter(|e| scope.is_empty() || e.scope == scope)
                    .cloned()
                    .collect();
                Ok(json!(list))
            }
            "logs.clear" => {
                self.logs.write().clear();
                Ok(json!(true))
            }
            "proxy.prefetch" => {
                let target = str_p("url");
                if !target.is_empty() {
                    let proxy = self.proxy.clone();
                    tokio::spawn(async move {
                        proxy.prefetch_stream(&target).await;
                    });
                }
                Ok(json!(true))
            }
            "proxy.prefetch_images" => {
                let urls: Vec<String> = p
                    .get("urls")
                    .and_then(|v| v.as_array())
                    .map(|arr| {
                        arr.iter()
                            .filter_map(|v| v.as_str().map(|s| s.to_string()))
                            .collect()
                    })
                    .unwrap_or_default();
                let queued = self.proxy.prefetch_images(urls);
                Ok(json!({ "queued": queued }))
            }
            "proxy.clear_cache" => {
                self.proxy.clear_prefetch_caches();
                Ok(json!(true))
            }
            "proxy.clear_image_cache" => {
                let (removed_items, removed_bytes) = self.proxy.clear_image_cache();
                self.proxy.clear_prefetch_caches();
                self.push_log(
                    "proxy",
                    "OK",
                    &format!(
                        "已清空图片与代理缓存（{} 张 / {} KB）",
                        removed_items,
                        removed_bytes / 1024
                    ),
                );
                Ok(json!({
                    "removedItems": removed_items,
                    "removedBytes": removed_bytes,
                }))
            }
            "proxy.last_error" => {
                let target = str_p("url");
                let err = if target.is_empty() {
                    self.proxy.last_error_for_stream(&str_p("token"))
                } else {
                    self.proxy.last_error_for_stream(&target)
                };
                Ok(json!({ "error": err }))
            }
            "proxy.wrap_stream" => {
                let raw_url = str_p("url");
                if raw_url.is_empty()
                    || (!raw_url.starts_with("http://") && !raw_url.starts_with("https://"))
                    || raw_url.starts_with("http://127.0.0.1:")
                    || raw_url.starts_with("http://localhost:")
                {
                    return Ok(json!({ "url": raw_url }));
                }
                if !crate::security::is_safe_playback_url(&raw_url, true) {
                    return Err(("E_PERMISSION".into(), "流地址不是安全的公网地址".into()));
                }
                let mut headers = std::collections::HashMap::new();
                if let Some(obj) = p.get("headers").and_then(|v| v.as_object()) {
                    for (k, v) in obj {
                        if let Some(vs) = v.as_str() {
                            headers.insert(k.clone(), vs.to_string());
                        }
                    }
                }
                let fmt = str_p("format");
                let proxied = self.proxy.register_stream(crate::proxy::ProxyTicket {
                    url: raw_url,
                    headers,
                    format: if fmt.is_empty() { "hls".into() } else { fmt },
                    ..Default::default()
                });
                Ok(json!({ "url": proxied }))
            }
            "app.proxy_status" => Ok(crate::net_proxy::proxy_status_json()),
            "app.set_proxy" => {
                let raw_mode = p.get("mode").and_then(|v| v.as_str()).unwrap_or("system");
                let raw_url = p.get("url").and_then(|v| v.as_str()).unwrap_or("");
                let allow_empty = !raw_mode.trim().eq_ignore_ascii_case("manual");
                let cfg = crate::net_proxy::set_global_proxy(raw_mode, raw_url, allow_empty)
                    .map_err(|e| ("E_PARSE".into(), e))?;
                if let Err(e) = self.proxy.reload_client() {
                    return Err(("E_INTERNAL".into(), format!("重载本地流媒体代理失败：{}", e)));
                }
                let settings_snapshot = {
                    let mut s = self.store.write();
                    s.state.settings.proxy_mode = cfg.mode.clone();
                    s.state.settings.proxy_url = cfg.url.clone();
                    s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                    s.state.settings.clone()
                };
                self.push_log(
                    "proxy",
                    "OK",
                    &format!(
                        "网络代理策略已切换为 mode={} url={}",
                        cfg.mode,
                        if cfg.url.is_empty() { "<empty>" } else { &cfg.url }
                    ),
                );
                Ok(json!({
                    "mode": cfg.mode,
                    "url": cfg.url,
                    "status": crate::net_proxy::proxy_status_json(),
                    "settings": settings_snapshot,
                }))
            }
            "app.test_proxy" => {
                let (saved_mode, saved_url) = {
                    let s = self.store.read();
                    (
                        s.state.settings.proxy_mode.clone(),
                        s.state.settings.proxy_url.clone(),
                    )
                };
                let mode = p.get("mode").and_then(|v| v.as_str()).unwrap_or(&saved_mode);
                let url = p.get("url").and_then(|v| v.as_str()).unwrap_or(&saved_url);
                let target = p.get("target").and_then(|v| v.as_str());
                crate::net_proxy::test_proxy_connectivity(mode, url, target)
                    .await
                    .map_err(|e| ("E_NETWORK".into(), e))
            }
            "app.check_update" => {
                let manual = p.get("manual").and_then(|v| v.as_bool()).unwrap_or(false);
                let platform = {
                    let raw = str_p("platform");
                    if raw.is_empty() {
                        std::env::consts::OS.to_string()
                    } else {
                        raw
                    }
                };
                let (auto_enabled, last_ms, ignored_tag, mirror) = {
                    let s = self.store.read();
                    (
                        s.state.settings.auto_check_update,
                        s.state.settings.last_update_check_ms,
                        s.state.settings.ignored_update_tag.clone(),
                        s.state.settings.update_mirror_prefix.clone(),
                    )
                };
                let now_ms = chrono::Utc::now().timestamp_millis();
                if !manual {
                    if !auto_enabled {
                        return Ok(json!(UpdateCheckOutcome {
                            current_version: APP_VERSION.to_string(),
                            has_update: false,
                            skipped: true,
                            reason: Some("disabled".to_string()),
                            release: None,
                        }));
                    }
                    if !platform.eq_ignore_ascii_case("windows") {
                        return Ok(json!(UpdateCheckOutcome {
                            current_version: APP_VERSION.to_string(),
                            has_update: false,
                            skipped: true,
                            reason: Some("unsupported_platform".to_string()),
                            release: None,
                        }));
                    }
                    if !should_auto_check(true, last_ms, now_ms, AUTO_CHECK_INTERVAL_MS) {
                        return Ok(json!(UpdateCheckOutcome {
                            current_version: APP_VERSION.to_string(),
                            has_update: false,
                            skipped: true,
                            reason: Some("throttled".to_string()),
                            release: None,
                        }));
                    }
                }
                match fetch_newer_release(APP_VERSION, &platform, &mirror).await {
                    Ok(maybe_release) => {
                        {
                            let mut s = self.store.write();
                            s.state.settings.last_update_check_ms = now_ms;
                            let _ = s.save();
                        }
                        if let Some(rel) = maybe_release {
                            if !manual && !ignored_tag.is_empty() && rel.tag == ignored_tag {
                                return Ok(json!(UpdateCheckOutcome {
                                    current_version: APP_VERSION.to_string(),
                                    has_update: false,
                                    skipped: true,
                                    reason: Some("ignored".to_string()),
                                    release: None,
                                }));
                            }
                            return Ok(json!(UpdateCheckOutcome {
                                current_version: APP_VERSION.to_string(),
                                has_update: true,
                                skipped: false,
                                reason: None,
                                release: Some(rel),
                            }));
                        }
                        Ok(json!(UpdateCheckOutcome {
                            current_version: APP_VERSION.to_string(),
                            has_update: false,
                            skipped: false,
                            reason: None,
                            release: None,
                        }))
                    }
                    Err(msg) => Err(("E_UPDATE".to_string(), msg)),
                }
            }
            "app.ignore_update" => {
                let tag = str_p("tag");
                let mut s = self.store.write();
                s.state.settings.ignored_update_tag = tag;
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                Ok(json!(s.state.settings))
            }
            "app.set_update_mirror" => {
                let raw = p.get("mirror").and_then(|v| v.as_str()).unwrap_or("");
                let norm = normalize_mirror_prefix(raw).map_err(|e| ("E_PARSE".into(), e))?;
                let mut s = self.store.write();
                s.state.settings.update_mirror_prefix = norm.clone();
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                Ok(json!({ "mirror": norm, "settings": s.state.settings }))
            }
            "app.list_releases" => {
                let platform = {
                    let raw = str_p("platform");
                    if raw.is_empty() {
                        std::env::consts::OS.to_string()
                    } else {
                        raw
                    }
                };
                let mirror = self.store.read().state.settings.update_mirror_prefix.clone();
                let releases = fetch_release_list(&platform, &mirror)
                    .await
                    .map_err(|e| ("E_NETWORK".into(), e))?;
                Ok(json!({
                    "currentVersion": APP_VERSION,
                    "platform": platform,
                    "isInstalledWindows": is_installed_windows_build(),
                    "releases": releases,
                }))
            }
            "app.install_windows_release" => {
                let asset_url = str_p("assetUrl");
                let asset_name = str_p("assetName");
                let sha256 = p.get("sha256").and_then(|v| v.as_str()).map(|s| s.to_string());
                let mirror = self.store.read().state.settings.update_mirror_prefix.clone();
                let path = download_and_launch_windows_installer(
                    &asset_url,
                    &asset_name,
                    sha256.as_deref(),
                    &mirror,
                )
                .await
                .map_err(|e| ("E_UPDATE".into(), e))?;
                Ok(json!({
                    "launched": true,
                    "installerPath": path,
                }))
            }

            // -------- Settings & Library --------
            "settings.get" => Ok(json!(self.store.read().state.settings)),
            "settings.update" => {
                // 按字段更新：只覆盖传来的键，避免同步期间被界面手里的旧整份设置覆盖
                let mut next = {
                    let s = self.store.read();
                    apply_settings_patch(&s.state.settings, &p).map_err(|e| ("E_PARSE".into(), e))?
                };
                let proxy_touched = p.get("proxyMode").is_some() || p.get("proxyUrl").is_some();
                if proxy_touched {
                    let cfg = crate::net_proxy::set_global_proxy(
                        &next.proxy_mode,
                        &next.proxy_url,
                        !next.proxy_mode.trim().eq_ignore_ascii_case("manual"),
                    )
                    .map_err(|e| ("E_PARSE".into(), e))?;
                    next.proxy_mode = cfg.mode;
                    next.proxy_url = cfg.url;
                    let _ = self.proxy.reload_client();
                }
                if p.get("hlsAdFilter").is_some() {
                    self.proxy.set_hls_ad_filter(next.hls_ad_filter);
                }
                let mut s = self.store.write();
                let webdav_cleared = s.state.settings.webdav.is_some() && next.webdav.is_none();
                s.state.settings = next.clone();
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                if webdav_cleared {
                    delete_base(&s.data_dir).map_err(|e| ("E_IO".into(), e))?;
                }
                Ok(json!(next))
            }
            "library.snapshot" => {
                let s = self.store.read();
                let history = self.decorate_history_covers(&s.state.plugins, &s.state.history);
                let favorites = self.decorate_favorite_covers(&s.state.plugins, &s.state.favorites);
                Ok(json!({
                    "plugins": s.state.plugins,
                    "subscriptions": s.state.subscriptions,
                    "musicPlugins": s.state.music_plugins,
                    "maccmsSites": s.state.maccms_sites.iter().map(vod_site_json).collect::<Vec<_>>(),
                    "liveSources": s.state.live_sources,
                    "tvboxConfigs": s.state.tvbox_configs.iter().map(tvbox_config_json).collect::<Vec<_>>(),
                    "history": history,
                    "favorites": favorites,
                    "musicFavorites": s.state.music_favorites,
                    "musicLocalPlaylists": s.state.music_local_playlists,
                    "accountProfiles": s.state.account_profiles,
                    "proxyStatus": crate::net_proxy::proxy_status_json(),
                    "settings": s.state.settings,
                    "tgChannels": s.state.tg_channels,
                    "tgRules": s.state.tg_rules,
                    "tgFilterMode": s.state.tg_filter_mode,
                    "tgHeuristics": s.state.tg_heuristics,
                    "tgBaseUrl": s.state.tg_base_url,
                    "tgAuth": self.tg.status(),
                }))
            }
            "history.upsert" => {
                let mut item: WatchProgress =
                    serde_json::from_value(p).map_err(|e| ("E_PARSE".into(), e.to_string()))?;
                let mut s = self.store.write();
                if item.cover.starts_with("http://127.0.0.1:") {
                    item.cover = self
                        .proxy
                        .original_url_for_proxied(&item.cover)
                        .or_else(|| {
                            s.state
                                .history
                                .iter()
                                .find(|h| h.sid == item.sid)
                                .map(|h| h.cover.clone())
                                .filter(|c| !c.starts_with("http://127.0.0.1:"))
                        })
                        .unwrap_or_default();
                }
                s.state.history.retain(|h| h.sid != item.sid);
                s.state.history.insert(0, item);
                s.state.history.truncate(200);
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                Ok(json!(
                    self.decorate_history_covers(&s.state.plugins, &s.state.history)
                ))
            }
            "history.remove" => {
                let sid = str_p("sid");
                let mut s = self.store.write();
                s.state.history.retain(|h| h.sid != sid);
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                Ok(json!(
                    self.decorate_history_covers(&s.state.plugins, &s.state.history)
                ))
            }
            "history.clear" => {
                let mut s = self.store.write();
                s.state.history.clear();
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                Ok(json!(true))
            }
            "favorite.toggle" => {
                let mut item: FavoriteMedia =
                    serde_json::from_value(p).map_err(|e| ("E_PARSE".into(), e.to_string()))?;
                let mut s = self.store.write();
                if item.cover.starts_with("http://127.0.0.1:") {
                    item.cover = self
                        .proxy
                        .original_url_for_proxied(&item.cover)
                        .or_else(|| {
                            s.state
                                .favorites
                                .iter()
                                .find(|f| f.sid == item.sid)
                                .map(|f| f.cover.clone())
                                .filter(|c| !c.starts_with("http://127.0.0.1:"))
                        })
                        .unwrap_or_default();
                }
                let existed = s.state.favorites.iter().any(|f| f.sid == item.sid);
                if existed {
                    s.state.favorites.retain(|f| f.sid != item.sid);
                } else {
                    s.state.favorites.insert(0, item);
                }
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                let decorated = self.decorate_favorite_covers(&s.state.plugins, &s.state.favorites);
                Ok(json!({ "favorited": !existed, "favorites": decorated }))
            }
            "favorite.remove" => {
                let sid = str_p("sid");
                let mut s = self.store.write();
                s.state.favorites.retain(|f| f.sid != sid);
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                Ok(json!(
                    self.decorate_favorite_covers(&s.state.plugins, &s.state.favorites)
                ))
            }

            // -------- idj1 Plugins Install / Manage / Run --------
            "plugin.install_text" => {
                let text = str_p("text");
                let origin = p.get("originUrl").and_then(|v| v.as_str()).map(|s| s.to_string());
                self.install_local_plugin_text(&text, origin).await
            }
            "plugin.install_file" => {
                let path = PathBuf::from(str_p("path"));
                let text = std::fs::read_to_string(&path)
                    .map_err(|e| ("E_IO".into(), format!("读取插件文件失败：{}", e)))?;
                self.install_local_plugin_text(&text, Some(path.to_string_lossy().into_owned()))
                    .await
            }
            "plugin.install_url" => {
                let url_str = str_p("url");
                // Subscriptions never auto-install by default; the user checks
                // entries inside the subscription. Single-plugin URLs still
                // install (explicit intent) regardless of this flag.
                let auto_install = p.get("autoInstall").and_then(|v| v.as_bool()).unwrap_or(false);
                self.install_from_url(&url_str, auto_install).await
            }
            "plugin.install_subscription_plugins" => {
                let url_str = str_p("url");
                let plugin_ids = str_vec(p.get("pluginIds"));
                let cms_apis = str_vec(p.get("cmsApis"));
                self.install_subscription_selection(&url_str, &plugin_ids, &cms_apis)
                    .await
            }
            "plugin.refresh_subscriptions" => {
                let single = str_p("url");
                let install_all = p.get("installAll").and_then(|v| v.as_bool()).unwrap_or(false);
                self.refresh_subscriptions_concurrent(
                    if single.is_empty() {
                        None
                    } else {
                        Some(single.as_str())
                    },
                    install_all,
                )
                .await
            }
            "plugin.install_subscription_entry" => {
                let url_str = str_p("url");
                if url_str.is_empty() {
                    return Err(("E_PARSE".into(), "插件下载地址不能为空".into()));
                }
                self.install_single_plugin_url(&url_str).await
            }
            "plugin.install_subscription_all" => {
                let url_str = str_p("url");
                if url_str.is_empty() {
                    return Err(("E_PARSE".into(), "订阅地址不能为空".into()));
                }
                self.refresh_subscriptions_concurrent(Some(url_str.as_str()), true)
                    .await
            }
            "plugin.remove_failed_subscriptions" => {
                let mut s = self.store.write();
                let before = s.state.subscriptions.len();
                s.state.subscriptions.retain(|x| x.last_error.is_none());
                let removed = before.saturating_sub(s.state.subscriptions.len());
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                Ok(json!({
                    "removedCount": removed,
                    "subscriptions": s.state.subscriptions,
                }))
            }
            "plugin.check_updates" => self.check_plugin_updates().await,
            "plugin.reload_runtime" => {
                self.proxy.clear_prefetch_caches();
                let _ = self.proxy.reload_client();
                let plugin_count = {
                    let mut s = self.store.write();
                    for pl in &mut s.state.plugins {
                        pl.last_error = None;
                    }
                    let _ = s.save();
                    s.state.plugins.len()
                };
                self.push_log(
                    "core",
                    "OK",
                    &format!("插件运行时与本地代理客户端已重载（共 {} 个插件）", plugin_count),
                );
                Ok(json!({ "ok": true, "pluginCount": plugin_count }))
            }
            "plugin.remove_subscription" => {
                let url_str = str_p("url");
                let mut s = self.store.write();
                s.state.subscriptions.retain(|x| x.url != url_str);
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                Ok(json!(s.state.subscriptions))
            }
            "plugin.toggle" => {
                let id = str_p("id");
                let enabled = p.get("enabled").and_then(|v| v.as_bool()).unwrap_or(true);
                let mut s = self.store.write();
                let updated = if let Some(pl) = s.state.plugins.iter_mut().find(|x| x.id == id) {
                    pl.enabled = enabled;
                    Some(pl.clone())
                } else {
                    None
                };
                if let Some(pl) = updated {
                    s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                    Ok(json!(pl))
                } else {
                    Err(("E_NOT_FOUND".into(), "插件不存在".into()))
                }
            }
            "plugin.remove" => {
                let id = str_p("id");
                let _ = self.novel_clear_cache(Some(&id));
                let mut s = self.store.write();
                s.state.plugins.retain(|x| x.id != id);
                s.state.account_profiles.remove(&id);
                s.state.novel_shelf.retain(|x| x.plugin_id != id);
                s.remove_plugin_dir(&id);
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                Ok(json!(true))
            }
            "plugin.clear_data" => {
                let id = str_p("id");
                let _ = self.novel_clear_cache(Some(&id));
                let dir = self.store.read().plugin_dir(&id);
                let _ = std::fs::remove_file(dir.join("storage.json"));
                clear_plugin_cookies(&dir);
                let mut s = self.store.write();
                s.state.account_profiles.remove(&id);
                if let Some(pl) = s.state.plugins.iter_mut().find(|x| x.id == id) {
                    pl.cached_categories.clear();
                }
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                Ok(json!(true))
            }
            "plugin.update_settings" => {
                let id = str_p("id");
                let map = p
                    .get("settings")
                    .and_then(|v| v.as_object())
                    .cloned()
                    .unwrap_or_default();
                let mut s = self.store.write();
                let Some(pl) = s.state.plugins.iter_mut().find(|x| x.id == id) else {
                    return Err(("E_NOT_FOUND".into(), "插件不存在".into()));
                };
                for (k, v) in map {
                    if let Some(sv) = v.as_str() {
                        pl.settings.insert(k, sv.to_string());
                    }
                }
                let cloned = pl.clone();
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                Ok(json!(cloned))
            }
            "plugin.add_domain" => {
                let id = str_p("id");
                let dom = str_p("domain").trim().to_ascii_lowercase();
                // Only public domain rules may be authorized: IP literals and
                // private/loopback/LAN hosts stay blocked even if added here
                // (DomainPolicy also refuses them at request time).
                let rule = crate::security::DomainRule::parse(&dom);
                if rule
                    .as_ref()
                    .is_none_or(|r| crate::security::is_blocked_private_host(&r.suffix))
                {
                    return Err((
                        "E_PARSE".into(),
                        "域名格式无效（示例：example.com 或 *.example.com，不支持 IP/内网地址）"
                            .into(),
                    ));
                }
                let mut s = self.store.write();
                let Some(pl) = s.state.plugins.iter_mut().find(|x| x.id == id) else {
                    return Err(("E_NOT_FOUND".into(), "插件不存在".into()));
                };
                if !pl.extra_domains.iter().any(|d| d.eq_ignore_ascii_case(&dom)) {
                    pl.extra_domains.push(dom);
                }
                let cloned = pl.clone();
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                Ok(json!(cloned))
            }
            "plugin.remove_domain" => {
                let id = str_p("id");
                let dom = str_p("domain").trim().to_ascii_lowercase();
                let mut s = self.store.write();
                let Some(pl) = s.state.plugins.iter_mut().find(|x| x.id == id) else {
                    return Err(("E_NOT_FOUND".into(), "插件不存在".into()));
                };
                pl.extra_domains.retain(|d| !d.eq_ignore_ascii_case(&dom));
                let cloned = pl.clone();
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                Ok(json!(cloned))
            }
            "plugin.home" => {
                let pid = str_p("pluginId");
                self.run_plugin_home(&pid).await
            }
            "plugin.category" => {
                let pid = str_p("pluginId");
                let cat_id = str_p("categoryId");
                let page = p.get("page").and_then(|v| v.as_i64()).unwrap_or(1) as i32;
                let filters = p.get("filters").cloned();
                let offset = p.get("offset").and_then(|v| v.as_i64()).map(|n| n as i32);
                let session_id = p.get("sessionId").and_then(|v| v.as_str()).map(|s| s.to_string());
                let seen_ids = str_vec(p.get("seenIds"));
                self.run_plugin_category(&pid, &cat_id, page, filters, offset, session_id, seen_ids)
                    .await
            }
            "plugin.filter_panel" => {
                let pid = str_p("pluginId");
                let genre = str_p("genre");
                self.run_filter_panel(&pid, &genre).await
            }
            "plugin.suggestions" => {
                let pid = str_p("pluginId");
                let keyword = str_p("keyword");
                let limit = p.get("limit").and_then(|v| v.as_u64()).unwrap_or(10) as usize;
                self.run_suggestions(&pid, &keyword, limit).await
            }
            "plugin.people_rank" => {
                let pid = str_p("pluginId");
                let offset = p.get("offset").and_then(|v| v.as_i64()).unwrap_or(0) as i32;
                let session_id = str_p("sessionId");
                let limit = p.get("limit").and_then(|v| v.as_i64()).unwrap_or(20) as i32;
                let start_rank = p.get("startRank").and_then(|v| v.as_i64()).unwrap_or(0) as i32;
                self.run_people_rank(&pid, offset, &session_id, limit, start_rank)
                    .await
            }
            "plugin.person" => {
                let pid = str_p("pluginId");
                let id = str_p("id");
                self.run_person(&pid, &id).await
            }
            "plugin.search" => {
                let keyword = str_p("keyword");
                let plugin_id = str_p("pluginId");
                let page = p.get("page").and_then(|v| v.as_i64()).unwrap_or(1) as i32;
                let cursor = p.get("cursor").and_then(|v| v.as_str()).filter(|s| !s.is_empty());
                self.run_search(&keyword, &plugin_id, page, cursor).await
            }
            "plugin.detail" => {
                let pid = str_p("pluginId");
                let id = str_p("id");
                let page = p.get("page").and_then(|v| v.as_i64()).unwrap_or(1).max(1) as i32;
                let cursor = p.get("cursor").and_then(|v| v.as_str()).filter(|s| !s.is_empty());
                // The clicked list item's fields: direct-play XBPQ
                // sites have no detail page, so without these the
                // detail comes back coverless with a generic title.
                // They double as the live-plugin fallback title/cover.
                let hint = DetailHint {
                    title: str_p("title"),
                    cover: str_p("cover"),
                    remarks: str_p("remarks"),
                };
                self.run_detail(&pid, &id, page, cursor, &hint).await
            }
            "plugin.play" => {
                let pid = str_p("pluginId");
                let id = str_p("id");
                let ep_id = str_p("episodeId");
                let line = str_p("line");
                let skip_danmaku = p.get("skipDanmaku").and_then(|v| v.as_bool()).unwrap_or(false);
                self.run_play(&pid, &id, &ep_id, &line, skip_danmaku).await
            }
            "plugin.danmaku" => {
                let pid = str_p("pluginId");
                self.run_danmaku(&pid, p.clone()).await
            }
            "plugin.pages" => {
                let pid = str_p("pluginId");
                let manga_id = p
                    .get("mangaId")
                    .or_else(|| p.get("id"))
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string();
                let chapter_id = str_p("chapterId");
                self.run_comic_pages(&pid, &manga_id, &chapter_id).await
            }

            // -------- idj1 novel plugins (type: "novel", SPEC_ZH §6.6) --------
            "novel.home" => {
                let pid = str_p("pluginId");
                self.run_novel_home(&pid).await
            }
            "novel.category" => {
                let pid = str_p("pluginId");
                let cat_id = str_p("categoryId");
                let page = p.get("page").and_then(|v| v.as_i64()).unwrap_or(1) as i32;
                let offset = p.get("offset").cloned();
                let session_id = p.get("sessionId").and_then(|v| v.as_str()).map(|s| s.to_string());
                self.run_novel_category(&pid, &cat_id, page, offset, session_id)
                    .await
            }
            "novel.search" => {
                let pid = str_p("pluginId");
                let keyword = str_p("keyword");
                let page = p.get("page").and_then(|v| v.as_i64()).unwrap_or(1) as i32;
                self.run_novel_search(&pid, &keyword, page).await
            }
            "novel.detail" => {
                let pid = str_p("pluginId");
                let id = p
                    .get("bookId")
                    .or_else(|| p.get("id"))
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string();
                self.run_novel_detail(&pid, &id).await
            }
            "novel.chapters" => {
                let pid = str_p("pluginId");
                let id = p
                    .get("bookId")
                    .or_else(|| p.get("id"))
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string();
                let page = p.get("page").and_then(|v| v.as_i64()).map(|n| n as i32);
                let cursor = p.get("cursor").and_then(|v| v.as_str()).map(|s| s.to_string());
                self.run_novel_chapters(&pid, &id, page, cursor).await
            }
            "novel.content" => {
                let pid = str_p("pluginId");
                let book_id = str_p("bookId");
                let chapter_id = str_p("chapterId");
                self.run_novel_content(&pid, &book_id, &chapter_id).await
            }
            "novel.reviews" => {
                let pid = str_p("pluginId");
                let book_id = str_p("bookId");
                let page = p.get("page").and_then(|v| v.as_i64()).unwrap_or(1) as i32;
                let cursor = p.get("cursor").and_then(|v| v.as_str()).map(|s| s.to_string());
                self.run_novel_reviews(&pid, &book_id, page, cursor).await
            }
            "novel.paragraph_comments" => {
                let pid = str_p("pluginId");
                let book_id = str_p("bookId");
                let chapter_id = str_p("chapterId");
                let para_index = p.get("paraIndex").and_then(|v| v.as_i64()).unwrap_or(0) as i32;
                let cursor = p.get("cursor").and_then(|v| v.as_str()).map(|s| s.to_string());
                self.run_novel_paragraph_comments(&pid, &book_id, &chapter_id, para_index, cursor)
                    .await
            }
            "novel.audio" => {
                let pid = str_p("pluginId");
                let book_id = str_p("bookId");
                let chapter_id = str_p("chapterId");
                let tone_id = p.get("toneId").and_then(|v| v.as_str()).map(|s| s.to_string());
                self.run_novel_audio(&pid, &book_id, &chapter_id, tone_id).await
            }
            "novel.bookshelf" => {
                let pid = str_p("pluginId");
                let page = p.get("page").and_then(|v| v.as_i64()).unwrap_or(1) as i32;
                let group = p.get("group").and_then(|v| v.as_str()).map(|s| s.to_string());
                self.run_novel_bookshelf(&pid, page, group).await
            }
            "novel.set_bookshelf" => {
                let pid = str_p("pluginId");
                let book_id = str_p("bookId");
                let in_shelf = p.get("inShelf").and_then(|v| v.as_bool()).unwrap_or(false);
                let group_id = p.get("groupId").and_then(|v| v.as_str()).map(|s| s.to_string());
                self.run_novel_set_bookshelf(&pid, &book_id, in_shelf, group_id)
                    .await
            }
            "novel.clear_cache" => {
                let pid = p
                    .get("pluginId")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .trim()
                    .to_string();
                self.novel_clear_cache(if pid.is_empty() { None } else { Some(pid.as_str()) })
            }
            "novel.shelf" => Ok(self.novel_shelf_list()),
            "novel.shelf_upsert" => {
                let row = NovelShelfEntry {
                    plugin_id: str_p("pluginId"),
                    book_id: str_p("bookId"),
                    title: str_p("title"),
                    author: str_p("author"),
                    cover: str_p("cover"),
                    chapter_id: str_p("chapterId"),
                    chapter_index: p.get("chapterIndex").and_then(|v| v.as_i64()).unwrap_or(0) as i32,
                    chapter_title: str_p("chapterTitle"),
                    chapter_count: p.get("chapterCount").and_then(|v| v.as_i64()).unwrap_or(0) as i32,
                    progress_ratio: p.get("progressRatio").and_then(|v| v.as_f64()).unwrap_or(0.0),
                    updated_at_ms: p
                        .get("updatedAtMs")
                        .and_then(|v| v.as_i64())
                        .unwrap_or_else(|| chrono::Utc::now().timestamp_millis()),
                };
                self.novel_shelf_upsert(row)
            }
            "novel.shelf_remove" => {
                let pid = str_p("pluginId");
                let book_id = str_p("bookId");
                self.novel_shelf_remove(&pid, &book_id)
            }
            "novel.report_progress" => {
                let pid = str_p("pluginId");
                let book_id = str_p("bookId");
                let chapter_id = str_p("chapterId");
                let chapter_index = p.get("chapterIndex").and_then(|v| v.as_i64()).unwrap_or(0) as i32;
                let progress_ratio = p.get("progressRatio").and_then(|v| v.as_f64()).unwrap_or(0.0);
                let read_at_ms = p
                    .get("readAtMs")
                    .and_then(|v| v.as_i64())
                    .unwrap_or_else(|| chrono::Utc::now().timestamp_millis());
                self.run_novel_report_progress(
                    &pid,
                    &book_id,
                    &chapter_id,
                    chapter_index,
                    progress_ratio,
                    read_at_ms,
                )
                .await
            }
            "plugin.test" => {
                let pid = str_p("pluginId");
                let (kind, has_home) = self
                    .store
                    .read()
                    .state
                    .plugins
                    .iter()
                    .find(|x| x.id == pid)
                    .map(|x| {
                        (
                            x.manifest.kind.clone(),
                            x.manifest.capabilities.iter().any(|c| c == "home"),
                        )
                    })
                    .unwrap_or((PluginType::Video, true));
                let t0 = std::time::Instant::now();
                let res = match kind {
                    PluginType::Music => self.music_charts(Some(&pid)).await,
                    PluginType::Novel => {
                        if has_home {
                            self.run_novel_home(&pid).await
                        } else {
                            Ok(json!({ "items": [] }))
                        }
                    }
                    _ => self.run_plugin_home(&pid).await,
                };
                let elapsed = t0.elapsed().as_millis() as u64;
                let mut s = self.store.write();
                if let Some(pl) = s.state.plugins.iter_mut().find(|x| x.id == pid) {
                    pl.last_latency_ms = Some(elapsed);
                    pl.last_error = res.as_ref().err().map(|(_, m)| m.clone());
                    let _ = s.save();
                }
                match res {
                    Ok(v) => {
                        let count = v
                            .get("items")
                            .or_else(|| v.get("charts"))
                            .and_then(|x| x.as_array())
                            .map(|a| a.len())
                            .unwrap_or(0);
                        self.push_log(
                            &pid,
                            "OK",
                            &format!("测试解析通过：返回 {} 条内容 ({}ms)", count, elapsed),
                        );
                        Ok(json!({ "ok": true, "itemCount": count, "latencyMs": elapsed }))
                    }
                    Err((c, m)) => Err((c, m)),
                }
            }

            // -------- Generic Plugin Account & QR Login (idj1) --------
            "plugin.auth_qr_start" => {
                let pid = str_p("pluginId");
                self.run_auth_qr_start(&pid).await
            }
            "plugin.auth_qr_poll" => {
                let pid = str_p("pluginId");
                let token = str_p("token");
                let extra = p.get("extra").cloned().unwrap_or(json!({}));
                self.run_auth_qr_poll(&pid, &token, extra).await
            }
            "plugin.account_profile" => {
                let pid = str_p("pluginId");
                self.run_account_profile(&pid).await
            }
            "plugin.account_sync" => {
                let pid = str_p("pluginId");
                self.run_account_sync(&pid).await
            }
            "plugin.account_report_progress" => {
                let pid = str_p("pluginId");
                self.run_account_report_progress(&pid, p.clone()).await
            }
            "plugin.account_set_favorite" => {
                let pid = str_p("pluginId");
                self.run_account_set_favorite(&pid, p.clone()).await
            }
            "plugin.account_logout" => {
                let pid = str_p("pluginId");
                self.run_account_logout(&pid).await
            }
            "plugin.import_cookies" => {
                let pid = str_p("pluginId");
                let url = str_p("url");
                let cookies = str_p("cookies");
                self.run_import_cookies(&pid, &url, &cookies).await
            }

            // -------- Unified Music Hub (idj1 Music + MusicFree + LX + NAS + LRCLIB) --------
            "music.sources" => Ok(self.list_music_sources()),
            "music.import_url" => {
                let url_str = str_p("url");
                let kind = str_p("kind");
                self.import_music_url(&url_str, &kind).await
            }
            "music.import_script" => {
                let script = str_p("script");
                let protocol = str_p("protocol");
                let source_url = str_p("sourceUrl");
                self.install_music_script(
                    &script,
                    &protocol,
                    if source_url.is_empty() {
                        None
                    } else {
                        Some(source_url)
                    },
                )
                .await
            }
            "music.add_nas" => {
                let name = str_p("name");
                let cfg: NasMusicConfig =
                    serde_json::from_value(p.get("config").cloned().unwrap_or(Value::Null))
                        .map_err(|e| ("E_PARSE".into(), e.to_string()))?;
                let kind_label = match cfg.kind.to_ascii_lowercase().as_str() {
                    "emby" => "Emby",
                    "jellyfin" => "Jellyfin",
                    "fnos" => "飞牛音乐 fnOS",
                    _ => "Navidrome",
                };
                let item = MusicPluginConfig {
                    id: format!("nas_{}", uuid::Uuid::new_v4().simple()),
                    protocol: "nas".to_string(),
                    name: if name.is_empty() {
                        kind_label.to_string()
                    } else {
                        name
                    },
                    version: "1.0.0".to_string(),
                    author: format!("个人 NAS · {}", kind_label),
                    source_url: Some(cfg.server_url.clone()),
                    script: String::new(),
                    enabled: true,
                    capabilities: vec![
                        "search".into(),
                        "mediaSource".into(),
                        cfg.kind.to_ascii_lowercase(),
                    ],
                    nas_config: Some(cfg),
                    added_at_ms: chrono::Utc::now().timestamp_millis(),
                    last_error: None,
                };
                let mut s = self.store.write();
                s.state.music_plugins.push(item.clone());
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                Ok(json!(item))
            }
            "music.test_nas" => {
                let cfg: NasMusicConfig =
                    serde_json::from_value(p.get("config").cloned().unwrap_or(Value::Null))
                        .map_err(|e| ("E_PARSE".into(), e.to_string()))?;
                let started = std::time::Instant::now();
                let tracks = nas_fetch_tracks(&cfg, None, "test")
                    .await
                    .map_err(|e| ("E_NET".into(), e))?;
                let sample: Vec<String> = tracks.iter().take(3).map(|t| t.title.clone()).collect();
                Ok(json!({
                    "ok": true,
                    "trackCount": tracks.len(),
                    "latencyMs": started.elapsed().as_millis() as u64,
                    "sampleTitles": sample
                }))
            }
            "music.nas_tracks" => {
                let id = str_p("id");
                let src = self
                    .store
                    .read()
                    .state
                    .music_plugins
                    .iter()
                    .find(|m| m.id == id && m.protocol == "nas")
                    .cloned()
                    .ok_or(("E_NOT_FOUND".into(), "NAS 音源不存在".into()))?;
                let ncfg = src
                    .nas_config
                    .as_ref()
                    .ok_or(("E_CONFIG".into(), "缺少 NAS 配置".into()))?;
                let mut tracks = nas_fetch_tracks(ncfg, None, &src.id)
                    .await
                    .map_err(|e| ("E_NET".into(), e))?;
                self.proxy_nas_track_covers(&mut tracks);
                Ok(json!({ "tracks": tracks }))
            }
            "music.toggle" => {
                let id = str_p("id");
                let enabled = p.get("enabled").and_then(|v| v.as_bool()).unwrap_or(true);
                let mut s = self.store.write();
                if let Some(pl) = s.state.music_plugins.iter_mut().find(|x| x.id == id) {
                    pl.enabled = enabled;
                    let cloned = pl.clone();
                    s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                    return Ok(json!(cloned));
                }
                if let Some(pl) = s
                    .state
                    .plugins
                    .iter_mut()
                    .find(|x| x.id == id && x.manifest.kind == PluginType::Music)
                {
                    pl.enabled = enabled;
                    let cloned = pl.clone();
                    s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                    return Ok(json!(cloned));
                }
                Err(("E_NOT_FOUND".into(), "音源不存在".into()))
            }
            "music.remove" => {
                let id = str_p("id");
                let mut s = self.store.write();
                let before_m = s.state.music_plugins.len();
                s.state.music_plugins.retain(|x| x.id != id);
                if s.state.music_plugins.len() == before_m {
                    s.state.plugins.retain(|x| x.id != id);
                    s.state.account_profiles.remove(&id);
                    s.remove_plugin_dir(&id);
                }
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                Ok(json!(true))
            }
            "music.charts" => {
                let pid = str_p("pluginId");
                self.music_charts(if pid.is_empty() { None } else { Some(pid.as_str()) })
                    .await
            }
            "music.playlists" => {
                let pid = str_p("pluginId");
                self.music_playlists(if pid.is_empty() { None } else { Some(pid.as_str()) })
                    .await
            }
            "music.search_playlists" => {
                let query = str_p("query");
                let pid = str_p("pluginId");
                let limit = p.get("limit").and_then(|v| v.as_u64()).unwrap_or(18) as usize;
                self.music_search_playlists(
                    &query,
                    if pid.is_empty() { None } else { Some(pid.as_str()) },
                    limit,
                )
                .await
            }
            "music.playlist_detail" => {
                let pid = str_p("pluginId");
                let id = str_p("id");
                self.music_playlist_detail(&pid, &id).await
            }
            "music.daily" => self.music_daily().await,
            "music.fm" => self.music_fm().await,
            "music.account_playlists" => self.music_account_playlists().await,
            "music.artist" => {
                let pid = str_p("pluginId");
                let id = str_p("id");
                let name = str_p("name");
                self.music_artist(&pid, &id, &name).await
            }
            "music.album" => {
                let pid = str_p("pluginId");
                let id = str_p("id");
                let name = str_p("name");
                let artist = str_p("artist");
                self.music_album(&pid, &id, &name, &artist).await
            }
            "music.search" => {
                let query = str_p("query");
                let pid = str_p("pluginId");
                let page = p.get("page").and_then(|v| v.as_u64()).unwrap_or(1).max(1) as usize;
                let limit = p
                    .get("limit")
                    .and_then(|v| v.as_u64())
                    .unwrap_or(50)
                    .clamp(10, 100) as usize;
                self.search_music(
                    &query,
                    if pid.is_empty() { None } else { Some(pid.as_str()) },
                    page,
                    limit,
                )
                .await
            }
            "music.resolve" => {
                let plugin_id = str_p("pluginId");
                let track = p.get("track").cloned().unwrap_or(json!({}));
                let quality = str_p("quality");
                self.resolve_music(
                    &plugin_id,
                    track,
                    if quality.is_empty() {
                        "high".into()
                    } else {
                        quality
                    },
                )
                .await
            }
            "music.alternatives" => {
                let plugin_id = str_p("pluginId");
                let track = p.get("track").cloned().unwrap_or(json!({}));
                let quality = str_p("quality");
                let source_id = str_p("sourceId");
                self.music_alternatives(
                    &plugin_id,
                    track,
                    if quality.is_empty() {
                        "high".into()
                    } else {
                        quality
                    },
                    &source_id,
                )
                .await
            }
            "music.source_qualities" => {
                let source_id = str_p("sourceId");
                let lx_platform = str_p("lxPlatform");
                self.music_source_qualities(&source_id, &lx_platform).await
            }
            "music.promote_source" => {
                let id = str_p("id");
                let mut s = self.store.write();
                if let Some(pos) = s.state.music_plugins.iter().position(|m| m.id == id) {
                    let mut item = s.state.music_plugins.remove(pos);
                    item.enabled = true;
                    s.state.music_plugins.insert(0, item);
                    s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                    Ok(json!(true))
                } else {
                    Err(("E_NOT_FOUND".into(), "音源不存在".into()))
                }
            }
            "music.lyrics" => {
                let plugin_id = str_p("pluginId");
                let song_id = str_p("id");
                let title = str_p("title");
                let artist = str_p("artist");
                let extra_hash = str_p("extraHash");
                self.fetch_music_lyrics(&plugin_id, &song_id, &title, &artist, &extra_hash)
                    .await
            }
            "music.favorite_toggle" => {
                let track: MusicTrack =
                    serde_json::from_value(p).map_err(|e| ("E_PARSE".into(), e.to_string()))?;
                let mut s = self.store.write();
                let key = canonical_track_key(&track);
                let existed = s
                    .state
                    .music_favorites
                    .iter()
                    .any(|t| canonical_track_key(t) == key);
                if existed {
                    s.state.music_favorites.retain(|t| canonical_track_key(t) != key);
                } else {
                    s.state.music_favorites.insert(0, track);
                }
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                Ok(json!({
                    "favorited": !existed,
                    "musicFavorites": s.state.music_favorites
                }))
            }
            "music.local_playlists" => Ok(self.music_local_playlists()),
            "music.create_playlist" => {
                let name = str_p("name");
                let initial_track: Option<MusicTrack> = match p.get("track") {
                    Some(v) if !v.is_null() => Some(
                        serde_json::from_value(v.clone()).map_err(|e| ("E_PARSE".into(), e.to_string()))?,
                    ),
                    _ => None,
                };
                self.music_create_playlist(&name, initial_track)
            }
            "music.rename_playlist" => {
                let id = str_p("id");
                let name = str_p("name");
                self.music_rename_playlist(&id, &name)
            }
            "music.delete_playlist" => {
                let id = str_p("id");
                self.music_delete_playlist(&id)
            }
            "music.clone_playlist" => {
                let name = str_p("name");
                let tracks: Vec<MusicTrack> = match p.get("tracks") {
                    Some(v) if !v.is_null() => {
                        serde_json::from_value(v.clone()).map_err(|e| ("E_PARSE".into(), e.to_string()))?
                    }
                    _ => Vec::new(),
                };
                self.music_clone_playlist(&name, tracks)
            }
            "music.add_track_to_playlist" => {
                let playlist_id = str_p("playlistId");
                let track: MusicTrack =
                    serde_json::from_value(p.get("track").cloned().unwrap_or(Value::Null))
                        .map_err(|e| ("E_PARSE".into(), e.to_string()))?;
                self.music_add_track_to_playlist(&playlist_id, track)
            }
            "music.remove_track_from_playlist" => {
                let playlist_id = str_p("playlistId");
                let track_id = str_p("trackId");
                self.music_remove_track_from_playlist(&playlist_id, &track_id)
            }

            // -------- Optional MacCMS / M3U / TVBox --------
            "maccms.add" => {
                let name = str_p("name");
                let api = normalize_maccms_api(&str_p("api"));
                let Ok(u) = Url::parse(&api) else {
                    return Err(("E_PARSE".into(), "采集站 API 地址无效".into()));
                };
                if is_blocked_private_host(u.host_str().unwrap_or("")) {
                    return Err(("E_PERMISSION".into(), "禁止内网地址".into()));
                }
                let key = cms_site_key(&api);
                let mut site = MacCmsSite {
                    key: key.clone(),
                    name: if name.is_empty() {
                        u.host_str().unwrap_or("采集站").to_string()
                    } else {
                        name
                    },
                    api: api.clone(),
                    adult: p.get("adult").and_then(|v| v.as_bool()).unwrap_or(false),
                    enabled: true,
                    origin: Some("manual".into()),
                    ..Default::default()
                };
                let mut s = self.store.write();
                if let Some(ex) = s
                    .state
                    .maccms_sites
                    .iter_mut()
                    .find(|x| x.key == key || normalize_maccms_api(&x.api) == api)
                {
                    // Manually adding a site that came from a TVBox
                    // config converts it to a home CMS site (origin
                    // "manual") while keeping its TVBox membership and
                    // kind/ext, so deleting the config later only
                    // untags it instead of removing it.
                    site.key = ex.key.clone();
                    site.enabled = ex.enabled;
                    site.kind = ex.kind.clone();
                    site.ext = ex.ext.clone();
                    site.jar = ex.jar.clone();
                    site.searchable = ex.searchable;
                    site.hide = ex.hide;
                    site.tvbox_config_ids = ex.tvbox_config_ids.clone();
                    *ex = site.clone();
                } else {
                    s.state.maccms_sites.push(site.clone());
                }
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                Ok(vod_site_json(&site))
            }
            "maccms.toggle" => {
                let key = str_p("key");
                let enabled = p.get("enabled").and_then(|v| v.as_bool()).unwrap_or(true);
                let mut s = self.store.write();
                let Some(site) = s.state.maccms_sites.iter_mut().find(|x| x.key == key) else {
                    return Err(("E_NOT_FOUND".into(), "采集站不存在".into()));
                };
                site.enabled = enabled;
                let cloned = site.clone();
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                Ok(vod_site_json(&cloned))
            }
            "maccms.remove" => {
                let key = str_p("key");
                let mut s = self.store.write();
                s.state.maccms_sites.retain(|x| x.key != key);
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                Ok(json!(true))
            }
            "tvbox.remove_live" => {
                let id = str_p("id");
                let mut s = self.store.write();
                let owners: Vec<String> = s
                    .state
                    .live_sources
                    .iter()
                    .find(|x| x.id == id)
                    .map(|x| x.tvbox_config_ids.clone())
                    .unwrap_or_default();
                s.state.live_sources.retain(|x| x.id != id);
                for owner in &owners {
                    s.recount_tvbox_config(owner);
                }
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                Ok(json!(true))
            }
            "tvbox.import_m3u" => {
                let name = str_p("name");
                let raw_url = str_p("url");
                let origin = tvbox_origin(&str_p("origin"), &raw_url);
                let content = if !raw_url.is_empty() {
                    fetch_tvbox_text(&raw_url).await?
                } else {
                    str_p("content")
                };
                let channels = parse_live_channels(&content);
                if channels.is_empty() {
                    // Not a playlist after all — treat as a TVBox config.
                    return self
                        .import_tvbox_content(&name, &origin, &raw_url, &content)
                        .await;
                }
                let channel_count = channels.len();
                let display_name = if name.is_empty() {
                    live_title_from_url(&raw_url, "自定义直播列表")
                } else {
                    name.clone()
                };
                let (record, existed) = self.register_direct_live(
                    &display_name,
                    &origin,
                    if raw_url.is_empty() { None } else { Some(raw_url.as_str()) },
                    if raw_url.is_empty() { None } else { Some(raw_url.clone()) },
                    channels,
                )?;
                Ok(json!({
                    "addedSites": 0, "addedLives": 1,
                    "totalSites": 0, "totalLives": 1,
                    "channelCount": channel_count,
                    "alreadyExists": existed,
                    "config": tvbox_config_json(&record),
                }))
            }
            "tvbox.import_json" => {
                let name = str_p("name");
                let raw_url = str_p("url");
                let origin = tvbox_origin(&str_p("origin"), &raw_url);
                let content = if !raw_url.is_empty() {
                    fetch_tvbox_text(&raw_url).await?
                } else {
                    str_p("content")
                };
                self.import_tvbox_content(&name, &origin, &raw_url, &content)
                    .await
            }
            "tvbox.remove_config" => {
                // Deleting a config also removes the sites/live lists
                // it solely owns (shared and manual/subscription CMS
                // sites survive); the legacy pseudo id clears the
                // unassigned legacy entries.
                let id = str_p("id");
                let mut s = self.store.write();
                let (existed, removed_sites, removed_lives) = s.remove_tvbox_config(&id);
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                Ok(json!({
                    "existed": existed,
                    "removedSites": removed_sites,
                    "removedLives": removed_lives,
                }))
            }
            "tvbox.refresh_config" => {
                let id = str_p("id");
                let target = {
                    let s = self.store.read();
                    s.state
                        .tvbox_configs
                        .iter()
                        .find(|x| x.id == id)
                        .map(|x| (x.name.clone(), x.url.clone()))
                };
                let Some((name, Some(url))) = target else {
                    return Err(("E_INVALID".into(), "该配置没有在线订阅地址，无法刷新".into()));
                };
                let content = fetch_tvbox_text(&url).await?;
                self.import_tvbox_content(&name, "url", &url, &content).await
            }
            "tvbox.load_live" => {
                let id = str_p("id");
                let target_url = {
                    let s = self.store.read();
                    s.state
                        .live_sources
                        .iter()
                        .find(|x| x.id == id)
                        .and_then(|x| x.url.clone())
                };
                let Some(url) = target_url.filter(|u| !u.trim().is_empty()) else {
                    return Err(("E_INVALID".into(), "该直播源没有在线订阅地址".into()));
                };
                let text = fetch_tvbox_text(&url).await?;
                let channels = parse_live_channels(&text);
                if channels.is_empty() {
                    return Err(("E_PARSE".into(), "该直播源暂未解析到有效频道".into()));
                }
                let now = chrono::Utc::now().timestamp_millis();
                let mut s = self.store.write();
                let Some(src) = s.state.live_sources.iter_mut().find(|x| x.id == id) else {
                    return Err(("E_INVALID".into(), "直播源不存在".into()));
                };
                src.channels = channels;
                src.updated_at_ms = now;
                let updated = src.clone();
                for owner in &updated.tvbox_config_ids {
                    s.recount_tvbox_config(owner);
                }
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                Ok(json!(updated))
            }
            "tvbox.probe_channel" => {
                let url = str_p("url");
                let ms = probe_stream_latency(&url).await;
                Ok(json!({ "url": url, "latencyMs": ms }))
            }
            // Site-picker speed test: the UI passes a site key (or a
            // live-list id) and only ever receives a status + latency —
            // the probed address (api / ext / jar host) stays in Rust,
            // since ext/jar can carry subscription URLs.
            "tvbox.probe_site" => {
                let key = str_p("key");
                let live_id = str_p("liveId");
                let target = {
                    let s = self.store.read();
                    if !live_id.is_empty() {
                        s.state
                            .live_sources
                            .iter()
                            .find(|x| x.id == live_id)
                            .and_then(crate::tvbox_probe::live_probe_target)
                    } else {
                        s.state
                            .maccms_sites
                            .iter()
                            .find(|x| x.key == key)
                            .filter(|x| !x.adult || s.state.settings.show_adult)
                            .and_then(crate::tvbox_probe::site_probe_target)
                    }
                };
                let outcome = match target {
                    Some(origin) => crate::tvbox_probe::probe_origin(&origin).await,
                    None => crate::tvbox_probe::ProbeOutcome::NoTarget,
                };
                Ok(json!({
                    "status": outcome.status(),
                    "latencyMs": outcome.latency_ms(),
                }))
            }

            // -------- Backup & WebDAV Sync --------
            "backup.export_file" => {
                let path = PathBuf::from(str_p("path"));
                let bytes = self
                    .store
                    .read()
                    .export_idjbackup()
                    .map_err(|e| ("E_INTERNAL".into(), e))?;
                std::fs::write(&path, &bytes).map_err(|e| ("E_IO".into(), e.to_string()))?;
                Ok(json!({ "path": path.to_string_lossy(), "bytes": bytes.len() }))
            }
            "backup.import_file" => {
                let path = PathBuf::from(str_p("path"));
                let raw = read_file_bytes(&path).map_err(|e| ("E_IO".into(), e))?;
                let res = self
                    .store
                    .write()
                    .import_idjbackup(&raw)
                    .map_err(|e| ("E_PARSE".into(), e))?;
                self.push_log("sync", "OK", &format!("导入 .idjbackup 成功：{}", res));
                Ok(res)
            }
            "sync.webdav_test" => {
                let cfg: WebDavConfig = match p.get("config") {
                    Some(v) if !v.is_null() => {
                        serde_json::from_value(v.clone()).map_err(|e| ("E_PARSE".into(), e.to_string()))?
                    }
                    _ => self
                        .store
                        .read()
                        .state
                        .settings
                        .webdav
                        .clone()
                        .ok_or(("E_CONFIG".into(), "请先填写 WebDAV 地址与凭据".into()))?,
                };
                if cfg.url.trim().is_empty() {
                    return Err(("E_CONFIG".into(), "请先填写 WebDAV 服务器地址".into()));
                }
                let started = std::time::Instant::now();
                let status = run_webdav_test(&cfg)
                    .await
                    .map_err(|e| (e.code().to_string(), e.to_string()))?;
                let save = p.get("save").and_then(|v| v.as_bool()).unwrap_or(false);
                if save {
                    let mut s = self.store.write();
                    let prev_last = s.state.settings.webdav.as_ref().and_then(|w| w.last_sync_ms);
                    let mut saved_cfg = cfg;
                    if saved_cfg.last_sync_ms.is_none() {
                        saved_cfg.last_sync_ms = prev_last;
                    }
                    s.state.settings.webdav = Some(saved_cfg);
                    s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                }
                let elapsed = started.elapsed().as_millis() as u64;
                self.push_log(
                    "sync",
                    "OK",
                    &format!("WebDAV 连通性测试成功 (HTTP {}, {}ms)", status, elapsed),
                );
                Ok(json!({ "ok": true, "status": status, "elapsedMs": elapsed }))
            }
            "webdav.sync" | "sync.webdav_sync" => {
                let cfg: WebDavConfig = match p.get("config") {
                    Some(v) if !v.is_null() => {
                        serde_json::from_value(v.clone()).map_err(|e| ("E_PARSE".into(), e.to_string()))?
                    }
                    _ => self
                        .store
                        .read()
                        .state
                        .settings
                        .webdav
                        .clone()
                        .ok_or(("E_CONFIG".into(), "请先配置 WebDAV 地址与凭据".into()))?,
                };
                let pulled = run_webdav_sync(&self.store, &cfg)
                    .await
                    .map_err(|e| (e.code().to_string(), e.to_string()))?;
                let now = chrono::Utc::now().timestamp_millis();
                {
                    let mut s = self.store.write();
                    let mut updated_cfg = cfg;
                    updated_cfg.last_sync_ms = Some(now);
                    s.state.settings.webdav = Some(updated_cfg);
                    s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                }
                self.push_log("sync", "OK", "WebDAV 三方合并双向同步完成");
                Ok(json!({ "syncedAtMs": now, "pulled": pulled }))
            }
            "sync.webdav_push" => {
                let cfg: WebDavConfig = match p.get("config") {
                    Some(v) if !v.is_null() => {
                        serde_json::from_value(v.clone()).map_err(|e| ("E_PARSE".into(), e.to_string()))?
                    }
                    _ => self
                        .store
                        .read()
                        .state
                        .settings
                        .webdav
                        .clone()
                        .ok_or(("E_CONFIG".into(), "请先配置 WebDAV 地址与凭据".into()))?,
                };
                let pushed = run_webdav_push(&self.store, &cfg)
                    .await
                    .map_err(|e| (e.code().to_string(), e.to_string()))?;
                let now = chrono::Utc::now().timestamp_millis();
                {
                    let mut s = self.store.write();
                    let mut updated_cfg = cfg;
                    updated_cfg.last_sync_ms = Some(now);
                    s.state.settings.webdav = Some(updated_cfg);
                    s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                }
                self.push_log("sync", "OK", "WebDAV 仅上传完成");
                Ok(json!({ "syncedAtMs": now, "pushed": pushed }))
            }
            "sync.webdav_pull" => {
                let cfg: WebDavConfig = match p.get("config") {
                    Some(v) if !v.is_null() => {
                        serde_json::from_value(v.clone()).map_err(|e| ("E_PARSE".into(), e.to_string()))?
                    }
                    _ => self
                        .store
                        .read()
                        .state
                        .settings
                        .webdav
                        .clone()
                        .ok_or(("E_CONFIG".into(), "请先配置 WebDAV 地址与凭据".into()))?,
                };
                let pulled = run_webdav_pull(&self.store, &cfg)
                    .await
                    .map_err(|e| (e.code().to_string(), e.to_string()))?;
                let now = chrono::Utc::now().timestamp_millis();
                {
                    let mut s = self.store.write();
                    let mut updated_cfg = cfg;
                    updated_cfg.last_sync_ms = Some(now);
                    s.state.settings.webdav = Some(updated_cfg);
                    s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                }
                self.push_log("sync", "OK", "WebDAV 仅拉取（云端优先）完成");
                Ok(json!({ "syncedAtMs": now, "pulled": pulled }))
            }
            "sync.webdav_clear" => {
                let mut s = self.store.write();
                s.state.settings.webdav = None;
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
                delete_base(&s.data_dir).map_err(|e| ("E_IO".into(), e))?;
                self.push_log("sync", "OK", "已清除 WebDAV 配置与本地同步基线");
                Ok(json!({ "cleared": true }))
            }
            other if other.starts_with("tg.") => self.dispatch_telegram(other, p).await,
            _ => Err(("E_UNSUPPORTED".into(), format!("未知接口：{}", method))),
        }
    }


    /// Records (or updates) one imported TVBox/live config so it stays
    /// listed on the TVBox page even if dedup added nothing new.
    /// Returns the record and whether it already existed.
    fn record_tvbox_config(
        &self,
        name: &str,
        origin: &str,
        url: Option<&str>,
        site_count: usize,
        live_count: usize,
        channel_count: usize,
    ) -> Result<(TvboxConfigRecord, bool), (String, String)> {
        let display_name = if name.trim().is_empty() {
            match url {
                Some(u) => live_title_from_url(u, "TVBox 配置"),
                None => "TVBox 配置".to_string(),
            }
        } else {
            name.trim().to_string()
        };
        let now = chrono::Utc::now().timestamp_millis();
        let mut s = self.store.write();
        let existing = s.state.tvbox_configs.iter_mut().find(|x| match (url, &x.url) {
            (Some(u), Some(xu)) => xu == u,
            (None, None) => x.name == display_name,
            _ => false,
        });
        let (record, existed) = match existing {
            Some(rec) => {
                rec.name = display_name;
                rec.origin = origin.to_string();
                rec.site_count = site_count;
                rec.live_count = live_count;
                rec.channel_count = channel_count;
                rec.imported_at_ms = now;
                (rec.clone(), true)
            }
            None => {
                let rec = TvboxConfigRecord {
                    id: format!("cfg_{}", uuid::Uuid::new_v4().simple()),
                    name: display_name,
                    origin: origin.to_string(),
                    url: url.map(|u| u.to_string()),
                    site_count,
                    live_count,
                    channel_count,
                    imported_at_ms: now,
                };
                s.state.tvbox_configs.push(rec.clone());
                (rec, false)
            }
        };
        s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
        Ok((record, existed))
    }

    /// Config import / refresh / re-import: downloaded spider
    /// scripts (py / js / jar) count as stale, so a revised script
    /// is refetched on next use instead of running the old copy for
    /// the rest of its freshness window.
    fn invalidate_tvbox_caches(&self) {
        clear_tvbox_content_caches();
        self.py.invalidate_script_cache();
        self.js.invalidate_script_cache();
        self.jar.invalidate_script_cache();
    }

    /// Registers a directly-imported live playlist (M3U / TXT / depot
    /// sub-config) under its config record: the record is created
    /// first so the live list can carry its ownership, a replaced
    /// same-link list keeps its other owners, and entries the config
    /// previously owned but no longer contains are pruned.
    fn register_direct_live(
        &self,
        display_name: &str,
        origin: &str,
        record_url: Option<&str>,
        live_url: Option<String>,
        channels: Vec<crate::models::TvChannel>,
    ) -> Result<(TvboxConfigRecord, bool), (String, String)> {
        let channel_count = channels.len();
        let (record, existed) =
            self.record_tvbox_config(display_name, origin, record_url, 0, 1, channel_count)?;
        let mut src = LivePlaylistSource {
            id: format!("live_{}", uuid::Uuid::new_v4().simple()),
            name: display_name.to_string(),
            url: live_url,
            channels,
            updated_at_ms: chrono::Utc::now().timestamp_millis(),
            tvbox_config_ids: vec![record.id.clone()],
        };
        let keep_live_ids: std::collections::HashSet<String> =
            [src.id.clone()].into_iter().collect();
        let record = {
            let mut s = self.store.write();
            // Re-importing the same link/file replaces the old entry
            // instead of stacking duplicates; other owners carry over.
            let mut carried: Vec<String> = Vec::new();
            s.state.live_sources.retain(|x| {
                let same = match (&src.url, &x.url) {
                    (Some(u), Some(xu)) => xu == u,
                    (None, None) => x.name == src.name,
                    _ => false,
                };
                if same {
                    carried.extend(x.tvbox_config_ids.iter().cloned());
                }
                !same
            });
            for id in carried {
                if !src.tvbox_config_ids.contains(&id) {
                    src.tvbox_config_ids.push(id);
                }
            }
            s.state.live_sources.push(src);
            s.prune_tvbox_membership(
                &record.id,
                &std::collections::HashSet::new(),
                &keep_live_ids,
            );
            s.recount_tvbox_config(&record.id);
            let record = s
                .state
                .tvbox_configs
                .iter()
                .find(|c| c.id == record.id)
                .cloned()
                .unwrap_or(record);
            s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
            record
        };
        self.invalidate_tvbox_caches();
        Ok((record, existed))
    }

    /// Shared TVBox config import (file / URL / paste / refresh):
    /// extracts on-demand sites + live lists, registers them with
    /// dedup, and always records the config itself for display.
    async fn import_tvbox_content(
        &self,
        name: &str,
        origin: &str,
        raw_url: &str,
        content: &str,
    ) -> Result<Value, (String, String)> {
        let record_url = if raw_url.is_empty() { None } else { Some(raw_url) };
        let direct_channels = parse_live_channels(content);
        if !direct_channels.is_empty() {
            let channel_count = direct_channels.len();
            let display_name = if name.is_empty() {
                live_title_from_url(raw_url, "自定义直播列表")
            } else {
                name.to_string()
            };
            let (record, existed) = self.register_direct_live(
                &display_name,
                origin,
                record_url,
                record_url.map(|u| u.to_string()),
                direct_channels,
            )?;
            return Ok(json!({
                "addedSites": 0, "addedLives": 1,
                "totalSites": 0, "totalLives": 1,
                "channelCount": channel_count,
                "alreadyExists": existed,
                "config": tvbox_config_json(&record),
            }));
        }
        let base = record_url;
        let (mut sites, mut live_urls) =
            parse_tvbox_json_with_base(content, base).map_err(|e| ("E_PARSE".into(), e))?;
        if sites.is_empty() && live_urls.is_empty() {
            // Multi-repo (depot) config: follow the first sub-configs.
            for (_, sub_url) in extract_tvbox_depot_urls(content, base).into_iter().take(3) {
                let Ok(sub_text) = fetch_tvbox_text(&sub_url).await else {
                    continue;
                };
                let sub_chs = parse_live_channels(&sub_text);
                if !sub_chs.is_empty() {
                    let channel_count = sub_chs.len();
                    let display_name = if name.is_empty() {
                        live_title_from_url(&sub_url, "多仓直播源")
                    } else {
                        name.to_string()
                    };
                    let (record, existed) = self.register_direct_live(
                        &display_name,
                        origin,
                        record_url,
                        Some(sub_url.clone()),
                        sub_chs,
                    )?;
                    return Ok(json!({
                        "addedSites": 0, "addedLives": 1,
                        "totalSites": 0, "totalLives": 1,
                        "channelCount": channel_count,
                        "alreadyExists": existed,
                        "config": tvbox_config_json(&record),
                    }));
                }
                if let Ok((sub_sites, sub_lives)) =
                    parse_tvbox_json_with_base(&sub_text, Some(sub_url.as_str()))
                {
                    if !sub_sites.is_empty() || !sub_lives.is_empty() {
                        sites = sub_sites;
                        live_urls = sub_lives;
                        break;
                    }
                }
            }
        }
        if sites.is_empty() && live_urls.is_empty() {
            return Err(("E_PARSE".into(), "配置里没有可导入的站点或直播源".into()));
        }
        let supported_sites = sites.iter().filter(|x| x.supported()).count();
        let unsupported_sites = sites.len() - supported_sites;
        // Record the config first so every registered site/live list
        // can carry its ownership; counts are recounted from actual
        // membership after registration + pruning.
        let (record, existed) = self.record_tvbox_config(
            name,
            origin,
            record_url,
            sites.len(),
            live_urls.len(),
            0,
        )?;
        let (added_sites, added_lives, total_sites, total_lives) = self
            .register_tvbox_entries(sites, live_urls, &record.id)
            .await?;
        self.invalidate_tvbox_caches();
        let (record, channel_count) = {
            let s = self.store.read();
            let rec = s
                .state
                .tvbox_configs
                .iter()
                .find(|c| c.id == record.id)
                .cloned()
                .unwrap_or(record);
            let channels = rec.channel_count;
            (rec, channels)
        };
        Ok(json!({
            "addedSites": added_sites, "addedLives": added_lives,
            "totalSites": total_sites, "totalLives": total_lives,
            "supportedSites": supported_sites, "unsupportedSites": unsupported_sites,
            "channelCount": channel_count,
            "alreadyExists": existed || (added_sites == 0 && added_lives == 0),
            "config": tvbox_config_json(&record),
        }))
    }

    /// Registers one config's sites + live lists under `config_id`
    /// ownership (dedup by site key/API and live name+URL), then prunes
    /// entries this config owned before but no longer contains, so a
    /// refresh reflects the config's current content exactly.
    async fn register_tvbox_entries(
        &self,
        sites: Vec<MacCmsSite>,
        live_urls: Vec<(String, String)>,
        config_id: &str,
    ) -> Result<(usize, usize, usize, usize), (String, String)> {
        let total_sites = sites.len();
        let total_lives = live_urls.len();
        let mut added_sites = 0usize;
        let mut keep_site_keys: std::collections::HashSet<String> = std::collections::HashSet::new();
        let mut keep_live_ids: std::collections::HashSet<String> = std::collections::HashSet::new();
        // Live identity is (name, address): the same playlist
        // address under a different name is a distinct entry.
        let mut existing_config_lives: Vec<(String, String)> = Vec::new();
        let existing_live_pairs: std::collections::HashSet<(String, String)> = {
            let mut s = self.store.write();
            let mut changed = false;
            for mut site in sites {
                // CMS sites dedup by normalized API (historical key); T4 and
                // code sites dedup by their derived key (same API with a
                // different ext is a different site).
                let norm = normalize_maccms_api(&site.api);
                let existing = s.state.maccms_sites.iter_mut().find(|x| {
                    x.key == site.key
                        || (site.kind.starts_with("cms-")
                            && x.kind.starts_with("cms-")
                            && normalize_maccms_api(&x.api) == norm)
                });
                match existing {
                    Some(x) => {
                        keep_site_keys.insert(x.key.clone());
                        // Refresh mutable fields so re-import / config refresh
                        // picks up kind/ext/adult changes for old records.
                        // A manual/subscription CMS site keeps its origin
                        // (stays on the home page); only ownership is added.
                        if x.name != site.name
                            || x.kind != site.kind
                            || x.ext != site.ext
                            || x.jar != site.jar
                            || x.adult != site.adult
                            || x.searchable != site.searchable
                            || x.hide != site.hide
                        {
                            x.name = site.name;
                            x.kind = site.kind;
                            x.ext = site.ext;
                            x.jar = site.jar;
                            x.adult = site.adult;
                            x.searchable = site.searchable;
                            x.hide = site.hide;
                            if !x.supported() {
                                x.enabled = false;
                            }
                            changed = true;
                        }
                        if x.origin.is_none() {
                            x.origin = Some("TVBox".to_string());
                            changed = true;
                        }
                        if !x.tvbox_config_ids.iter().any(|id| id == config_id) {
                            x.tvbox_config_ids.push(config_id.to_string());
                            changed = true;
                        }
                    }
                    None => {
                        keep_site_keys.insert(site.key.clone());
                        site.tvbox_config_ids = vec![config_id.to_string()];
                        s.state.maccms_sites.push(site);
                        added_sites += 1;
                        changed = true;
                    }
                }
            }
            // Existing live lists in this config gain ownership now;
            // only genuinely new name+address pairs go through the
            // pending fetch.
            let live_pair_set: std::collections::HashSet<(&str, &str)> = live_urls
                .iter()
                .map(|(n, u)| (n.as_str(), u.as_str()))
                .collect();
            for src in &mut s.state.live_sources {
                if src
                    .url
                    .as_deref()
                    .is_some_and(|u| live_pair_set.contains(&(src.name.as_str(), u)))
                {
                    keep_live_ids.insert(src.id.clone());
                    if let Some(u) = &src.url {
                        existing_config_lives.push((src.id.clone(), u.clone()));
                    }
                    if !src.tvbox_config_ids.iter().any(|id| id == config_id) {
                        src.tvbox_config_ids.push(config_id.to_string());
                        changed = true;
                    }
                }
            }
            if changed {
                s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
            }
            s.state
                .live_sources
                .iter()
                .filter_map(|x| x.url.clone().map(|u| (x.name.clone(), u)))
                .collect()
        };

        let pending: Vec<(String, String)> = live_urls
            .into_iter()
            .filter(|(n, u)| !existing_live_pairs.contains(&(n.clone(), u.clone())))
            .take(200)
            .collect();

        let mut eager_loaded: std::collections::HashMap<String, Vec<crate::models::TvChannel>> =
            std::collections::HashMap::new();
        for (_, lurl) in pending.iter().take(2) {
            if let Ok(text) = fetch_tvbox_text(lurl).await {
                let chs = parse_live_channels(&text);
                if !chs.is_empty() {
                    eager_loaded.insert(lurl.clone(), chs);
                    break;
                }
            }
        }

        // Refresh semantics for live lists already known: refetch
        // their channels so a config refresh reflects the current
        // playlist instead of the copy downloaded at first import.
        // A failed / empty fetch keeps the old channels (a transient
        // outage must not blank the list). Bounded parallelism so a
        // config with many live lists does not serialize on timeouts.
        let mut refreshed_channels: std::collections::HashMap<
            String,
            Vec<crate::models::TvChannel>,
        > = std::collections::HashMap::new();
        for chunk in existing_config_lives.chunks(8) {
            let futs = chunk.iter().map(|(id, url)| async move {
                let channels = match fetch_tvbox_text(url).await {
                    Ok(text) => parse_live_channels(&text),
                    Err(_) => Vec::new(),
                };
                (id.clone(), channels)
            });
            for (id, channels) in futures_util::future::join_all(futs).await {
                if !channels.is_empty() {
                    refreshed_channels.insert(id, channels);
                }
            }
        }

        let now = chrono::Utc::now().timestamp_millis();
        let mut added_lives = 0usize;
        {
            let mut s = self.store.write();
            for src in &mut s.state.live_sources {
                if let Some(channels) = refreshed_channels.remove(&src.id) {
                    src.channels = channels;
                    src.updated_at_ms = now;
                }
            }
            for (lname, lurl) in pending {
                let chs = eager_loaded.get(&lurl).cloned().unwrap_or_default();
                let updated_at_ms = if chs.is_empty() { 0 } else { now };
                let src = LivePlaylistSource {
                    id: format!("live_{}", uuid::Uuid::new_v4().simple()),
                    name: lname,
                    url: Some(lurl),
                    channels: chs,
                    updated_at_ms,
                    tvbox_config_ids: vec![config_id.to_string()],
                };
                keep_live_ids.insert(src.id.clone());
                s.state.live_sources.push(src);
                added_lives += 1;
            }
            // Refresh semantics: entries this config owned before but
            // the current content no longer lists lose ownership (and
            // are deleted when no owner remains).
            s.prune_tvbox_membership(config_id, &keep_site_keys, &keep_live_ids);
            s.recount_tvbox_config(config_id);
            s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
        }
        Ok((added_sites, added_lives, total_sites, total_lives))
    }
}


/// Snapshot-safe view of a 点播 site: `ext` and `jar` (may hold
/// subscription URLs) never reach the UI, and code sites do not expose
/// their spider address (`csp_*` api) either. Supported CMS/T4 APIs keep
/// the existing 采集站列表 display behaviour.
fn vod_site_json(site: &MacCmsSite) -> Value {
    json!({
        "key": site.key,
        "name": site.name,
        "api": if site.supported() && site.kind != "jar" && site.kind != "py" && site.kind != "js" { site.api.as_str() } else { "" },
        "adult": site.adult,
        "enabled": site.enabled,
        "origin": site.origin,
        "kind": site.kind,
        "searchable": site.searchable,
        "hide": site.hide,
        "tvboxConfigIds": site.tvbox_config_ids,
    })
}

/// Snapshot-safe view of an imported config: the subscription URL
/// itself is never sent to the UI (only whether refresh is possible).
fn tvbox_config_json(rec: &TvboxConfigRecord) -> Value {
    json!({
        "id": rec.id,
        "name": rec.name,
        "origin": rec.origin,
        "hasUrl": rec.url.as_ref().is_some_and(|u| !u.trim().is_empty()),
        "siteCount": rec.site_count,
        "liveCount": rec.live_count,
        "channelCount": rec.channel_count,
        "importedAtMs": rec.imported_at_ms,
    })
}

fn tvbox_origin(raw: &str, raw_url: &str) -> String {
    match raw.trim() {
        "file" | "url" | "paste" => raw.trim().to_string(),
        _ if !raw_url.trim().is_empty() => "url".to_string(),
        _ => "paste".to_string(),
    }
}

fn live_title_from_url(url: &str, fallback: &str) -> String {
    if let Ok(u) = Url::parse(url.trim()) {
        if let Some(seg) = u.path_segments().and_then(|mut s| s.next_back()) {
            let stem = seg.split('.').next().unwrap_or("").trim();
            if !stem.is_empty() && !stem.eq_ignore_ascii_case("json") && !stem.eq_ignore_ascii_case("index") {
                return stem.to_string();
            }
        }
        if let Some(host) = u.host_str() {
            if !host.is_empty() {
                return host.to_string();
            }
        }
    }
    fallback.to_string()
}

async fn fetch_tvbox_text(raw_url: &str) -> Result<String, (String, String)> {
    let url = raw_url.trim();
    let parsed = Url::parse(url).map_err(|e| ("E_INVALID".into(), format!("链接格式无效：{}", e)))?;
    if !matches!(parsed.scheme(), "http" | "https") {
        return Err(("E_INVALID".into(), "仅支持 http(s) 直播/配置链接".into()));
    }
    let client = crate::net_proxy::apply_proxy_policy(
        reqwest::Client::builder()
            .timeout(std::time::Duration::from_secs(15))
            .user_agent("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"),
    )
    .build()
    .map_err(|e| ("E_NETWORK".into(), e.to_string()))?;
    let resp = client
        .get(url)
        .send()
        .await
        .map_err(|e| ("E_NETWORK".into(), e.to_string()))?;
    if !resp.status().is_success() {
        return Err((
            "E_NETWORK".into(),
            format!("请求失败 HTTP {}", resp.status().as_u16()),
        ));
    }
    resp.text().await.map_err(|e| ("E_NETWORK".into(), e.to_string()))
}
