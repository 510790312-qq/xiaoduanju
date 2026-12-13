//! TVBox site-picker speed probe (`tvbox.probe_site`).
//!
//! The Dart UI never sees the probed address: it passes a site key (or a
//! live-list id) and gets back only a status + latency. That matters for
//! JAR/JS/PY sites, whose real address lives in `ext` / `jar` — fields
//! that are deliberately stripped from the UI snapshot because they can
//! carry subscription URLs.
//!
//! What is measured is domain connectivity: one GET to the origin root
//! (`scheme://host[:port]/`), timed until the response headers arrive.
//! Any HTTP status counts as reachable (a 403/404 from the root still
//! proves the host answers); only transport errors and the 5s timeout
//! count as failures. Redirects are not followed, so the number stays
//! a single round trip to the site's own host.

use crate::models::{LivePlaylistSource, MacCmsSite};
use std::time::{Duration, Instant};
use url::Url;

/// Per-probe budget: connect + TLS + first response headers.
pub const PROBE_TIMEOUT: Duration = Duration::from_secs(5);

const PROBE_UA: &str =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ProbeOutcome {
    /// Host answered; payload is the round-trip time in milliseconds.
    Ms(u64),
    /// No answer within [`PROBE_TIMEOUT`].
    Timeout,
    /// DNS / connect / TLS / transport failure.
    Fail,
    /// The site has no measurable http(s) address (UI shows 「—」).
    NoTarget,
}

impl ProbeOutcome {
    /// Wire status for the Dart UI: ok | timeout | fail | none.
    pub fn status(&self) -> &'static str {
        match self {
            ProbeOutcome::Ms(_) => "ok",
            ProbeOutcome::Timeout => "timeout",
            ProbeOutcome::Fail => "fail",
            ProbeOutcome::NoTarget => "none",
        }
    }

    pub fn latency_ms(&self) -> Option<u64> {
        match self {
            ProbeOutcome::Ms(ms) => Some(*ms),
            _ => None,
        }
    }
}

/// Reduces an http(s) URL to its origin root, dropping path, query and
/// any embedded credentials. `None` for non-http(s) or host-less input.
fn origin_of(raw: &str) -> Option<String> {
    let u = Url::parse(raw.trim()).ok()?;
    if !matches!(u.scheme(), "http" | "https") {
        return None;
    }
    let host = u.host_str()?;
    if host.is_empty() {
        return None;
    }
    // IPv6 literals need brackets in the rebuilt authority.
    let authority = if host.contains(':') {
        format!("[{}]", host)
    } else {
        host.to_string()
    };
    Some(match u.port() {
        Some(port) => format!("{}://{}:{}/", u.scheme(), authority, port),
        None => format!("{}://{}/", u.scheme(), authority),
    })
}

/// First http(s) URL embedded in free text (a JAR/JS/PY `ext` is often
/// a rule JSON whose first URL is the site homepage, or a plain URL).
fn first_http_url(text: &str) -> Option<String> {
    // JSON-serialized ext may carry escaped slashes.
    let cleaned = text.replace("\\/", "/");
    let lower = cleaned.to_ascii_lowercase();
    let start = match (lower.find("http://"), lower.find("https://")) {
        (Some(a), Some(b)) => a.min(b),
        (Some(a), None) => a,
        (None, Some(b)) => b,
        (None, None) => return None,
    };
    let rest = &cleaned[start..];
    let end = rest
        .find(|ch: char| {
            ch.is_whitespace() || matches!(ch, '"' | '\'' | '<' | '>' | '}' | ']' | ')' | ',')
        })
        .unwrap_or(rest.len());
    let candidate = rest[..end].trim_end_matches(['.', ';']);
    origin_of(candidate)
}

/// Address part of a canonical jar spec (`[img+]url[;md5;...]`).
fn jar_spec_url(spec: &str) -> Option<String> {
    let t = spec.trim();
    let body = if t.get(..4).is_some_and(|p| p.eq_ignore_ascii_case("img+")) {
        &t[4..]
    } else {
        t
    };
    let url = body.split(";md5;").next().unwrap_or("").trim();
    origin_of(url)
}

/// The origin to probe for one 点播 site, by kind:
/// - CMS / T4: the `api` endpoint's host (that is the site).
/// - JAR: the first URL in `ext` (usually the site homepage / rule
///   address), else the spider jar's host (the dependency every such
///   site needs before it can answer at all).
/// - JS / PY: same idea — `ext` first, else the script `api` host.
/// - anything else: `api` when it happens to be an http(s) URL.
pub fn site_probe_target(site: &MacCmsSite) -> Option<String> {
    match site.kind.as_str() {
        "jar" => first_http_url(&site.ext).or_else(|| jar_spec_url(&site.jar)),
        "js" | "py" => first_http_url(&site.ext).or_else(|| origin_of(&site.api)),
        _ => origin_of(&site.api).or_else(|| first_http_url(&site.ext)),
    }
}

/// The origin to probe for one live list: its subscription host, else
/// the first channel's stream host.
pub fn live_probe_target(live: &LivePlaylistSource) -> Option<String> {
    live.url
        .as_deref()
        .and_then(origin_of)
        .or_else(|| live.channels.first().and_then(|ch| origin_of(&ch.url)))
}

/// Times one GET to `origin` (already reduced by the helpers above).
/// Goes through the app proxy policy so the number reflects how the
/// app itself would reach the site.
pub async fn probe_origin(origin: &str) -> ProbeOutcome {
    let client = crate::net_proxy::apply_proxy_policy(
        reqwest::Client::builder()
            .timeout(PROBE_TIMEOUT)
            .connect_timeout(PROBE_TIMEOUT)
            .redirect(reqwest::redirect::Policy::none())
            .user_agent(PROBE_UA),
    )
    .build();
    let Ok(client) = client else {
        return ProbeOutcome::Fail;
    };
    let t0 = Instant::now();
    match client.get(origin).send().await {
        // Any status proves the host answered; the body is dropped
        // unread, so this stays a headers-only round trip.
        Ok(_resp) => ProbeOutcome::Ms(t0.elapsed().as_millis() as u64),
        Err(e) if e.is_timeout() => ProbeOutcome::Timeout,
        Err(_) => ProbeOutcome::Fail,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::models::TvChannel;

    fn site(kind: &str, api: &str, ext: &str, jar: &str) -> MacCmsSite {
        MacCmsSite {
            key: "k".into(),
            name: "站".into(),
            api: api.into(),
            kind: kind.into(),
            ext: ext.into(),
            jar: jar.into(),
            ..Default::default()
        }
    }

    #[test]
    fn cms_and_t4_probe_api_origin() {
        let cms = site(
            "cms-json",
            "https://cms.example.com:8443/api.php/provide/vod/?ac=list",
            "",
            "",
        );
        assert_eq!(
            site_probe_target(&cms).as_deref(),
            Some("https://cms.example.com:8443/")
        );
        let t4 = site("t4", "https://t4.example.com/api?x=1", "https://cdn.example.com/ext.json", "");
        assert_eq!(
            site_probe_target(&t4).as_deref(),
            Some("https://t4.example.com/")
        );
    }

    #[test]
    fn jar_prefers_ext_url_then_jar_host() {
        let with_ext = site(
            "jar",
            "csp_XBPQ",
            "{\"主页url\":\"https://site.example.com/\",\"分类url\":\"https://site.example.com/list\"}",
            "https://cdn.example.com/spider.jar;md5;0123456789abcdef0123456789abcdef",
        );
        assert_eq!(
            site_probe_target(&with_ext).as_deref(),
            Some("https://site.example.com/")
        );
        // Token-only ext: fall back to the jar host, img+ spec included.
        let token_ext = site(
            "jar",
            "csp_C",
            "token123",
            "img+https://img.example.com/pic.jpg;md5;https://img.example.com/pic.md5",
        );
        assert_eq!(
            site_probe_target(&token_ext).as_deref(),
            Some("https://img.example.com/")
        );
        // No ext URL and no jar address: nothing measurable.
        let bare = site("jar", "csp_C", "", "");
        assert_eq!(site_probe_target(&bare), None);
    }

    #[test]
    fn js_py_probe_ext_then_script_host() {
        let js = site("js", "https://cdn.example.com/drpy.js", "https://js-site.example.com/", "");
        assert_eq!(
            site_probe_target(&js).as_deref(),
            Some("https://js-site.example.com/")
        );
        let py = site("py", "https://cdn.example.com/py.py", "", "");
        assert_eq!(
            site_probe_target(&py).as_deref(),
            Some("https://cdn.example.com/")
        );
        let relative = site("py", "py_local", "", "");
        assert_eq!(site_probe_target(&relative), None);
    }

    #[test]
    fn ext_url_extraction_handles_escapes_and_punctuation() {
        assert_eq!(
            first_http_url("{\"url\":\"https:\\/\\/a.example.com\\/x\"}").as_deref(),
            Some("https://a.example.com/")
        );
        assert_eq!(first_http_url("no address here"), None);
        assert_eq!(origin_of("clan://localhost/file"), None);
        assert_eq!(origin_of("csp_Foo"), None);
    }

    #[test]
    fn live_probe_prefers_subscription_then_first_channel() {
        let mut live = LivePlaylistSource {
            id: "l".into(),
            name: "直播".into(),
            url: Some("https://live.example.com/list.m3u".into()),
            channels: vec![TvChannel {
                id: "c".into(),
                group: "g".into(),
                name: "频道".into(),
                url: "https://stream.example.com/live.m3u8".into(),
                logo: None,
                epg_id: None,
                latency_ms: None,
            }],
            updated_at_ms: 0,
            tvbox_config_ids: Vec::new(),
        };
        assert_eq!(
            live_probe_target(&live).as_deref(),
            Some("https://live.example.com/")
        );
        live.url = None;
        assert_eq!(
            live_probe_target(&live).as_deref(),
            Some("https://stream.example.com/")
        );
        live.channels.clear();
        assert_eq!(live_probe_target(&live), None);
    }
}
