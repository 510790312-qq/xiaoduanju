//! 「去广告」: removes inserted ad segments from an HLS **media** playlist.
//!
//! Ported 1:1 from `STV/Playback/HLSAdFilter.swift`.
//! Rules (never a blanket DISCONTINUITY drop — 如意 cuts every 5 segments):
//! 1. a segment whose URI contains `adjump` (暴风 `/video/adjump/`);
//! 2. a DISCONTINUITY-bounded block on another host / directory than the main content, 5–30 s and
//!    <= 10 segments (爱坤 bfikuncdn.com, 樱花's leading ts1.yhzybf.com block);
//! 3. when the main content is AES-128, a `METHOD=NONE` block of 8–30 s (360资源 / 猫眼);
//! 4. segment URIs repeated within the episode (same creative spliced in several times, < 25% total).
//! Safety: never removes more than 40% of the playlist's duration; master playlists pass through.

use std::collections::{HashMap, HashSet};
use std::hash::Hash;
use url::Url;

#[derive(Debug, Default, Clone)]
struct Segment {
    tags: Vec<String>,
    extinf: String,
    duration: f64,
    uri: String,
    url: Option<Url>,
    discontinuity: bool,
    key_line: Option<String>,
    map_line: Option<String>,
}

impl Segment {
    fn encrypted(&self) -> bool {
        self.key_line
            .as_ref()
            .is_some_and(|k| !k.to_ascii_uppercase().contains("METHOD=NONE"))
    }
}

#[derive(Debug, Clone)]
pub struct FilterResult {
    pub text: String,
    pub removed: usize,
    pub removed_seconds: f64,
    pub reasons: Vec<String>,
}

fn is_segment_tag(up: &str) -> bool {
    up.starts_with("#EXT-X-BYTERANGE")
        || up.starts_with("#EXT-X-PROGRAM-DATE-TIME")
        || up.starts_with("#EXT-X-GAP")
        || up.starts_with("#EXT-X-BITRATE")
}

fn url_dir(url: &Url) -> String {
    let path = url.path();
    match path.rfind('/') {
        Some(0) => "/".to_string(),
        Some(idx) => path[..idx].to_string(),
        None => String::new(),
    }
}

fn major<K: Eq + Hash>(
    segs: &[Segment],
    indices: &[usize],
    key_fn: impl Fn(&Segment) -> K,
) -> Option<(K, f64)> {
    let mut weights: HashMap<K, f64> = HashMap::new();
    for &i in indices {
        let w = segs[i].duration.max(0.001);
        *weights.entry(key_fn(&segs[i])).or_insert(0.0) += w;
    }
    weights
        .into_iter()
        .max_by(|a, b| a.1.partial_cmp(&b.1).unwrap_or(std::cmp::Ordering::Equal))
}

pub fn filter(text: &str, base: &Url) -> FilterResult {
    let lines: Vec<&str> = text.split('\n').map(|l| l.trim()).collect();
    let has_extinf = lines
        .iter()
        .any(|l| l.to_ascii_uppercase().starts_with("#EXTINF"));
    let is_master = lines
        .iter()
        .any(|l| l.to_ascii_uppercase().starts_with("#EXT-X-STREAM-INF"));
    if !has_extinf || is_master {
        return FilterResult {
            text: text.to_string(),
            removed: 0,
            removed_seconds: 0.0,
            reasons: Vec::new(),
        };
    }

    let mut header: Vec<String> = Vec::new();
    let mut trailer: Vec<String> = Vec::new();
    let mut segs: Vec<Segment> = Vec::new();
    let mut cur = Segment::default();
    let mut key: Option<String> = None;
    let mut map: Option<String> = None;
    let mut pending_disc = false;
    let mut started = false;

    for line in lines {
        let up = line.to_ascii_uppercase();
        if up.starts_with("#EXT-X-KEY") {
            key = Some(line.to_string());
            continue;
        }
        if up.starts_with("#EXT-X-MAP") {
            map = Some(line.to_string());
            continue;
        }
        if up.starts_with("#EXT-X-DISCONTINUITY-SEQUENCE") {
            header.push(line.to_string());
            continue;
        }
        if up.starts_with("#EXT-X-DISCONTINUITY") {
            pending_disc = true;
            continue;
        }
        if up.starts_with("#EXT-X-ENDLIST") {
            trailer.push(line.to_string());
            continue;
        }
        if up.starts_with("#EXTINF") {
            started = true;
            cur.extinf = line.to_string();
            let rest = line.get(8..).unwrap_or("");
            let dur_str = rest.split(',').next().unwrap_or("").trim();
            let d = dur_str.parse::<f64>().unwrap_or(0.0);
            cur.duration = if d.is_finite() && (0.0..=86_400.0).contains(&d) {
                d
            } else {
                0.0
            };
            continue;
        }
        if line.is_empty() {
            continue;
        }
        if line.starts_with('#') {
            if !started && cur.extinf.is_empty() && segs.is_empty() && !is_segment_tag(&up) {
                header.push(line.to_string());
            } else {
                cur.tags.push(line.to_string());
            }
            continue;
        }
        // URI line
        cur.uri = line.to_string();
        cur.url = base.join(line).ok();
        cur.discontinuity = pending_disc;
        cur.key_line = key.clone();
        cur.map_line = map.clone();
        segs.push(cur);
        cur = Segment::default();
        pending_disc = false;
    }

    if segs.len() < 3 {
        return FilterResult {
            text: text.to_string(),
            removed: 0,
            removed_seconds: 0.0,
            reasons: Vec::new(),
        };
    }

    let total: f64 = segs.iter().map(|s| s.duration).sum();
    let mut drop: HashSet<usize> = HashSet::new();
    let mut reasons: Vec<String> = Vec::new();

    let host_of = |s: &Segment| -> String {
        s.url
            .as_ref()
            .and_then(|u| u.host_str())
            .map(|h| h.to_ascii_lowercase())
            .unwrap_or_default()
    };
    let dir_of = |s: &Segment| -> String { s.url.as_ref().map(url_dir).unwrap_or_default() };

    let all: Vec<usize> = (0..segs.len()).collect();
    let main_host = major(&segs, &all, host_of).map(|(k, _)| k).unwrap_or_default();
    let main_dir = major(&segs, &all, dir_of);
    let dir_reliable = main_dir.as_ref().is_some_and(|(_, w)| *w >= total * 0.5);
    let main_dir_path = main_dir.map(|(k, _)| k).unwrap_or_default();
    let main_encrypted = major(&segs, &all, |s| s.encrypted())
        .map(|(k, _)| k)
        .unwrap_or(false);

    // 1. adjump
    for &i in &all {
        if segs[i].uri.to_ascii_lowercase().contains("adjump") {
            drop.insert(i);
        }
    }
    if !drop.is_empty() {
        reasons.push(format!("adjump×{}", drop.len()));
    }

    // Blocks split at DISCONTINUITY
    let mut blocks: Vec<Vec<usize>> = Vec::new();
    let mut current_block: Vec<usize> = Vec::new();
    for &i in &all {
        if segs[i].discontinuity && !current_block.is_empty() {
            blocks.push(current_block);
            current_block = Vec::new();
        }
        current_block.push(i);
    }
    if !current_block.is_empty() {
        blocks.push(current_block);
    }

    if blocks.len() > 1 {
        for blk in &blocks {
            let dur: f64 = blk.iter().map(|&i| segs[i].duration).sum();
            let b_host = major(&segs, blk, host_of).map(|(k, _)| k).unwrap_or_default();
            let b_dir = major(&segs, blk, dir_of).map(|(k, _)| k).unwrap_or_default();
            // 2. foreign host / directory
            let foreign = b_host != main_host || (dir_reliable && b_dir != main_dir_path);
            if foreign && dur.is_finite() && (5.0..=30.0).contains(&dur) && blk.len() <= 10 {
                for &i in blk {
                    drop.insert(i);
                }
                reasons.push(format!("foreign {}{} {}s", b_host, b_dir, dur as i64));
                continue;
            }
            // 3. clear block inside AES content
            if main_encrypted
                && blk.iter().all(|&i| !segs[i].encrypted())
                && dur.is_finite()
                && (8.0..=30.0).contains(&dur)
            {
                for &i in blk {
                    drop.insert(i);
                }
                reasons.push(format!("clear-in-AES {}s", dur as i64));
            }
        }
    }

    // 4. repeated URIs
    let mut seen: HashMap<String, Vec<usize>> = HashMap::new();
    for &i in &all {
        let key = segs[i]
            .url
            .as_ref()
            .map(|u| u.as_str().to_string())
            .unwrap_or_else(|| segs[i].uri.clone());
        seen.entry(key).or_default().push(i);
    }
    let repeated: Vec<usize> = seen
        .into_values()
        .filter(|idxs| idxs.len() > 1)
        .flatten()
        .collect();
    if !repeated.is_empty() {
        let rd: f64 = repeated.iter().map(|&i| segs[i].duration).sum();
        if rd < total * 0.25 {
            for &i in &repeated {
                drop.insert(i);
            }
            reasons.push(format!("repeated×{}", repeated.len()));
        }
    }

    let removed_seconds: f64 = drop
        .iter()
        .filter_map(|&i| segs.get(i).map(|s| s.duration))
        .filter(|d| d.is_finite())
        .sum();
    if drop.is_empty()
        || !removed_seconds.is_finite()
        || removed_seconds > total * 0.4
        || drop.len() >= segs.len()
    {
        let out_reasons = if drop.is_empty() {
            Vec::new()
        } else {
            vec![format!(
                "skipped: too much ({}s)",
                if removed_seconds.is_finite() {
                    removed_seconds as i64
                } else {
                    0
                }
            )]
        };
        return FilterResult {
            text: text.to_string(),
            removed: 0,
            removed_seconds: 0.0,
            reasons: out_reasons,
        };
    }

    // Emit: preserve KEY / MAP state cleanly for every kept segment; one DISCONTINUITY per seam.
    let mut out = header;
    let mut last_key: Option<String> = None;
    let mut last_map: Option<String> = None;
    let mut disc = false;
    let mut first = true;

    for (i, s) in segs.iter().enumerate() {
        if drop.contains(&i) {
            if !first {
                disc = true;
            }
            continue;
        }
        if !first && (disc || s.discontinuity) {
            out.push("#EXT-X-DISCONTINUITY".to_string());
        }
        disc = false;
        if let Some(ref k) = s.key_line {
            if last_key.as_ref() != Some(k) {
                out.push(k.clone());
                last_key = Some(k.clone());
            }
        } else if last_key.is_some() {
            out.push("#EXT-X-KEY:METHOD=NONE".to_string());
            last_key = None;
        }
        if let Some(ref m) = s.map_line {
            if last_map.as_ref() != Some(m) {
                out.push(m.clone());
                last_map = Some(m.clone());
            }
        }
        out.extend(s.tags.iter().cloned());
        if s.extinf.is_empty() {
            out.push(format!("#EXTINF:{},", s.duration));
        } else {
            out.push(s.extinf.clone());
        }
        out.push(s.uri.clone());
        first = false;
    }
    out.extend(trailer);
    let mut joined = out.join("\n");
    joined.push('\n');

    FilterResult {
        text: joined,
        removed: drop.len(),
        removed_seconds,
        reasons,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn base_url() -> Url {
        Url::parse("https://cdn.example.com/hls/ep1/index.m3u8").unwrap()
    }

    #[test]
    fn passes_through_master_playlist() {
        let master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2000000\n720p/index.m3u8\n";
        let r = filter(master, &base_url());
        assert_eq!(r.removed, 0);
        assert_eq!(r.text, master);
    }

    #[test]
    fn removes_adjump_segments() {
        let m3u8 = "\
#EXTM3U
#EXT-X-VERSION:3
#EXT-X-TARGETDURATION:10
#EXTINF:10.0,
seg1.ts
#EXTINF:10.0,
seg2.ts
#EXTINF:5.0,
/video/adjump/ad1.ts
#EXTINF:10.0,
seg3.ts
#EXTINF:10.0,
seg4.ts
#EXT-X-ENDLIST
";
        let r = filter(m3u8, &base_url());
        assert_eq!(r.removed, 1);
        assert!(!r.text.contains("adjump"));
        assert!(r.text.contains("seg1.ts"));
        assert!(r.text.contains("seg3.ts"));
        assert!(r.text.contains("#EXT-X-DISCONTINUITY"));
    }

    #[test]
    fn removes_foreign_host_discontinuity_ad_block() {
        let m3u8 = "\
#EXTM3U
#EXT-X-TARGETDURATION:10
#EXTINF:10.0,
seg1.ts
#EXTINF:10.0,
seg2.ts
#EXT-X-DISCONTINUITY
#EXTINF:6.0,
https://ads.othercdn.net/promo/a1.ts
#EXTINF:6.0,
https://ads.othercdn.net/promo/a2.ts
#EXT-X-DISCONTINUITY
#EXTINF:10.0,
seg3.ts
#EXTINF:10.0,
seg4.ts
#EXTINF:10.0,
seg5.ts
#EXT-X-ENDLIST
";
        let r = filter(m3u8, &base_url());
        assert_eq!(r.removed, 2);
        assert!((r.removed_seconds - 12.0).abs() < 1e-6);
        assert!(!r.text.contains("ads.othercdn.net"));
        assert!(r.text.contains("seg2.ts"));
        assert!(r.text.contains("seg3.ts"));
    }

    #[test]
    fn keeps_same_host_same_dir_discontinuities_like_ruyi() {
        let m3u8 = "\
#EXTM3U
#EXT-X-TARGETDURATION:10
#EXTINF:6.0,
seg1.ts
#EXTINF:6.0,
seg2.ts
#EXT-X-DISCONTINUITY
#EXTINF:6.0,
seg3.ts
#EXTINF:6.0,
seg4.ts
#EXT-X-DISCONTINUITY
#EXTINF:6.0,
seg5.ts
#EXT-X-ENDLIST
";
        let r = filter(m3u8, &base_url());
        assert_eq!(r.removed, 0);
        assert_eq!(r.text, m3u8);
    }

    #[test]
    fn removes_clear_block_inside_aes_encrypted_playlist() {
        let m3u8 = "\
#EXTM3U
#EXT-X-TARGETDURATION:10
#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"
#EXTINF:10.0,
seg1.ts
#EXTINF:10.0,
seg2.ts
#EXTINF:10.0,
seg3.ts
#EXT-X-DISCONTINUITY
#EXT-X-KEY:METHOD=NONE
#EXTINF:5.0,
ad_clear_1.ts
#EXTINF:5.0,
ad_clear_2.ts
#EXT-X-DISCONTINUITY
#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"
#EXTINF:10.0,
seg4.ts
#EXTINF:10.0,
seg5.ts
#EXT-X-ENDLIST
";
        let r = filter(m3u8, &base_url());
        assert_eq!(r.removed, 2);
        assert!(!r.text.contains("ad_clear_1.ts"));
        assert!(r.text.contains("seg3.ts"));
        assert!(r.text.contains("seg4.ts"));
        assert!(r.text.contains("#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\""));
    }

    #[test]
    fn removes_repeated_creative_uris_and_respects_safety_cap() {
        let m3u8 = "\
#EXTM3U
#EXTINF:10.0,
seg1.ts
#EXTINF:4.0,
promo.ts
#EXTINF:10.0,
seg2.ts
#EXTINF:10.0,
seg3.ts
#EXTINF:4.0,
promo.ts
#EXTINF:10.0,
seg4.ts
#EXT-X-ENDLIST
";
        let r = filter(m3u8, &base_url());
        assert_eq!(r.removed, 2);
        assert!(!r.text.contains("promo.ts"));

        // Safety cap: if > 40% would be dropped, leave playlist untouched
        let too_much = "\
#EXTM3U
#EXTINF:10.0,
seg1.ts
#EXTINF:10.0,
/video/adjump/a1.ts
#EXTINF:10.0,
/video/adjump/a2.ts
#EXT-X-ENDLIST
";
        let capped = filter(too_much, &base_url());
        assert_eq!(capped.removed, 0);
        assert_eq!(capped.text, too_much);
    }
}
