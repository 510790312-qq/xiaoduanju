//! Season title parsing & sorting shared by Rust `MediaDetail.seasons` normalization.
//!
//! Mirrors `STV/Providers/Hongguo/HongguoClient+SeriesAndWeb.swift` (`SeasonParser`):
//! supports `第N季`, Chinese numerals (`一`..`九十九`), `Season N`, `S\d+`, `第N部/期/辑`,
//! bare `N季/部`, and `(N)`/`（N）`/`【N】`.

use crate::models::MediaItem;
use once_cell::sync::Lazy;
use regex::Regex;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SeasonInfo {
    pub base: String,
    pub number: u32,
    pub explicit: bool,
}

fn chinese_digit(ch: char) -> Option<u32> {
    match ch {
        '零' => Some(0),
        '一' => Some(1),
        '二' | '两' => Some(2),
        '三' => Some(3),
        '四' => Some(4),
        '五' => Some(5),
        '六' => Some(6),
        '七' => Some(7),
        '八' => Some(8),
        '九' => Some(9),
        _ => None,
    }
}

fn parse_number_token(s: &str) -> Option<u32> {
    let trimmed = s.trim();
    if trimmed.is_empty() {
        return None;
    }
    if let Ok(n) = trimmed.parse::<u32>() {
        return Some(n);
    }
    let chars: Vec<char> = trimmed.chars().collect();
    match chars.as_slice() {
        ['十'] => Some(10),
        [a] => chinese_digit(*a),
        ['十', b] => chinese_digit(*b).map(|v| 10 + v),
        [a, '十'] => chinese_digit(*a).map(|v| v * 10),
        [a, '十', b] => match (chinese_digit(*a), chinese_digit(*b)) {
            (Some(tens), Some(ones)) => Some(tens * 10 + ones),
            _ => None,
        },
        _ => None,
    }
}

fn is_season_boundary_prefix(s: &str) -> bool {
    if s.is_empty() {
        return true;
    }
    // Note: in Rust regex crate lookbehind is unavailable, so we check the preceding char manually
    // when matching ASCII `Season` / `S` tokens.
    !s.chars().last().is_some_and(|c| c.is_ascii_alphabetic())
}

static PATTERNS: Lazy<Vec<(Regex, bool)>> = Lazy::new(|| {
    // Second tuple element = requires non-ASCII-letter preceding boundary (for Season/S)
    let specs: &[(&str, bool)] = &[
        // 1. Exact-tail explicit `第N季/部/期/辑`
        (
            r"[（(【\s:：·—-]*第\s*([0-9零一二两三四五六七八九十]+)\s*(?:季|部|期|辑)[）)】\s]*$",
            false,
        ),
        // 2. Explicit `第N季` followed by subtitle/edition suffix (avoid `第N季度`)
        (
            r"[（(【\s:：·—-]*第\s*([0-9零一二两三四五六七八九十]+)\s*季(?:[^度].*)?$",
            false,
        ),
        // 3. Explicit `第N部/期/辑` followed by delimiter or edition suffix
        (
            r"[（(【\s:：·—-]*第\s*([0-9零一二两三四五六七八九十]+)\s*(?:部|期|辑)(?:[（(【）)】\s:：·—-]|完结|结局|大结局|终|上|中|下|篇|版|番外|特别|前|后|续|之|$).*$",
            false,
        ),
        // 4. Bare ASCII `N季/部/期/辑` (avoid `季度`)
        (
            r"[（(【\s:：·—-]*([0-9]+)\s*(?:季|部|期|辑)(?:[（(【）)】\s:：·—-]|完结|结局|大结局|终|上|中|下|篇|版|番外|特别|前|后|续|之|$).*$",
            false,
        ),
        // 5. Delimited CJK `三季完结篇` (avoids matching `四季`)
        (
            r"[（(【\s:：·—-]+([零一二两三四五六七八九十]+)\s*(?:季|部|期|辑)(?:[（(【）)】\s:：·—-]|完结|结局|大结局|终|上|中|下|篇|版|番外|特别|前|后|续|之|$).*$",
            false,
        ),
        // 6. `Season N` / `S N` / `S02`
        (
            r"(?i)[（(【\s:：·—-]*(?:Season|S)\s*([0-9]+)(?:[（(【）)】\s:：·—-]|完结|结局|大结局|终|上|中|下|篇|版|番外|特别|Finale|Final|Part|$).*$",
            true,
        ),
        // 7. `(N)` / `（N）` / `【N】` at end or before edition suffix
        (
            r"[（(【]\s*([0-9]+)\s*[）)】](?:\s*(?:完结篇|完结|大结局|番外篇?|特别篇|精编版|全集))?\s*$",
            false,
        ),
    ];
    specs
        .iter()
        .map(|(pat, boundary)| (Regex::new(pat).expect("valid season regex"), *boundary))
        .collect()
});

const TRIM_CHARS: &[char] = &[' ', '\t', ':', '：', '·', '_', '—', '-'];

pub fn spinoff_tag(title: &str) -> Option<&'static str> {
    let t = title.trim();
    if t.contains("番外") {
        Some("番外")
    } else if t.contains("特别篇") {
        Some("特别篇")
    } else if t.contains("前传") {
        Some("前传")
    } else if t.contains("彩蛋") {
        Some("彩蛋")
    } else if t.contains("合集") || t.contains("精编") {
        Some("合集")
    } else {
        None
    }
}

pub fn parse_season(raw: &str) -> SeasonInfo {
    let title = raw.trim();
    for (re, check_ascii_boundary) in PATTERNS.iter() {
        if let Some(caps) = re.captures(title) {
            let Some(whole) = caps.get(0) else { continue };
            let Some(num_match) = caps.get(1) else { continue };
            let prefix = &title[..whole.start()];
            if *check_ascii_boundary {
                // Ensure the matched `Season`/`S` is not stuck to a preceding ASCII letter (e.g. `VS2`)
                let matched_slice = whole.as_str();
                let first_non_delim = matched_slice
                    .find(|c: char| {
                        !matches!(c, '（' | '(' | '【' | ' ' | '\t' | ':' | '：' | '·' | '—' | '-')
                    })
                    .unwrap_or(0);
                if first_non_delim == 0 && !is_season_boundary_prefix(prefix) {
                    continue;
                }
            }
            // Guard against `季度` right after `季`
            let matched_after_num = &title[num_match.end()..];
            if matched_after_num.trim_start().starts_with("季度") {
                continue;
            }
            let Some(n) = parse_number_token(num_match.as_str()) else {
                continue;
            };
            if n == 0 || n > 100 {
                continue;
            }
            let base = prefix.trim_matches(TRIM_CHARS);
            if !base.is_empty() {
                return SeasonInfo {
                    base: base.to_string(),
                    number: n,
                    explicit: true,
                };
            }
        }
    }
    SeasonInfo {
        base: title.trim_matches(TRIM_CHARS).to_string(),
        number: 1,
        explicit: false,
    }
}

/// Returns the explicit season number (`Some(1..=100)`) if the title contains a recognized season marker,
/// or `None` when no explicit season marker is present.
pub fn parse_season_number(title: &str) -> Option<u32> {
    let info = parse_season(title);
    info.explicit.then_some(info.number)
}

/// Strips any trailing season suffix (`第N季`, `Season N`, `S2`, `第N部`, etc.) and returns the base series title.
pub fn strip_season_base_title(title: &str) -> String {
    parse_season(title).base
}

/// Sorts seasons ascending by parsed season number (stable sort preserving original order for ties).
/// Implicit season-1 items sort at season 1, while spinoffs (`番外`/`特别篇`/etc. without explicit numbers) sort last.
/// When no item contains an explicit season marker, preserves the plugin's original order untouched.
pub fn sort_seasons(items: &mut [MediaItem]) {
    if items.len() <= 1 {
        return;
    }
    let has_explicit = items.iter().any(|s| parse_season_number(&s.title).is_some());
    if !has_explicit {
        return;
    }
    // `slice::sort_by_key` is guaranteed stable in Rust, preserving original order on ties.
    items.sort_by_key(|s| {
        let info = parse_season(&s.title);
        let is_spinoff = !info.explicit && spinoff_tag(&s.title).is_some();
        (is_spinoff, info.number)
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mk_item(id: &str, title: &str) -> MediaItem {
        MediaItem {
            id: id.into(),
            plugin_id: "p1".into(),
            title: title.into(),
            ..Default::default()
        }
    }

    #[test]
    fn parses_chinese_and_arabic_season_numbers() {
        assert_eq!(parse_season_number("庆余年 第一季"), Some(1));
        assert_eq!(parse_season_number("庆余年第二季"), Some(2));
        assert_eq!(parse_season_number("赘婿 第十季"), Some(10));
        assert_eq!(parse_season_number("某剧 第十二季"), Some(12));
        assert_eq!(parse_season_number("某剧 第二十季"), Some(20));
        assert_eq!(parse_season_number("某剧 第3部"), Some(3));
        assert_eq!(parse_season_number("长相思 Season 2"), Some(2));
        assert_eq!(parse_season_number("长相思 S03"), Some(3));
        assert_eq!(parse_season_number("武神主宰（4）"), Some(4));
        assert_eq!(parse_season_number("武神主宰 第三季完结篇"), Some(3));
        assert_eq!(parse_season_number("霸道总裁爱上我"), None);
        assert_eq!(parse_season_number("四季如春"), None);
        assert_eq!(parse_season_number("2025年第一季度报告"), None);
        assert_eq!(parse_season_number("VS2竞技场"), None);
    }

    #[test]
    fn strips_base_title_cleanly() {
        assert_eq!(strip_season_base_title("庆余年 第二季"), "庆余年");
        assert_eq!(strip_season_base_title("长相思·Season 2"), "长相思");
        assert_eq!(strip_season_base_title("某剧 S3 大结局"), "某剧");
        assert_eq!(strip_season_base_title("神豪归来（第3部）"), "神豪归来");
        assert_eq!(strip_season_base_title("单季剧集"), "单季剧集");
    }

    #[test]
    fn sorts_seasons_ascending_and_preserves_tie_order() {
        let mut items = vec![
            mk_item("s3", "长相思 第三季"),
            mk_item("sp", "长相思 番外篇"),
            mk_item("s1", "长相思"),
            mk_item("s2a", "长相思 第二季 导演剪辑版"),
            mk_item("s2b", "长相思 S2"),
        ];
        sort_seasons(&mut items);
        let ids: Vec<&str> = items.iter().map(|i| i.id.as_str()).collect();
        assert_eq!(ids, vec!["s1", "s2a", "s2b", "s3", "sp"]);
    }

    #[test]
    fn preserves_order_when_no_explicit_seasons() {
        let mut items = vec![mk_item("b", "无印篇"), mk_item("a", "续集故事")];
        sort_seasons(&mut items);
        assert_eq!(items[0].id, "b");
        assert_eq!(items[1].id, "a");
    }
}
