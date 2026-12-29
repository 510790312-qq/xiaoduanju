use super::helpers::{opt_str_field, str_field, str_vec};
use super::CoreEngine;
use crate::maccms_tvbox::{cms_site_key, normalize_maccms_api};
use crate::models::{
    InstalledPlugin, MacCmsSite, MediaItem, PluginArchive, PluginManifest, PluginSubscription,
    PluginSubscriptionEntry, PluginType, SubscriptionCmsEntry, SubscriptionPluginEntry,
};
use crate::plugin_runtime::{cookie_header_for_url, load_plugin_cookies};
use crate::proxy::{cover_pipeline_required, ProxyTicket};
use crate::security::{is_blocked_private_host, plugin_directory_name, validate_manifest};
use futures_util::stream::{self, StreamExt};
use serde_json::{json, Value};
use std::cmp::Ordering;
use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use url::Url;

const SUBSCRIPTION_CONCURRENCY: usize = 6;

pub(crate) fn compare_versions(a: &str, b: &str) -> Ordering {
    let parse_parts = |s: &str| -> Vec<u64> {
        let trimmed = s.trim().trim_start_matches(['v', 'V']);
        let main = trimmed.split(['-', '+']).next().unwrap_or(trimmed);
        main.split('.')
            .map(|seg| seg.trim().parse::<u64>().unwrap_or(0))
            .collect()
    };
    let pa = parse_parts(a);
    let pb = parse_parts(b);
    let max_len = pa.len().max(pb.len());
    for i in 0..max_len {
        let va = pa.get(i).copied().unwrap_or(0);
        let vb = pb.get(i).copied().unwrap_or(0);
        match va.cmp(&vb) {
            Ordering::Equal => continue,
            other => return other,
        }
    }
    Ordering::Equal
}

pub(crate) fn parse_subscription_entries(val: &Value, base_url: &Url) -> Vec<PluginSubscriptionEntry> {
    subscription_entries(val, Some(base_url))
}

fn subscription_entries(val: &Value, base: Option<&Url>) -> Vec<PluginSubscriptionEntry> {
    let Some(arr) = val.get("plugins").and_then(|v| v.as_array()) else {
        return Vec::new();
    };
    let mut entries = Vec::new();
    let mut seen_urls = HashSet::new();
    for entry in arr {
        let raw_url = entry
            .get("manifest")
            .or_else(|| entry.get("url"))
            .or_else(|| entry.get("downloadUrl"))
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .trim();
        if raw_url.is_empty() {
            continue;
        }
        let Ok(url) = Url::options().base_url(base).parse(raw_url) else {
            continue;
        };
        if !matches!(url.scheme(), "http" | "https") || !url.has_host() {
            continue;
        }
        let resolved_url = url.to_string();
        if !seen_urls.insert(resolved_url.clone()) {
            continue;
        }
        let id = str_field(entry.get("id"));
        let name = str_field(entry.get("name"));
        let author = match entry.get("author") {
            Some(Value::String(s)) => s.trim().to_string(),
            Some(Value::Object(obj)) => str_field(obj.get("name")),
            _ => String::new(),
        };
        let fallback_id = if id.is_empty() {
            resolved_url.rsplit('/').next().unwrap_or("plugin").to_string()
        } else {
            id.clone()
        };
        entries.push(PluginSubscriptionEntry {
            id: fallback_id.clone(),
            name: if name.is_empty() { fallback_id } else { name },
            version: str_field(entry.get("version")),
            description: str_field(entry.get("description").or_else(|| entry.get("desc"))),
            plugin_type: str_field(entry.get("type").or_else(|| entry.get("kind"))),
            url: resolved_url,
            icon: opt_str_field(entry.get("icon")),
            author,
            adult: entry.get("adult").and_then(|v| v.as_bool()).unwrap_or(false),
        });
    }
    entries
}

fn allowed_plugin_url(url: &Url, allow_insecure: bool) -> bool {
    matches!(url.scheme(), "http" | "https")
        && url.has_host()
        && (allow_insecure
            || (url.scheme() == "https"
                && url.port().is_none()
                && url.username().is_empty()
                && url.password().is_none()
                && matches!(url.host(), Some(url::Host::Domain(h)) if !is_blocked_private_host(h.trim_end_matches('.')))))
}

// Filter the addresses used for the actual connection, including redirects.
struct PluginDns;
impl reqwest::dns::Resolve for PluginDns {
    fn resolve(&self, name: reqwest::dns::Name) -> reqwest::dns::Resolving {
        Box::pin(async move {
            let addresses = tokio::net::lookup_host((name.as_str(), 0))
                .await?
                .filter(|addr| !crate::security::is_blocked_ip(addr.ip().to_canonical()))
                .collect::<Vec<_>>();
            if addresses.is_empty() {
                return Err(
                    std::io::Error::new(std::io::ErrorKind::PermissionDenied, "没有可用的公网地址").into(),
                );
            }
            Ok(Box::new(addresses.into_iter()) as reqwest::dns::Addrs)
        })
    }
}

fn build_plugin_http_client(allow_insecure: bool) -> Result<reqwest::Client, (String, String)> {
    let mut builder = reqwest::Client::builder()
        .connect_timeout(std::time::Duration::from_secs(10))
        .timeout(std::time::Duration::from_secs(25))
        .redirect(reqwest::redirect::Policy::custom(move |attempt| {
            if attempt.previous().len() >= 10 || !allowed_plugin_url(attempt.url(), allow_insecure) {
                attempt.error("插件地址重定向被拒绝")
            } else {
                attempt.follow()
            }
        }));
    if !allow_insecure {
        builder = builder.dns_resolver(std::sync::Arc::new(PluginDns));
    }
    crate::net_proxy::apply_proxy_policy(builder)
        .build()
        .map_err(|e| ("E_INTERNAL".into(), e.to_string()))
}

impl CoreEngine {
    // ==================== Image Proxy Helper ====================

    pub(super) fn plugin_dir_path(&self, plugin_id: &str) -> PathBuf {
        self.plugins_dir.join(plugin_directory_name(plugin_id))
    }

    pub(crate) fn proxy_image_if_needed(
        &self,
        plugin: &InstalledPlugin,
        raw_url: &str,
        headers_val: Option<&Value>,
        transform_val: Option<&Value>,
    ) -> String {
        let u = raw_url.trim();
        if u.is_empty() || (!u.starts_with("http://") && !u.starts_with("https://")) {
            return u.to_string();
        }
        let mut headers = HashMap::new();
        if let Some(obj) = headers_val.and_then(|v| v.as_object()) {
            for (k, v) in obj {
                if let Some(vs) = v.as_str() {
                    headers.insert(k.clone(), vs.to_string());
                }
            }
        }
        let transform = transform_val.filter(|v| v.is_object()).cloned();
        let dir = self.plugin_dir_path(&plugin.id);
        let cookies = load_plugin_cookies(&dir);
        if !cookies.is_empty() {
            if let Ok(parsed) = Url::parse(u) {
                let share = plugin.manifest.permissions.cookie_share.as_deref().unwrap_or(&[]);
                if let Some(ck) = cookie_header_for_url(&cookies, &parsed, share) {
                    headers.entry("Cookie".to_string()).or_insert(ck);
                }
            }
        }
        // Anti-hotlink protection on Music / Comic CDNs rejects default Dart UA without browser UA/Referer.
        let lower_u = u.to_ascii_lowercase();
        let needs_anti_hotlink = plugin.manifest.kind == PluginType::Music
            || plugin.manifest.kind == PluginType::Comic
            || lower_u.contains("music.126.net")
            || lower_u.contains(".126.net/")
            || lower_u.contains("y.gtimg.cn")
            || lower_u.contains("kugou.com")
            || lower_u.contains("kgimg.com");
        if needs_anti_hotlink {
            if !headers.keys().any(|k| k.eq_ignore_ascii_case("user-agent")) {
                // Use Chromium desktop UA instead of Safari UA so dynamic CDNs never negotiate HEIC.
                headers.insert(
                    "User-Agent".to_string(),
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36".to_string(),
                );
            }
            if lower_u.contains("126.net") {
                headers
                    .entry("Referer".to_string())
                    .or_insert_with(|| "https://music.163.com/".to_string());
            } else if lower_u.contains("gtimg.cn") || lower_u.contains("qq.com") {
                headers
                    .entry("Referer".to_string())
                    .or_insert_with(|| "https://y.qq.com/".to_string());
            } else if lower_u.contains("kugou") || lower_u.contains("kgimg") {
                headers
                    .entry("Referer".to_string())
                    .or_insert_with(|| "https://www.kugou.com/".to_string());
            }
        }
        let prefers_direct = plugin.manifest.permissions.prefers_direct();
        let needs_cover_crypto = cover_pipeline_required(&lower_u);
        let force_proxy = if prefers_direct {
            crate::net_proxy::should_proxy_external_streams()
        } else {
            crate::net_proxy::should_proxy_external_media()
        };
        if headers.is_empty() && transform.is_none() && !needs_cover_crypto && !force_proxy {
            return u.to_string();
        }
        self.proxy.register_image(ProxyTicket {
            url: u.to_string(),
            headers,
            format: "image".into(),
            image_transform: transform,
            direct: prefers_direct,
            ..Default::default()
        })
    }

    pub(crate) fn proxy_plain_external_image_if_needed(&self, raw_url: &str) -> String {
        let u = raw_url.trim();
        if u.is_empty()
            || (!u.starts_with("http://") && !u.starts_with("https://"))
            || u.starts_with("http://127.0.0.1:")
            || u.starts_with("http://localhost:")
        {
            return u.to_string();
        }
        if !cover_pipeline_required(u) && !crate::net_proxy::should_proxy_external_media() {
            return u.to_string();
        }
        self.proxy.register_image(ProxyTicket {
            url: u.to_string(),
            format: "image".into(),
            ..Default::default()
        })
    }

    pub(super) fn decorate_history_covers(
        &self,
        plugins: &[InstalledPlugin],
        rows: &[crate::models::WatchProgress],
    ) -> Vec<crate::models::WatchProgress> {
        rows.iter()
            .map(|r| {
                let mut next = r.clone();
                if !next.cover.is_empty() && !next.cover.starts_with("http://127.0.0.1:") {
                    if let Some(pl) = plugins.iter().find(|p| p.id == next.plugin_id) {
                        next.cover = self.proxy_image_if_needed(pl, &next.cover, None, None);
                    } else {
                        next.cover = self.proxy_plain_external_image_if_needed(&next.cover);
                    }
                }
                next
            })
            .collect()
    }

    pub(super) fn decorate_favorite_covers(
        &self,
        plugins: &[InstalledPlugin],
        rows: &[crate::models::FavoriteMedia],
    ) -> Vec<crate::models::FavoriteMedia> {
        rows.iter()
            .map(|r| {
                let mut next = r.clone();
                if !next.cover.is_empty() && !next.cover.starts_with("http://127.0.0.1:") {
                    if let Some(pl) = plugins.iter().find(|p| p.id == next.plugin_id) {
                        next.cover = self.proxy_image_if_needed(pl, &next.cover, None, None);
                    } else {
                        next.cover = self.proxy_plain_external_image_if_needed(&next.cover);
                    }
                }
                next
            })
            .collect()
    }

    pub(super) fn normalize_media_items(
        &self,
        val: Option<&Value>,
        plugin: &InstalledPlugin,
    ) -> Vec<MediaItem> {
        let mut out = Vec::new();
        let mut seen = HashSet::new();
        if let Some(arr) = val.and_then(|v| v.as_array()) {
            for x in arr {
                let id = str_field(x.get("id"));
                let title = str_field(x.get("title"));
                if id.is_empty() || title.is_empty() || !seen.insert(id.clone()) {
                    continue;
                }
                let raw_cover = str_field(x.get("cover"));
                let cover = self.proxy_image_if_needed(
                    plugin,
                    &raw_cover,
                    x.get("coverHeaders"),
                    x.get("coverTransform"),
                );
                let remarks = str_field(x.get("remarks"));
                let subtitle = opt_str_field(x.get("subtitle")).or_else(|| {
                    if !remarks.is_empty() {
                        Some(remarks.clone())
                    } else {
                        None
                    }
                });
                let score = match x.get("score") {
                    Some(Value::String(s)) if !s.trim().is_empty() => Some(s.trim().to_string()),
                    Some(Value::Number(n)) => Some(n.to_string()),
                    _ => None,
                };
                out.push(MediaItem {
                    id,
                    plugin_id: plugin.id.clone(),
                    title,
                    cover,
                    remarks,
                    subtitle,
                    score,
                    year: opt_str_field(x.get("year")),
                    rank: x.get("rank").and_then(|v| v.as_i64()).map(|n| n as i32),
                    play_count: opt_str_field(x.get("playCount").or_else(|| x.get("hotText"))),
                    episode_count: x
                        .get("episodeCount")
                        .or_else(|| x.get("totalEps"))
                        .and_then(|v| v.as_i64())
                        .map(|n| n as i32),
                    is_new: x.get("isNew").and_then(|v| v.as_bool()).unwrap_or(false),
                    orientation: opt_str_field(x.get("orientation")),
                    tags: str_vec(x.get("tags")),
                    actors: str_vec(x.get("actors")),
                    badges: str_vec(x.get("badges")),
                    kind: Some(plugin.manifest.kind.clone()),
                });
            }
        }
        out
    }

    // ==================== Plugin Install / Subscription ====================

    pub(super) fn install_plugin_archive_text(
        &self,
        text: &str,
        origin_url: Option<String>,
    ) -> Result<Value, (String, String)> {
        let archive: PluginArchive = serde_json::from_str(text)
            .map_err(|e| ("E_PARSE".into(), format!("无效的 .idjplugin JSON：{}", e)))?;
        let errs = validate_manifest(&archive.manifest, &archive.files);
        if !errs.is_empty() {
            return Err(("E_MANIFEST".into(), errs.join("；")));
        }
        let id = archive.manifest.id.clone();
        let mut s = self.store.write();
        let prev = s.state.plugins.iter().find(|p| p.id == id).cloned();
        let prev_enabled = prev.as_ref().map(|p| p.enabled).unwrap_or(true);
        let prev_settings = prev.as_ref().map(|p| p.settings.clone()).unwrap_or_default();
        let prev_extra_domains = prev.as_ref().map(|p| p.extra_domains.clone()).unwrap_or_default();
        let prev_origin = prev.as_ref().and_then(|p| p.origin_url.clone());
        s.write_plugin_files(&id, text, &archive.files)
            .map_err(|e| ("E_IO".into(), e))?;
        let installed = InstalledPlugin {
            id: id.clone(),
            manifest: archive.manifest,
            enabled: prev_enabled,
            origin_url: origin_url.or(prev_origin),
            settings: prev_settings,
            extra_domains: prev_extra_domains,
            cached_categories: Vec::new(),
            installed_at_ms: chrono::Utc::now().timestamp_millis(),
            last_latency_ms: None,
            last_error: None,
        };
        s.state.plugins.retain(|p| p.id != id);
        s.state.plugins.push(installed.clone());
        s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
        self.push_log(
            &id,
            "OK",
            &format!(
                "安装插件 {} v{}",
                installed.manifest.name, installed.manifest.version
            ),
        );
        Ok(json!({ "installed": [installed] }))
    }

    /// Parses a subscription catalog without installing anything. Entries are
    /// deduplicated by id (first wins); manifest URLs resolve against the
    /// subscription URL. A missing name stays empty — the UI shows
    /// 「未命名订阅源」 instead of exposing the URL.
    fn parse_subscription_catalog(
        val: &Value,
        base: &Url,
    ) -> (String, Vec<SubscriptionPluginEntry>, Vec<SubscriptionCmsEntry>) {
        let name = str_field(val.get("name"));
        let mut plugins: Vec<SubscriptionPluginEntry> = Vec::new();
        if let Some(arr) = val.get("plugins").and_then(|v| v.as_array()) {
            for entry in arr {
                let mut murl = str_field(entry.get("manifest"));
                if murl.is_empty() {
                    murl = str_field(entry.get("url"));
                }
                if murl.is_empty() {
                    continue;
                }
                let Ok(full) = base.join(&murl) else { continue };
                let manifest = full.to_string();
                let mut id = str_field(entry.get("id"));
                if id.is_empty() {
                    // Legacy entries without an id: deterministic placeholder,
                    // patched to the real plugin id once the user installs it.
                    use std::collections::hash_map::DefaultHasher;
                    use std::hash::{Hash, Hasher};
                    let mut h = DefaultHasher::new();
                    manifest.hash(&mut h);
                    id = format!("sub-entry-{:x}", h.finish());
                }
                let entry_name = str_field(entry.get("name"));
                let cand = SubscriptionPluginEntry {
                    name: if entry_name.is_empty() { id.clone() } else { entry_name },
                    id,
                    manifest,
                    kind: opt_str_field(entry.get("type")),
                    adult: entry.get("adult").and_then(|v| v.as_bool()),
                    version: opt_str_field(entry.get("version")),
                    description: opt_str_field(entry.get("description")),
                };
                // 同 id 只留一条：优先非成人（隐藏时仍可见，与安卓 distinct 口径一致），
                // 同为成人/非成人时留版本高的。
                if let Some(prev) = plugins.iter_mut().find(|p| p.id == cand.id) {
                    let prev_adult = prev.adult.unwrap_or(false);
                    let cand_adult = cand.adult.unwrap_or(false);
                    let replace = (prev_adult && !cand_adult)
                        || (prev_adult == cand_adult
                            && compare_versions(
                                cand.version.as_deref().unwrap_or(""),
                                prev.version.as_deref().unwrap_or(""),
                            ) == Ordering::Greater);
                    if replace {
                        *prev = cand;
                    }
                    continue;
                }
                plugins.push(cand);
            }
        }
        let mut cms: Vec<SubscriptionCmsEntry> = Vec::new();
        if let Some(arr) = val.get("cms").and_then(|v| v.as_array()) {
            for c in arr {
                let api = normalize_maccms_api(&str_field(c.get("api")));
                if Url::parse(&api).is_err() {
                    continue;
                }
                let cand = SubscriptionCmsEntry {
                    name: str_field(c.get("name")),
                    api,
                    adult: c.get("adult").and_then(|v| v.as_bool()),
                };
                if let Some(prev) = cms.iter_mut().find(|x| x.api == cand.api) {
                    if prev.adult.unwrap_or(false) && !cand.adult.unwrap_or(false) {
                        *prev = cand;
                    }
                    continue;
                }
                cms.push(cand);
            }
        }
        (name, plugins, cms)
    }

    /// Adds selected catalog CMS entries to the site list (dedup by key/api).
    fn add_subscription_cms(&self, entries: &[SubscriptionCmsEntry], origin_name: &str) -> usize {
        let mut added = 0usize;
        let mut s = self.store.write();
        let allow_insecure = s.state.settings.allow_insecure_plugin_urls;
        for c in entries {
            let api = normalize_maccms_api(&c.api);
            let Ok(u) = Url::parse(&api) else { continue };
            if !allow_insecure && is_blocked_private_host(u.host_str().unwrap_or("")) {
                continue;
            }
            let key = cms_site_key(&api);
            if let Some(existing) = s
                .state
                .maccms_sites
                .iter_mut()
                .find(|x| x.key == key || normalize_maccms_api(&x.api) == api)
            {
                // Checking a site that only exists as a TVBox import
                // promotes it to a subscription CMS site (home page),
                // keeping its TVBox config membership.
                if existing.is_tvbox() {
                    existing.origin = Some(origin_name.to_string());
                    existing.enabled = true;
                    added += 1;
                }
                continue;
            }
            s.state.maccms_sites.push(MacCmsSite {
                key,
                name: if c.name.trim().is_empty() {
                    u.host_str().unwrap_or("采集站").to_string()
                } else {
                    c.name.clone()
                },
                api,
                adult: c.adult.unwrap_or(false),
                enabled: true,
                origin: Some(origin_name.to_string()),
                ..Default::default()
            });
            added += 1;
        }
        if added > 0 {
            let _ = s.save();
        }
        added
    }

    /// Installs only the entries the user checked inside one subscription
    /// (plugins by catalog id, CMS sites by api). Already-installed entries
    /// are reinstalled/updated in place.
    pub(super) async fn install_subscription_selection(
        &self,
        url_str: &str,
        plugin_ids: &[String],
        cms_apis: &[String],
    ) -> Result<Value, (String, String)> {
        let sub = self
            .store
            .read()
            .state
            .subscriptions
            .iter()
            .find(|x| x.url == url_str)
            .cloned()
            .ok_or(("E_NOT_FOUND".into(), "订阅不存在，请先添加或同步订阅".into()))?;
        if sub.plugins.is_empty() && sub.cms.is_empty() {
            return Err(("E_NOT_FOUND".into(), "订阅目录为空，请先同步该订阅".into()));
        }
        let mut installed_list: Vec<Value> = Vec::new();
        let mut failed: Vec<Value> = Vec::new();
        for pid in plugin_ids {
            let Some(entry) = sub.plugins.iter().find(|p| &p.id == pid) else {
                failed.push(json!({ "id": pid, "error": "目录中不存在该插件" }));
                continue;
            };
            match self.install_from_url(&entry.manifest, false).await {
                Ok(res) => {
                    if let Some(arr) = res.get("installed").and_then(|v| v.as_array()) {
                        // Patch placeholder catalog ids to the real plugin id
                        // so installed counts stay exact.
                        for inst in arr {
                            let real_id = str_field(inst.get("id"));
                            if !real_id.is_empty() && real_id != entry.id {
                                let mut s = self.store.write();
                                if let Some(stored) =
                                    s.state.subscriptions.iter_mut().find(|x| x.url == url_str)
                                {
                                    if let Some(e) =
                                        stored.plugins.iter_mut().find(|p| p.id == entry.id)
                                    {
                                        e.id = real_id;
                                        let real_name =
                                            str_field(inst.pointer("/manifest/name"));
                                        if !real_name.is_empty() {
                                            e.name = real_name;
                                        }
                                        e.version =
                                            opt_str_field(inst.pointer("/manifest/version"));
                                    }
                                }
                                let _ = s.save();
                            }
                        }
                        if arr.is_empty() {
                            failed.push(json!({ "id": pid, "error": "该条目不是可安装的插件包" }));
                        }
                        installed_list.extend(arr.clone());
                    } else {
                        failed.push(json!({ "id": pid, "error": "该条目不是可安装的插件包" }));
                    }
                }
                Err((_, msg)) => failed.push(json!({ "id": pid, "error": msg })),
            }
        }
        let cms_selected: Vec<SubscriptionCmsEntry> = sub
            .cms
            .iter()
            .filter(|c| cms_apis.iter().any(|a| normalize_maccms_api(a) == c.api))
            .cloned()
            .collect();
        let cms_added = if cms_selected.is_empty() {
            0
        } else {
            self.add_subscription_cms(&cms_selected, &sub.name)
        };
        Ok(json!({
            "installed": installed_list,
            "cmsAdded": cms_added,
            "failed": failed,
        }))
    }

    async fn fetch_plugin_url_text(&self, url_str: &str) -> Result<(Url, String), (String, String)> {
        let parsed =
            Url::parse(url_str).map_err(|_| ("E_PARSE".into(), "请输入有效的 HTTP/HTTPS 链接".into()))?;
        let allow_insecure = self.store.read().state.settings.allow_insecure_plugin_urls;
        if !allowed_plugin_url(&parsed, allow_insecure) {
            return Err((
                "E_PERMISSION".into(),
                "请使用无凭证的公网 HTTPS 插件地址，自建服务请检查订阅安全设置".into(),
            ));
        }
        let client = build_plugin_http_client(allow_insecure)?;
        let resp = client
            .get(parsed.clone())
            .send()
            .await
            .map_err(|e| ("E_NETWORK".into(), e.to_string()))?;
        if !resp.status().is_success() {
            return Err((
                "E_NETWORK".into(),
                format!("远端返回 HTTP {}", resp.status().as_u16()),
            ));
        }
        let text = resp
            .text()
            .await
            .map_err(|e| ("E_NETWORK".into(), e.to_string()))?;
        Ok((parsed, text))
    }

    pub(super) async fn install_single_plugin_url(&self, url_str: &str) -> Result<Value, (String, String)> {
        let (parsed, text) = self.fetch_plugin_url_text(url_str).await?;
        let val: Value = serde_json::from_str(&text)
            .map_err(|e| ("E_PARSE".into(), format!("远端内容不是有效 JSON：{}", e)))?;
        if val.get("manifest").is_some() && val.get("files").is_some() {
            return self.install_plugin_archive_text(&text, Some(url_str.to_string()));
        }
        if val.get("schema").is_some() && val.get("entry").is_some() {
            let manifest: PluginManifest =
                serde_json::from_value(val).map_err(|e| ("E_MANIFEST".into(), e.to_string()))?;
            let entry_url = parsed
                .join(&manifest.entry)
                .map_err(|e| ("E_PARSE".into(), e.to_string()))?;
            let (_, script) = self.fetch_plugin_url_text(entry_url.as_str()).await?;
            let mut files = HashMap::new();
            files.insert(manifest.entry.clone(), script);
            let archive = PluginArchive { manifest, files };
            let arch_text =
                serde_json::to_string(&archive).map_err(|e| ("E_INTERNAL".into(), e.to_string()))?;
            return self.install_plugin_archive_text(&arch_text, Some(url_str.to_string()));
        }
        Err(("E_PARSE".into(), "无法识别的插件包或 manifest 格式".into()))
    }

    pub(super) async fn install_local_plugin_text(
        &self,
        text: &str,
        origin: Option<String>,
    ) -> Result<Value, (String, String)> {
        let text = text.trim().trim_start_matches('\u{feff}');
        let val: Value = serde_json::from_str(text)
            .map_err(|e| ("E_PARSE".into(), format!("无效的插件或订阅 JSON：{e}")))?;
        if val.get("manifest").is_none() && (val.get("plugins").is_some() || val.get("cms").is_some()) {
            return self.install_local_subscription(&val).await;
        }
        self.install_plugin_archive_text(text, origin)
    }

    // Local files and pasted JSON have no refresh URL: one-time import only.
    // Never resolve a relative plugin URL against a file path, or persist
    // that path as an online feed. CMS sites are kept and added like the
    // online catalog path; online subscriptions go through the catalog
    // case in `install_from_url` (nothing auto-installs there).
    async fn install_local_subscription(&self, val: &Value) -> Result<Value, (String, String)> {
        let cms_total = val["cms"].as_array().map_or(0, Vec::len);
        let total = val["plugins"].as_array().map_or(0, Vec::len);
        let entries = subscription_entries(val, None);
        // CMS apis are absolute; a dummy base only satisfies the catalog parser.
        let dummy = Url::parse("https://localhost/").unwrap();
        let (sub_name, _catalog_plugins, catalog_cms) = Self::parse_subscription_catalog(val, &dummy);
        if entries.is_empty() && catalog_cms.is_empty() {
            let reason = if total == 0 && cms_total == 0 {
                "订阅中没有可安装的插件"
            } else if total > 0 {
                "本地订阅需要完整插件链接，含相对路径的订阅请通过在线地址导入"
            } else {
                "订阅中没有有效的采集站地址"
            };
            return Err(("E_PARSE".into(), reason.into()));
        }
        let urls: Vec<_> = entries.iter().map(|e| e.url.clone()).collect();
        let mut results = stream::iter(urls)
            .map(|u| async move { self.install_single_plugin_url(&u).await })
            .buffer_unordered(SUBSCRIPTION_CONCURRENCY);
        let mut installed = Vec::new();
        let mut failed = 0;
        let mut first_error = None;
        while let Some(result) = results.next().await {
            match result {
                Ok(v) => {
                    if let Some(items) = v["installed"].as_array() {
                        installed.extend(items.iter().cloned());
                    }
                }
                Err(err) => {
                    failed += 1;
                    first_error.get_or_insert(err);
                }
            }
        }
        let cms_added = if catalog_cms.is_empty() {
            0
        } else {
            self.add_subscription_cms(&catalog_cms, &sub_name)
        };
        if installed.is_empty() && cms_added == 0 && !entries.is_empty() {
            let (code, reason) = first_error.unwrap_or_else(|| ("E_PARSE".into(), "无可用插件".into()));
            return Err((code, format!("未安装任何插件，失败 {failed} 个：{reason}")));
        }
        Ok(json!({
            "installed": installed,
            "failed": failed, "skipped": total - entries.len(), "cmsAdded": cms_added,
            "oneTime": true
        }))
    }

    /// `auto_install` only affects subscription JSON: when false (the default
    /// everywhere in the UI) adding/refreshing a subscription stores its
    /// catalog and installs nothing; a single plugin/manifest URL is an
    /// explicit install and always installs. Upstream auto-update of
    /// already-installed plugins lives in `refresh_one_subscription`.
    pub(super) async fn install_from_url(
        &self,
        url_str: &str,
        auto_install: bool,
    ) -> Result<Value, (String, String)> {
        let (parsed, text) = self.fetch_plugin_url_text(url_str).await?;
        let val: Value = serde_json::from_str(&text)
            .map_err(|e| ("E_PARSE".into(), format!("远端内容不是有效 JSON：{}", e)))?;

        // Case 1: Single `.idjplugin` archive
        if val.get("manifest").is_some() && val.get("files").is_some() {
            return self.install_plugin_archive_text(&text, Some(url_str.to_string()));
        }
        // Case 2: Single `manifest.json`
        if val.get("schema").is_some() && val.get("entry").is_some() {
            let manifest: PluginManifest =
                serde_json::from_value(val).map_err(|e| ("E_MANIFEST".into(), e.to_string()))?;
            let entry_url = parsed
                .join(&manifest.entry)
                .map_err(|e| ("E_PARSE".into(), e.to_string()))?;
            let (_, script) = self.fetch_plugin_url_text(entry_url.as_str()).await?;
            let mut files = HashMap::new();
            files.insert(manifest.entry.clone(), script);
            let archive = PluginArchive { manifest, files };
            let arch_text =
                serde_json::to_string(&archive).map_err(|e| ("E_INTERNAL".into(), e.to_string()))?;
            return self.install_plugin_archive_text(&arch_text, Some(url_str.to_string()));
        }
        // Case 3: Subscription JSON `{ name, plugins: [...], cms: [...] }`.
        // Default (`auto_install == false`): store the catalog only — the user
        // checks entries inside the subscription to install them.
        if val.get("plugins").and_then(|v| v.as_array()).is_some()
            || val.get("cms").and_then(|v| v.as_array()).is_some()
        {
            let (sub_name, catalog_plugins, catalog_cms) =
                Self::parse_subscription_catalog(&val, &parsed);
            let plugin_count = catalog_plugins.len();
            let cms_count = catalog_cms.len();
            let show_adult = self.store.read().state.settings.show_adult;
            let hidden_plugin_count = if show_adult {
                0
            } else {
                catalog_plugins.iter().filter(|p| p.adult.unwrap_or(false)).count()
            };
            let hidden_cms_count = if show_adult {
                0
            } else {
                catalog_cms.iter().filter(|c| c.adult.unwrap_or(false)).count()
            };
            {
                let mut s = self.store.write();
                s.state.subscriptions.retain(|x| x.url != url_str);
                s.state.subscriptions.push(PluginSubscription {
                    url: url_str.to_string(),
                    name: sub_name.clone(),
                    updated_at_ms: chrono::Utc::now().timestamp_millis(),
                    plugin_count,
                    cms_count,
                    plugins: catalog_plugins.clone(),
                    cms: catalog_cms.clone(),
                    entries: parse_subscription_entries(&val, &parsed),
                    last_error: None,
                });
                let _ = s.save();
            }
            let mut installed_list = Vec::new();
            let mut cms_added = 0usize;
            if auto_install {
                let ids: Vec<String> = catalog_plugins.iter().map(|p| p.id.clone()).collect();
                let apis: Vec<String> = catalog_cms.iter().map(|c| c.api.clone()).collect();
                if let Ok(res) = Box::pin(self.install_subscription_selection(url_str, &ids, &apis)).await {
                    if let Some(arr) = res.get("installed").and_then(|v| v.as_array()) {
                        installed_list = arr.clone();
                    }
                    cms_added = res.get("cmsAdded").and_then(|v| v.as_u64()).unwrap_or(0) as usize;
                }
            }
            return Ok(json!({
                "installed": installed_list,
                "cmsAdded": cms_added,
                "autoInstall": auto_install,
                "subscription": {
                    "name": sub_name,
                    "pluginCount": plugin_count,
                    "cmsCount": cms_count,
                    "hiddenPluginCount": hidden_plugin_count,
                    "hiddenCmsCount": hidden_cms_count,
                },
            }));
        }
        Err(("E_PARSE".into(), "无法识别的插件或订阅格式".into()))
    }

    async fn refresh_one_subscription(
        &self,
        url_str: &str,
        install_all: bool,
    ) -> (usize, usize, Option<String>) {
        let now_ms = chrono::Utc::now().timestamp_millis();
        let fetched = match self.fetch_plugin_url_text(url_str).await {
            Ok(ok) => ok,
            Err((_, msg)) => {
                let mut s = self.store.write();
                if let Some(sub) = s.state.subscriptions.iter_mut().find(|x| x.url == url_str) {
                    sub.last_error = Some(msg.clone());
                    sub.updated_at_ms = now_ms;
                    let _ = s.save();
                }
                return (0, 1, Some(msg));
            }
        };
        let (parsed, text) = fetched;
        let val: Value = match serde_json::from_str(&text) {
            Ok(v) => v,
            Err(e) => {
                let msg = format!("订阅 JSON 解析失败：{}", e);
                let mut s = self.store.write();
                if let Some(sub) = s.state.subscriptions.iter_mut().find(|x| x.url == url_str) {
                    sub.last_error = Some(msg.clone());
                    sub.updated_at_ms = now_ms;
                    let _ = s.save();
                }
                return (0, 1, Some(msg));
            }
        };
        if val.get("plugins").and_then(|v| v.as_array()).is_none()
            && val.get("cms").and_then(|v| v.as_array()).is_none()
        {
            let msg = "订阅文件缺少 plugins 列表".to_string();
            let mut s = self.store.write();
            if let Some(sub) = s.state.subscriptions.iter_mut().find(|x| x.url == url_str) {
                sub.last_error = Some(msg.clone());
                sub.updated_at_ms = now_ms;
                let _ = s.save();
            }
            return (0, 1, Some(msg));
        }

        let sub_name = val
            .get("name")
            .and_then(|v| v.as_str())
            .filter(|s| !s.trim().is_empty())
            .map(|s| s.trim().to_string());
        let entries = parse_subscription_entries(&val, &parsed);
        // Keep the customized catalog (plugins/cms, selection UI + counts)
        // in sync with the upstream entries view on every refresh.
        let (_, catalog_plugins, catalog_cms) = Self::parse_subscription_catalog(&val, &parsed);
        let cms_origin = sub_name.clone().unwrap_or_default();
        let installed_versions: HashMap<String, String> = {
            let mut s = self.store.write();
            if let Some(sub) = s.state.subscriptions.iter_mut().find(|x| x.url == url_str) {
                if let Some(n) = sub_name {
                    sub.name = n;
                }
                sub.entries = entries.clone();
                sub.plugins = catalog_plugins.clone();
                sub.cms = catalog_cms.clone();
                sub.cms_count = catalog_cms.len();
                sub.plugin_count = catalog_plugins.len();
                sub.updated_at_ms = now_ms;
                sub.last_error = None;
            } else {
                s.state.subscriptions.push(PluginSubscription {
                    url: url_str.to_string(),
                    name: sub_name.unwrap_or_else(|| "插件订阅".to_string()),
                    updated_at_ms: now_ms,
                    plugin_count: catalog_plugins.len(),
                    cms_count: catalog_cms.len(),
                    plugins: catalog_plugins.clone(),
                    cms: catalog_cms.clone(),
                    entries: entries.clone(),
                    last_error: None,
                });
            }
            let _ = s.save();
            s.state
                .plugins
                .iter()
                .map(|p| (p.id.clone(), p.manifest.version.clone()))
                .collect()
        };

        let to_install: Vec<String> = entries
            .iter()
            .filter(|e| !e.url.is_empty())
            .filter(|e| {
                if install_all {
                    match installed_versions.get(&e.id) {
                        None => true,
                        Some(cur_ver) => {
                            e.version.is_empty() || compare_versions(&e.version, cur_ver) == Ordering::Greater
                        }
                    }
                } else if let Some(cur_ver) = installed_versions.get(&e.id) {
                    !e.version.is_empty() && compare_versions(&e.version, cur_ver) == Ordering::Greater
                } else {
                    false
                }
            })
            .map(|e| e.url.clone())
            .collect();

        if install_all && !catalog_cms.is_empty() {
            self.add_subscription_cms(&catalog_cms, &cms_origin);
        }
        if to_install.is_empty() {
            return (0, 0, None);
        }

        let results: Vec<Result<Value, (String, String)>> = stream::iter(to_install)
            .map(|u| async move { self.install_single_plugin_url(&u).await })
            .buffer_unordered(SUBSCRIPTION_CONCURRENCY)
            .collect()
            .await;

        let mut updated = 0usize;
        let mut failed = 0usize;
        for r in results {
            match r {
                Ok(_) => updated += 1,
                Err(_) => failed += 1,
            }
        }
        (updated, failed, None)
    }

    pub(super) async fn refresh_subscriptions_concurrent(
        &self,
        single_url: Option<&str>,
        install_all: bool,
    ) -> Result<Value, (String, String)> {
        let urls: Vec<String> = if let Some(u) = single_url.filter(|s| !s.trim().is_empty()) {
            vec![u.trim().to_string()]
        } else {
            self.store
                .read()
                .state
                .subscriptions
                .iter()
                .map(|x| x.url.clone())
                .collect()
        };

        let outcomes: Vec<(usize, usize, Option<String>)> = stream::iter(urls)
            .map(|u| async move { self.refresh_one_subscription(&u, install_all).await })
            .buffer_unordered(SUBSCRIPTION_CONCURRENCY)
            .collect()
            .await;

        let mut total_refreshed = 0usize;
        let mut total_failed = 0usize;
        let mut first_error: Option<String> = None;
        for (ok, fail, err) in outcomes {
            total_refreshed += ok;
            total_failed += fail;
            if first_error.is_none() {
                first_error = err;
            }
        }
        let now_ms = chrono::Utc::now().timestamp_millis();
        let subs_snapshot = {
            let mut s = self.store.write();
            if single_url.is_none() {
                s.state.settings.last_auto_refresh_subs_ms = now_ms;
                let _ = s.save();
            }
            s.state.subscriptions.clone()
        };
        Ok(json!({
            "refreshed": total_refreshed,
            "failed": total_failed,
            "error": first_error,
            "lastAutoRefreshSubsMs": now_ms,
            "subscriptions": subs_snapshot,
        }))
    }

    pub(super) async fn check_plugin_updates(&self) -> Result<Value, (String, String)> {
        let (plugins, sub_entries_by_id): (Vec<InstalledPlugin>, HashMap<String, PluginSubscriptionEntry>) = {
            let s = self.store.read();
            let mut best: HashMap<String, PluginSubscriptionEntry> = HashMap::new();
            for sub in &s.state.subscriptions {
                for entry in &sub.entries {
                    if entry.id.is_empty() || entry.url.is_empty() || entry.version.is_empty() {
                        continue;
                    }
                    let replace = match best.get(&entry.id) {
                        None => true,
                        Some(prev) => compare_versions(&entry.version, &prev.version) == Ordering::Greater,
                    };
                    if replace {
                        best.insert(entry.id.clone(), entry.clone());
                    }
                }
            }
            // Legacy catalog-only subscriptions (pre-entries) still count.
            for sub in &s.state.subscriptions {
                for entry in &sub.plugins {
                    let version = entry.version.clone().unwrap_or_default();
                    if entry.id.is_empty() || entry.manifest.is_empty() || version.is_empty() {
                        continue;
                    }
                    let cand = PluginSubscriptionEntry {
                        id: entry.id.clone(),
                        name: entry.name.clone(),
                        version,
                        description: entry.description.clone().unwrap_or_default(),
                        plugin_type: entry.kind.clone().unwrap_or_default(),
                        url: entry.manifest.clone(),
                        icon: None,
                        author: String::new(),
                        adult: entry.adult.unwrap_or(false),
                    };
                    let replace = match best.get(&cand.id) {
                        None => true,
                        Some(prev) => compare_versions(&cand.version, &prev.version) == Ordering::Greater,
                    };
                    if replace {
                        best.insert(cand.id.clone(), cand);
                    }
                }
            }
            (s.state.plugins.clone(), best)
        };

        let results: Vec<Option<Value>> = stream::iter(plugins)
            .map(|pl| {
                let sub_entry = sub_entries_by_id.get(&pl.id).cloned();
                async move {
                    let mut best_ver = pl.manifest.version.clone();
                    let mut best_url = String::new();
                    let mut best_changelog = String::new();

                    if let Some(entry) = sub_entry {
                        if compare_versions(&entry.version, &best_ver) == Ordering::Greater {
                            best_ver = entry.version;
                            best_url = entry.url;
                            best_changelog = entry.description;
                        }
                    }

                    if let Some(update_url) = pl
                        .manifest
                        .update
                        .as_ref()
                        .and_then(|u| u.url.as_deref())
                        .map(str::trim)
                        .filter(|u| !u.is_empty())
                    {
                        if let Ok((parsed, text)) = self.fetch_plugin_url_text(update_url).await {
                            if let Ok(val) = serde_json::from_str::<Value>(&text) {
                                let candidate = extract_update_candidate(&pl.id, &val, &parsed, update_url);
                                if let Some((ver, dl_url, notes)) = candidate {
                                    if compare_versions(&ver, &best_ver) == Ordering::Greater
                                        && !dl_url.is_empty()
                                    {
                                        best_ver = ver;
                                        best_url = dl_url;
                                        best_changelog = notes;
                                    }
                                }
                            }
                        }
                    }

                    if compare_versions(&best_ver, &pl.manifest.version) == Ordering::Greater
                        && !best_url.is_empty()
                    {
                        Some(json!({
                            "id": pl.id,
                            "name": pl.manifest.name,
                            "currentVersion": pl.manifest.version,
                            "latestVersion": best_ver,
                            "downloadUrl": best_url,
                            "changelog": best_changelog,
                        }))
                    } else {
                        None
                    }
                }
            })
            .buffer_unordered(SUBSCRIPTION_CONCURRENCY)
            .collect()
            .await;

        let updates: Vec<Value> = results.into_iter().flatten().collect();
        Ok(json!(updates))
    }

    pub(crate) fn load_plugin_bundle(
        &self,
        pid: &str,
    ) -> Result<(InstalledPlugin, String, PathBuf), (String, String)> {
        let s = self.store.read();
        let pl = s
            .state
            .plugins
            .iter()
            .find(|x| x.id == pid)
            .cloned()
            .ok_or(("E_NOT_FOUND".into(), format!("插件 {} 不存在", pid)))?;
        let script = s.read_plugin_entry(&pl).map_err(|e| ("E_IO".into(), e))?;
        let dir = s.plugin_dir(&pl.id);
        Ok((pl, script, dir))
    }
}

#[cfg(test)]
mod subscription_catalog_tests {
    use super::*;

    #[test]
    fn catalog_parse_dedups_and_resolves_without_installing() {
        let val: Value = serde_json::from_str(
            r#"{
                "plugins": [
                    {"id":"demo","name":"Demo","manifest":"plugins/demo/manifest.json","type":"video","version":"1.2.0"},
                    {"id":"demo","name":"Dupe","manifest":"plugins/dupe/manifest.json"},
                    {"id":"bad"},
                    {"manifest":"https://cdn.example.org/a.idjplugin"}
                ],
                "cms": [
                    {"name":"站","api":"https://cms.example.org/api.php/provide/vod/"},
                    {"name":"站2","api":"https://cms.example.org/api.php/provide/vod/"},
                    {"api":"not a url"}
                ]
            }"#,
        )
        .unwrap();
        let base = Url::parse("https://example.org/sub/list.json").unwrap();
        let (name, plugins, cms) = CoreEngine::parse_subscription_catalog(&val, &base);
        // Missing name stays empty so the UI shows 「未命名订阅源」, not the URL.
        assert_eq!(name, "");
        assert_eq!(plugins.len(), 2);
        assert_eq!(plugins[0].id, "demo");
        assert_eq!(
            plugins[0].manifest,
            "https://example.org/sub/plugins/demo/manifest.json"
        );
        assert_eq!(plugins[0].version.as_deref(), Some("1.2.0"));
        // Id-less legacy entry gets a stable placeholder id.
        assert!(plugins[1].id.starts_with("sub-entry-"));
        assert_eq!(cms.len(), 1);
        assert_eq!(cms[0].name, "站");
    }
}

fn extract_update_candidate(
    plugin_id: &str,
    val: &Value,
    base_url: &Url,
    source_url: &str,
) -> Option<(String, String, String)> {
    // 1. Archive `.idjplugin` (`{ manifest: { version }, files }`)
    if let Some(manifest) = val.get("manifest").and_then(|v| v.as_object()) {
        let ver = manifest
            .get("version")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .trim()
            .to_string();
        if !ver.is_empty() {
            let notes = manifest
                .get("changelog")
                .or_else(|| manifest.get("description"))
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .trim()
                .to_string();
            return Some((ver, source_url.to_string(), notes));
        }
    }
    // 2. Manifest or update descriptor (`{ version, url/downloadUrl/manifest, changelog }`)
    if let Some(ver) = val
        .get("version")
        .and_then(|v| v.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        let dl_raw = val
            .get("downloadUrl")
            .or_else(|| val.get("url"))
            .or_else(|| val.get("manifest"))
            .and_then(|v| v.as_str())
            .map(str::trim)
            .filter(|s| !s.is_empty());
        let dl_url = match dl_raw {
            Some(raw) => base_url
                .join(raw)
                .map(|u| u.to_string())
                .unwrap_or_else(|_| raw.to_string()),
            None => source_url.to_string(),
        };
        let notes = val
            .get("changelog")
            .or_else(|| val.get("releaseNotes"))
            .or_else(|| val.get("notes"))
            .or_else(|| val.get("description"))
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .trim()
            .to_string();
        return Some((ver.to_string(), dl_url, notes));
    }
    // 3. Subscription JSON containing `plugins` array
    if val.get("plugins").and_then(|v| v.as_array()).is_some() {
        let entries = parse_subscription_entries(val, base_url);
        if let Some(hit) = entries
            .into_iter()
            .find(|e| e.id == plugin_id && !e.version.is_empty())
        {
            return Some((hit.version, hit.url, hit.description));
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn compares_semver_versions_accurately() {
        assert_eq!(compare_versions("1.2.0", "1.1.9"), Ordering::Greater);
        assert_eq!(compare_versions("v2.0", "1.9.9"), Ordering::Greater);
        assert_eq!(compare_versions("1.0.10", "1.0.2"), Ordering::Greater);
        assert_eq!(compare_versions("1.2", "1.2.0"), Ordering::Equal);
        assert_eq!(compare_versions("1.0.0", "1.0.1"), Ordering::Less);
    }

    #[test]
    fn parses_subscription_entries_with_relative_urls() {
        let base = Url::parse("https://plugins.example.com/feed/subscription.json").unwrap();
        let val = json!({
            "name": "测试订阅",
            "plugins": [
                {
                    "id": "com.demo.a",
                    "name": "短剧A",
                    "version": "1.3.0",
                    "type": "shortdrama",
                    "description": "热门短剧",
                    "manifest": "a/manifest.json",
                    "author": { "name": "Alice" }
                },
                {
                    "id": "com.demo.b",
                    "name": "长剧B",
                    "version": "2.0.1",
                    "type": "video",
                    "url": "https://cdn.example.com/b.idjplugin",
                    "author": "Bob"
                }
            ]
        });
        let entries = parse_subscription_entries(&val, &base);
        assert_eq!(entries.len(), 2);
        assert_eq!(entries[0].url, "https://plugins.example.com/feed/a/manifest.json");
        assert_eq!(entries[0].author, "Alice");
        assert_eq!(entries[0].plugin_type, "shortdrama");
        assert_eq!(entries[1].url, "https://cdn.example.com/b.idjplugin");
        assert_eq!(entries[1].author, "Bob");
    }
    #[test]
    fn subscription_catalog_counts_reconcile_with_hidden() {
        // 同 id 成人+非成人只留非成人（隐藏时可见），同 id 双非成人留高版本，
        // 采集站同 api 只留非成人；总数 = 可见 + 隐藏。
        let base = Url::parse("https://plugins.example.com/feed/subscription.json").unwrap();
        let val = json!({
            "name": "计数订阅",
            "plugins": [
                {"id": "a", "name": "A成人", "manifest": "a1.json", "adult": true, "version": "9.0"},
                {"id": "a", "name": "A", "manifest": "a2.json", "version": "1.0"},
                {"id": "b", "name": "B旧", "manifest": "b1.json", "version": "1.0"},
                {"id": "b", "name": "B新", "manifest": "b2.json", "version": "2.0"},
                {"id": "c", "name": "C成人", "manifest": "c.json", "adult": true}
            ],
            "cms": [
                {"name": "站成人", "api": "https://cms.example.com/api.php", "adult": true},
                {"name": "站", "api": "https://cms.example.com/api.php"},
                {"name": "成人站", "api": "https://adult.example.com/api.php", "adult": true}
            ]
        });
        let (_, plugins, cms) = CoreEngine::parse_subscription_catalog(&val, &base);
        assert_eq!(plugins.len(), 3);
        assert_eq!(plugins.iter().filter(|p| !p.adult.unwrap_or(false)).count(), 2);
        assert_eq!(plugins.iter().find(|p| p.id == "b").unwrap().name, "B新");
        assert_eq!(cms.len(), 2);
        assert_eq!(cms.iter().filter(|c| !c.adult.unwrap_or(false)).count(), 1);
        let entries = parse_subscription_entries(&val, &base);
        assert_eq!(entries.iter().filter(|e| e.adult).count(), 2);
    }

    #[test]
    fn local_subscription_rpc_handles_paste_file_mixed_and_unsupported_entries() {
        let tmp = std::env::temp_dir().join(format!("idj_sub_{}", uuid::Uuid::new_v4()));
        let engine = CoreEngine::init(tmp.clone()).unwrap();
        for (doc, reason) in [
            (json!({"plugins":[]}), "没有可安装"),
            (json!({"plugins":[{"url":"relative.json"}]}), "在线地址"),
            (
                json!({"plugins":[{"url":"http://127.0.0.1:1/demo"}]}),
                "未安装任何插件",
            ),
        ] {
            let r = engine.invoke(
                "plugin.install_text",
                json!({"text":doc.to_string(),"originUrl":"paste"}),
            );
            assert!(r.error.unwrap().message.contains(reason));
        }
        assert!(engine.store.read().state.subscriptions.is_empty());
        // CMS-only local subscription: sites are kept and added one-time.
        let cms_only = engine.invoke(
            "plugin.install_text",
            json!({"text":json!({"plugins":[],"cms":[{"name":"站","api":"https://example.org/api.php"}]}).to_string(),"originUrl":"paste"}),
        );
        assert!(cms_only.ok, "{:?}", cms_only.error);
        assert_eq!(cms_only.data.unwrap()["cmsAdded"], 1);
        // Use a loopback-only fake feed. No third-party plugin or external request is involved.
        engine.store.write().state.settings.allow_insecure_plugin_urls = true;
        let listener = engine
            .rt
            .block_on(tokio::net::TcpListener::bind("127.0.0.1:0"))
            .unwrap();
        let root = format!("http://{}", listener.local_addr().unwrap());
        let app = axum::Router::new()
            .route("/feed", axum::routing::get(|| async { r#"{"plugins":[{"manifest":"demo"}]}"# }))
            .route("/demo", axum::routing::get(|| async {
                json!({"manifest":{"schema":1,"id":"com.test.sub","name":"Demo","type":"video",
                    "author":{"name":"QA"},"version":"1.0.0","minAppVersion":"1.0","adult":false,
                    "permissions":{"http":["example.com"]},"entry":"main.js","capabilities":["home","detail","play"]},
                    "files":{"main.js":"export default {};"}}).to_string()
            }));
        let server = engine
            .rt
            .spawn(async move { axum::serve(listener, app).await.unwrap() });
        let doc = json!({"plugins":[{"url":format!("{root}/demo")},{"manifest":format!("{root}/demo")},
            {"downloadUrl":format!("{root}/missing")},{"url":"relative.json"}],"cms":[{}]});
        let path = tmp.join("subscription.json");
        let text = format!("\u{feff}{doc}");
        std::fs::write(&path, &text).unwrap();
        for r in [
            engine.invoke("plugin.install_text", json!({"text":text,"originUrl":"paste"})),
            engine.invoke("plugin.install_file", json!({"path":path})),
        ] {
            assert!(r.ok, "{:?}", r.error);
            let result = r.data.unwrap();
            assert_eq!(result["installed"][0]["id"], "com.test.sub");
            assert_eq!(result["failed"], 1);
            assert_eq!(result["skipped"], 2);
            assert_eq!(result["cmsAdded"], 0);
            assert_eq!(result["oneTime"], true);
        }
        assert!(engine.store.read().state.subscriptions.is_empty());
        let online = engine.invoke("plugin.install_url", json!({"url":format!("{root}/feed")}));
        assert!(online.ok, "{:?}", online.error);
        assert_eq!(engine.store.read().state.subscriptions.len(), 1);
        assert_eq!(engine.store.read().state.plugins.len(), 1);
        server.abort();
        drop(engine);
        let _ = std::fs::remove_dir_all(tmp);
    }
}
