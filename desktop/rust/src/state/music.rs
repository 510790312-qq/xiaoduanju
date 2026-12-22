use super::helpers::{
    extract_headers_map, opt_str_field, parse_lyrics_value, str_field, str_vec,
    track_cover_field,
};
use super::CoreEngine;
use crate::library::trim_btreemap_ts;
use crate::models::{
    InstalledPlugin, MusicChart, MusicPlaylist, MusicPluginConfig, MusicResolveResult, MusicTrack, PluginType,
};
use crate::music_runtime::{
    fetch_lrclib_lyrics, invoke_lx_source, invoke_musicfree, lx_declared_qualities,
    nas_fetch_tracks, nas_resolve_stream, parse_lx_header,
};
use crate::maccms_tvbox::parse_lenient_json;
use crate::plugin_runtime::invoke_idj1;
use crate::proxy::ProxyTicket;
use crate::security::{is_blocked_private_host, is_safe_playback_url};
use crate::sync::music::canonical_track_key;
use futures_util::future::join_all;
use futures_util::stream::{FuturesUnordered, StreamExt};
use std::future::Future;
use std::pin::Pin;
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant};
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};
use url::Url;


/// Short-lived cache of resolved stream URLs. Replaying a track (or the
/// Dart side prefetching the next queue track) must not re-walk every
/// source again — that serial walk was why pressing play took so long to
/// produce sound. Complete lines are cached for 5 minutes (signed URLs
/// expire), preview lines only 60s so a login/import can take effect.
fn music_resolve_cache() -> &'static Mutex<HashMap<String, (Instant, Duration, Value)>> {
    static CACHE: OnceLock<Mutex<HashMap<String, (Instant, Duration, Value)>>> = OnceLock::new();
    CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

fn music_resolve_cache_key(plugin_id: &str, track: &Value, quality: &str) -> String {
    format!(
        "{}|{}|{}|{}",
        plugin_id,
        str_field(track.get("id")),
        str_field(track.get("extraHash")),
        quality
    )
}

fn music_resolve_cache_get(key: &str) -> Option<Value> {
    let mut cache = music_resolve_cache().lock().ok()?;
    let (at, ttl, val) = cache.get(key)?;
    if at.elapsed() >= *ttl {
        cache.remove(key);
        return None;
    }
    Some(val.clone())
}

fn music_resolve_cache_put(key: String, val: Value) {
    let ttl = if str_field(val.get("entitlement")) == "preview" {
        Duration::from_secs(60)
    } else {
        Duration::from_secs(300)
    };
    if let Ok(mut cache) = music_resolve_cache().lock() {
        cache.retain(|_, (at, ttl, _)| at.elapsed() < *ttl);
        if cache.len() > 256 {
            cache.clear();
        }
        cache.insert(key, (Instant::now(), ttl, val));
    }
}

/// Parsed 青听 (QingMusic) audio-source config: header metadata plus the
/// declared platform lines. The published config format is a JS-style
/// header comment (`@name`/`@version`/`@author`) followed by JSON
/// `{ "lines": [{ id, name, enabled, searchApi, detailApi, levels }] }`.
/// The config itself carries no endpoint or code — `searchApi`/`detailApi`
/// name adapters built into the 青听 app — so on PC each line is served by
/// delegating to the matching installed platform music plugin (see
/// `qingtin_delegate_plugin`); lines without a delegate stay listed and
/// toggleable but yield no results.
pub(super) struct QingtinConfig {
    pub name: String,
    pub version: String,
    pub author: String,
    pub lines: Vec<Value>,
}

pub(super) fn parse_qingtin_config(text: &str) -> Option<QingtinConfig> {
    let mut name = String::new();
    let mut version = String::new();
    let mut author = String::new();
    for line in text.lines().take(40) {
        let t = line.trim().trim_start_matches(['/', '*', ' ']);
        for (key, slot) in [
            ("@name", &mut name),
            ("@version", &mut version),
            ("@author", &mut author),
        ] {
            if let Some(rest) = t.strip_prefix(key) {
                let v = rest.trim();
                if !v.is_empty() && slot.is_empty() {
                    *slot = v.to_string();
                }
            }
        }
    }
    let start = text.find(['{', '['])?;
    let val = parse_lenient_json(&text[start..]).ok()?;
    let lines: Vec<Value> = if let Some(arr) = val.get("lines").and_then(|v| v.as_array()) {
        arr.clone()
    } else if let Some(arr) = val.as_array() {
        arr.clone()
    } else if val.get("searchApi").is_some() || val.get("detailApi").is_some() {
        vec![val.clone()]
    } else {
        return None;
    };
    // Require the 青听 adapter fields so a MusicFree plugins.json (bare
    // array of {name,url,...}) is never misread as a 青听 config.
    let lines: Vec<Value> = lines
        .into_iter()
        .filter(|l| l.get("searchApi").is_some() || l.get("detailApi").is_some())
        .collect();
    if lines.is_empty() {
        return None;
    }
    Some(QingtinConfig {
        name: if name.is_empty() {
            "青听音源".to_string()
        } else {
            name
        },
        version: if version.is_empty() {
            "1.0.0".to_string()
        } else {
            version
        },
        author,
        lines,
    })
}

/// 青听 line platform code stored on an imported source (`script` holds the
/// line JSON; capabilities carry `qt:<code>` as a fallback).
fn qingtin_line_code(src: &MusicPluginConfig) -> String {
    if let Ok(v) = serde_json::from_str::<Value>(&src.script) {
        let id = str_field(v.get("id")).to_ascii_lowercase();
        if !id.is_empty() {
            return id;
        }
    }
    src.capabilities
        .iter()
        .find_map(|c| c.strip_prefix("qt:").map(|s| s.to_ascii_lowercase()))
        .unwrap_or_default()
}

/// Installed idj1 music plugin that can serve a 青听 platform line.
/// 青听 configs declare lines only; search/playback run through the user's
/// own platform plugin for that line (wy 网易 / tx QQ / kg 酷狗 / qs 汽水).
fn qingtin_delegate_matches(code: &str, plugin_id: &str) -> bool {
    let id = plugin_id.to_ascii_lowercase();
    match code {
        "wy" => id.contains("netease") || id.contains("163"),
        "tx" => id.ends_with(".qq") || id.contains("qqmusic") || id.contains(".qq."),
        "kg" => id.contains("kugou"),
        "qs" => id.contains("qishui") || id.contains("luna"),
        "kw" => id.contains("kuwo"),
        "mg" => id.contains("migu"),
        "bili" => id.contains("bilibili") || id.contains("bili"),
        _ => false,
    }
}


/// Classify a resolved stream as "full" | "preview" | "unknown".
///
/// The old code treated a missing entitlement as "full", so unauthenticated
/// official-platform trial streams (30s) were presented as complete audio —
/// the user reported every line in the picker playing only 30 seconds.
/// Now only an explicit full declaration counts as full; trial markers in
/// the entitlement/quality/url, trial flags, or a stream duration that is
/// a small fraction of the track duration (Android parity rule) mark a
/// preview, and everything else stays honestly "unknown".
fn classify_stream_entitlement(
    ent: &str,
    quality: &str,
    url: &str,
    trial_flag: bool,
    stream_dur_sec: f64,
    expected_dur_ms: i64,
) -> &'static str {
    let ent_l = ent.trim().to_ascii_lowercase();
    let q_l = quality.to_ascii_lowercase();
    let url_l = url.to_ascii_lowercase();
    let preview_marker = |t: &str| {
        t.contains("preview") || t.contains("trial") || t.contains("试听")
    };
    if trial_flag || preview_marker(&ent_l) || preview_marker(&q_l) {
        return "preview";
    }
    // Trial URLs commonly carry a path segment like /trial/ or ?trial=1;
    // avoid matching song titles that merely contain the substring.
    if url_l.contains("/trial/") || url_l.contains("trial=1") || url_l.contains("/preview/") {
        return "preview";
    }
    let expected_sec = expected_dur_ms as f64 / 1000.0;
    if expected_sec > 75.0
        && (10.0..=65.0).contains(&stream_dur_sec)
        && stream_dur_sec < expected_sec * 0.55
    {
        return "preview";
    }
    if ent_l == "full" || ent_l == "complete" {
        return "full";
    }
    "unknown"
}

fn entitlement_rank(ent: &str) -> u8 {
    match ent {
        "full" => 0,
        "unknown" => 1,
        _ => 2,
    }
}

/// Track duration from plugin payloads. Recommendation/daily payloads use
/// varying keys (`durationMs`, `dt`, "03:33" strings); reading only a
/// numeric `duration` dropped the length, which disabled the Dart-side
/// trial-stream upgrade that compares stream vs track duration.
fn parse_track_duration_ms(o: &Value) -> i64 {
    for key in ["durationMs", "duration_ms", "duration", "dt", "length", "time"] {
        match o.get(key) {
            Some(Value::Number(n)) => {
                if let Some(d) = n.as_f64() {
                    if d > 0.0 {
                        return if d > 10_000.0 { d as i64 } else { (d * 1000.0) as i64 };
                    }
                }
            }
            Some(Value::String(t)) => {
                let parts: Vec<&str> = t.trim().split(':').collect();
                if parts.len() == 2 || parts.len() == 3 {
                    let mut sec = 0i64;
                    let mut ok = true;
                    for part in &parts {
                        match part.trim().parse::<i64>() {
                            Ok(v) => sec = sec * 60 + v,
                            Err(_) => { ok = false; break; }
                        }
                    }
                    if ok && sec > 0 {
                        return sec * 1000;
                    }
                } else if let Ok(d) = t.trim().parse::<f64>() {
                    if d > 0.0 {
                        return if d > 10_000.0 { d as i64 } else { (d * 1000.0) as i64 };
                    }
                }
            }
            _ => {}
        }
    }
    0
}

/// Stream duration declared by a resolve payload, in seconds (0 = absent).
fn stream_duration_sec(o: &Value) -> f64 {
    for key in ["trialDuration", "previewDuration", "streamDuration", "durationSec", "duration"] {
        if let Some(d) = o.get(key).and_then(|v| v.as_f64()) {
            if d > 0.0 {
                return if d > 10_000.0 { d / 1000.0 } else { d };
            }
        }
    }
    0.0
}

/// MusicFree quality keys are low/standard/high/super; map the canonical
/// quality ids (and per-source picks) onto them.
fn musicfree_quality(quality: &str) -> &'static str {
    match quality {
        "low" => "low",
        "standard" => "standard",
        "high" | "320k" | "exhigh" => "high",
        "super" | "lossless" | "flac" | "hires" | "flac24bit" => "super",
        _ => "high",
    }
}

/// LX quality ids are 128k/320k/flac/flac24bit; map canonical ids onto them
/// and pass per-source picks through unchanged.
fn lx_quality_id(quality: &str) -> &'static str {
    match quality {
        "128k" | "standard" | "low" => "128k",
        "320k" | "high" | "exhigh" => "320k",
        "flac" | "lossless" => "flac",
        "flac24bit" | "hires" => "flac24bit",
        _ => "320k",
    }
}

fn quality_label_for(id: &str) -> String {
    match id {
        "standard" => "标准 128k".into(),
        "high" => "极高 320k".into(),
        "lossless" => "无损 FLAC".into(),
        "hires" => "Hi-Res".into(),
        "128k" => "标准 128k".into(),
        "320k" => "极高 320k".into(),
        "flac" => "无损 FLAC".into(),
        "flac24bit" => "Hi-Res 24bit".into(),
        "low" => "流畅".into(),
        "super" => "无损 / 超高".into(),
        "original" => "原流".into(),
        other => other.to_string(),
    }
}

impl CoreEngine {
    // ==================== Unified Music Hub ====================

    fn qingtin_delegate_plugin(&self, code: &str, cap: &str) -> Option<InstalledPlugin> {
        self.enabled_idj1_music_plugins(cap, None)
            .into_iter()
            .find(|p| qingtin_delegate_matches(code, &p.id))
    }

    pub(super) fn list_music_sources(&self) -> Value {
        let s = self.store.read();
        let mut out = Vec::new();
        for p in &s.state.plugins {
            if p.manifest.kind != PluginType::Music {
                continue;
            }
            let prof = s.state.account_profiles.get(&p.id);
            out.push(json!({
                "id": p.id,
                "name": p.manifest.name,
                "protocol": "idj1",
                "version": p.manifest.version,
                "author": p.manifest.author.name,
                "enabled": p.enabled,
                "capabilities": p.manifest.capabilities,
                "allowsLogin": p.manifest.permissions.login.unwrap_or(false),
                "supportsQrLogin": p.manifest.permissions.login.unwrap_or(false)
                    && p.manifest.capabilities.iter().any(|c| c == "authQrStart")
                    && p.manifest.capabilities.iter().any(|c| c == "authQrPoll"),
                "profile": prof
            }));
        }
        for m in &s.state.music_plugins {
            out.push(json!({
                "id": m.id,
                "name": m.name,
                "protocol": m.protocol,
                "version": m.version,
                "author": m.author,
                "enabled": m.enabled,
                "capabilities": m.capabilities,
                "allowsLogin": false,
                "supportsQrLogin": false,
                "profile": Value::Null
            }));
        }
        json!({ "sources": out })
    }

    pub(super) fn enabled_idj1_music_plugins(
        &self,
        cap: &str,
        filter_pid: Option<&str>,
    ) -> Vec<InstalledPlugin> {
        let s = self.store.read();
        s.state
            .plugins
            .iter()
            .filter(|p| {
                p.enabled
                    && p.manifest.kind == PluginType::Music
                    && (filter_pid.is_none() || filter_pid == Some(p.id.as_str()))
                    && (cap.is_empty() || p.manifest.capabilities.iter().any(|c| c == cap))
            })
            .cloned()
            .collect()
    }

    pub(super) fn parse_idj1_tracks(
        &self,
        raw: Option<&Value>,
        plugin: &InstalledPlugin,
        limit: usize,
    ) -> Vec<MusicTrack> {
        let mut out = Vec::new();
        let mut seen = HashSet::new();
        let Some(arr) = raw.and_then(|v| v.as_array()) else {
            return out;
        };
        for o in arr.iter().take(limit) {
            let sid = str_field(o.get("id"));
            let title = str_field(o.get("title").or_else(|| o.get("name")));
            if sid.is_empty() || title.is_empty() || !seen.insert(sid.clone()) {
                continue;
            }
            let artist = opt_str_field(o.get("artist").or_else(|| o.get("singer")))
                .unwrap_or_else(|| "未知歌手".to_string());
            let album = str_field(o.get("album").or_else(|| o.get("albumName")));
            let raw_cover = track_cover_field(o);
            let cover = self.proxy_image_if_needed(&plugin, &raw_cover, None, None);
            let duration_ms = parse_track_duration_ms(o);
            let quality_label = opt_str_field(o.get("quality")).unwrap_or_else(|| "标准".to_string());
            let ent = str_field(o.get("entitlement")).to_ascii_lowercase();
            let entitlement =
                classify_stream_entitlement(&ent, &quality_label, "", false, 0.0, duration_ms)
                    .to_string();
            let mut stream_headers = HashMap::new();
            if let Some(h) = o.get("headers").and_then(|v| v.as_object()) {
                for (k, v) in h {
                    if let Some(vs) = v.as_str() {
                        stream_headers.insert(k.clone(), vs.to_string());
                    }
                }
            }
            out.push(MusicTrack {
                id: sid,
                plugin_id: plugin.id.clone(),
                platform: plugin.manifest.name.clone(),
                title,
                artist,
                album,
                cover,
                duration_ms,
                quality_label,
                entitlement,
                extra_hash: opt_str_field(o.get("extraHash")),
                artist_id: opt_str_field(o.get("artistId")),
                album_id: opt_str_field(o.get("albumId")),
                lx_platform: opt_str_field(o.get("lxPlatform")).map(|s| s.to_ascii_lowercase()),
                stream_url: opt_str_field(o.get("url")),
                stream_headers,
                raw: Some(o.clone()),
            });
        }
        out
    }

    pub(super) async fn music_charts(&self, filter_pid: Option<&str>) -> Result<Value, (String, String)> {
        let targets = self.enabled_idj1_music_plugins("charts", filter_pid);
        let futs = targets.into_iter().map(|pl| async move {
            let Ok((_, script, dir)) = self.load_plugin_bundle(&pl.id) else {
                return Vec::new();
            };
            let Ok(raw) = invoke_idj1(
                pl.clone(),
                script,
                dir,
                "charts".into(),
                json!({ "limit": 10 }),
                self.log_sink(),
            )
            .await
            else {
                return Vec::new();
            };
            let arr = raw
                .get("items")
                .and_then(|v| v.as_array())
                .or_else(|| raw.as_array())
                .cloned()
                .unwrap_or_default();
            let mut charts = Vec::new();
            for o in arr.iter().take(10) {
                let cid = str_field(o.get("id"));
                let name = str_field(o.get("name"));
                if cid.is_empty() || name.is_empty() {
                    continue;
                }
                let tracks = self.parse_idj1_tracks(o.get("tracks"), &pl, 100);
                let mut covers = Vec::new();
                let main_cov = self.proxy_image_if_needed(&pl, &track_cover_field(o), None, None);
                if !main_cov.is_empty() {
                    covers.push(main_cov);
                }
                for t in &tracks {
                    if !t.cover.is_empty() && !covers.contains(&t.cover) {
                        covers.push(t.cover.clone());
                        if covers.len() >= 4 {
                            break;
                        }
                    }
                }
                charts.push(MusicChart {
                    id: cid,
                    plugin_id: pl.id.clone(),
                    plugin_name: pl.manifest.name.clone(),
                    name,
                    subtitle: opt_str_field(o.get("subtitle").or_else(|| o.get("updateFrequency")))
                        .unwrap_or_else(|| pl.manifest.name.clone()),
                    updated_label: opt_str_field(o.get("updatedLabel"))
                        .unwrap_or_else(|| "实时更新".to_string()),
                    covers,
                    tracks,
                });
            }
            charts
        });
        let all: Vec<MusicChart> = join_all(futs).await.into_iter().flatten().collect();
        Ok(json!({ "charts": all }))
    }

    fn parse_idj1_playlists(&self, raw: &Value, pl: &InstalledPlugin, limit: usize) -> Vec<MusicPlaylist> {
        let arr = raw
            .get("items")
            .and_then(|v| v.as_array())
            .or_else(|| raw.as_array())
            .cloned()
            .unwrap_or_default();
        let mut list = Vec::new();
        for item in arr.iter().take(limit) {
            let rid = str_field(item.get("id"));
            let name = str_field(item.get("name"));
            if rid.is_empty() || name.is_empty() {
                continue;
            }
            let tracks = self.parse_idj1_tracks(item.get("tracks"), pl, 200);
            let cnt = item
                .get("trackCount")
                .and_then(|v| v.as_u64())
                .map(|n| n as usize)
                .unwrap_or(tracks.len());
            let play_count_text = str_field(item.get("playCountText"));
            let subtitle = opt_str_field(item.get("subtitle")).unwrap_or_else(|| {
                if play_count_text.is_empty() {
                    pl.manifest.name.clone()
                } else {
                    format!("{} · {}", pl.manifest.name, play_count_text)
                }
            });
            list.push(MusicPlaylist {
                id: rid,
                plugin_id: pl.id.clone(),
                plugin_name: pl.manifest.name.clone(),
                name,
                subtitle,
                cover: self.proxy_image_if_needed(pl, &track_cover_field(item), None, None),
                track_count: cnt,
                play_count_text,
                is_subscribed: item
                    .get("isSubscribed")
                    .and_then(|v| v.as_bool())
                    .unwrap_or(false),
                created_at_ms: 0,
                tracks,
            });
        }
        list
    }

    pub(super) async fn music_playlists(&self, filter_pid: Option<&str>) -> Result<Value, (String, String)> {
        let targets = self.enabled_idj1_music_plugins("playlists", filter_pid);
        let futs = targets.into_iter().map(|pl| async move {
            let Ok((_, script, dir)) = self.load_plugin_bundle(&pl.id) else {
                return (Vec::new(), false);
            };
            let Ok(raw) = invoke_idj1(
                pl.clone(),
                script,
                dir,
                "playlists".into(),
                json!({ "limit": 12 }),
                self.log_sink(),
            )
            .await
            else {
                return (Vec::new(), false);
            };
            let personalized = raw.get("personalized").and_then(|v| v.as_bool()).unwrap_or(false);
            let list = self.parse_idj1_playlists(&raw, &pl, 12);
            (list, personalized)
        });
        let res = join_all(futs).await;
        let mut playlists = Vec::new();
        let mut personalized = false;
        for (l, p) in res {
            playlists.extend(l);
            personalized |= p;
        }
        Ok(json!({ "playlists": playlists, "personalized": personalized }))
    }

    pub(super) async fn music_search_playlists(
        &self,
        query: &str,
        filter_pid: Option<&str>,
        limit: usize,
    ) -> Result<Value, (String, String)> {
        let q = query.trim();
        if q.is_empty() {
            return Ok(json!({ "playlists": [], "onlineSources": 0 }));
        }
        let per_limit = limit.clamp(4, 30);
        let targets = self.enabled_idj1_music_plugins("searchPlaylists", filter_pid);
        let online_sources = targets.len();
        let q_owned = q.to_string();
        let futs = targets.into_iter().map(|pl| {
            let kw = q_owned.clone();
            async move {
                let Ok((_, script, dir)) = self.load_plugin_bundle(&pl.id) else {
                    return Vec::new();
                };
                let Ok(raw) = invoke_idj1(
                    pl.clone(),
                    script,
                    dir,
                    "searchPlaylists".into(),
                    json!({ "keyword": kw, "page": 1, "limit": per_limit }),
                    self.log_sink(),
                )
                .await
                else {
                    return Vec::new();
                };
                self.parse_idj1_playlists(&raw, &pl, per_limit)
            }
        });
        let batches = join_all(futs).await;
        let mut playlists = Vec::new();
        let mut seen = HashSet::new();
        for batch in batches {
            for pl in batch {
                let key = format!("{}:{}", pl.plugin_id, pl.id);
                if seen.insert(key) {
                    playlists.push(pl);
                }
            }
        }
        Ok(json!({ "playlists": playlists, "onlineSources": online_sources }))
    }

    pub(super) async fn music_playlist_detail(&self, pid: &str, id: &str) -> Result<Value, (String, String)> {
        let (plugin, script, dir) = self.load_plugin_bundle(pid)?;
        let raw = invoke_idj1(
            plugin.clone(),
            script,
            dir,
            "playlistDetail".into(),
            json!({ "id": id }),
            self.log_sink(),
        )
        .await?;
        let arr_val = raw.get("tracks").or_else(|| raw.get("items")).or(Some(&raw));
        let tracks = self.parse_idj1_tracks(arr_val, &plugin, 500);
        Ok(json!({ "tracks": tracks }))
    }

    pub(super) async fn music_daily(&self) -> Result<Value, (String, String)> {
        let targets = self.enabled_idj1_music_plugins("daily", None);
        for pl in targets {
            if let Ok((_, script, dir)) = self.load_plugin_bundle(&pl.id) {
                if let Ok(raw) = invoke_idj1(
                    pl.clone(),
                    script,
                    dir,
                    "daily".into(),
                    json!({ "limit": 30 }),
                    self.log_sink(),
                )
                .await
                {
                    let tracks = self.parse_idj1_tracks(raw.get("items"), &pl, 30);
                    if !tracks.is_empty() {
                        let personalized = raw.get("personalized").and_then(|v| v.as_bool()).unwrap_or(false);
                        return Ok(json!({
                            "tracks": tracks,
                            "personalized": personalized,
                            "pluginName": pl.manifest.name
                        }));
                    }
                }
            }
        }
        Ok(json!({ "tracks": [], "personalized": false, "pluginName": "" }))
    }

    pub(super) async fn music_fm(&self) -> Result<Value, (String, String)> {
        let targets = self.enabled_idj1_music_plugins("fm", None);
        for pl in targets {
            if let Ok((_, script, dir)) = self.load_plugin_bundle(&pl.id) {
                if let Ok(raw) = invoke_idj1(
                    pl.clone(),
                    script,
                    dir,
                    "fm".into(),
                    json!({ "limit": 15 }),
                    self.log_sink(),
                )
                .await
                {
                    let tracks = self.parse_idj1_tracks(raw.get("items"), &pl, 15);
                    if !tracks.is_empty() {
                        let personalized = raw.get("personalized").and_then(|v| v.as_bool()).unwrap_or(false);
                        let label = opt_str_field(raw.get("sourceLabel"))
                            .unwrap_or_else(|| format!("{} 私人 FM", pl.manifest.name));
                        return Ok(json!({
                            "tracks": tracks,
                            "personalized": personalized,
                            "sourceLabel": label
                        }));
                    }
                }
            }
        }
        Ok(json!({ "tracks": [], "personalized": false, "sourceLabel": "私人 FM" }))
    }

    pub(super) async fn music_account_playlists(&self) -> Result<Value, (String, String)> {
        let targets = self.enabled_idj1_music_plugins("accountPlaylists", None);
        let mut all = Vec::new();
        for pl in targets {
            if !self.store.read().state.account_profiles.contains_key(&pl.id) {
                continue;
            }
            if let Ok((_, script, dir)) = self.load_plugin_bundle(&pl.id) {
                if let Ok(raw) = invoke_idj1(
                    pl.clone(),
                    script,
                    dir,
                    "accountPlaylists".into(),
                    json!({}),
                    self.log_sink(),
                )
                .await
                {
                    let arr = raw
                        .get("items")
                        .and_then(|v| v.as_array())
                        .or_else(|| raw.as_array())
                        .cloned()
                        .unwrap_or_default();
                    for item in arr.iter().take(60) {
                        let rid = str_field(item.get("id"));
                        let name = str_field(item.get("name"));
                        if rid.is_empty() || name.is_empty() {
                            continue;
                        }
                        let tracks = self.parse_idj1_tracks(item.get("tracks"), &pl, 200);
                        let cnt = item
                            .get("trackCount")
                            .and_then(|v| v.as_u64())
                            .map(|n| n as usize)
                            .unwrap_or(tracks.len());
                        all.push(MusicPlaylist {
                            id: rid,
                            plugin_id: pl.id.clone(),
                            plugin_name: pl.manifest.name.clone(),
                            name,
                            subtitle: format!("{} · 云端歌单 · {} 首", pl.manifest.name, cnt),
                            cover: self.proxy_image_if_needed(&pl, &track_cover_field(item), None, None),
                            track_count: cnt,
                            play_count_text: String::new(),
                            is_subscribed: item
                                .get("isSubscribed")
                                .and_then(|v| v.as_bool())
                                .unwrap_or(false),
                            created_at_ms: 0,
                            tracks,
                        });
                    }
                }
            }
        }
        Ok(json!({ "playlists": all }))
    }

    pub(super) async fn music_artist(
        &self,
        pid: &str,
        id: &str,
        name: &str,
    ) -> Result<Value, (String, String)> {
        let (plugin, script, dir) = self.load_plugin_bundle(pid)?;
        let raw = invoke_idj1(
            plugin.clone(),
            script,
            dir,
            "artist".into(),
            json!({ "id": id, "name": name }),
            self.log_sink(),
        )
        .await?;
        let songs = self.parse_idj1_tracks(raw.get("hotSongs").or_else(|| raw.get("tracks")), &plugin, 100);
        let artist_cover = self.proxy_image_if_needed(&plugin, &track_cover_field(&raw), None, None);
        let albums = match raw.get("albums").and_then(|v| v.as_array()) {
            Some(arr) => Value::Array(
                arr.iter()
                    .map(|item| {
                        if let Some(obj) = item.as_object() {
                            let mut cloned = obj.clone();
                            let raw_c = track_cover_field(item);
                            if !raw_c.is_empty() {
                                cloned.insert(
                                    "cover".to_string(),
                                    Value::String(self.proxy_image_if_needed(&plugin, &raw_c, None, None)),
                                );
                            }
                            Value::Object(cloned)
                        } else {
                            item.clone()
                        }
                    })
                    .collect(),
            ),
            None => json!([]),
        };
        Ok(json!({
            "id": opt_str_field(raw.get("id")).unwrap_or_else(|| id.to_string()),
            "name": opt_str_field(raw.get("name")).unwrap_or_else(|| name.to_string()),
            "cover": artist_cover,
            "bio": str_field(raw.get("bio")),
            "hotSongs": songs,
            "albums": albums
        }))
    }

    pub(super) async fn music_album(
        &self,
        pid: &str,
        id: &str,
        name: &str,
        artist: &str,
    ) -> Result<Value, (String, String)> {
        let (plugin, script, dir) = self.load_plugin_bundle(pid)?;
        let raw = invoke_idj1(
            plugin.clone(),
            script,
            dir,
            "album".into(),
            json!({ "id": id, "name": name, "artist": artist }),
            self.log_sink(),
        )
        .await?;
        let tracks = self.parse_idj1_tracks(raw.get("tracks").or_else(|| raw.get("items")), &plugin, 200);
        let album_cover = self.proxy_image_if_needed(&plugin, &track_cover_field(&raw), None, None);
        Ok(json!({
            "id": opt_str_field(raw.get("id")).unwrap_or_else(|| id.to_string()),
            "name": opt_str_field(raw.get("name")).unwrap_or_else(|| name.to_string()),
            "artist": opt_str_field(raw.get("artist")).unwrap_or_else(|| artist.to_string()),
            "cover": album_cover,
            "releaseDate": str_field(raw.get("releaseDate")),
            "description": str_field(raw.get("description")),
            "tracks": tracks
        }))
    }

    pub(super) async fn import_music_url(
        &self,
        url_str: &str,
        kind_hint: &str,
    ) -> Result<Value, (String, String)> {
        let parsed = Url::parse(url_str).map_err(|_| ("E_PARSE".into(), "音乐源链接无效".into()))?;
        if is_blocked_private_host(parsed.host_str().unwrap_or("")) {
            return Err(("E_PERMISSION".into(), "禁止内网地址".into()));
        }
        let client = crate::net_proxy::apply_proxy_policy(
            reqwest::Client::builder()
                .connect_timeout(std::time::Duration::from_secs(10))
                .timeout(std::time::Duration::from_secs(25)),
        )
        .build()
        .map_err(|e| ("E_INTERNAL".into(), e.to_string()))?;
        let text = client
            .get(parsed)
            .send()
            .await
            .map_err(|e| ("E_NETWORK".into(), e.to_string()))?
            .text()
            .await
            .map_err(|e| ("E_NETWORK".into(), e.to_string()))?;

        // 青听 audio-source config (explicit kind, or auto-detected lines JSON)
        if kind_hint == "qingtin" || parse_qingtin_config(&text).is_some() {
            return self.install_qingtin_config(&text, Some(url_str.to_string()));
        }
        // Check if it's an idj1 music `.idjplugin` archive or subscription first
        if let Ok(val) = serde_json::from_str::<Value>(&text) {
            if val.get("manifest").is_some() && val.get("files").is_some() {
                return self.install_plugin_archive_text(&text, Some(url_str.to_string()));
            }
            if let Some(arr) = val.get("plugins").and_then(|v| v.as_array()) {
                let mut imported = Vec::new();
                for item in arr {
                    if let Some(u) = item.get("url").and_then(|v| v.as_str()) {
                        if let Ok(js_resp) = client.get(u).send().await {
                            if let Ok(js_text) = js_resp.text().await {
                                if let Ok(cfg) = self
                                    .install_music_script(&js_text, "musicfree", Some(u.to_string()))
                                    .await
                                {
                                    imported.push(cfg);
                                }
                            }
                        }
                    }
                }
                return Ok(json!({ "imported": imported }));
            }
        }
        let protocol = if kind_hint == "lx" || kind_hint == "musicfree" {
            kind_hint
        } else if text.contains("globalThis.lx") || text.contains("lx.on") {
            "lx"
        } else {
            "musicfree"
        };
        let one = self
            .install_music_script(&text, protocol, Some(url_str.to_string()))
            .await?;
        Ok(json!({ "imported": [one] }))
    }

    pub(super) async fn install_music_script(
        &self,
        script: &str,
        protocol: &str,
        source_url: Option<String>,
    ) -> Result<Value, (String, String)> {
        if protocol == "qingtin" {
            return self.install_qingtin_config(script, source_url);
        }
        // MusicFree plugins.json pasted/picked as a file: fetch each plugin
        // script it lists, same as importing the plugins.json link.
        if protocol == "musicfree" {
            if let Ok(val) = serde_json::from_str::<Value>(script) {
                if let Some(arr) = val.get("plugins").and_then(|v| v.as_array()) {
                    let client = crate::net_proxy::apply_proxy_policy(
                        reqwest::Client::builder()
                            .connect_timeout(std::time::Duration::from_secs(10))
                            .timeout(std::time::Duration::from_secs(25)),
                    )
                    .build()
                    .map_err(|e| ("E_INTERNAL".into(), e.to_string()))?;
                    let mut imported = Vec::new();
                    for item in arr {
                        if let Some(u) = item.get("url").and_then(|v| v.as_str()) {
                            if let Ok(resp) = client.get(u).send().await {
                                if let Ok(js_text) = resp.text().await {
                                    if let Ok(cfg) = Box::pin(self.install_music_script(
                                        &js_text,
                                        "musicfree",
                                        Some(u.to_string()),
                                    ))
                                    .await
                                    {
                                        imported.push(cfg);
                                    }
                                }
                            }
                        }
                    }
                    if imported.is_empty() {
                        return Err(("E_PARSE".into(), "plugins.json 中没有可导入的插件".into()));
                    }
                    return Ok(json!({ "imported": imported }));
                }
            }
        }
        let cfg = if protocol == "lx" {
            let (name, ver, author, _) = parse_lx_header(script, "洛雪自定义音源");
            MusicPluginConfig {
                id: format!("lx_{}", uuid::Uuid::new_v4().simple()),
                protocol: "lx".into(),
                name,
                version: if ver.is_empty() { "1.0.0".into() } else { ver },
                author,
                source_url,
                script: script.to_string(),
                enabled: true,
                capabilities: vec!["mediaSource".into()],
                nas_config: None,
                added_at_ms: chrono::Utc::now().timestamp_millis(),
                last_error: None,
            }
        } else {
            let probe = MusicPluginConfig {
                id: format!("mf_{}", uuid::Uuid::new_v4().simple()),
                protocol: "musicfree".into(),
                name: "MusicFree 音源".into(),
                version: "1.0.0".into(),
                author: String::new(),
                source_url: source_url.clone(),
                script: script.to_string(),
                enabled: true,
                capabilities: vec![],
                nas_config: None,
                added_at_ms: chrono::Utc::now().timestamp_millis(),
                last_error: None,
            };
            let meta = invoke_musicfree(probe.clone(), "inspect".into(), json!({}))
                .await
                .map_err(|e| ("E_PARSE".into(), e))?;
            MusicPluginConfig {
                name: meta
                    .get("platform")
                    .and_then(|v| v.as_str())
                    .filter(|s| !s.is_empty())
                    .unwrap_or("MusicFree 音源")
                    .to_string(),
                version: meta
                    .get("version")
                    .and_then(|v| v.as_str())
                    .unwrap_or("1.0.0")
                    .to_string(),
                author: meta
                    .get("author")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string(),
                capabilities: str_vec(meta.get("capabilities")),
                ..probe
            }
        };
        let mut s = self.store.write();
        s.state.music_plugins.push(cfg.clone());
        s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
        self.push_log(
            "music",
            "OK",
            &format!("安装音乐源 {} ({})", cfg.name, cfg.protocol),
        );
        Ok(json!(cfg))
    }

    /// Import a 青听 config: one source per declared line, so each line can
    /// be enabled/disabled/removed individually like in 青听 itself.
    /// Re-importing the same config URL replaces its previous lines.
    pub(super) fn install_qingtin_config(
        &self,
        text: &str,
        source_url: Option<String>,
    ) -> Result<Value, (String, String)> {
        let parsed = parse_qingtin_config(text).ok_or((
            "E_PARSE".into(),
            "未识别为青听音源配置（需含 lines 线路声明）".into(),
        ))?;
        let now = chrono::Utc::now().timestamp_millis();
        let mut cfgs: Vec<MusicPluginConfig> = Vec::new();
        for line in &parsed.lines {
            let code = str_field(line.get("id")).to_ascii_lowercase();
            let line_name = str_field(line.get("name"));
            let name = if line_name.is_empty() {
                parsed.name.clone()
            } else {
                line_name
            };
            let levels = str_vec(line.get("levels"));
            let mut capabilities = vec!["search".to_string(), "mediaSource".to_string()];
            if !code.is_empty() {
                capabilities.push(format!("qt:{code}"));
            }
            capabilities.extend(levels);
            cfgs.push(MusicPluginConfig {
                id: format!("qt_{}", uuid::Uuid::new_v4().simple()),
                protocol: "qingtin".into(),
                name,
                version: parsed.version.clone(),
                author: if parsed.author.is_empty() {
                    "青听音源".into()
                } else {
                    parsed.author.clone()
                },
                source_url: source_url.clone(),
                script: line.to_string(),
                enabled: line.get("enabled").and_then(|v| v.as_bool()).unwrap_or(true),
                capabilities,
                nas_config: None,
                added_at_ms: now,
                last_error: None,
            });
        }
        let mut s = self.store.write();
        if let Some(url) = source_url.as_deref() {
            s.state
                .music_plugins
                .retain(|m| !(m.protocol == "qingtin" && m.source_url.as_deref() == Some(url)));
        }
        for cfg in &cfgs {
            s.state.music_plugins.push(cfg.clone());
        }
        s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
        self.push_log(
            "music",
            "OK",
            &format!("安装青听音源 {}（{} 条线路）", parsed.name, cfgs.len()),
        );
        Ok(json!({ "imported": cfgs }))
    }

    fn extract_search_track_array<'a>(raw: &'a Value) -> Option<&'a Value> {
        if raw.is_array() {
            return Some(raw);
        }
        let obj = raw.as_object()?;
        for key in ["items", "songs", "list", "data"] {
            if let Some(v) = obj.get(key) {
                if v.is_array() {
                    return Some(v);
                }
                if let Some(sub) = v.as_object() {
                    for sub_key in ["items", "songs", "list", "data"] {
                        if let Some(sv) = sub.get(sub_key) {
                            if sv.is_array() {
                                return Some(sv);
                            }
                        }
                    }
                }
            }
        }
        None
    }

    fn parse_search_has_more(raw: &Value, parsed_count: usize, limit: usize) -> bool {
        if parsed_count == 0 {
            return false;
        }
        if let Some(obj) = raw.as_object() {
            if let Some(hm) = obj.get("hasMore").and_then(|v| v.as_bool()) {
                return hm;
            }
            if let Some(is_end) = obj.get("isEnd").and_then(|v| v.as_bool()) {
                return !is_end;
            }
        }
        parsed_count >= limit.min(15)
    }

    pub(super) async fn search_music(
        &self,
        query: &str,
        filter_pid: Option<&str>,
        page: usize,
        limit: usize,
    ) -> Result<Value, (String, String)> {
        let q = query.trim();
        let page = page.max(1);
        let limit = limit.clamp(10, 100);
        if q.is_empty() {
            return Ok(json!({
                "tracks": [],
                "items": [],
                "hasMore": false,
                "queriedSources": 0,
                "page": page
            }));
        }
        // 1) All enabled idj1 `type: "music"` plugins concurrently
        let idj_targets = self.enabled_idj1_music_plugins("search", filter_pid);
        let idj_count = idj_targets.len();
        let idj_futs = idj_targets.into_iter().map(|pl| {
            let q = q.to_string();
            async move {
                let Ok((_, script, dir)) = self.load_plugin_bundle(&pl.id) else {
                    return (Vec::new(), false);
                };
                match invoke_idj1(
                    pl.clone(),
                    script,
                    dir,
                    "search".into(),
                    json!({ "keyword": q, "page": page, "limit": limit }),
                    self.log_sink(),
                )
                .await
                {
                    Ok(raw) => {
                        let arr = Self::extract_search_track_array(&raw);
                        let list = self.parse_idj1_tracks(arr, &pl, limit);
                        let has_more = Self::parse_search_has_more(&raw, list.len(), limit);
                        (list, has_more)
                    }
                    Err(_) => (Vec::new(), false),
                }
            }
        });

        // 2) MusicFree & Navidrome NAS concurrently
        let legacy_sources: Vec<MusicPluginConfig> = self
            .store
            .read()
            .state
            .music_plugins
            .iter()
            .filter(|m| m.enabled && (filter_pid.is_none() || filter_pid == Some(m.id.as_str())))
            .cloned()
            .collect();
        let legacy_searchable_count = legacy_sources
            .iter()
            .filter(|src| {
                (src.protocol == "nas" && src.nas_config.is_some())
                    || (src.protocol == "musicfree" && src.capabilities.iter().any(|c| c == "search"))
            })
            .count();
        let queried_sources = idj_count + legacy_searchable_count;

        let legacy_futs = legacy_sources.into_iter().map(|src| {
            let q = q.to_string();
            async move {
                let mut tracks = Vec::new();
                let mut has_more = false;
                if src.protocol == "nas" {
                    if page == 1 {
                        if let Some(ref ncfg) = src.nas_config {
                            if let Ok(mut list) = nas_fetch_tracks(ncfg, Some(&q), &src.id).await {
                                self.proxy_nas_track_covers(&mut list);
                                tracks.extend(list);
                            }
                        }
                    }
                } else if src.protocol == "musicfree"
                    && src.capabilities.iter().any(|c| c == "search")
                {
                    if let Ok(res) = invoke_musicfree(
                        src.clone(),
                        "search".into(),
                        json!({ "query": q, "page": page, "type": "music" }),
                    )
                    .await
                    {
                        if let Some(arr) =
                            Self::extract_search_track_array(&res).and_then(|v| v.as_array())
                        {
                            for t in arr.iter().take(limit) {
                                let id = str_field(t.get("id"));
                                let title = str_field(t.get("title").or_else(|| t.get("name")));
                                if id.is_empty() || title.is_empty() {
                                    continue;
                                }
                                let duration_ms = parse_track_duration_ms(t);
                                tracks.push(MusicTrack {
                                    id,
                                    plugin_id: src.id.clone(),
                                    platform: src.name.clone(),
                                    title,
                                    artist: str_field(
                                        t.get("artist").or_else(|| t.get("singer")),
                                    ),
                                    album: str_field(
                                        t.get("album").or_else(|| t.get("albumName")),
                                    ),
                                    cover: {
                                        let raw_c = track_cover_field(t);
                                        if raw_c.starts_with("http://") || raw_c.starts_with("https://") {
                                            let mut hdrs = HashMap::new();
                                            hdrs.insert("User-Agent".into(), "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36".into());
                                            self.proxy.register_image(ProxyTicket {
                                                url: raw_c,
                                                headers: hdrs,
                                                ..Default::default()
                                            })
                                        } else {
                                            raw_c
                                        }
                                    },
                                    duration_ms,
                                    quality_label: "标准".into(),
                                    entitlement: "unknown".into(),
                                    raw: Some(t.clone()),
                                    ..Default::default()
                                });
                            }
                        }
                        has_more = if tracks.is_empty() {
                            false
                        } else if res
                            .get("hasExplicitIsEnd")
                            .and_then(|v| v.as_bool())
                            .unwrap_or(false)
                        {
                            !res.get("isEnd").and_then(|v| v.as_bool()).unwrap_or(true)
                        } else if let Some(hm) = res.get("hasMore").and_then(|v| v.as_bool()) {
                            hm
                        } else {
                            tracks.len() >= limit.min(15)
                        };
                    }
                } else if src.protocol == "qingtin" {
                    // 青听 lines declare platforms only; search runs through
                    // the matching installed platform plugin, results are
                    // attributed to the 青听 line source.
                    let code = qingtin_line_code(&src);
                    if let Some(pl) = self.qingtin_delegate_plugin(&code, "search") {
                        if let Ok((_, script, dir)) = self.load_plugin_bundle(&pl.id) {
                            if let Ok(raw) = invoke_idj1(
                                pl.clone(),
                                script,
                                dir,
                                "search".into(),
                                json!({ "keyword": q, "page": 1, "limit": 20 }),
                                self.log_sink(),
                            )
                            .await
                            {
                                let arr = raw.get("items").or(Some(&raw));
                                for mut t in self.parse_idj1_tracks(arr, &pl, 20) {
                                    t.plugin_id = src.id.clone();
                                    t.platform = src.name.clone();
                                    tracks.push(t);
                                }
                            }
                        }
                    }
                }
                (tracks, has_more)
            }
        });

        let (idj_res, legacy_res) =
            futures_util::future::join(join_all(idj_futs), join_all(legacy_futs)).await;
        let mut any_has_more = false;
        let mut buckets: Vec<Vec<MusicTrack>> = Vec::new();
        for (batch, hm) in idj_res.into_iter().chain(legacy_res.into_iter()) {
            if hm {
                any_has_more = true;
            }
            if !batch.is_empty() {
                buckets.push(batch);
            }
        }
        let max_len = buckets.iter().map(|b| b.len()).max().unwrap_or(0);
        let mut tracks: Vec<MusicTrack> = Vec::new();
        let mut seen: HashSet<(String, String)> = HashSet::new();
        for i in 0..max_len {
            for b in &buckets {
                if let Some(t) = b.get(i) {
                    if seen.insert((t.plugin_id.clone(), t.id.clone())) {
                        tracks.push(t.clone());
                    }
                }
            }
        }
        let has_more = any_has_more && !tracks.is_empty();
        Ok(json!({
            "tracks": tracks,
            "items": tracks,
            "hasMore": has_more,
            "queriedSources": queried_sources,
            "page": page
        }))
    }

    pub(super) fn proxy_nas_track_covers(&self, tracks: &mut [MusicTrack]) {
        let force_proxy = crate::net_proxy::should_proxy_external_media();
        for t in tracks.iter_mut() {
            if (!t.stream_headers.is_empty() || force_proxy)
                && (t.cover.starts_with("http://") || t.cover.starts_with("https://"))
            {
                t.cover = self.proxy.register_image(ProxyTicket {
                    url: t.cover.clone(),
                    headers: t.stream_headers.clone(),
                    ..Default::default()
                });
            }
        }
    }

    pub(super) async fn resolve_idj1_music_once(
        &self,
        plugin: &InstalledPlugin,
        song_id: &str,
        title: &str,
        artist: &str,
        quality: &str,
        extra_hash: &str,
        expected_dur_ms: i64,
    ) -> Option<MusicResolveResult> {
        if !plugin.manifest.capabilities.iter().any(|c| c == "play") {
            return None;
        }
        let (_, script, dir) = self.load_plugin_bundle(&plugin.id).ok()?;
        let raw = invoke_idj1(
            plugin.clone(),
            script,
            dir,
            "play".into(),
            json!({
                "id": song_id,
                "title": title,
                "artist": artist,
                "quality": quality,
                "extraHash": extra_hash
            }),
            self.log_sink(),
        )
        .await
        .ok()?;

        // (url, headers, quality label, entitlement)
        let mut cands: Vec<(String, HashMap<String, String>, String, String)> = Vec::new();
        let trial_flag = |o: &Value| -> bool {
            o.get("trial").and_then(|v| v.as_bool()).unwrap_or(false)
                || o.get("isTrial").and_then(|v| v.as_bool()).unwrap_or(false)
                || o.get("preview").and_then(|v| v.as_bool()).unwrap_or(false)
                || o.get("freeTrialInfo").map(|v| !v.is_null()).unwrap_or(false)
        };
        let stream_dur_sec = |o: &Value| -> f64 {
            for key in ["trialDuration", "previewDuration", "streamDuration", "durationSec"] {
                if let Some(d) = o.get(key).and_then(|v| v.as_f64()) {
                    if d > 0.0 {
                        return if d > 10_000.0 { d / 1000.0 } else { d };
                    }
                }
            }
            0.0
        };
        let top_u = str_field(raw.get("url"));
        if !top_u.is_empty() {
            let q = str_field(raw.get("quality"));
            let ent = classify_stream_entitlement(
                &str_field(raw.get("entitlement")),
                &q,
                &top_u,
                trial_flag(&raw),
                stream_dur_sec(&raw),
                expected_dur_ms,
            );
            cands.push((top_u, extract_headers_map(raw.get("headers")), q, ent.to_string()));
        }
        if let Some(arr) = raw.get("streams").and_then(|v| v.as_array()) {
            for st in arr.iter().take(6) {
                let u = str_field(st.get("url"));
                if !u.is_empty() {
                    let q = str_field(st.get("quality").or_else(|| st.get("name")));
                    let ent = classify_stream_entitlement(
                        &str_field(st.get("entitlement")),
                        &q,
                        &u,
                        trial_flag(st),
                        stream_dur_sec(st),
                        expected_dur_ms,
                    );
                    cands.push((u, extract_headers_map(st.get("headers")), q, ent.to_string()));
                }
            }
        }
        // Prefer a complete stream over an unmarked one over a 30s preview:
        // the old code returned the first candidate, which was often the
        // trial line even when a full stream was also present.
        cands.sort_by_key(|c| entitlement_rank(&c.3));
        for (url, headers, q, ent) in cands {
            if !is_safe_playback_url(&url, true) {
                self.push_log(&plugin.id, "WARN", &format!("丢弃非公网/非法音乐流地址：{}", url));
                continue;
            }
            let proxied_url = if headers.is_empty() && !crate::net_proxy::should_proxy_external_streams() {
                Some(url.clone())
            } else {
                Some(self.proxy.register_stream(ProxyTicket {
                    url: url.clone(),
                    headers: headers.clone(),
                    format: "audio".into(),
                    ..Default::default()
                }))
            };
            let entitlement = ent;
            let q_label = if q.is_empty() {
                format!("{} · {}", quality, plugin.manifest.name)
            } else {
                format!("{} · {}", q, plugin.manifest.name)
            };
            let resolved_cover = {
                let c = track_cover_field(&raw);
                if c.is_empty() {
                    None
                } else {
                    Some(self.proxy_image_if_needed(plugin, &c, None, None))
                }
            };
            let resolved_album = opt_str_field(raw.get("album").or_else(|| raw.get("albumName")));
            return Some(MusicResolveResult {
                url,
                proxied_url,
                headers,
                quality: q_label,
                entitlement,
                actual_source: plugin.manifest.name.clone(),
                cover: resolved_cover,
                album: resolved_album,
            });
        }
        None
    }

    pub(super) async fn resolve_music(
        &self,
        plugin_id: &str,
        track: Value,
        quality: String,
    ) -> Result<Value, (String, String)> {
        let key = music_resolve_cache_key(plugin_id, &track, &quality);
        if let Some(hit) = music_resolve_cache_get(&key) {
            return Ok(hit);
        }
        let res = self.resolve_music_inner(plugin_id, track, quality).await?;
        music_resolve_cache_put(key, res.clone());
        Ok(res)
    }

    async fn resolve_music_inner(
        &self,
        plugin_id: &str,
        track: Value,
        quality: String,
    ) -> Result<Value, (String, String)> {
        let song_id = str_field(track.get("id"));
        let title = str_field(track.get("title"));
        let artist = str_field(track.get("artist"));
        let extra_hash = str_field(track.get("extraHash"));
        let lx_platform = str_field(track.get("lxPlatform")).to_ascii_lowercase();
        let track_dur_ms = track.get("durationMs").and_then(|v| v.as_i64()).unwrap_or(0);

        let mut best_preview: Option<MusicResolveResult> = None;

        // Fast-path: track already includes a direct streamUrl. A marked
        // trial stream must NOT short-circuit here (recommendation tracks
        // often carry one): keep it as the preview fallback and let the
        // own-source resolve + cross-source race find a complete line.
        let direct_url = str_field(track.get("streamUrl"));
        if direct_url.starts_with("http://") || direct_url.starts_with("https://") {
            let hdrs = extract_headers_map(track.get("streamHeaders"));
            let proxied = if hdrs.is_empty() && !crate::net_proxy::should_proxy_external_streams() {
                Some(direct_url.clone())
            } else {
                Some(self.proxy.register_stream(ProxyTicket {
                    url: direct_url.clone(),
                    headers: hdrs.clone(),
                    format: "audio".into(),
                    ..Default::default()
                }))
            };
            let direct_res = MusicResolveResult {
                url: direct_url.clone(),
                proxied_url: proxied,
                headers: hdrs,
                quality: opt_str_field(track.get("qualityLabel")).unwrap_or_else(|| quality.clone()),
                entitlement: classify_stream_entitlement(
                    &str_field(track.get("entitlement")),
                    &str_field(track.get("qualityLabel")),
                    &direct_url,
                    false,
                    0.0,
                    track_dur_ms,
                )
                .to_string(),
                actual_source: str_field(track.get("platform")),
                cover: opt_str_field(track.get("cover"))
                    .map(|c| self.proxy_plain_external_image_if_needed(&c)),
                album: opt_str_field(track.get("album")),
            };
            if direct_res.entitlement != "preview" {
                return Ok(json!(direct_res));
            }
            best_preview = Some(direct_res);
        }

        // ALL imported/enabled sources resolve CONCURRENTLY: the track's
        // own plugin, legacy MusicFree/青听/NAS, LX scripts, cross-source
        // idj1 plugins and cross MusicFree sources race together and the
        // first complete (non-preview) line wins. The old chain resolved
        // the own source first (up to 8s) and only then started fallbacks,
        // so a preview-only recommendation track wasted that whole window
        // before any complete line was even probed. Slow sources hit their
        // own deadline and are skipped; when a preview line is already in
        // hand the whole race is capped at 7s and the Dart side upgrades
        // in the background.
        {
            type ResolveFut<'a> =
                Pin<Box<dyn Future<Output = Option<MusicResolveResult>> + Send + 'a>>;
            let mut futs: FuturesUnordered<ResolveFut<'_>> = FuturesUnordered::new();
            let engine = self;

            // Own native idj1 `type: "music"` plugin.
            let idj_pl = self
                .store
                .read()
                .state
                .plugins
                .iter()
                .find(|p| p.id == plugin_id && p.manifest.kind == PluginType::Music)
                .cloned();
            if let Some(pl) = idj_pl {
                let (sid, t, a, q, eh) = (
                    song_id.clone(),
                    title.clone(),
                    artist.clone(),
                    quality.clone(),
                    extra_hash.clone(),
                );
                futs.push(Box::pin(async move {
                    tokio::time::timeout(
                        Duration::from_secs(10),
                        engine.resolve_idj1_music_once(&pl, &sid, &t, &a, &q, &eh, track_dur_ms),
                    )
                    .await
                    .ok()
                    .flatten()
                }));
            }

            // Own legacy source (NAS / MusicFree / 青听 delegation).
            let legacy_pl = self
                .store
                .read()
                .state
                .music_plugins
                .iter()
                .find(|m| m.id == plugin_id)
                .cloned();
            if let Some(src) = legacy_pl {
                if src.protocol == "nas" {
                    if let Some(ncfg) = src.nas_config.clone() {
                        let sid = song_id.clone();
                        futs.push(Box::pin(async move {
                            let mut res = tokio::time::timeout(
                                Duration::from_secs(10),
                                nas_resolve_stream(&ncfg, &sid),
                            )
                            .await
                            .ok()?
                            .ok()?;
                            if !res.headers.is_empty() {
                                res.proxied_url = Some(engine.proxy.register_stream(ProxyTicket {
                                    url: res.url.clone(),
                                    headers: res.headers.clone(),
                                    format: "audio".into(),
                                    ..Default::default()
                                }));
                            }
                            Some(res)
                        }));
                    }
                } else if src.protocol == "musicfree" {
                    let raw_track = track.get("raw").cloned().unwrap_or(track.clone());
                    let q = quality.clone();
                    futs.push(Box::pin(async move {
                        let res = tokio::time::timeout(
                            Duration::from_secs(10),
                            invoke_musicfree(
                                src.clone(),
                                "mediaSource".into(),
                                json!({ "track": raw_track, "quality": musicfree_quality(&q) }),
                            ),
                        )
                        .await
                        .ok()?
                        .ok()?;
                        let url = str_field(res.get("url"));
                        if url.is_empty() {
                            return None;
                        }
                        let headers = extract_headers_map(res.get("headers"));
                        let proxied_url =
                            if headers.is_empty() && !crate::net_proxy::should_proxy_external_streams() {
                                Some(url.clone())
                            } else {
                                Some(engine.proxy.register_stream(ProxyTicket {
                                    url: url.clone(),
                                    headers: headers.clone(),
                                    format: "audio".into(),
                                    ..Default::default()
                                }))
                            };
                        Some(MusicResolveResult {
                            url: url.clone(),
                            proxied_url,
                            headers,
                            quality: format!("{} · {}", musicfree_quality(&q), src.name),
                            entitlement: classify_stream_entitlement(
                                &str_field(res.get("entitlement")),
                                "",
                                &url,
                                res.get("trial").and_then(|v| v.as_bool()).unwrap_or(false),
                                stream_duration_sec(&res),
                                track_dur_ms,
                            )
                            .to_string(),
                            actual_source: src.name.clone(),
                            cover: { let c = track_cover_field(&res); if c.is_empty() { None } else { Some(c) } }
                                .map(|c| engine.proxy_plain_external_image_if_needed(&c)),
                            album: opt_str_field(res.get("album")),
                        })
                    }));
                } else if src.protocol == "qingtin" {
                    let code = qingtin_line_code(&src);
                    if let Some(pl) = self.qingtin_delegate_plugin(&code, "play") {
                        let (sid, t, a, q, eh) = (
                            song_id.clone(),
                            title.clone(),
                            artist.clone(),
                            quality.clone(),
                            extra_hash.clone(),
                        );
                        let src_name = src.name.clone();
                        futs.push(Box::pin(async move {
                            let mut res = tokio::time::timeout(
                                Duration::from_secs(10),
                                engine.resolve_idj1_music_once(&pl, &sid, &t, &a, &q, &eh, track_dur_ms),
                            )
                            .await
                            .ok()
                            .flatten()?;
                            if res.entitlement != "preview" {
                                res.actual_source = format!("青听 · {}", src_name);
                            }
                            Some(res)
                        }));
                    }
                }
            }

            // 3a) Installed enabled LX custom JS scripts.
            let lx_scripts: Vec<MusicPluginConfig> = self
                .store
                .read()
                .state
                .music_plugins
                .iter()
                .filter(|m| m.enabled && m.protocol == "lx")
                .cloned()
                .collect();
            if !lx_scripts.is_empty() {
                let platform_code = if !lx_platform.is_empty() {
                    lx_platform.clone()
                } else if plugin_id.contains("netease") {
                    "wy".to_string()
                } else if plugin_id.contains("qq") {
                    "tx".to_string()
                } else if plugin_id.contains("kugou") {
                    "kg".to_string()
                } else {
                    "wy".to_string()
                };
                let lx_quality = lx_quality_id(&quality).to_string();
                let song_info = json!({
                    "songmid": song_id,
                    "id": song_id,
                    "hash": if extra_hash.is_empty() { &song_id } else { &extra_hash },
                    "name": title,
                    "singer": artist
                });
                for lx in lx_scripts {
                    let pc = platform_code.clone();
                    let si = song_info.clone();
                    let lq = lx_quality.clone();
                    futs.push(Box::pin(async move {
                        let u = tokio::time::timeout(
                            Duration::from_secs(10),
                            invoke_lx_source(lx.script.clone(), pc, si, lq.clone()),
                        )
                        .await
                        .ok()?
                        .ok()?;
                        if !is_safe_playback_url(&u, true) {
                            return None;
                        }
                        Some(MusicResolveResult {
                            url: u.clone(),
                            proxied_url: Some(u.clone()),
                            headers: HashMap::new(),
                            quality: format!("{} · {}", lq, lx.name),
                            entitlement: classify_stream_entitlement("", "", &u, false, 0.0, track_dur_ms)
                                .to_string(),
                            actual_source: lx.name.clone(),
                            cover: None,
                            album: None,
                        })
                    }));
                }
            }

            if !title.is_empty() {
                let kw = if artist.is_empty() || artist == "未知歌手" {
                    title.clone()
                } else {
                    format!("{} {}", title, artist)
                };
                let title_l = title.to_ascii_lowercase();

                // 3b) Cross-source idj1 plugins (logged-in first in the
                // old serial order; now they simply race).
                let logged_in_ids: HashSet<String> =
                    self.store.read().state.account_profiles.keys().cloned().collect();
                let mut others = self.enabled_idj1_music_plugins("play", None);
                others.retain(|p| p.id != plugin_id && !p.id.contains("catalog"));
                others.sort_by_key(|p| {
                    let auth_tier = if logged_in_ids.contains(&p.id) { 0 } else { 1 };
                    let plat_tier = if p.id.contains("qishui") {
                        0
                    } else if p.id.contains("netease") {
                        1
                    } else if p.id.contains("qq") {
                        2
                    } else {
                        3
                    };
                    (auth_tier, plat_tier)
                });
                for alt in others {
                    if !alt.manifest.capabilities.iter().any(|c| c == "search") {
                        continue;
                    }
                    let kw = kw.clone();
                    let title_l = title_l.clone();
                    let quality = quality.clone();
                    let title = title.clone();
                    futs.push(Box::pin(async move {
                        let probe = async {
                            let (_, script, dir) = engine.load_plugin_bundle(&alt.id).ok()?;
                            let sraw = invoke_idj1(
                                alt.clone(),
                                script,
                                dir,
                                "search".into(),
                                json!({ "keyword": kw, "page": 1, "limit": 5 }),
                                engine.log_sink(),
                            )
                            .await
                            .ok()?;
                            let cand_tracks =
                                engine.parse_idj1_tracks(sraw.get("items").or(Some(&sraw)), &alt, 5);
                            let picked = cand_tracks
                                .iter()
                                .find(|t| t.title.to_ascii_lowercase().contains(&title_l))
                                .or_else(|| cand_tracks.first())?;
                            let res = engine
                                .resolve_idj1_music_once(
                                    &alt,
                                    &picked.id,
                                    &picked.title,
                                    &picked.artist,
                                    &quality,
                                    picked.extra_hash.as_deref().unwrap_or(""),
                                    picked.duration_ms,
                                )
                                .await?;
                            if res.entitlement != "preview" {
                                engine.push_log(
                                    "music",
                                    "OK",
                                    &format!("自动跨源换源成功：{} -> {}", title, alt.manifest.name),
                                );
                            }
                            Some(res)
                        };
                        tokio::time::timeout(Duration::from_secs(12), probe)
                            .await
                            .ok()
                            .flatten()
                    }));
                }

                // 3c) Cross-MusicFree sources.
                let mf_sources: Vec<MusicPluginConfig> = self
                    .store
                    .read()
                    .state
                    .music_plugins
                    .iter()
                    .filter(|m| m.enabled && m.protocol == "musicfree" && m.id != plugin_id)
                    .cloned()
                    .collect();
                for mf in mf_sources {
                    let kw = kw.clone();
                    let title_l = title_l.clone();
                    let quality = quality.clone();
                    let title = title.clone();
                    futs.push(Box::pin(async move {
                        let probe = async {
                            let sraw = invoke_musicfree(
                                mf.clone(),
                                "search".into(),
                                json!({ "query": kw, "page": 1, "type": "music" }),
                            )
                            .await
                            .ok()?;
                            let arr = sraw
                                .get("data")
                                .and_then(|v| v.as_array())
                                .or_else(|| sraw.as_array())
                                .cloned()
                                .unwrap_or_default();
                            let picked = arr
                                .iter()
                                .find(|item| {
                                    str_field(item.get("title").or_else(|| item.get("name")))
                                        .to_ascii_lowercase()
                                        .contains(&title_l)
                                })
                                .or_else(|| arr.first())?;
                            let res = invoke_musicfree(
                                mf.clone(),
                                "mediaSource".into(),
                                json!({ "track": picked, "quality": musicfree_quality(&quality) }),
                            )
                            .await
                            .ok()?;
                            let url = str_field(res.get("url"));
                            if url.is_empty() || !is_safe_playback_url(&url, true) {
                                return None;
                            }
                            let headers = extract_headers_map(res.get("headers"));
                            let proxied_url =
                                if headers.is_empty() && !crate::net_proxy::should_proxy_external_streams() {
                                    Some(url.clone())
                                } else {
                                    Some(engine.proxy.register_stream(ProxyTicket {
                                        url: url.clone(),
                                        headers: headers.clone(),
                                        format: "audio".into(),
                                        ..Default::default()
                                    }))
                                };
                            engine.push_log(
                                "music",
                                "OK",
                                &format!("自动跨源换源成功：{} -> {}", title, mf.name),
                            );
                            Some(MusicResolveResult {
                                url: url.clone(),
                                proxied_url,
                                headers,
                                quality: format!("{} · {}", musicfree_quality(&quality), mf.name),
                                entitlement: classify_stream_entitlement("", "", &url, false, 0.0, track_dur_ms)
                                    .to_string(),
                                actual_source: mf.name.clone(),
                                cover: { let c = track_cover_field(&res); if c.is_empty() { None } else { Some(c) } }
                                    .map(|c| engine.proxy_plain_external_image_if_needed(&c)),
                                album: opt_str_field(res.get("album")),
                            })
                        };
                        tokio::time::timeout(Duration::from_secs(12), probe)
                            .await
                            .ok()
                            .flatten()
                    }));
                }
            }

            if !futs.is_empty() {
                let budget = if best_preview.is_some() { 7 } else { 14 };
                let deadline = tokio::time::sleep(Duration::from_secs(budget));
                tokio::pin!(deadline);
                while !futs.is_empty() {
                    tokio::select! {
                        _ = &mut deadline => break,
                        item = futs.next() => {
                            match item {
                                Some(Some(res)) if res.entitlement != "preview" => {
                                    return Ok(json!(res));
                                }
                                Some(Some(res)) => {
                                    if best_preview.is_none() {
                                        best_preview = Some(res);
                                    }
                                }
                                _ => {}
                            }
                        }
                    }
                }
            }
        }

        if let Some(prev) = best_preview {
            return Ok(json!(prev));
        }
        Err((
            "E_NOT_FOUND".into(),
            "当前音源未能解析出可播放音频（可尝试在「音源」登录对应平台或导入洛雪音源）".into(),
        ))
    }

    pub(super) async fn music_alternatives(
        &self,
        plugin_id: &str,
        track: Value,
        quality: String,
        only_source_id: &str,
    ) -> Result<Value, (String, String)> {
        // Every source is probed in parallel with its own deadline. The old
        // implementation walked sources sequentially with no timeout on the
        // idj1 plugin HTTP client, so one slow/dead source froze the whole
        // "音源优选与换源" dialog (spinner forever, close felt dead).
        // `only_source_id` probes exactly one imported source (even if it is
        // currently disabled) so tapping a source in the picker always shows
        // that source's playable audio instead of silently omitting it.
        let song_id = str_field(track.get("id"));
        let title = str_field(track.get("title"));
        let artist = str_field(track.get("artist"));
        let extra_hash = str_field(track.get("extraHash"));
        let lx_platform = str_field(track.get("lxPlatform")).to_ascii_lowercase();
        let track_dur_ms = track.get("durationMs").and_then(|v| v.as_i64()).unwrap_or(0);
        let kw = if artist.is_empty() || artist == "未知歌手" {
            title.clone()
        } else {
            format!("{} {}", title, artist)
        };
        let title_l = title.to_ascii_lowercase();
        let only = only_source_id.trim();
        let want = |id: &str, enabled: bool| -> bool {
            if only.is_empty() {
                enabled
            } else {
                id == only
            }
        };

        let (lx_scripts, mf_plugins, nas_plugins, qt_plugins, idj_plugins) = {
            let s = self.store.read();
            let lx: Vec<MusicPluginConfig> = s
                .state
                .music_plugins
                .iter()
                .filter(|m| m.protocol == "lx" && want(&m.id, m.enabled))
                .cloned()
                .collect();
            let mf: Vec<MusicPluginConfig> = s
                .state
                .music_plugins
                .iter()
                .filter(|m| m.protocol == "musicfree" && want(&m.id, m.enabled))
                .cloned()
                .collect();
            let nas: Vec<MusicPluginConfig> = s
                .state
                .music_plugins
                .iter()
                .filter(|m| m.protocol == "nas" && want(&m.id, m.enabled))
                .cloned()
                .collect();
            let qt: Vec<MusicPluginConfig> = s
                .state
                .music_plugins
                .iter()
                .filter(|m| m.protocol == "qingtin" && want(&m.id, m.enabled))
                .cloned()
                .collect();
            let idj: Vec<InstalledPlugin> = s
                .state
                .plugins
                .iter()
                .filter(|p| {
                    p.manifest.kind == PluginType::Music
                        && !p.id.contains("catalog")
                        && want(&p.id, p.enabled)
                        && p.manifest.capabilities.iter().any(|c| c == "play")
                })
                .cloned()
                .collect();
            (lx, mf, nas, qt, idj)
        };

        let platform_code = if !lx_platform.is_empty() {
            lx_platform.clone()
        } else if plugin_id.contains("netease") {
            "wy".to_string()
        } else if plugin_id.contains("qq") {
            "tx".to_string()
        } else if plugin_id.contains("kugou") {
            "kg".to_string()
        } else {
            "wy".to_string()
        };
        let lx_quality = lx_quality_id(&quality).to_string();
        let song_info = json!({
            "songmid": song_id,
            "id": song_id,
            "hash": if extra_hash.is_empty() { &song_id } else { &extra_hash },
            "name": title,
            "singer": artist
        });

        // 1) LX custom sources, each on its own deadline.
        let lx_futs = lx_scripts.into_iter().map(|lx| {
            let pc = platform_code.clone();
            let si = song_info.clone();
            let lq = lx_quality.clone();
            let title = title.clone();
            let artist = artist.clone();
            async move {
                let u = tokio::time::timeout(
                    std::time::Duration::from_secs(14),
                    invoke_lx_source(lx.script.clone(), pc, si, lq.clone()),
                )
                .await
                .ok()?
                .ok()?;
                if !is_safe_playback_url(&u, true) {
                    return None;
                }
                Some(json!({
                    "id": format!("alt_lx_{}", lx.id),
                    "sourceId": lx.id,
                    "sourceLabel": format!("洛雪 · {}", lx.name),
                    "lxSourceId": lx.id,
                    "url": u,
                    "proxiedUrl": u,
                    "quality": format!("{} · {}", lq, lx.name),
                    "entitlement": classify_stream_entitlement("", "", &u, false, 0.0, 0),
                    "title": title,
                    "artist": artist
                }))
            }
        });

        // 2) idj1 music plugins: search (unless same plugin) then resolve.
        let idj_futs = idj_plugins.into_iter().map(|pl| {
            let kw = kw.clone();
            let title_l = title_l.clone();
            let quality = quality.clone();
            let song_id = song_id.clone();
            let title = title.clone();
            let artist = artist.clone();
            let extra_hash = extra_hash.clone();
            let plugin_id = plugin_id.to_string();
            let track_dur_ms = track_dur_ms;
            async move {
                let probe = async {
                    let cand = if pl.id == plugin_id {
                        Some((
                            song_id.clone(),
                            title.clone(),
                            artist.clone(),
                            extra_hash.clone(),
                            track_dur_ms,
                        ))
                    } else if !kw.is_empty()
                        && pl.manifest.capabilities.iter().any(|c| c == "search")
                    {
                        let (_, script, dir) = self.load_plugin_bundle(&pl.id).ok()?;
                        let sraw = invoke_idj1(
                            pl.clone(),
                            script,
                            dir,
                            "search".into(),
                            json!({ "keyword": kw, "page": 1, "limit": 5 }),
                            self.log_sink(),
                        )
                        .await
                        .ok()?;
                        let cand_tracks =
                            self.parse_idj1_tracks(sraw.get("items").or(Some(&sraw)), &pl, 5);
                        cand_tracks
                            .iter()
                            .find(|t| t.title.to_ascii_lowercase().contains(&title_l))
                            .or_else(|| cand_tracks.first())
                            .map(|t| {
                                (
                                    t.id.clone(),
                                    t.title.clone(),
                                    t.artist.clone(),
                                    t.extra_hash.clone().unwrap_or_default(),
                                    t.duration_ms,
                                )
                            })
                    } else {
                        None
                    }?;
                    let (cid, ct, ca, ch, cdur) = cand;
                    let res = self
                        .resolve_idj1_music_once(&pl, &cid, &ct, &ca, &quality, &ch, cdur)
                        .await?;
                    Some(json!({
                        "id": format!("alt_idj_{}_{}", pl.id, cid),
                        "sourceId": pl.id,
                        "sourceLabel": pl.manifest.name,
                        "url": res.url,
                        "proxiedUrl": res.proxied_url.unwrap_or_else(|| res.url.clone()),
                        "quality": res.quality,
                        "entitlement": res.entitlement,
                        "title": ct,
                        "artist": ca
                    }))
                };
                tokio::time::timeout(std::time::Duration::from_secs(18), probe)
                    .await
                    .ok()
                    .flatten()
            }
        });

        // 3) MusicFree plugins.
        let mf_futs = mf_plugins.into_iter().map(|mf| {
            let kw = kw.clone();
            let title_l = title_l.clone();
            let quality = quality.clone();
            let title = title.clone();
            let artist = artist.clone();
            let plugin_id = plugin_id.to_string();
            let track = track.clone();
            async move {
                let probe = async {
                    let raw_cand = if mf.id == plugin_id {
                        Some(track.get("raw").cloned().unwrap_or_else(|| track.clone()))
                    } else if !kw.is_empty() {
                        let sraw = invoke_musicfree(
                            mf.clone(),
                            "search".into(),
                            json!({ "query": kw, "page": 1, "type": "music" }),
                        )
                        .await
                        .ok()?;
                        let arr = sraw
                            .get("data")
                            .and_then(|v| v.as_array())
                            .or_else(|| sraw.as_array())
                            .cloned()
                            .unwrap_or_default();
                        arr.iter()
                            .find(|item| {
                                str_field(item.get("title").or_else(|| item.get("name")))
                                    .to_ascii_lowercase()
                                    .contains(&title_l)
                            })
                            .or_else(|| arr.first())
                            .cloned()
                    } else {
                        None
                    }?;
                    let res = invoke_musicfree(
                        mf.clone(),
                        "mediaSource".into(),
                        json!({ "track": raw_cand, "quality": musicfree_quality(&quality) }),
                    )
                    .await
                    .ok()?;
                    let url = str_field(res.get("url"));
                    if url.is_empty() || !is_safe_playback_url(&url, true) {
                        return None;
                    }
                    let headers = extract_headers_map(res.get("headers"));
                    let proxied =
                        if headers.is_empty() && !crate::net_proxy::should_proxy_external_streams()
                        {
                            url.clone()
                        } else {
                            self.proxy.register_stream(ProxyTicket {
                                url: url.clone(),
                                headers,
                                format: "audio".into(),
                                ..Default::default()
                            })
                        };
                    Some(json!({
                        "id": format!("alt_mf_{}", mf.id),
                        "sourceId": mf.id,
                        "sourceLabel": format!("MusicFree · {}", mf.name),
                        "url": url,
                        "proxiedUrl": proxied,
                        "quality": format!("{} · {}", musicfree_quality(&quality), mf.name),
                        "entitlement": classify_stream_entitlement("", "", &url, false, 0.0, 0),
                        "title": title,
                        "artist": artist
                    }))
                };
                tokio::time::timeout(std::time::Duration::from_secs(18), probe)
                    .await
                    .ok()
                    .flatten()
            }
        });

        // 4) Personal NAS sources.
        let nas_futs = nas_plugins.into_iter().map(|nas| {
            let title = title.clone();
            let title_l = title_l.clone();
            async move {
                if title.is_empty() {
                    return None;
                }
                let probe = async {
                    let ncfg = nas.nas_config.as_ref()?;
                    let tracks = nas_fetch_tracks(ncfg, Some(&title), &nas.id).await.ok()?;
                    let hit = tracks
                        .iter()
                        .find(|t| t.title.to_ascii_lowercase().contains(&title_l))?;
                    let mut res = nas_resolve_stream(ncfg, &hit.id).await.ok()?;
                    let proxied = if res.headers.is_empty() {
                        res.url.clone()
                    } else {
                        self.proxy.register_stream(ProxyTicket {
                            url: res.url.clone(),
                            headers: res.headers.clone(),
                            format: "audio".into(),
                            ..Default::default()
                        })
                    };
                    res.proxied_url = Some(proxied.clone());
                    Some(json!({
                        "id": format!("alt_nas_{}_{}", nas.id, hit.id),
                        "sourceId": nas.id,
                        "sourceLabel": format!("NAS · {}", nas.name),
                        "url": res.url,
                        "proxiedUrl": proxied,
                        "quality": res.quality,
                        "entitlement": "full",
                        "title": hit.title,
                        "artist": hit.artist
                    }))
                };
                tokio::time::timeout(std::time::Duration::from_secs(14), probe)
                    .await
                    .ok()
                    .flatten()
            }
        });

        // 5) 青听 lines: delegate to the matching platform plugin.
        let qt_futs = qt_plugins.into_iter().map(|qt| {
            let kw = kw.clone();
            let title_l = title_l.clone();
            let quality = quality.clone();
            async move {
                let probe = async {
                    let code = qingtin_line_code(&qt);
                    let pl = self.qingtin_delegate_plugin(&code, "play")?;
                    if kw.is_empty() || !pl.manifest.capabilities.iter().any(|c| c == "search") {
                        return None;
                    }
                    let (_, script, dir) = self.load_plugin_bundle(&pl.id).ok()?;
                    let sraw = invoke_idj1(
                        pl.clone(),
                        script,
                        dir,
                        "search".into(),
                        json!({ "keyword": kw, "page": 1, "limit": 5 }),
                        self.log_sink(),
                    )
                    .await
                    .ok()?;
                    let cand_tracks =
                        self.parse_idj1_tracks(sraw.get("items").or(Some(&sraw)), &pl, 5);
                    let cand = cand_tracks
                        .iter()
                        .find(|t| t.title.to_ascii_lowercase().contains(&title_l))
                        .or_else(|| cand_tracks.first())?;
                    let res = self
                        .resolve_idj1_music_once(
                            &pl,
                            &cand.id,
                            &cand.title,
                            &cand.artist,
                            &quality,
                            cand.extra_hash.as_deref().unwrap_or_default(),
                            cand.duration_ms,
                        )
                        .await?;
                    if !is_safe_playback_url(&res.url, true) {
                        return None;
                    }
                    Some(json!({
                        "id": format!("alt_qt_{}_{}", qt.id, cand.id),
                        "sourceId": qt.id,
                        "sourceLabel": format!("青听 · {}", qt.name),
                        "url": res.url,
                        "proxiedUrl": res.proxied_url.unwrap_or_else(|| res.url.clone()),
                        "quality": res.quality,
                        "entitlement": res.entitlement,
                        "title": cand.title,
                        "artist": cand.artist
                    }))
                };
                tokio::time::timeout(std::time::Duration::from_secs(18), probe)
                    .await
                    .ok()
                    .flatten()
            }
        });

        // Run every family concurrently; overall deadline bounds the dialog.
        let collect = async {
            let (lx, idj, mf, nas, qt) = tokio::join!(
                join_all(lx_futs),
                join_all(idj_futs),
                join_all(mf_futs),
                join_all(nas_futs),
                join_all(qt_futs)
            );
            let mut alts: Vec<Value> = Vec::new();
            let mut seen_urls: HashSet<String> = HashSet::new();
            let mut preview_filtered = 0usize;
            for item in lx.into_iter().chain(idj).chain(mf).chain(nas).chain(qt).flatten() {
                // Never offer 30s trial lines as playable alternatives; the
                // dialog reports how many were filtered instead.
                if str_field(item.get("entitlement")) == "preview" {
                    preview_filtered += 1;
                    continue;
                }
                let url = str_field(item.get("url"));
                if !url.is_empty() && seen_urls.insert(url) {
                    alts.push(item);
                }
            }
            alts.sort_by_key(|a| entitlement_rank(&str_field(a.get("entitlement"))));
            (alts, preview_filtered)
        };
        let (alts, preview_filtered) =
            tokio::time::timeout(std::time::Duration::from_secs(24), collect)
                .await
                .unwrap_or_default();
        Ok(json!({ "alternatives": alts, "previewFiltered": preview_filtered }))
    }

    /// Qualities a single imported source can be asked for, shown when the
    /// user taps that source in the picker (replaces the old global
    /// "默认请求音质" row): LX scripts declare `qualitys` per platform in
    /// their inited payload, 青听 lines declare `levels`, MusicFree uses
    /// low/standard/high/super, idj1 plugins take the canonical ids, NAS
    /// serves the original file only.
    pub(super) async fn music_source_qualities(
        &self,
        source_id: &str,
        lx_platform: &str,
    ) -> Result<Value, (String, String)> {
        let (legacy, is_idj1) = {
            let s = self.store.read();
            (
                s.state
                    .music_plugins
                    .iter()
                    .find(|m| m.id == source_id)
                    .cloned(),
                s.state
                    .plugins
                    .iter()
                    .any(|p| p.id == source_id && p.manifest.kind == PluginType::Music),
            )
        };
        let ids: Vec<String> = if let Some(src) = legacy {
            match src.protocol.as_str() {
                "lx" => {
                    let platform = if lx_platform.trim().is_empty() {
                        "wy"
                    } else {
                        lx_platform.trim()
                    };
                    let declared = lx_declared_qualities(src.script.clone(), platform.to_string())
                        .await
                        .unwrap_or_default();
                    if declared.is_empty() {
                        vec!["128k".into(), "320k".into(), "flac".into(), "flac24bit".into()]
                    } else {
                        declared
                    }
                }
                "musicfree" => vec!["low".into(), "standard".into(), "high".into(), "super".into()],
                "qingtin" => {
                    let mut levels: Vec<String> = src
                        .capabilities
                        .iter()
                        .filter(|c| {
                            matches!(
                                c.as_str(),
                                "standard" | "high" | "lossless" | "hires" | "128k" | "320k"
                                    | "flac" | "flac24bit"
                            )
                        })
                        .cloned()
                        .collect();
                    if levels.is_empty() {
                        if let Ok(v) = serde_json::from_str::<Value>(&src.script) {
                            levels = str_vec(v.get("levels"));
                        }
                    }
                    if levels.is_empty() {
                        vec!["standard".into(), "lossless".into()]
                    } else {
                        levels
                    }
                }
                "nas" => vec!["original".into()],
                _ => vec!["standard".into(), "high".into(), "lossless".into(), "hires".into()],
            }
        } else if is_idj1 {
            vec!["standard".into(), "high".into(), "lossless".into(), "hires".into()]
        } else {
            return Err(("E_NOT_FOUND".into(), "音源不存在".into()));
        };
        let qualities: Vec<Value> = ids
            .iter()
            .map(|id| json!({ "id": id, "label": quality_label_for(id) }))
            .collect();
        Ok(json!({ "qualities": qualities }))
    }

    pub(super) async fn fetch_music_lyrics(
        &self,
        plugin_id: &str,
        song_id: &str,
        title: &str,
        artist: &str,
        extra_hash: &str,
    ) -> Result<Value, (String, String)> {
        // 1) Try track's native idj1 music plugin
        if !plugin_id.is_empty() && !song_id.is_empty() {
            if let Ok((pl, script, dir)) = self.load_plugin_bundle(plugin_id) {
                if pl.manifest.kind == PluginType::Music
                    && pl.manifest.capabilities.iter().any(|c| c == "lyrics")
                {
                    if let Ok(raw) = invoke_idj1(
                        pl.clone(),
                        script,
                        dir,
                        "lyrics".into(),
                        json!({
                            "id": song_id,
                            "title": title,
                            "artist": artist,
                            "extraHash": extra_hash
                        }),
                        self.log_sink(),
                    )
                    .await
                    {
                        if let Some(lrc_res) = parse_lyrics_value(&raw, &pl.manifest.name) {
                            return Ok(json!(lrc_res));
                        }
                    }
                }
            }
        }
        // 2) Fallback to LRCLIB
        fetch_lrclib_lyrics(title, artist)
            .await
            .map(|l| json!(l))
            .map_err(|e| ("E_NOT_FOUND".into(), e))
    }

    // ==================== Desktop Local Custom Playlists ====================

    pub(super) fn music_local_playlists(&self) -> Value {
        let s = self.store.read();
        json!({ "playlists": s.state.music_local_playlists })
    }

    pub(super) fn music_create_playlist(
        &self,
        name: &str,
        initial_track: Option<MusicTrack>,
    ) -> Result<Value, (String, String)> {
        let trimmed = name.trim();
        if trimmed.is_empty() {
            return Err(("E_INVALID".into(), "歌单名称不能为空".into()));
        }
        let tracks: Vec<MusicTrack> = initial_track.into_iter().collect();
        let cover = tracks
            .iter()
            .find(|t| !t.cover.trim().is_empty())
            .map(|t| t.cover.trim().to_string())
            .unwrap_or_default();
        let now_ms = chrono::Utc::now().timestamp_millis();
        let pl = MusicPlaylist {
            id: uuid::Uuid::new_v4().to_string(),
            plugin_id: "local".into(),
            plugin_name: "本机歌单".into(),
            name: trimmed.to_string(),
            subtitle: format!("自建歌单 · {} 首", tracks.len()),
            cover,
            track_count: tracks.len(),
            play_count_text: String::new(),
            is_subscribed: false,
            created_at_ms: now_ms,
            tracks,
        };
        let mut s = self.store.write();
        s.state.deleted_music_playlists.remove(&pl.id);
        s.state.music_local_playlists.insert(0, pl.clone());
        s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
        Ok(json!({
            "playlist": pl,
            "playlists": s.state.music_local_playlists
        }))
    }

    pub(super) fn music_rename_playlist(&self, id: &str, name: &str) -> Result<Value, (String, String)> {
        let trimmed = name.trim();
        if trimmed.is_empty() {
            return Err(("E_INVALID".into(), "歌单名称不能为空".into()));
        }
        let mut s = self.store.write();
        let Some(pl) = s.state.music_local_playlists.iter_mut().find(|p| p.id == id) else {
            return Err(("E_NOT_FOUND".into(), "本机歌单不存在".into()));
        };
        pl.name = trimmed.to_string();
        s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
        Ok(json!({ "playlists": s.state.music_local_playlists }))
    }

    pub(super) fn music_delete_playlist(&self, id: &str) -> Result<Value, (String, String)> {
        let target_id = id.trim();
        if target_id.is_empty() {
            return Err(("E_INVALID".into(), "歌单 ID 不能为空".into()));
        }
        let mut s = self.store.write();
        let before = s.state.music_local_playlists.len();
        s.state.music_local_playlists.retain(|p| p.id != target_id);
        let removed = s.state.music_local_playlists.len() != before;
        let now_ms = chrono::Utc::now().timestamp_millis();
        let prev = s
            .state
            .deleted_music_playlists
            .get(target_id)
            .copied()
            .unwrap_or(0);
        s.state
            .deleted_music_playlists
            .insert(target_id.to_string(), now_ms.max(prev.saturating_add(1)));
        trim_btreemap_ts(&mut s.state.deleted_music_playlists, 500);
        s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
        Ok(json!({
            "removed": removed,
            "playlists": s.state.music_local_playlists
        }))
    }

    pub(super) fn music_clone_playlist(
        &self,
        name: &str,
        tracks: Vec<MusicTrack>,
    ) -> Result<Value, (String, String)> {
        let trimmed = {
            let t = name.trim();
            if t.is_empty() {
                "克隆歌单"
            } else {
                t
            }
        };
        let dedup_sig = |t: &MusicTrack| -> (String, String) {
            (
                canonical_track_key(t),
                format!(
                    "{}|{}",
                    t.title.trim().to_ascii_lowercase(),
                    t.artist.trim().to_ascii_lowercase()
                ),
            )
        };
        let mut s = self.store.write();
        if let Some(existing) = s
            .state
            .music_local_playlists
            .iter_mut()
            .find(|p| p.name == trimmed)
        {
            let mut seen_keys: HashSet<String> = HashSet::new();
            let mut seen_sigs: HashSet<String> = HashSet::new();
            for t in &existing.tracks {
                let (k, sig) = dedup_sig(t);
                seen_keys.insert(k);
                seen_sigs.insert(sig);
            }
            let mut added = 0usize;
            let mut skipped = 0usize;
            for t in tracks {
                let (k, sig) = dedup_sig(&t);
                if seen_keys.contains(&k) || seen_sigs.contains(&sig) {
                    skipped += 1;
                } else {
                    seen_keys.insert(k);
                    seen_sigs.insert(sig);
                    existing.tracks.push(t);
                    added += 1;
                }
            }
            existing.track_count = existing.tracks.len();
            existing.subtitle = format!("自建歌单 · {} 首", existing.track_count);
            if existing.cover.trim().is_empty() {
                if let Some(c) = existing
                    .tracks
                    .iter()
                    .find(|t| !t.cover.trim().is_empty())
                    .map(|t| t.cover.trim().to_string())
                {
                    existing.cover = c;
                }
            }
            let cloned = existing.clone();
            s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
            return Ok(json!({
                "playlist": cloned,
                "added": added,
                "skipped": skipped,
                "merged": true,
                "playlists": s.state.music_local_playlists
            }));
        }

        let mut seen_keys: HashSet<String> = HashSet::new();
        let mut seen_sigs: HashSet<String> = HashSet::new();
        let mut unique = Vec::new();
        let mut skipped = 0usize;
        for t in tracks {
            let (k, sig) = dedup_sig(&t);
            if seen_keys.contains(&k) || seen_sigs.contains(&sig) {
                skipped += 1;
            } else {
                seen_keys.insert(k);
                seen_sigs.insert(sig);
                unique.push(t);
            }
        }
        let added = unique.len();
        let cover = unique
            .iter()
            .find(|t| !t.cover.trim().is_empty())
            .map(|t| t.cover.trim().to_string())
            .unwrap_or_default();
        let pl = MusicPlaylist {
            id: uuid::Uuid::new_v4().to_string(),
            plugin_id: "local".into(),
            plugin_name: "本机歌单".into(),
            name: trimmed.to_string(),
            subtitle: format!("本地克隆歌单 · {} 首", added),
            cover,
            track_count: added,
            play_count_text: String::new(),
            is_subscribed: false,
            created_at_ms: chrono::Utc::now().timestamp_millis(),
            tracks: unique,
        };
        s.state.music_local_playlists.insert(0, pl.clone());
        s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
        Ok(json!({
            "playlist": pl,
            "added": added,
            "skipped": skipped,
            "merged": false,
            "playlists": s.state.music_local_playlists
        }))
    }

    pub(super) fn music_add_track_to_playlist(
        &self,
        playlist_id: &str,
        track: MusicTrack,
    ) -> Result<Value, (String, String)> {
        let mut s = self.store.write();
        let Some(pl) = s
            .state
            .music_local_playlists
            .iter_mut()
            .find(|p| p.id == playlist_id)
        else {
            return Err(("E_NOT_FOUND".into(), "本机歌单不存在".into()));
        };
        let key = canonical_track_key(&track);
        let existed = pl
            .tracks
            .iter()
            .any(|t| t.id == track.id && t.plugin_id == track.plugin_id || canonical_track_key(t) == key);
        if !existed {
            pl.tracks.insert(0, track);
        }
        pl.track_count = pl.tracks.len();
        pl.subtitle = format!("自建歌单 · {} 首", pl.track_count);
        if pl.cover.trim().is_empty() {
            if let Some(c) = pl
                .tracks
                .iter()
                .find(|t| !t.cover.trim().is_empty())
                .map(|t| t.cover.trim().to_string())
            {
                pl.cover = c;
            }
        }
        s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
        Ok(json!({
            "added": !existed,
            "playlists": s.state.music_local_playlists
        }))
    }

    pub(super) fn music_remove_track_from_playlist(
        &self,
        playlist_id: &str,
        track_id: &str,
    ) -> Result<Value, (String, String)> {
        let mut s = self.store.write();
        let Some(pl) = s
            .state
            .music_local_playlists
            .iter_mut()
            .find(|p| p.id == playlist_id)
        else {
            return Err(("E_NOT_FOUND".into(), "本机歌单不存在".into()));
        };
        let before = pl.tracks.len();
        pl.tracks.retain(|t| {
            t.id != track_id
                && format!("{}:{}", t.plugin_id, t.id) != track_id
                && canonical_track_key(t) != track_id
        });
        let removed = pl.tracks.len() != before;
        pl.track_count = pl.tracks.len();
        pl.subtitle = format!("自建歌单 · {} 首", pl.track_count);
        if removed {
            pl.cover = pl
                .tracks
                .iter()
                .find(|t| !t.cover.trim().is_empty())
                .map(|t| t.cover.trim().to_string())
                .unwrap_or_default();
        }
        s.save().map_err(|e| ("E_INTERNAL".into(), e))?;
        Ok(json!({
            "removed": removed,
            "playlists": s.state.music_local_playlists
        }))
    }
}

#[cfg(test)]
mod qingtin_tests {
    use super::*;

    const SAMPLE: &str = r#"/**
 * @name 青听音源
 * @version 1.1
 * @author 某作者
 */
{
  "lines": [
    {"id":"kw","name":"小窝源","enabled":true,"searchApi":"fetchSearchMusic","detailApi":"fetchMusicDetail","levels":["standard","lossless"]},
    {"id":"wy","name":"小云源","enabled":false,"searchApi":"wySearchMusic","detailApi":"wyMusicDetail","levels":["standard"]}
  ]
}"#;

    #[test]
    fn parses_qingtin_header_and_lines() {
        let cfg = parse_qingtin_config(SAMPLE).expect("qingtin config");
        assert_eq!(cfg.name, "青听音源");
        assert_eq!(cfg.version, "1.1");
        assert_eq!(cfg.author, "某作者");
        assert_eq!(cfg.lines.len(), 2);
        assert_eq!(str_field(cfg.lines[1].get("id")), "wy");
    }

    #[test]
    fn rejects_musicfree_plugins_json() {
        let mf = r#"{"plugins":[{"name":"某插件","url":"https://example.com/a.js","version":"1.0.0"}]}"#;
        assert!(parse_qingtin_config(mf).is_none());
        let bare = r#"[{"name":"某插件","url":"https://example.com/a.js"}]"#;
        assert!(parse_qingtin_config(bare).is_none());
    }

    #[test]
    fn delegate_platform_mapping() {
        assert!(qingtin_delegate_matches("wy", "com.iduanju.music.netease"));
        assert!(qingtin_delegate_matches("tx", "com.iduanju.music.qq"));
        assert!(qingtin_delegate_matches("kg", "com.iduanju.music.kugou"));
        assert!(qingtin_delegate_matches("qs", "com.iduanju.music.qishui"));
        assert!(qingtin_delegate_matches("kw", "com.iduanju.music.kuwo"));
        assert!(qingtin_delegate_matches("mg", "com.iduanju.music.migu"));
        assert!(qingtin_delegate_matches("bili", "com.iduanju.music.bilibili"));
        assert!(!qingtin_delegate_matches("wy", "com.iduanju.music.qq"));
        assert!(!qingtin_delegate_matches("kw", "com.iduanju.music.netease"));
    }

    #[test]
    fn entitlement_classification_never_defaults_to_full() {
        // Missing entitlement must not be presented as complete audio.
        assert_eq!(classify_stream_entitlement("", "320k", "https://x/a.mp3", false, 0.0, 240_000), "unknown");
        assert_eq!(classify_stream_entitlement("full", "320k", "https://x/a.mp3", false, 0.0, 240_000), "full");
        assert_eq!(classify_stream_entitlement("preview", "", "https://x/a.mp3", false, 0.0, 0), "preview");
        assert_eq!(classify_stream_entitlement("", "320k · 30s试听", "https://x/a.mp3", false, 0.0, 0), "preview");
        assert_eq!(classify_stream_entitlement("", "", "https://x/a.mp3", true, 0.0, 0), "preview");
        assert_eq!(classify_stream_entitlement("", "", "https://x/trial/a.mp3", false, 0.0, 0), "preview");
        // Android duration rule: 30s stream for a 4-minute track is a preview
        // even when the plugin claims full.
        assert_eq!(classify_stream_entitlement("full", "", "https://x/a.mp3", false, 30.0, 240_000), "preview");
        // A short song is not a preview.
        assert_eq!(classify_stream_entitlement("full", "", "https://x/a.mp3", false, 30.0, 40_000), "full");
        assert!(entitlement_rank("full") < entitlement_rank("unknown"));
        assert!(entitlement_rank("unknown") < entitlement_rank("preview"));
    }

    #[test]
    fn resolve_cache_roundtrip_and_expiry() {
        let key = format!("test-cache-{}", std::process::id());
        music_resolve_cache_put(
            key.clone(),
            json!({ "url": "https://x/a.mp3", "entitlement": "full" }),
        );
        let hit = music_resolve_cache_get(&key).expect("cache hit");
        assert_eq!(str_field(hit.get("url")), "https://x/a.mp3");
        // Expired entries are evicted on read.
        {
            let mut cache = music_resolve_cache().lock().unwrap();
            cache.insert(
                key.clone(),
                (
                    Instant::now() - Duration::from_secs(10),
                    Duration::from_secs(1),
                    json!({ "url": "https://x/old.mp3" }),
                ),
            );
        }
        assert!(music_resolve_cache_get(&key).is_none());
        let track = json!({ "id": "42", "extraHash": "h" });
        assert_eq!(
            music_resolve_cache_key("p1", &track, "high"),
            "p1|42|h|high"
        );
    }

    #[test]
    fn quality_id_mapping_per_source_family() {
        assert_eq!(musicfree_quality("lossless"), "super");
        assert_eq!(musicfree_quality("high"), "high");
        assert_eq!(musicfree_quality("super"), "super");
        assert_eq!(lx_quality_id("standard"), "128k");
        assert_eq!(lx_quality_id("hires"), "flac24bit");
        assert_eq!(lx_quality_id("flac"), "flac");
    }

    #[test]
    fn track_cover_field_skips_empty_and_reads_nested() {
        // Empty first field must not shadow a real later one.
        let o = json!({ "cover": "", "artwork": "https://x/a.jpg" });
        assert_eq!(track_cover_field(&o), "https://x/a.jpg");
        // MusicFree / LX / iTunes spellings.
        assert_eq!(
            track_cover_field(&json!({ "coverImg": "https://x/b.jpg" })),
            "https://x/b.jpg"
        );
        assert_eq!(
            track_cover_field(&json!({ "picUrl": "https://x/c.jpg" })),
            "https://x/c.jpg"
        );
        // NetEase raw nested album object.
        let o = json!({ "al": { "picUrl": "https://x/d.jpg" } });
        assert_eq!(track_cover_field(&o), "https://x/d.jpg");
        let o = json!({ "album": { "cover": "", "blurPicUrl": "https://x/e.jpg" } });
        assert_eq!(track_cover_field(&o), "https://x/e.jpg");
        assert_eq!(track_cover_field(&json!({ "title": "x" })), "");
    }
    #[test]
    fn track_duration_variants_and_trial_classify() {
        assert_eq!(parse_track_duration_ms(&json!({"duration": 213})), 213_000);
        assert_eq!(parse_track_duration_ms(&json!({"durationMs": 213_000})), 213_000);
        assert_eq!(parse_track_duration_ms(&json!({"dt": 213_000})), 213_000);
        assert_eq!(parse_track_duration_ms(&json!({"duration": "03:33"})), 213_000);
        assert_eq!(parse_track_duration_ms(&json!({})), 0);
        // 30s stream against a 213s track is a trial even unmarked.
        assert_eq!(classify_stream_entitlement("", "", "https://x/a.mp3", false, 30.0, 213_000), "preview");
        assert_eq!(stream_duration_sec(&json!({"duration": 30})), 30.0);
    }
}
