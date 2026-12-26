use crate::models::{
    CategoryDef, EpisodeItem, HomeResult, MacCmsSite, MediaDetail, MediaItem, PageResult, PlayLine,
    PluginType, TvChannel,
};
use crate::security::is_blocked_private_host;
use futures_util::future::join_all;
use md5::{Digest as _, Md5};
use once_cell::sync::Lazy;
use parking_lot::RwLock;
use regex::Regex;
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};
use url::Url;

const MACCMS_UA: &str = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

/// Cached parent `type_id` -> child `type_id`s per normalized MacCMS API URL.
/// Many MacCMS v10 sites return empty `list` when querying a parent category (e.g. `电影` id=1, `type_pid=0`),
/// because videos are attached only to leaf child categories (`动作片`, `喜剧片`, etc.).
static MACCMS_CHILDREN: Lazy<RwLock<HashMap<String, HashMap<String, Vec<String>>>>> =
    Lazy::new(|| RwLock::new(HashMap::new()));

/// Drops derived TVBox content caches (MacCMS category tree, T4
/// remote extend payloads) so a config refresh / re-import reloads
/// current content instead of the pre-refresh download.
pub fn clear_tvbox_content_caches() {
    MACCMS_CHILDREN.write().clear();
    T4_EXTEND.write().clear();
}

/// Strips transient MacCMS query parameters (`ac`, `t`, `pg`, `wd`, `ids`, `h`) and fragment from a site API URL,
/// and upgrades public `http://` URLs to `https://` matching iOS `CMSStore.normalize` and Android `MacCMS.normalize`.
pub fn normalize_maccms_api(raw: &str) -> String {
    let trimmed = raw.trim();
    let Ok(mut u) = Url::parse(trimmed) else {
        return trimmed.to_string();
    };
    if u.scheme() == "http" && !u.host_str().is_some_and(is_blocked_private_host) {
        let _ = u.set_scheme("https");
    }
    let kept: Vec<(String, String)> = u
        .query_pairs()
        .filter(|(k, _)| !matches!(k.as_ref(), "ac" | "t" | "pg" | "wd" | "ids" | "h"))
        .map(|(k, v)| (k.into_owned(), v.into_owned()))
        .collect();
    u.set_fragment(None);
    if kept.is_empty() {
        u.set_query(None);
    } else {
        let mut ser = u.query_pairs_mut();
        ser.clear();
        for (k, v) in kept {
            ser.append_pair(&k, &v);
        }
    }
    u.to_string()
}

/// Deterministic 10-char lowercase hex MD5 key for a normalized MacCMS API URL,
/// matching iOS `CMSSite.key(for:)` and Android `CMSSite.key(api)`.
pub fn cms_site_key(api: &str) -> String {
    let norm = normalize_maccms_api(api);
    let digest = Md5::digest(norm.as_bytes());
    hex::encode(digest)[..10].to_string()
}

/// Legacy desktop random UUID CMS key (`cms_<32 hex chars>`).
pub fn is_legacy_random_cms_key(key: &str) -> bool {
    key.strip_prefix("cms_")
        .is_some_and(|rest| rest.len() == 32 && rest.bytes().all(|b| b.is_ascii_hexdigit()))
}

fn maccms_client() -> Result<reqwest::Client, String> {
    crate::net_proxy::apply_proxy_policy(
        reqwest::Client::builder()
            .timeout(std::time::Duration::from_secs(15))
            .user_agent(MACCMS_UA),
    )
    .build()
    .map_err(|e| e.to_string())
}

fn val_to_string(v: Option<&Value>) -> String {
    match v {
        Some(Value::String(s)) => s.trim().to_string(),
        Some(Value::Number(n)) => n.to_string(),
        _ => String::new(),
    }
}

pub(crate) fn parse_pagecount(resp: &Value) -> i32 {
    match resp.get("pagecount") {
        Some(Value::Number(n)) => n.as_i64().unwrap_or(1) as i32,
        Some(Value::String(s)) => s.trim().parse::<i32>().unwrap_or(1),
        _ => 1,
    }
}

fn strip_cdata(raw: &str) -> String {
    let t = raw.trim();
    if let Some(rest) = t.strip_prefix("<![CDATA[") {
        if let Some(inner) = rest.strip_suffix("]]>") {
            return inner.trim().to_string();
        }
    }
    t.replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
}

/// Minimal MacCMS v10 XML (`?at=xml` or default XML endpoints) decoder into JSON-compatible structure.
fn parse_maccms_xml(text: &str) -> Option<Value> {
    if !text.contains("<rss") && !text.contains("<list") && !text.contains("<class") {
        return None;
    }
    let re_ty = Regex::new(r#"(?s)<ty\b([^>]*)>(.*?)</ty>"#).ok()?;
    let re_id = Regex::new(r#"\bid\s*=\s*["']([^"']+)["']"#).ok()?;
    let re_pid = Regex::new(r#"\bpid\s*=\s*["']([^"']+)["']"#).ok()?;
    let re_list_attrs = Regex::new(r#"(?s)<list\b([^>]*)>"#).ok()?;
    let re_pagecount = Regex::new(r#"\bpagecount\s*=\s*["'](\d+)["']"#).ok()?;
    let re_video = Regex::new(r#"(?s)<video>(.*?)</video>"#).ok()?;
    let re_dd = Regex::new(r#"(?s)<dd\b([^>]*)>(.*?)</dd>"#).ok()?;
    let re_flag = Regex::new(r#"\bflag\s*=\s*["']([^"']+)["']"#).ok()?;

    let mut classes = Vec::new();
    for cap in re_ty.captures_iter(text) {
        let attrs = cap.get(1).map(|m| m.as_str()).unwrap_or("");
        let name = strip_cdata(cap.get(2).map(|m| m.as_str()).unwrap_or(""));
        let id = re_id
            .captures(attrs)
            .and_then(|c| c.get(1))
            .map(|m| m.as_str().trim().to_string())
            .unwrap_or_default();
        let pid = re_pid
            .captures(attrs)
            .and_then(|c| c.get(1))
            .map(|m| m.as_str().trim().to_string())
            .unwrap_or_default();
        if !id.is_empty() && !name.is_empty() {
            classes.push(json!({ "type_id": id, "type_pid": pid, "type_name": name }));
        }
    }

    let pagecount = re_list_attrs
        .captures(text)
        .and_then(|c| c.get(1))
        .and_then(|attrs| re_pagecount.captures(attrs.as_str()))
        .and_then(|c| c.get(1))
        .and_then(|m| m.as_str().parse::<i64>().ok())
        .unwrap_or(1);

    let xml_tag = |block: &str, tag: &str| -> String {
        let pat = format!(r"(?s)<{0}\b[^>]*>(.*?)</{0}>", tag);
        Regex::new(&pat)
            .ok()
            .and_then(|r| r.captures(block))
            .and_then(|c| c.get(1))
            .map(|m| strip_cdata(m.as_str()))
            .unwrap_or_default()
    };

    let mut list = Vec::new();
    for cap in re_video.captures_iter(text) {
        let block = cap.get(1).map(|m| m.as_str()).unwrap_or("");
        let id = xml_tag(block, "id");
        let name = xml_tag(block, "name");
        if id.is_empty() || name.is_empty() {
            continue;
        }
        let mut flags = Vec::new();
        let mut urls = Vec::new();
        for dcap in re_dd.captures_iter(block) {
            let dattrs = dcap.get(1).map(|m| m.as_str()).unwrap_or("");
            let flag = re_flag
                .captures(dattrs)
                .and_then(|c| c.get(1))
                .map(|m| m.as_str().trim().to_string())
                .unwrap_or_else(|| "默认线路".to_string());
            let body = strip_cdata(dcap.get(2).map(|m| m.as_str()).unwrap_or(""));
            if !body.is_empty() {
                flags.push(flag);
                urls.push(body);
            }
        }
        list.push(json!({
            "vod_id": id,
            "vod_name": name,
            "vod_pic": xml_tag(block, "pic"),
            "vod_remarks": xml_tag(block, "note"),
            "vod_year": xml_tag(block, "year"),
            "vod_actor": xml_tag(block, "actor"),
            "vod_director": xml_tag(block, "director"),
            "vod_content": xml_tag(block, "des"),
            "type_name": xml_tag(block, "type"),
            "vod_class": xml_tag(block, "type"),
            "vod_play_from": flags.join("$$$"),
            "vod_play_url": urls.join("$$$"),
        }));
    }

    if classes.is_empty() && list.is_empty() {
        return None;
    }
    Some(json!({
        "code": 1,
        "pagecount": pagecount,
        "class": classes,
        "list": list,
    }))
}

async fn maccms_fetch(client: &reqwest::Client, api: &str, params: &[(&str, &str)]) -> Result<Value, String> {
    let clean_api = normalize_maccms_api(api);
    let resp = client
        .get(&clean_api)
        .query(params)
        .send()
        .await
        .map_err(|e| e.to_string())?;
    if !resp.status().is_success() {
        return Err(format!("采集站 HTTP {}", resp.status().as_u16()));
    }
    let body = resp.text().await.map_err(|e| e.to_string())?;
    let cleaned = body.trim_start_matches('\u{FEFF}').trim();
    if cleaned.starts_with('<') {
        if let Some(v) = parse_maccms_xml(cleaned) {
            return Ok(v);
        }
    }
    match serde_json::from_str::<Value>(cleaned) {
        Ok(v) => Ok(v),
        Err(json_err) => {
            // Lenient fallback only for JSON-shaped bodies, so an HTML
            // error page still surfaces as an error instead of a bare string.
            if jsonish_start(cleaned) {
                if let Ok(v) = parse_lenient_json(cleaned) {
                    return Ok(v);
                }
            }
            parse_maccms_xml(cleaned).ok_or_else(|| json_err.to_string())
        }
    }
}

fn parse_maccms_classes(resp: &Value) -> (Vec<CategoryDef>, HashMap<String, Vec<String>>) {
    let mut categories = Vec::new();
    let mut seen_ids = HashSet::new();
    let mut children_map: HashMap<String, Vec<String>> = HashMap::new();
    if let Some(cls) = resp.get("class").and_then(|v| v.as_array()) {
        for c in cls {
            let id = val_to_string(c.get("type_id"));
            let pid = val_to_string(c.get("type_pid"));
            let name = c
                .get("type_name")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .trim()
                .to_string();
            if id.is_empty() || name.is_empty() {
                continue;
            }
            if !pid.is_empty() && pid != "0" && pid != id {
                let entry = children_map.entry(pid).or_default();
                if !entry.contains(&id) {
                    entry.push(id.clone());
                }
            }
            if seen_ids.insert(id.clone()) {
                categories.push(CategoryDef {
                    id,
                    name,
                    is_rank: false,
                    group: None,
                    is_home: false,
                });
            }
        }
    }
    (categories, children_map)
}

/// Parses standard M3U / M3U8 IPTV live playlists into grouped channels.
pub fn parse_m3u(text: &str) -> Vec<TvChannel> {
    let re_group = Regex::new(r#"group-title="([^"]*)""#).unwrap();
    let re_logo = Regex::new(r#"tvg-logo="([^"]*)""#).unwrap();
    let re_id = Regex::new(r#"tvg-id="([^"]*)""#).unwrap();

    let mut channels = Vec::new();
    let mut pending_meta: Option<(String, String, Option<String>, Option<String>)> = None;

    for raw in text.lines() {
        let line = raw.trim();
        if line.is_empty() {
            continue;
        }
        if line.starts_with("#EXTINF:") {
            let group = re_group
                .captures(line)
                .and_then(|c| c.get(1))
                .map(|m| m.as_str().trim().to_string())
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| "默认频道".to_string());
            let logo = re_logo
                .captures(line)
                .and_then(|c| c.get(1))
                .map(|m| m.as_str().trim().to_string())
                .filter(|s| !s.is_empty());
            let epg_id = re_id
                .captures(line)
                .and_then(|c| c.get(1))
                .map(|m| m.as_str().trim().to_string())
                .filter(|s| !s.is_empty());
            let name = line.rsplit(',').next().unwrap_or("未命名频道").trim().to_string();
            pending_meta = Some((group, name, logo, epg_id));
        } else if !line.starts_with('#')
            && (line.starts_with("http://") || line.starts_with("https://") || line.starts_with("rtmp://"))
        {
            let (group, name, logo, epg_id) = pending_meta.take().unwrap_or_else(|| {
                (
                    "默认频道".to_string(),
                    format!("频道 {}", channels.len() + 1),
                    None,
                    None,
                )
            });
            channels.push(TvChannel {
                id: format!("ch_{}", channels.len() + 1),
                group,
                name,
                url: line.to_string(),
                logo,
                epg_id,
                latency_ms: None,
            });
        }
    }
    channels
}

fn is_stream_url(u: &str) -> bool {
    let lower = u.to_ascii_lowercase();
    lower.starts_with("http://")
        || lower.starts_with("https://")
        || lower.starts_with("rtmp://")
        || lower.starts_with("rtsp://")
        || lower.starts_with("rtp://")
        || lower.starts_with("udp://")
        || lower.starts_with("mms://")
}

/// Splits `url#url2` (only treating `#` as separator when another scheme follows).
fn split_live_urls(raw: &str) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for part in raw.split('#') {
        if part.contains("://") || out.is_empty() {
            out.push(part.trim().to_string());
        } else if let Some(last) = out.last_mut() {
            last.push('#');
            last.push_str(part);
        }
    }
    out.into_iter().filter(|u| is_stream_url(u)).collect()
}

fn first_non_empty_str(obj: &Value, keys: &[&str]) -> String {
    for k in keys {
        let s = val_to_string(obj.get(*k));
        if !s.is_empty() {
            return s;
        }
    }
    String::new()
}

fn parse_zhubo_array(arr: &[Value]) -> Vec<TvChannel> {
    let mut channels = Vec::new();
    for item in arr {
        let title = first_non_empty_str(item, &["title", "name"]);
        let raw_addr = first_non_empty_str(item, &["address", "url"]);
        let urls = split_live_urls(&raw_addr);
        if title.is_empty() || urls.is_empty() {
            continue;
        }
        let group = first_non_empty_str(item, &["group", "category"]);
        let group = if group.is_empty() {
            "默认频道".to_string()
        } else {
            group
        };
        let logo = {
            let l = first_non_empty_str(item, &["img", "logo", "xinimg"]);
            if l.is_empty() {
                None
            } else {
                Some(l)
            }
        };
        channels.push(TvChannel {
            id: format!("ch_{}", channels.len() + 1),
            group,
            name: title,
            url: urls[0].clone(),
            logo,
            epg_id: None,
            latency_ms: None,
        });
    }
    channels
}

fn parse_json_live_groups(arr: &[Value]) -> Vec<TvChannel> {
    let mut channels = Vec::new();
    for g in arr {
        let Some(ch_arr) = g
            .get("channels")
            .or_else(|| g.get("channel"))
            .and_then(|v| v.as_array())
        else {
            continue;
        };
        let group = first_non_empty_str(g, &["group", "name"]);
        let group = if group.is_empty() {
            "默认频道".to_string()
        } else {
            group
        };
        for c in ch_arr {
            let name = first_non_empty_str(c, &["name", "title"]);
            if name.is_empty() {
                continue;
            }
            let url = if let Some(u_arr) = c.get("urls").and_then(|v| v.as_array()) {
                u_arr
                    .iter()
                    .filter_map(|v| v.as_str())
                    .map(|s| s.trim().to_string())
                    .find(|s| is_stream_url(s))
            } else {
                let raw = first_non_empty_str(c, &["urls", "url", "address"]);
                split_live_urls(&raw).into_iter().next()
            };
            let Some(url) = url else { continue };
            let logo = {
                let l = first_non_empty_str(c, &["logo", "img"]);
                if l.is_empty() {
                    None
                } else {
                    Some(l)
                }
            };
            let epg_id = {
                let id = first_non_empty_str(c, &["tvgId", "tvgName"]);
                if id.is_empty() {
                    None
                } else {
                    Some(id)
                }
            };
            channels.push(TvChannel {
                id: format!("ch_{}", channels.len() + 1),
                group: group.clone(),
                name,
                url,
                logo,
                epg_id,
                latency_ms: None,
            });
        }
    }
    channels
}

/// Lenient JSON as TVBox configs are really written — a port of Android
/// `LenientJson`: `//`, `/* */` and `#` comments, single quotes, bare keys
/// and values, `=` for `:`, trailing / missing / doubled commas (and `;`),
/// raw line breaks inside strings, a BOM, unknown escapes (kept verbatim,
/// regex rules are often written with a single backslash). Strict
/// `serde_json` rejected configs the Android app imports fine — e.g. a
/// comment line inside the `lives` array failed with
/// "expected `,` or `]` at line 1987". Strings are scanned as strings, so
/// `//` and commas inside quoted URLs are never touched; a bare
/// `http://…` value also survives because `//` right after `:` is not a
/// comment.
pub(crate) fn parse_lenient_json(text: &str) -> Result<Value, String> {
    LenientParser {
        s: text.chars().collect(),
        i: 0,
        depth: 0,
    }
    .root()
}

/// TVBox config entry point shared by every import path (file / URL /
/// paste / drag-in / refresh, depot sub-configs, live JSON): lenient parse,
/// with Android `TVBoxConfig.parse` parity for a leading BOM / junk before
/// the first `{` or `[` and for HTML error pages.
fn parse_tvbox_config_value(text: &str) -> Result<Value, String> {
    let t = text.trim_start_matches(['\u{FEFF}', ' ', '\t', '\r', '\n']);
    if t.starts_with('<') {
        return Err("这个地址返回的是网页，不是 TVBox 配置".to_string());
    }
    if !t.contains(['{', '[']) {
        return Err("不是 TVBox 配置或直播列表".to_string());
    }
    let first = parse_lenient_json(t);
    if let Ok(v) = &first {
        if v.is_object() || v.is_array() {
            return first;
        }
    }
    // Leading junk (e.g. a 说明 line before the config) parses as a bare
    // string value and "succeeds", silently dropping the real config
    // object after it. Retry from each early `{`/`[` (a stray one may sit
    // inside the junk itself) until one parses to an object/array.
    for (start, _) in t
        .char_indices()
        .filter(|(_, c)| matches!(c, '{' | '['))
        .take(32)
    {
        if start == 0 {
            continue;
        }
        if let Ok(v) = parse_lenient_json(&t[start..]) {
            if v.is_object() || v.is_array() {
                return Ok(v);
            }
        }
    }
    first
}

struct LenientParser {
    s: Vec<char>,
    i: usize,
    depth: usize,
}

impl LenientParser {
    fn root(mut self) -> Result<Value, String> {
        self.skip();
        if self.i >= self.s.len() {
            return Err("内容为空".to_string());
        }
        self.value()
    }

    fn fail<T>(&self, what: &str) -> Result<T, String> {
        let upto = &self.s[..self.i.min(self.s.len())];
        let line = upto.iter().filter(|&&c| c == '\n').count() + 1;
        let col = upto.iter().rev().take_while(|&&c| c != '\n').count() + 1;
        Err(format!("JSON 第 {line} 行第 {col} 列：{what}"))
    }

    fn skip(&mut self) {
        while self.i < self.s.len() {
            let c = self.s[self.i];
            match c {
                _ if c <= ' ' || c == '\u{FEFF}' || c == '\u{00A0}' || c == '\u{200B}' => {
                    self.i += 1
                }
                '#' => self.line(),
                '/' if self.peek(1) == Some('/') => self.line(),
                '/' if self.peek(1) == Some('*') => {
                    let mut j = self.i + 2;
                    while j + 1 < self.s.len() && !(self.s[j] == '*' && self.s[j + 1] == '/') {
                        j += 1;
                    }
                    self.i = if j + 1 < self.s.len() { j + 2 } else { self.s.len() };
                }
                _ => return,
            }
        }
    }

    fn peek(&self, ahead: usize) -> Option<char> {
        self.s.get(self.i + ahead).copied()
    }

    fn line(&mut self) {
        while self.i < self.s.len() && self.s[self.i] != '\n' {
            self.i += 1;
        }
        if self.i < self.s.len() {
            self.i += 1;
        }
    }

    fn value(&mut self) -> Result<Value, String> {
        self.skip();
        if self.i >= self.s.len() {
            return self.fail("内容不完整");
        }
        self.depth += 1;
        if self.depth > 256 {
            return self.fail("嵌套过深");
        }
        let v = match self.s[self.i] {
            '{' => self.obj(),
            '[' => self.arr(),
            '"' | '\'' => self.string(self.s[self.i]).map(Value::String),
            _ => self.bare(),
        };
        self.depth -= 1;
        v
    }

    fn obj(&mut self) -> Result<Value, String> {
        let mut out = serde_json::Map::new();
        self.i += 1;
        loop {
            self.skip();
            if self.i >= self.s.len() {
                return self.fail("对象没有结束");
            }
            match self.s[self.i] {
                '}' => {
                    self.i += 1;
                    return Ok(Value::Object(out));
                }
                ',' | ';' => {
                    self.i += 1;
                    continue;
                }
                _ => {}
            }
            let key = if matches!(self.s[self.i], '"' | '\'') {
                self.string(self.s[self.i])?
            } else {
                self.bare_key()?
            };
            self.skip();
            if self.i >= self.s.len() || !matches!(self.s[self.i], ':' | '=') {
                return self.fail(&format!("键 {key} 后面缺少冒号"));
            }
            self.i += 1;
            self.skip();
            if self.i < self.s.len() && matches!(self.s[self.i], ',' | '}') {
                out.insert(key, Value::Null);
                continue;
            }
            let v = self.value()?;
            out.insert(key, v);
        }
    }

    fn arr(&mut self) -> Result<Value, String> {
        let mut out = Vec::new();
        self.i += 1;
        loop {
            self.skip();
            if self.i >= self.s.len() {
                return self.fail("数组没有结束");
            }
            match self.s[self.i] {
                ']' => {
                    self.i += 1;
                    return Ok(Value::Array(out));
                }
                ',' | ';' => {
                    self.i += 1;
                    continue;
                }
                '}' => return self.fail("数组没有结束"),
                _ => {}
            }
            out.push(self.value()?);
        }
    }

    fn bare_key(&mut self) -> Result<String, String> {
        let start = self.i;
        while self.i < self.s.len()
            && !matches!(self.s[self.i], ':' | '=' | ',' | ';' | '}' | '{' | '\n')
        {
            self.i += 1;
        }
        if self.i == start {
            return self.fail("键名为空");
        }
        Ok(self.s[start..self.i].iter().collect::<String>().trim().to_string())
    }

    fn bare(&mut self) -> Result<Value, String> {
        let start = self.i;
        while self.i < self.s.len() {
            let c = self.s[self.i];
            // `;` separates entries like `,` (obj() already skips it);
            // without this a bare value swallows the rest of the object,
            // e.g. `{type:3;api:'csp_B'}` parsed type as the whole tail.
            if matches!(c, ',' | ';' | '}' | ']' | '\n' | '\r') {
                break;
            }
            if c == '/' && self.peek(1) == Some('*') {
                break;
            }
            // `//` starts a comment, except in a bare `http://…` value.
            if c == '/'
                && self.peek(1) == Some('/')
                && self.i > start
                && self.s[self.i - 1] != ':'
            {
                break;
            }
            self.i += 1;
        }
        let t: String = self.s[start..self.i].iter().collect();
        let t = t.trim();
        Ok(match t {
            "" => return self.fail("缺少值"),
            "true" | "True" => Value::Bool(true),
            "false" | "False" => Value::Bool(false),
            "null" | "None" | "undefined" => Value::Null,
            _ => lenient_number(t).unwrap_or_else(|| Value::String(t.to_string())),
        })
    }

    fn string(&mut self, quote: char) -> Result<String, String> {
        let mut out = String::new();
        self.i += 1;
        while self.i < self.s.len() {
            let c = self.s[self.i];
            self.i += 1;
            match c {
                _ if c == quote => return Ok(out),
                '\\' => {
                    if self.i >= self.s.len() {
                        return self.fail("字符串没有结束");
                    }
                    let e = self.s[self.i];
                    self.i += 1;
                    match e {
                        'n' => out.push('\n'),
                        't' => out.push('\t'),
                        'r' => out.push('\r'),
                        'b' => out.push('\u{0008}'),
                        'f' => out.push('\u{000C}'),
                        '0' => out.push('\u{0000}'),
                        'u' => match self.hex4() {
                            Some(code) => out.push(self.unicode_escape(code)),
                            None => out.push_str("\\u"),
                        },
                        'x' => match self.hex2() {
                            Some(code) => out.push(char::from_u32(code).unwrap_or('\u{FFFD}')),
                            None => out.push_str("\\x"),
                        },
                        '\n' => {}
                        '\r' => {
                            if self.peek(0) == Some('\n') {
                                self.i += 1;
                            }
                        }
                        '"' | '\'' | '\\' | '/' | '`' => out.push(e),
                        // Unknown escape: keep both characters.
                        _ => {
                            out.push('\\');
                            out.push(e);
                        }
                    }
                }
                _ => out.push(c),
            }
        }
        self.fail("字符串没有结束")
    }

    fn hex4(&mut self) -> Option<u32> {
        let part: String = self.s.get(self.i..self.i + 4)?.iter().collect();
        let code = u32::from_str_radix(&part, 16).ok()?;
        self.i += 4;
        Some(code)
    }

    fn hex2(&mut self) -> Option<u32> {
        let part: String = self.s.get(self.i..self.i + 2)?.iter().collect();
        let code = u32::from_str_radix(&part, 16).ok()?;
        self.i += 2;
        Some(code)
    }

    fn unicode_escape(&mut self, code: u32) -> char {
        // Combine a UTF-16 surrogate pair written as two \uXXXX escapes.
        if (0xD800..0xDC00).contains(&code)
            && self.peek(0) == Some('\\')
            && self.peek(1) == Some('u')
        {
            let save = self.i;
            self.i += 2;
            if let Some(low) = self.hex4() {
                if (0xDC00..0xE000).contains(&low) {
                    let c = 0x10000 + ((code - 0xD800) << 10) + (low - 0xDC00);
                    return char::from_u32(c).unwrap_or('\u{FFFD}');
                }
            }
            self.i = save;
        }
        char::from_u32(code).unwrap_or('\u{FFFD}')
    }
}

fn lenient_number(t: &str) -> Option<Value> {
    let first = t.chars().next()?;
    if !(first.is_ascii_digit() || matches!(first, '-' | '+' | '.')) {
        return None;
    }
    if let Some(hex) = t.strip_prefix("0x").or_else(|| t.strip_prefix("0X")) {
        return i64::from_str_radix(hex, 16).ok().map(Value::from);
    }
    let n = t.strip_prefix('+').unwrap_or(t);
    if let Ok(v) = n.parse::<i64>() {
        return Some(Value::from(v));
    }
    if n.chars().all(|c| c.is_ascii_digit() || matches!(c, '.' | 'e' | 'E' | '+' | '-')) {
        return n
            .parse::<f64>()
            .ok()
            .filter(|v| v.is_finite())
            .and_then(serde_json::Number::from_f64)
            .map(Value::Number);
    }
    None
}

/// True when the first meaningful token (past BOM / whitespace / comment
/// lines) opens a JSON object or array. `#EXTM3U` and TXT genre lists are
/// not JSON even though they start with `#`.
fn jsonish_start(t: &str) -> bool {
    let mut rest = t;
    loop {
        rest = rest.trim_start_matches(['\u{FEFF}', ' ', '\t', '\r', '\n']);
        if let Some(r) = rest.strip_prefix("//") {
            rest = r.split_once('\n').map(|(_, tail)| tail).unwrap_or("");
        } else if let Some(r) = rest.strip_prefix("/*") {
            match r.find("*/") {
                Some(end) => rest = &r[end + 2..],
                None => return false,
            }
        } else if rest.starts_with('#')
            && !rest[1..].trim_start().to_ascii_uppercase().starts_with("EXT")
        {
            // A `#` comment line only counts when JSON follows it; TXT
            // lists keep falling through to the genre parser below.
            let tail = rest.split_once('\n').map(|(_, tail)| tail).unwrap_or("");
            if jsonish_start(tail) {
                return true;
            }
            return false;
        } else {
            return rest.starts_with('{') || rest.starts_with('[');
        }
    }
}

/// Parses M3U/M3U8, TVBox TXT (`分组,#genre#`), Xiuguo `zhubo` JSON, and TVBox JSON channel lists.
pub fn parse_live_channels(text: &str) -> Vec<TvChannel> {
    let t = text.trim_start_matches('\u{FEFF}').trim();
    if t.is_empty() {
        return Vec::new();
    }
    if jsonish_start(t) {
        if let Ok(val) = parse_lenient_json(t) {
            if let Some(arr) = val.get("zhubo").and_then(|v| v.as_array()) {
                let chs = parse_zhubo_array(arr);
                if !chs.is_empty() {
                    return chs;
                }
            }
            let groups_arr = val.as_array().or_else(|| {
                val.get("groups")
                    .or_else(|| val.get("lives"))
                    .or_else(|| val.get("data"))
                    .and_then(|v| v.as_array())
            });
            if let Some(arr) = groups_arr {
                let chs = parse_json_live_groups(arr);
                if !chs.is_empty() {
                    return chs;
                }
            }
        }
        return Vec::new();
    }
    let upper = t.chars().take(16).collect::<String>().to_ascii_uppercase();
    if upper.starts_with("#EXTM3U") || t.contains("#EXTINF:") || t.contains("#extinf:") {
        let chs = parse_m3u(t);
        if !chs.is_empty() {
            return chs;
        }
    }

    // TVBox TXT format: `分组,#genre#` + `频道名,url#url2`
    let mut channels = Vec::new();
    let mut group = "默认频道".to_string();
    for raw in t.lines() {
        let line = raw.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let lower = line.to_ascii_lowercase();
        if lower.starts_with("ua=")
            || lower.starts_with("referer=")
            || lower.starts_with("origin=")
            || lower.starts_with("header=")
            || lower.starts_with("parse=")
            || lower.starts_with("click=")
            || lower.starts_with("format=")
        {
            continue;
        }
        let Some((left, right)) = line.split_once(',') else {
            continue;
        };
        let left = left.trim();
        let right = right.trim();
        if right.to_ascii_lowercase().contains("#genre#") {
            let clean_group = match left.rsplit_once('_') {
                Some((g, _)) if !g.trim().is_empty() => g.trim(),
                _ => left,
            };
            group = if clean_group.is_empty() {
                "默认频道".to_string()
            } else {
                clean_group.to_string()
            };
            continue;
        }
        if left.is_empty() {
            continue;
        }
        let urls = split_live_urls(right);
        if let Some(first_url) = urls.first() {
            let clean_url = first_url.split('$').next().unwrap_or(first_url).trim();
            if is_stream_url(clean_url) {
                channels.push(TvChannel {
                    id: format!("ch_{}", channels.len() + 1),
                    group: group.clone(),
                    name: left.to_string(),
                    url: clean_url.to_string(),
                    logo: None,
                    epg_id: None,
                    latency_ms: None,
                });
            }
        }
    }
    channels
}

fn resolve_http_url(base_url: Option<&str>, raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    let lower = trimmed.to_ascii_lowercase();
    if lower.starts_with("http://") || lower.starts_with("https://") {
        return Some(trimmed.to_string());
    }
    let base = base_url.and_then(|b| Url::parse(b.trim()).ok())?;
    let joined = base.join(trimmed).ok()?;
    if matches!(joined.scheme(), "http" | "https") {
        Some(joined.to_string())
    } else {
        None
    }
}

fn parse_positive_count(v: Option<&Value>) -> i64 {
    match v {
        Some(Value::Number(n)) => n.as_i64().unwrap_or(0).max(0),
        Some(Value::String(s)) => s.trim().parse::<i64>().unwrap_or(0).max(0),
        _ => 0,
    }
}

/// Extracts TVBox multi-repo (`storeHouse` / `urls`) sub-config addresses when no direct `sites` are present.
pub fn extract_tvbox_depot_urls(text: &str, base_url: Option<&str>) -> Vec<(String, String)> {
    let Ok(val) = parse_tvbox_config_value(text) else {
        return Vec::new();
    };
    let has_store = val.get("storeHouse").and_then(|v| v.as_array()).is_some();
    if !has_store && val.get("sites").is_some() {
        return Vec::new();
    }
    let mut out = Vec::new();
    let mut seen = HashSet::new();
    if let Some(arr) = val.get("storeHouse").and_then(|v| v.as_array()) {
        for item in arr {
            let raw = first_non_empty_str(item, &["sourceUrl", "url"]);
            if let Some(u) = resolve_http_url(base_url, &raw) {
                if seen.insert(u.clone()) {
                    let name = first_non_empty_str(item, &["sourceName", "name"]);
                    out.push((
                        if name.is_empty() {
                            "多仓线路".to_string()
                        } else {
                            name
                        },
                        u,
                    ));
                }
            }
        }
    }
    if let Some(arr) = val.get("urls").and_then(|v| v.as_array()) {
        for item in arr {
            let (name, raw) = if let Some(s) = item.as_str() {
                (String::new(), s.trim().to_string())
            } else {
                (
                    first_non_empty_str(item, &["name", "title"]),
                    first_non_empty_str(item, &["url", "sourceUrl"]),
                )
            };
            if let Some(u) = resolve_http_url(base_url, &raw) {
                if seen.insert(u.clone()) {
                    out.push((
                        if name.is_empty() {
                            "多仓线路".to_string()
                        } else {
                            name
                        },
                        u,
                    ));
                }
            }
        }
    }
    out
}

/// Site kind wire name, mirroring Android `SiteKind.of(type, api)`, plus
/// one desktop addition: a `csp_*` site whose ext is a plain `.py`
/// address is a Python site (on Android a JAR spider would load the
/// script; desktop runs it in the Python host directly).
pub fn tvbox_site_kind(stype: i64, api: &str, ext: &str) -> &'static str {
    let path = api
        .split(['?', '#'])
        .next()
        .unwrap_or("")
        .to_ascii_lowercase();
    let query = api
        .split_once('?')
        .map(|(_, q)| q.to_ascii_lowercase())
        .unwrap_or_default();
    match stype {
        0 => "cms-xml",
        1 => "cms-json",
        4 => "t4",
        3 => {
            if api.starts_with("csp_") && crate::py_runtime::is_py_address(ext) {
                "py"
            } else if api.starts_with("csp_") {
                "jar"
            } else if path.ends_with(".py") || api.starts_with("py_") || query.ends_with(".py") {
                "py"
            } else if path.ends_with(".js") || query.ends_with(".js") {
                "js"
            } else {
                "unsupported"
            }
        }
        _ => "unsupported",
    }
}

fn tvbox_flag(obj: &Value, key: &str) -> bool {
    // Android `flag()`: absent means true; "0"/"false" (or numeric 0) means false.
    match obj.get(key) {
        None | Some(Value::Null) => true,
        Some(Value::Bool(b)) => *b,
        Some(Value::Number(n)) => n.as_i64() != Some(0),
        Some(Value::String(v)) => {
            let v = v.trim();
            v != "0" && !v.eq_ignore_ascii_case("false")
        }
        _ => true,
    }
}

/// Android `resolveTree` + `ext()` parity for a site `ext`: only
/// `./` / `../` strings (including the `img+./` / `img+../` forms)
/// are resolved against the config address; every other string —
/// `/path`, `lib/x.json`, absolute URLs, `clan://…`, plain tokens —
/// passes through unchanged. Object/array exts have their string
/// values resolved recursively, then become compact JSON; a plain
/// string ext is trimmed. The result is what `spider.init` receives,
/// exactly as on Android (no host-side rewriting beyond this).
fn resolve_ext_value(v: Option<&Value>, base_url: Option<&str>) -> String {
    match v {
        None | Some(Value::Null) => String::new(),
        Some(Value::String(s)) => resolve_ext_string(s, base_url).trim().to_string(),
        Some(other) => resolve_ext_tree(other, base_url).to_string(),
    }
}

fn resolve_ext_tree(v: &Value, base_url: Option<&str>) -> Value {
    match v {
        Value::String(s) => Value::String(resolve_ext_string(s, base_url)),
        Value::Array(arr) => {
            Value::Array(arr.iter().map(|item| resolve_ext_tree(item, base_url)).collect())
        }
        Value::Object(map) => Value::Object(
            map.iter()
                .map(|(k, val)| (k.clone(), resolve_ext_tree(val, base_url)))
                .collect(),
        ),
        other => other.clone(),
    }
}

fn resolve_ext_string(s: &str, base_url: Option<&str>) -> String {
    let (prefix, path) = match s.strip_prefix("img+") {
        Some(rest) => ("img+", rest),
        None => ("", s),
    };
    if !(path.starts_with("./") || path.starts_with("../")) {
        return s.to_string();
    }
    match resolve_http_url(base_url, path) {
        Some(resolved) => format!("{prefix}{resolved}"),
        None => s.to_string(),
    }
}

fn tvbox_name_is_adult(name: &str) -> bool {
    // Android ADULT regex: 🔞|18\+|18禁|成人|情色|\bporn\b (case-insensitive).
    let lower = name.to_ascii_lowercase();
    name.contains('🔞')
        || name.contains("18+")
        || name.contains("18禁")
        || name.contains("成人")
        || name.contains("情色")
        || lower
            .split(|c: char| !c.is_ascii_alphanumeric() && c != '_')
            .any(|w| w == "porn")
}

fn tvbox_site_key(kind: &str, api: &str, ext: &str, name: &str) -> String {
    match kind {
        // Keep the long-standing CMS key so existing home folders / history match.
        "cms-xml" | "cms-json" => cms_site_key(api),
        "t4" => {
            let digest = Md5::digest(format!("{api}|{ext}").as_bytes());
            format!("t4_{}", &hex::encode(digest)[..10])
        }
        _ => {
            let digest = Md5::digest(format!("{name}|{api}|{ext}").as_bytes());
            format!("tv_{}", &hex::encode(digest)[..10])
        }
    }
}

/// Extracts TVBox 点播 sites and IPTV/Xiuguo live URLs from a TVBox JSON config.
///
/// Desktop can browse CMS XML (`type: 0`), CMS JSON (`type: 1`) and T4 remote
/// (`type: 4`) sites over plain HTTP, JAR sites (`type: 3`, `csp_*`) via
/// the bundled Java host — their spider address (site `jar`, else top-level
/// `spider`) is stored on the site — and Python sites (`type: 3`, `.py`
/// api / `py_*` / `csp_*` with a `.py` ext) via the bundled Python host,
/// and JS sites (`type: 3`, `.js` api — drpy engines with the rule in
/// `ext`, or a direct rule/spider script) via the embedded QuickJS
/// runtime. JAR/Python/JS sites stay `enabled: false` so they never
/// enter the home page / search-all; they are usable from the 点播
/// single-site page.
pub fn parse_tvbox_json(text: &str) -> Result<(Vec<MacCmsSite>, Vec<(String, String)>), String> {
    parse_tvbox_json_with_base(text, None)
}

/// Variant of `parse_tvbox_json` that also resolves relative live / site URLs against `base_url`
/// and supports Xiuguo multi-repo live configs (`{"pingtai": [{"address": "jsonkawayi.txt", "title": "...", "Number": "89"}]}`).
pub fn parse_tvbox_json_with_base(
    text: &str,
    base_url: Option<&str>,
) -> Result<(Vec<MacCmsSite>, Vec<(String, String)>), String> {
    let val: Value =
        parse_tvbox_config_value(text).map_err(|e| format!("TVBox 配置解析失败：{e}"))?;
    let mut sites: Vec<MacCmsSite> = Vec::new();
    let mut seen_keys = HashSet::new();
    // Top-level spider JAR, inherited by JAR sites without their own `jar`
    // (Android `TVBoxConfig.jarOf` parity).
    let spider = val
        .get("spider")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .trim()
        .to_string();

    if let Some(arr) = val.get("sites").and_then(|v| v.as_array()) {
        for s in arr {
            if sites.len() >= 300 {
                break;
            }
            let stype = s.get("type").and_then(|v| v.as_i64()).unwrap_or(-1);
            let raw_api = s.get("api").and_then(|v| v.as_str()).unwrap_or("").trim();
            let name = s
                .get("name")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .trim()
                .to_string();
            if raw_api.is_empty() && name.is_empty() {
                continue;
            }
            let ext = resolve_ext_value(s.get("ext"), base_url);
            let kind = tvbox_site_kind(stype, raw_api, &ext);
            // CMS/T4 are browsed over HTTP and join home/search; JAR/Python/JS
            // sites are supported too but stay disabled (点播 single-site only).
            let http_supported = matches!(kind, "cms-xml" | "cms-json" | "t4");
            let jar = if kind == "jar" {
                let own = s.get("jar").and_then(|v| v.as_str()).unwrap_or("").trim();
                let raw_jar = if own.is_empty() { spider.as_str() } else { own };
                crate::jar_runtime::resolve_jar_spec(raw_jar, base_url)
            } else {
                String::new()
            };
            let api = if (kind == "py" && crate::py_runtime::is_py_address(raw_api))
                || (kind == "js" && crate::js_runtime::is_js_address(raw_api))
            {
                // A relative script address (`./x.py` / `./drpy.js`) resolves
                // against the config address; absolute / local paths pass through.
                resolve_http_url(base_url, raw_api).unwrap_or_else(|| raw_api.to_string())
            } else if http_supported {
                let resolved = resolve_http_url(base_url, raw_api)
                    .unwrap_or_else(|| raw_api.to_string());
                // CMS keys/URLs keep the historical normalization; T4 endpoints
                // keep their own query string (it is part of the interface).
                let api = if kind == "t4" {
                    resolved
                } else {
                    normalize_maccms_api(&resolved)
                };
                let Ok(u) = Url::parse(&api) else { continue };
                if !matches!(u.scheme(), "http" | "https")
                    || is_blocked_private_host(u.host_str().unwrap_or(""))
                {
                    continue;
                }
                api
            } else {
                raw_api.to_string()
            };
            let display_name = if name.is_empty() {
                "TVBox 站点".to_string()
            } else {
                name.chars().take(60).collect()
            };
            let key = tvbox_site_key(kind, &api, &ext, &display_name);
            if !seen_keys.insert(key.clone()) {
                continue;
            }
            sites.push(MacCmsSite {
                key,
                adult: s.get("adult").and_then(|v| v.as_bool()).unwrap_or(false)
                    || tvbox_name_is_adult(&display_name),
                name: display_name,
                api,
                // JAR/JS/Python sites stay disabled so they never enter
                // home/search-all; they are usable from the 点播
                // single-site page.
                enabled: http_supported,
                origin: Some("TVBox".to_string()),
                kind: kind.to_string(),
                ext,
                jar,
                searchable: tvbox_flag(s, "searchable"),
                hide: s.get("hide").and_then(|v| v.as_i64()) == Some(1),
                // Ownership is assigned by the importer, which knows
                // which config record this parse belongs to.
                tvbox_config_ids: Vec::new(),
            });
        }
    }

    let mut live_urls = Vec::new();
    // Dedup by (name, address): the same playlist address under two
    // different names is two entries the config author listed on
    // purpose (Android parity); only an exact name+address repeat
    // collapses.
    let mut seen_lives: HashSet<(String, String)> = HashSet::new();
    if let Some(lives) = val.get("lives").and_then(|v| v.as_array()) {
        for (i, l) in lives.iter().enumerate() {
            if l.get("group").and_then(|v| v.as_str()) == Some("redirect") {
                if let Some(chs) = l.get("channels").and_then(|v| v.as_array()) {
                    for ch in chs {
                        let cname = first_non_empty_str(ch, &["name", "title"]);
                        if let Some(u_arr) = ch.get("urls").and_then(|v| v.as_array()) {
                            for u_val in u_arr {
                                if let Some(raw_u) = u_val.as_str() {
                                    if let Some(resolved) = resolve_http_url(base_url, raw_u) {
                                        let label = if cname.is_empty() {
                                            format!("TVBox 直播 {}", i + 1)
                                        } else {
                                            cname.clone()
                                        };
                                        if seen_lives.insert((label.clone(), resolved.clone())) {
                                            live_urls.push((label, resolved));
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                continue;
            }
            let raw_u = first_non_empty_str(l, &["url", "address"]);
            if let Some(resolved) = resolve_http_url(base_url, &raw_u) {
                let name = first_non_empty_str(l, &["name", "title"]);
                let label = if name.is_empty() {
                    "TVBox 直播源".to_string()
                } else {
                    name
                };
                if seen_lives.insert((label.clone(), resolved.clone())) {
                    live_urls.push((label, resolved));
                }
            }
        }
    }

    if let Some(pingtai) = val.get("pingtai").and_then(|v| v.as_array()) {
        for (i, item) in pingtai.iter().enumerate() {
            let raw_addr = first_non_empty_str(item, &["address", "url"]);
            let Some(resolved) = resolve_http_url(base_url, &raw_addr) else {
                continue;
            };
            let raw_title = first_non_empty_str(item, &["title", "name"]);
            let title = if raw_title.is_empty() {
                Url::parse(&resolved)
                    .ok()
                    .and_then(|u| u.path_segments()?.next_back().map(|s| s.to_string()))
                    .map(|s| s.split('.').next().unwrap_or(&s).to_string())
                    .filter(|s| !s.is_empty())
                    .unwrap_or_else(|| format!("直播 {}", i + 1))
            } else {
                raw_title
            };
            let count = parse_positive_count(item.get("Number").or_else(|| item.get("number")));
            let display_name = if count > 0 {
                format!("{} ({})", title, count)
            } else {
                title
            };
            if seen_lives.insert((display_name.clone(), resolved.clone())) {
                live_urls.push((display_name, resolved));
            }
        }
    }

    Ok((sites, live_urls))
}

/// Fetches MacCMS `/api.php/provide/vod/` home categories + items.
pub async fn maccms_home(site: &MacCmsSite) -> Result<HomeResult, String> {
    let client = maccms_client()?;
    let norm_api = normalize_maccms_api(&site.api);
    let cat_resp = maccms_fetch(&client, &norm_api, &[("ac", "list")]).await?;
    let (mut parsed_cats, mut children_map) = parse_maccms_classes(&cat_resp);

    let list_resp = maccms_fetch(&client, &norm_api, &[("ac", "detail"), ("pg", "1")]).await?;
    let mut items = extract_maccms_items(&list_resp, &site.key);
    if items.is_empty() {
        if let Ok(alt) = maccms_fetch(&client, &norm_api, &[("ac", "videolist"), ("pg", "1")]).await {
            items = extract_maccms_items(&alt, &site.key);
        }
    }
    if parsed_cats.is_empty() {
        let (fallback_cats, fallback_children) = parse_maccms_classes(&list_resp);
        parsed_cats = fallback_cats;
        children_map = fallback_children;
    }
    if !children_map.is_empty() {
        MACCMS_CHILDREN.write().insert(norm_api, children_map);
    }

    // Prepend a "最新" (unfiltered latest) tab matching iOS MacCMSProvider so the default home view
    // and the refresh button always reload the latest stream rather than querying a possibly-empty parent `type_id`.
    let mut categories = Vec::with_capacity(parsed_cats.len() + 1);
    categories.push(CategoryDef {
        id: "__latest__".to_string(),
        name: "最新".to_string(),
        is_rank: false,
        group: None,
        is_home: true,
    });
    categories.extend(parsed_cats);

    Ok(HomeResult { categories, items })
}

async fn fetch_maccms_category_single(
    client: &reqwest::Client,
    norm_api: &str,
    site_key: &str,
    type_id: &str,
    page: i32,
) -> Result<(Vec<MediaItem>, i32), String> {
    let pg = page.to_string();
    let is_latest = type_id.is_empty() || type_id == "__latest__";
    let resp = if is_latest {
        maccms_fetch(client, norm_api, &[("ac", "detail"), ("pg", &pg)]).await?
    } else {
        maccms_fetch(client, norm_api, &[("ac", "detail"), ("t", type_id), ("pg", &pg)]).await?
    };
    let mut items = extract_maccms_items(&resp, site_key);
    let mut pagecount = parse_pagecount(&resp);

    // Fallback to `ac=videolist` for MacCMS deployments that only return category feeds under `videolist`.
    if items.is_empty() {
        let alt_res = if is_latest {
            maccms_fetch(client, norm_api, &[("ac", "videolist"), ("pg", &pg)]).await
        } else {
            maccms_fetch(
                client,
                norm_api,
                &[("ac", "videolist"), ("t", type_id), ("pg", &pg)],
            )
            .await
        };
        if let Ok(alt) = alt_res {
            let alt_items = extract_maccms_items(&alt, site_key);
            if !alt_items.is_empty() {
                items = alt_items;
                pagecount = parse_pagecount(&alt);
            }
        }
    }
    Ok((items, pagecount))
}

pub async fn maccms_category(site: &MacCmsSite, type_id: &str, page: i32) -> Result<PageResult, String> {
    let client = maccms_client()?;
    let norm_api = normalize_maccms_api(&site.api);
    let (mut items, mut pagecount) =
        fetch_maccms_category_single(&client, &norm_api, &site.key, type_id, page).await?;

    // If a parent category (e.g. `电影` id=1, `电视剧` id=2) has zero direct items,
    // aggregate its child categories (where `type_pid == type_id`) so clicking top-level categories works.
    if items.is_empty() && !type_id.is_empty() && type_id != "__latest__" {
        let mut children = MACCMS_CHILDREN
            .read()
            .get(&norm_api)
            .and_then(|m| m.get(type_id))
            .cloned();

        if children.is_none() {
            if let Ok(cat_resp) = maccms_fetch(&client, &norm_api, &[("ac", "list")]).await {
                let (_, map) = parse_maccms_classes(&cat_resp);
                children = map.get(type_id).cloned();
                if !map.is_empty() {
                    MACCMS_CHILDREN.write().insert(norm_api.clone(), map);
                }
            }
        }

        if let Some(child_ids) = children.filter(|v| !v.is_empty()) {
            let futs = child_ids.iter().take(4).map(|cid| {
                let c = client.clone();
                let api = norm_api.clone();
                let key = site.key.clone();
                let cid_owned = cid.clone();
                async move { fetch_maccms_category_single(&c, &api, &key, &cid_owned, page).await }
            });
            let results = join_all(futs).await;
            let mut buckets: Vec<Vec<MediaItem>> = Vec::new();
            let mut max_pages = 1;
            for r in results {
                if let Ok((c_items, c_pc)) = r {
                    if c_pc > max_pages {
                        max_pages = c_pc;
                    }
                    if !c_items.is_empty() {
                        buckets.push(c_items);
                    }
                }
            }
            // Round-robin interleave child feeds for balanced variety and deduplicate by `vod_id`.
            let mut seen = HashSet::new();
            let mut merged = Vec::new();
            let max_len = buckets.iter().map(|b| b.len()).max().unwrap_or(0);
            for idx in 0..max_len {
                for b in &buckets {
                    if let Some(it) = b.get(idx) {
                        if seen.insert(it.id.clone()) {
                            merged.push(it.clone());
                        }
                    }
                }
            }
            items = merged;
            pagecount = max_pages;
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

pub async fn maccms_search(site: &MacCmsSite, keyword: &str, page: i32) -> Result<PageResult, String> {
    let client = maccms_client()?;
    let norm_api = normalize_maccms_api(&site.api);
    let pg = page.to_string();
    let resp = maccms_fetch(
        &client,
        &norm_api,
        &[("ac", "detail"), ("wd", keyword), ("pg", &pg)],
    )
    .await?;
    let mut items = extract_maccms_items(&resp, &site.key);
    let mut pagecount = parse_pagecount(&resp);
    if items.is_empty() {
        if let Ok(alt) = maccms_fetch(
            &client,
            &norm_api,
            &[("ac", "videolist"), ("wd", keyword), ("pg", &pg)],
        )
        .await
        {
            let alt_items = extract_maccms_items(&alt, &site.key);
            if !alt_items.is_empty() {
                items = alt_items;
                pagecount = parse_pagecount(&alt);
            }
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

pub async fn maccms_detail(site: &MacCmsSite, vod_id: &str) -> Result<MediaDetail, String> {
    let client = maccms_client()?;
    let norm_api = normalize_maccms_api(&site.api);
    let mut resp = maccms_fetch(&client, &norm_api, &[("ac", "detail"), ("ids", vod_id)]).await?;
    if resp
        .get("list")
        .and_then(|v| v.as_array())
        .is_none_or(|a| a.is_empty())
    {
        // XML (`type: 0`) deployments answer detail under `ac=videolist`.
        if let Ok(alt) = maccms_fetch(&client, &norm_api, &[("ac", "videolist"), ("ids", vod_id)]).await {
            if alt.get("list").and_then(|v| v.as_array()).is_some_and(|a| !a.is_empty()) {
                resp = alt;
            }
        }
    }
    let first = resp
        .get("list")
        .and_then(|v| v.as_array())
        .and_then(|a| a.first())
        .ok_or("未找到该剧集详情")?;

    Ok(detail_from_vod(site, vod_id, first, false))
}

pub(crate) fn extract_maccms_items(resp: &Value, plugin_id: &str) -> Vec<MediaItem> {
    let mut out = Vec::new();
    if let Some(list) = resp.get("list").and_then(|v| v.as_array()) {
        for x in list {
            let id = val_to_string(x.get("vod_id"));
            let title = val_to_string(x.get("vod_name"));
            if id.is_empty() || title.is_empty() {
                continue;
            }
            let raw_cover = val_to_string(x.get("vod_pic"));
            let cover = if raw_cover.starts_with("//") {
                format!("https:{}", raw_cover)
            } else {
                raw_cover
            };
            let score_s = val_to_string(x.get("vod_score"));
            let year_s = val_to_string(x.get("vod_year"));
            out.push(MediaItem {
                id,
                plugin_id: plugin_id.to_string(),
                title,
                cover,
                remarks: val_to_string(x.get("vod_remarks")),
                score: if score_s.is_empty() { None } else { Some(score_s) },
                year: if year_s.is_empty() { None } else { Some(year_s) },
                tags: x
                    .get("vod_class")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .split(',')
                    .map(|s| s.trim().to_string())
                    .filter(|s| !s.is_empty())
                    .collect(),
                actors: Vec::new(),
                badges: Vec::new(),
                kind: Some(PluginType::Video),
                ..Default::default()
            });
        }
    }
    out
}


// ---------------------------------------------------------------- T4 remote

/// Resolved T4 `extend` payloads keyed by `api|ext` (Android `RemoteSpider.init`
/// fetches a URL ext once and reuses it for every call).
static T4_EXTEND: Lazy<RwLock<HashMap<String, String>>> =
    Lazy::new(|| RwLock::new(HashMap::new()));

async fn t4_extend(client: &reqwest::Client, site: &MacCmsSite) -> String {
    let ext = site.ext.trim();
    if ext.is_empty() {
        return String::new();
    }
    if !ext.starts_with("http://") && !ext.starts_with("https://") {
        return ext.to_string();
    }
    let cache_key = format!("{}|{}", site.api, ext);
    if let Some(hit) = T4_EXTEND.read().get(&cache_key) {
        return hit.clone();
    }
    match client.get(ext).send().await {
        Ok(resp) if resp.status().is_success() => match resp.text().await {
            Ok(text) => {
                let text = text.trim().to_string();
                T4_EXTEND.write().insert(cache_key, text.clone());
                text
            }
            Err(_) => ext.to_string(),
        },
        _ => ext.to_string(),
    }
}

/// One T4 / hipy remote call (Android `RemoteSpider.call`): content calls as
/// query parameters, `extend` appended, form POST when extend is long.
async fn t4_call(site: &MacCmsSite, params: &[(&str, &str)]) -> Result<Value, String> {
    let client = maccms_client()?;
    let extend = t4_extend(&client, site).await;
    let mut q: Vec<(&str, &str)> = params.to_vec();
    if !extend.is_empty() {
        q.push(("extend", extend.as_str()));
    }
    let resp = if extend.len() <= 1000 {
        client.get(&site.api).query(&q).send().await
    } else {
        client.post(&site.api).form(&q).send().await
    }
    .map_err(|e| format!("T4 站点请求失败：{e}"))?;
    if !resp.status().is_success() {
        return Err(format!("T4 站点 HTTP {}", resp.status().as_u16()));
    }
    let body = resp.text().await.map_err(|e| e.to_string())?;
    let cleaned = body.trim_start_matches('\u{FEFF}').trim();
    let start = cleaned.find('{').unwrap_or(0);
    serde_json::from_str::<Value>(&cleaned[start..])
        .or_else(|_| parse_lenient_json(&cleaned[start..]))
        .map_err(|_| "T4 站点没有返回有效的 JSON".to_string())
}

pub(crate) fn t4_categories(resp: &Value) -> Vec<CategoryDef> {
    let mut out = Vec::new();
    let mut seen = HashSet::new();
    if let Some(cls) = resp.get("class").and_then(|v| v.as_array()) {
        for c in cls {
            let id = val_to_string(c.get("type_id"));
            let name = val_to_string(c.get("type_name"));
            if !id.is_empty() && !name.is_empty() && seen.insert(id.clone()) {
                out.push(CategoryDef {
                    id,
                    name,
                    is_rank: false,
                    group: None,
                    is_home: false,
                });
            }
        }
    }
    out
}

pub async fn t4_home(site: &MacCmsSite) -> Result<HomeResult, String> {
    let resp = t4_call(site, &[("filter", "true")]).await?;
    let mut categories = vec![CategoryDef {
        id: "__latest__".to_string(),
        name: "推荐".to_string(),
        is_rank: false,
        group: None,
        is_home: true,
    }];
    categories.extend(t4_categories(&resp));
    Ok(HomeResult {
        categories,
        items: extract_maccms_items(&resp, &site.key),
    })
}

pub async fn t4_category(site: &MacCmsSite, type_id: &str, page: i32) -> Result<PageResult, String> {
    let pg = page.to_string();
    let resp = if type_id.is_empty() || type_id == "__latest__" {
        t4_call(site, &[("filter", "true")]).await?
    } else {
        use base64::{engine::general_purpose::STANDARD as B64, Engine as _};
        let ext = B64.encode("{}");
        t4_call(
            site,
            &[("ac", "detail"), ("t", type_id), ("pg", &pg), ("ext", &ext)],
        )
        .await?
    };
    let items = extract_maccms_items(&resp, &site.key);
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

pub async fn t4_search(site: &MacCmsSite, keyword: &str, page: i32) -> Result<PageResult, String> {
    let pg = page.to_string();
    let mut params = vec![("wd", keyword), ("quick", "false")];
    if page > 1 {
        params.push(("pg", &pg));
    }
    let resp = t4_call(site, &params).await?;
    let items = extract_maccms_items(&resp, &site.key);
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

/// Shared detail builder for CMS and T4 payloads (same `vod_*` shape).
/// `keep_opaque_episodes`: T4 episode ids are resolved later via `?play=`,
/// so non-URL ids must survive; CMS episodes are direct stream URLs.
pub(crate) fn detail_from_vod(site: &MacCmsSite, vod_id: &str, first: &Value, keep_opaque_episodes: bool) -> MediaDetail {
    let froms: Vec<&str> = first
        .get("vod_play_from")
        .and_then(|v| v.as_str())
        .unwrap_or("默认线路")
        .split("$$$")
        .collect();
    let urls: Vec<&str> = first
        .get("vod_play_url")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .split("$$$")
        .collect();
    let mut lines = Vec::new();
    for (idx, group_str) in urls.iter().enumerate() {
        let line_name = froms.get(idx).copied().unwrap_or("线路").trim().to_string();
        let mut episodes = Vec::new();
        for seg in group_str.split('#') {
            let trimmed = seg.trim();
            if trimmed.is_empty() {
                continue;
            }
            let (ep_name, ep_url) = match trimmed.split_once('$') {
                Some((n, u)) => (n.trim().to_string(), u.trim().to_string()),
                None => (format!("第{}集", episodes.len() + 1), trimmed.to_string()),
            };
            if keep_opaque_episodes
                || ep_url.starts_with("http://")
                || ep_url.starts_with("https://")
            {
                if !ep_url.is_empty() {
                    episodes.push(EpisodeItem {
                        id: ep_url,
                        name: ep_name,
                        duration: 0,
                    });
                }
            }
        }
        if !episodes.is_empty() {
            lines.push(PlayLine {
                name: line_name,
                episodes,
            });
        }
    }
    MediaDetail {
        id: vod_id.to_string(),
        plugin_id: site.key.clone(),
        title: val_to_string(first.get("vod_name")),
        cover: val_to_string(first.get("vod_pic")),
        desc: val_to_string(first.get("vod_content"))
            .replace("<p>", "")
            .replace("</p>", ""),
        tags: val_to_string(first.get("vod_class"))
            .split(',')
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .collect(),
        actors: val_to_string(first.get("vod_actor"))
            .split(',')
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .collect(),
        lines,
        chapters: Vec::new(),
        ..Default::default()
    }
}

pub async fn t4_detail(site: &MacCmsSite, vod_id: &str) -> Result<MediaDetail, String> {
    let resp = t4_call(site, &[("ac", "detail"), ("ids", vod_id)]).await?;
    let first = resp
        .get("list")
        .and_then(|v| v.as_array())
        .and_then(|a| a.first())
        .ok_or("未找到该剧集详情")?;
    Ok(detail_from_vod(site, vod_id, first, true))
}

/// T4 `playerContent`: returns (stream url, headers) or an explicit error
/// when the site asks for web-page sniffing (`parse: 1` with a page URL),
/// which the desktop core does not do.
pub async fn t4_play(
    site: &MacCmsSite,
    flag: &str,
    episode_id: &str,
) -> Result<(String, HashMap<String, String>), String> {
    let resp = t4_call(site, &[("play", episode_id), ("flag", flag)]).await?;
    let url = val_to_string(resp.get("url"));
    if url.is_empty() {
        return Err("T4 站点未返回播放地址".to_string());
    }
    let mut headers = HashMap::new();
    if let Some(h) = resp.get("header").and_then(|v| v.as_object()) {
        for (k, v) in h {
            if let Some(vs) = v.as_str() {
                headers.insert(k.clone(), vs.to_string());
            }
        }
    }
    let needs_parse = matches!(resp.get("parse"), Some(Value::Number(n)) if n.as_i64() == Some(1))
        || resp.get("parse").and_then(|v| v.as_str()) == Some("1");
    let lower = url.to_ascii_lowercase();
    let direct = lower.contains(".m3u8")
        || lower.contains(".mp4")
        || lower.contains(".flv")
        || lower.contains(".mkv");
    if needs_parse && !direct {
        return Err("该线路需要网页嗅探解析，桌面端暂不支持；可换一条线路或在安卓端播放".to_string());
    }
    Ok((url, headers))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalize_strips_transient_maccms_params() {
        assert_eq!(
            normalize_maccms_api("https://cms.example.com/api.php/provide/vod/?ac=list&t=1&pg=2#frag"),
            "https://cms.example.com/api.php/provide/vod/"
        );
        assert_eq!(
            normalize_maccms_api("https://cms.example.com/api.php/provide/vod/?at=json&ac=detail&wd=abc"),
            "https://cms.example.com/api.php/provide/vod/?at=json"
        );
        assert_eq!(
            normalize_maccms_api("http://cms.example.com/api.php/provide/vod/?ac=list"),
            "https://cms.example.com/api.php/provide/vod/"
        );
        assert_eq!(
            normalize_maccms_api("http://127.0.0.1:8080/api.php/provide/vod/?ac=list"),
            "http://127.0.0.1:8080/api.php/provide/vod/"
        );
        // Deterministic 10-char MD5 hex matching iOS CMSSite.key(for:) & Android CMSSite.key(api)
        let k1 = cms_site_key("http://cms.example.com/api.php/provide/vod/?ac=list");
        let k2 = cms_site_key("https://cms.example.com/api.php/provide/vod/");
        assert_eq!(k1.len(), 10);
        assert_eq!(k1, k2);
        assert!(!is_legacy_random_cms_key(&k1));
        assert!(is_legacy_random_cms_key("cms_0123456789abcdef0123456789abcdef"));
    }

    #[test]
    fn parse_maccms_classes_builds_parent_children_map() {
        let resp = json!({
            "class": [
                {"type_id": 1, "type_pid": 0, "type_name": "电影"},
                {"type_id": 2, "type_pid": 0, "type_name": "电视剧"},
                {"type_id": 6, "type_pid": 1, "type_name": "动作片"},
                {"type_id": 7, "type_pid": 1, "type_name": "喜剧片"},
                {"type_id": 13, "type_pid": 2, "type_name": "国产剧"}
            ]
        });
        let (cats, children) = parse_maccms_classes(&resp);
        assert_eq!(cats.len(), 5);
        assert_eq!(children.get("1"), Some(&vec!["6".to_string(), "7".to_string()]));
        assert_eq!(children.get("2"), Some(&vec!["13".to_string()]));
        assert!(!children.contains_key("0"));
    }


    #[test]
    fn parse_tvbox_keeps_all_site_kinds_with_adult_and_hide_flags() {
        let cfg = r#"{"sites":[
            {"key":"xml","name":"XML站","type":0,"api":"https://xml.example.com/api.php/provide/vod/at/xml/"},
            {"key":"json","name":"JSON站","type":1,"api":"http://json.example.com/api.php/provide/vod/"},
            {"key":"t4","name":"T4站","type":4,"api":"https://t4.example.com/api?x=1","ext":"https://t4.example.com/ext.json","searchable":0},
            {"key":"jar","name":"JAR站","type":3,"api":"csp_Kuaikan","jar":"https://x.example.com/spider.jar"},
            {"key":"py","name":"PY站","type":3,"api":"https://x.example.com/py.py"},
            {"key":"js","name":"JS站","type":3,"api":"https://x.example.com/drpy.js"},
            {"key":"adult","name":"🔞成人站","type":1,"api":"https://adult.example.com/api.php/provide/vod/"},
            {"key":"hidden","name":"隐藏站","type":1,"api":"https://hidden.example.com/api.php/provide/vod/","hide":1}
        ],"lives":[]}"#;
        let (sites, lives) = parse_tvbox_json(cfg).unwrap();
        assert!(lives.is_empty());
        assert_eq!(sites.len(), 8);
        // Exact "<n>站" match (allowing a prefix like 🔞): a substring search
        // for "JS" would hit "JSON站" first and assert against the wrong site.
        let by_name = |n: &str| {
            sites
                .iter()
                .find(|s| s.name.ends_with(&format!("{n}站")))
                .unwrap()
        };
        assert_eq!(by_name("XML").kind, "cms-xml");
        assert!(by_name("XML").supported() && by_name("XML").enabled);
        assert_eq!(by_name("JSON").kind, "cms-json");
        // http CMS APIs keep the historical https upgrade.
        assert!(by_name("JSON").api.starts_with("https://"));
        let t4 = by_name("T4");
        assert_eq!(t4.kind, "t4");
        assert!(t4.supported() && t4.enabled && !t4.searchable);
        assert_eq!(t4.ext, "https://t4.example.com/ext.json");
        assert!(t4.key.starts_with("t4_"));
        // JAR sites are supported via the Java host but stay disabled so
        // they never enter home/search-all (点播 single-site only).
        let jar_site = by_name("JAR");
        assert_eq!(jar_site.kind, "jar");
        assert_eq!(jar_site.jar, "https://x.example.com/spider.jar");
        assert!(jar_site.supported() && !jar_site.enabled);
        // Python sites run in the bundled Python host but stay disabled
        // (点播 single-site only), like JAR.
        let py_site = by_name("PY");
        assert_eq!(py_site.kind, "py");
        assert!(py_site.supported() && !py_site.enabled);
        // JS/drpy sites run in the embedded QuickJS runtime but stay
        // disabled (点播 single-site only), like JAR/Python.
        let js_site = by_name("JS");
        assert_eq!(js_site.kind, "js");
        assert!(js_site.supported() && !js_site.enabled);
        assert!(by_name("成人").adult);
        assert!(by_name("隐藏").hide);
    }

    #[test]
    fn parse_tvbox_keeps_same_address_lives_with_different_names() {
        // Same playlist address under different names = distinct
        // entries in all three live shapes; only an exact
        // name+address repeat collapses.
        let cfg = r#"{"sites":[],"lives":[
            {"name":"直播甲","url":"https://live.example.com/list.m3u"},
            {"name":"直播乙","url":"https://live.example.com/list.m3u"},
            {"name":"直播甲","url":"https://live.example.com/list.m3u"},
            {"group":"redirect","channels":[
                {"name":"频道甲","urls":["https://live.example.com/redir.m3u"]},
                {"name":"频道乙","urls":["https://live.example.com/redir.m3u"]}
            ]}
        ],"pingtai":[
            {"title":"平台甲","address":"https://live.example.com/pt.txt"},
            {"title":"平台乙","address":"https://live.example.com/pt.txt"},
            {"title":"平台甲","address":"https://live.example.com/pt.txt"}
        ]}"#;
        let (_, lives) = parse_tvbox_json(cfg).unwrap();
        let names: Vec<&str> = lives.iter().map(|(n, _)| n.as_str()).collect();
        assert_eq!(
            names,
            ["直播甲", "直播乙", "频道甲", "频道乙", "平台甲", "平台乙"]
        );
    }

    #[test]
    fn parse_tvbox_jar_sites_inherit_spider_and_resolve_relative() {
        let cfg = r#"{"spider":"./spider.jar;md5;0123456789ABCDEF0123456789abcdef","sites":[
            {"key":"a","name":"继承站","type":3,"api":"csp_A"},
            {"key":"b","name":"自带站","type":3,"api":"csp_B","jar":"img+../pic.jpg;md5;./b.md5"},
            {"key":"c","name":"无jar站","type":3,"api":"csp_C","jar":""}
        ],"lives":[]}"#;
        // Site c has an empty jar, so it inherits the spider too; use a
        // spider-less config to check the missing-jar state separately.
        let (sites, _) = parse_tvbox_json_with_base(
            cfg,
            Some("https://cfg.example.com/box/config.json"),
        )
        .unwrap();
        let by_name = |n: &str| sites.iter().find(|s| s.name == n).unwrap();
        assert_eq!(
            by_name("继承站").jar,
            "https://cfg.example.com/box/spider.jar;md5;0123456789abcdef0123456789abcdef"
        );
        assert!(by_name("继承站").supported() && !by_name("继承站").enabled);
        assert_eq!(
            by_name("自带站").jar,
            "img+https://cfg.example.com/pic.jpg;md5;https://cfg.example.com/box/b.md5"
        );
        assert_eq!(by_name("无jar站").jar, by_name("继承站").jar);

        let (sites, _) = parse_tvbox_json(
            r#"{"sites":[{"key":"c","name":"无jar站","type":3,"api":"csp_C"}],"lives":[]}"#,
        )
        .unwrap();
        assert_eq!(sites[0].kind, "jar");
        assert!(sites[0].jar.is_empty() && !sites[0].supported() && !sites[0].enabled);
    }

    #[test]
    fn parse_tvbox_python_site_shapes() {
        // api .py (relative resolves against the config), py_xxx with
        // the script in ext, and csp_* with a .py ext all classify as
        // Python; a csp_* rule ext stays JAR.
        let cfg = r#"{"spider":"https://cfg.example.com/spider.jar","sites":[
            {"key":"a","name":"相对PY站","type":3,"api":"./lib/a.py","ext":"token"},
            {"key":"b","name":"py前缀站","type":3,"api":"py_demo","ext":"./lib/b.py"},
            {"key":"c","name":"csp带py站","type":3,"api":"csp_Demo","ext":"https://x.example.com/c.py"},
            {"key":"d","name":"规则站","type":3,"api":"csp_XBPQ","ext":"./lib/rule.json"}
        ],"lives":[]}"#;
        let (sites, _) =
            parse_tvbox_json_with_base(cfg, Some("https://cfg.example.com/box/config.json"))
                .unwrap();
        let by_name = |n: &str| sites.iter().find(|s| s.name == n).unwrap();
        let a = by_name("相对PY站");
        assert_eq!(a.kind, "py");
        assert_eq!(a.api, "https://cfg.example.com/box/lib/a.py");
        assert_eq!(a.ext, "token");
        assert!(a.supported() && !a.enabled);
        let b = by_name("py前缀站");
        assert_eq!(b.kind, "py");
        assert_eq!(b.ext, "https://cfg.example.com/box/lib/b.py");
        let c = by_name("csp带py站");
        assert_eq!(c.kind, "py");
        assert!(c.jar.is_empty() && c.supported() && !c.enabled);
        assert_eq!(by_name("规则站").kind, "jar");
    }

    #[test]
    fn parse_tvbox_resolves_relative_ext_rule_paths() {
        // Android `resolveTree` parity: only `./` / `../` strings
        // (incl. `img+./` / `img+../`) resolve against the config
        // address, recursively inside object/array exts; everything
        // else (`/path`, `lib/x.json`, tokens, absolute URLs) reaches
        // the spider unchanged.
        let cfg = r#"{"spider":"https://cfg.example.com/spider.jar","sites":[
            {"key":"a","name":"相对规则站","type":3,"api":"csp_XBPQ","ext":"./lib/chat.json"},
            {"key":"b","name":"上级规则站","type":3,"api":"csp_XBPQ","ext":"../shared/r.json"},
            {"key":"c","name":"图片规则站","type":3,"api":"csp_XBPQ","ext":"img+./pic.jpg"},
            {"key":"d","name":"根路径站","type":3,"api":"csp_XBPQ","ext":"/lib/chat.json"},
            {"key":"e","name":"裸路径站","type":3,"api":"csp_XBPQ","ext":"lib/chat.json"},
            {"key":"f","name":"内联规则站","type":3,"api":"csp_XBPQ","ext":{"主页url":"https://x.example.com/","规则":"./rule.json","图片":"img+../pic.jpg","裸路径":"lib/x.json","嵌套":{"地址":"../up.json"},"列表":["./a.json","token"]}},
            {"key":"g","name":"令牌站","type":3,"api":"csp_C","ext":" token123 "},
            {"key":"h","name":"绝对规则站","type":3,"api":"csp_XBPQ","ext":"https://cdn.example.com/r.json"}
        ],"lives":[]}"#;
        let (sites, _) = parse_tvbox_json_with_base(
            cfg,
            Some("https://cfg.example.com/box/config.json"),
        )
        .unwrap();
        let by_name = |n: &str| sites.iter().find(|s| s.name == n).unwrap();
        assert_eq!(
            by_name("相对规则站").ext,
            "https://cfg.example.com/box/lib/chat.json"
        );
        assert_eq!(
            by_name("上级规则站").ext,
            "https://cfg.example.com/shared/r.json"
        );
        assert_eq!(
            by_name("图片规则站").ext,
            "img+https://cfg.example.com/box/pic.jpg"
        );
        // Not `./`/`../`: unchanged, exactly as Android passes them.
        assert_eq!(by_name("根路径站").ext, "/lib/chat.json");
        assert_eq!(by_name("裸路径站").ext, "lib/chat.json");
        assert_eq!(by_name("令牌站").ext, "token123");
        assert_eq!(
            by_name("绝对规则站").ext,
            "https://cdn.example.com/r.json"
        );
        // Object ext: nested strings resolved recursively, then
        // compact JSON.
        let inline: Value = serde_json::from_str(&by_name("内联规则站").ext).unwrap();
        assert_eq!(inline["主页url"], "https://x.example.com/");
        assert_eq!(inline["规则"], "https://cfg.example.com/box/rule.json");
        assert_eq!(inline["图片"], "img+https://cfg.example.com/pic.jpg");
        assert_eq!(inline["裸路径"], "lib/x.json");
        assert_eq!(inline["嵌套"]["地址"], "https://cfg.example.com/up.json");
        assert_eq!(inline["列表"][0], "https://cfg.example.com/box/a.json");
        assert_eq!(inline["列表"][1], "token");
        assert!(!by_name("内联规则站").ext.contains(": "));
    }

    #[test]
    fn parse_tvbox_tolerates_comments_and_trailing_commas() {
        // Regression: a comment line inside the `lives` array (and trailing
        // commas) made strict serde_json fail with
        // "expected `,` or `]` at line 1987" while Android imported fine.
        let cfg = "{\n\
            // 点播站点\n\
            \"sites\": [\n\
                {\"key\":\"a\",\"name\":\"甲站\",\"type\":1,\"api\":\"https://a.example.com/api.php/provide/vod/\",},\n\
                /* 块注释\n                   跨行 */\n\
                {\"key\":\"b\",\"name\":\"乙站\",\"type\":3,\"api\":\"csp_B\"} // 行尾注释\n\
            ],\n\
            # 直播\n\
            \"lives\": [\n\
                {\"name\":\"直播一\",\"type\":0,\"url\":\"https://live.example.com/one.txt\",},\n\
                // 线路二\n\
                {\"name\":\"直播二\",\"type\":0,\"url\":\"https://live.example.com/two.txt\"},\n\
            ],\n\
        }";
        let (sites, lives) = parse_tvbox_json(cfg).unwrap();
        assert_eq!(sites.len(), 2);
        assert_eq!(sites[0].name, "甲站");
        assert_eq!(lives.len(), 2);
        assert_eq!(lives[1].1, "https://live.example.com/two.txt");
    }

    #[test]
    fn parse_lenient_json_android_parity() {
        // BOM, single quotes, bare keys/values, `=`, missing commas,
        // semicolons, raw newline in a string, unknown escape kept verbatim,
        // and `//` / commas inside quoted URLs untouched.
        let v = parse_lenient_json(
            "\u{FEFF}{sites:[{name:'甲,站',type=1,api:\"https://a.example.com/x//y?a=1,b=2\"} {name:'乙站';type:3;api:'csp_B';ext:\"line1\nline2 \\d+\"}],flag:True,none:undefined}",
        )
        .unwrap();
        let sites = v["sites"].as_array().unwrap();
        assert_eq!(sites.len(), 2);
        assert_eq!(sites[0]["name"], "甲,站");
        assert_eq!(sites[0]["api"], "https://a.example.com/x//y?a=1,b=2");
        assert_eq!(sites[1]["name"], "乙站");
        assert_eq!(sites[1]["ext"], "line1\nline2 \\d+");
        assert_eq!(v["flag"], true);
        assert!(v["none"].is_null());

        // Bare URL value: `//` after `:` is not a comment.
        let v = parse_lenient_json("{url:http://live.example.com/a.txt}").unwrap();
        assert_eq!(v["url"], "http://live.example.com/a.txt");

        // Numbers: hex, signed, float; non-numbers stay strings.
        let v = parse_lenient_json("{a:0x10,b:+3,c:1.5,d:abc123}").unwrap();
        assert_eq!(v["a"], 16);
        assert_eq!(v["b"], 3);
        assert_eq!(v["c"], 1.5);
        assert_eq!(v["d"], "abc123");

        // Leading junk before the object (Android fallback) and friendly
        // line/column errors.
        let (sites, _) = parse_tvbox_json(
            "配置说明文字\n{\"sites\":[{\"name\":\"甲站\",\"type\":1,\"api\":\"https://a.example.com/api.php/provide/vod/\"}]}",
        )
        .unwrap();
        assert_eq!(sites.len(), 1);
        let err = parse_lenient_json("{\n\"a\": [1,\n}").unwrap_err();
        assert!(err.contains("第 3 行"), "{err}");
        assert!(parse_tvbox_json("<html>404</html>")
            .unwrap_err()
            .contains("网页"));
    }

    #[test]
    fn parse_live_and_depot_tolerate_lenient_json() {
        // zhubo live JSON with comments / trailing comma.
        let chs = parse_live_channels(
            "// 直播列表\n{\"zhubo\":[{\"title\":\"频道一\",\"address\":\"http://live.example.com/1.flv\",},],}",
        );
        assert_eq!(chs.len(), 1);
        assert_eq!(chs[0].name, "频道一");

        // Multi-repo depot with comments.
        let depot = extract_tvbox_depot_urls(
            "{// 多仓\n\"storeHouse\":[{\"sourceName\":\"线路一\",\"sourceUrl\":\"https://cfg.example.com/one.json\",},],}",
            None,
        );
        assert_eq!(depot.len(), 1);
        assert_eq!(depot[0].1, "https://cfg.example.com/one.json");

        // TXT genre lists still parse as TXT, not JSON.
        let chs = parse_live_channels("# 注释\n央视,#genre#\nCCTV1,http://live.example.com/cctv1.m3u8\n");
        assert_eq!(chs.len(), 1);
        assert_eq!(chs[0].group, "央视");
    }

    #[test]
    fn parse_pagecount_handles_int_and_string() {
        assert_eq!(parse_pagecount(&json!({"pagecount": 42})), 42);
        assert_eq!(parse_pagecount(&json!({"pagecount": "128"})), 128);
        assert_eq!(parse_pagecount(&json!({})), 1);
    }

    #[test]
    fn parse_maccms_xml_parses_classes_and_videos() {
        let xml = r#"<rss version="5.1"><list page="1" pagecount="9"><video><id>101</id><name><![CDATA[测试剧]]></name><pic>https://img.example/a.jpg</pic><note>全12集</note><type>国产剧</type></video></list><class><ty id="1" pid="0">电影</ty><ty id="6" pid="1">动作片</ty></class></rss>"#;
        let v = parse_maccms_xml(xml).expect("valid xml");
        assert_eq!(parse_pagecount(&v), 9);
        let (cats, children) = parse_maccms_classes(&v);
        assert_eq!(cats.len(), 2);
        assert_eq!(children.get("1"), Some(&vec!["6".to_string()]));
        let items = extract_maccms_items(&v, "cms_test");
        assert_eq!(items.len(), 1);
        assert_eq!(items[0].id, "101");
        assert_eq!(items[0].title, "测试剧");
    }
}

/// Probes an IPTV stream URL latency via HEAD/GET connect timing.
pub async fn probe_stream_latency(url: &str) -> Option<u64> {
    let client = crate::net_proxy::apply_proxy_policy(
        reqwest::Client::builder().timeout(std::time::Duration::from_secs(5)),
    )
    .build()
    .ok()?;
    let t0 = std::time::Instant::now();
    let resp = client.head(url).send().await.ok()?;
    if resp.status().is_success() || resp.status().as_u16() == 405 {
        Some(t0.elapsed().as_millis() as u64)
    } else {
        None
    }
}
