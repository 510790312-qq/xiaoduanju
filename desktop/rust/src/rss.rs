use crate::security::is_blocked_private_host;
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine as _};
use chrono::{DateTime, Utc};
use parking_lot::Mutex;
use quick_xml::events::Event;
use quick_xml::Reader;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::{BTreeMap, HashSet};
use std::path::{Path, PathBuf};
use url::Url;

const MAX_XML_BYTES: usize = 8 * 1024 * 1024;
const MAX_ARTICLES: usize = 5000;
const MAX_CONTENT_CHARS: usize = 4 * 1024 * 1024;

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RssFeedRecord {
    pub id: String,
    pub name: String,
    pub url: String,
    #[serde(default)]
    pub site_url: String,
    #[serde(default)]
    pub icon: String,
    #[serde(default)]
    pub groups: Vec<String>,
    #[serde(default)]
    pub plugin_id: String,
    #[serde(default)]
    pub updated_at_ms: i64,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RssArticle {
    pub id: String,
    #[serde(default)]
    pub feed_id: String,
    pub title: String,
    pub link: String,
    #[serde(default)]
    pub author: String,
    #[serde(default)]
    pub published_at_ms: i64,
    #[serde(default)]
    pub updated_at_ms: i64,
    #[serde(default)]
    pub summary: String,
    #[serde(default)]
    pub content: String,
    #[serde(default)]
    pub cover: String,
    #[serde(default)]
    pub tags: Vec<String>,
    #[serde(default)]
    pub read: bool,
    #[serde(default)]
    pub starred: bool,
    #[serde(default)]
    pub read_later: bool,
    #[serde(default)]
    pub state_updated_at_ms: i64,
}

#[derive(Debug, Clone, Default)]
struct ParsedFeed {
    title: String,
    site_url: String,
    icon: String,
    articles: Vec<RssArticle>,
}

#[derive(Default)]
struct MutableArticle {
    id: String,
    title: String,
    link: String,
    alternate_link: String,
    author: String,
    published_at_ms: i64,
    updated_at_ms: i64,
    summary: String,
    content: String,
    cover: String,
    tags: Vec<String>,
}

impl MutableArticle {
    fn build(self, source_url: &str) -> Option<RssArticle> {
        let title = self.title.trim().chars().take(2000).collect::<String>();
        if title.is_empty() {
            return None;
        }
        let link = safe_url(
            if self.link.trim().is_empty() {
                &self.alternate_link
            } else {
                &self.link
            },
            source_url,
        );
        let id = if self.id.trim().is_empty() {
            if link.is_empty() {
                self.alternate_link.clone()
            } else {
                link.clone()
            }
        } else {
            self.id.trim().to_string()
        };
        let mut seen_tags = HashSet::new();
        let tags: Vec<String> = self
            .tags
            .into_iter()
            .map(|x| x.trim().chars().take(100).collect::<String>())
            .filter(|x| !x.is_empty() && seen_tags.insert(x.clone()))
            .take(30)
            .collect();
        Some(RssArticle {
            id,
            title,
            link,
            author: self.author.trim().chars().take(300).collect(),
            published_at_ms: self.published_at_ms,
            updated_at_ms: self.updated_at_ms,
            summary: self.summary.trim().chars().take(MAX_CONTENT_CHARS).collect(),
            content: self.content.trim().chars().take(MAX_CONTENT_CHARS).collect(),
            cover: safe_url(&self.cover, source_url),
            tags,
            ..Default::default()
        })
    }
}

pub fn parse_feed(xml: &str, source_url: &str) -> Result<(String, String, String, Vec<RssArticle>), String> {
    if xml.trim().is_empty() {
        return Err("订阅响应为空".into());
    }
    if xml.as_bytes().len() > MAX_XML_BYTES {
        return Err("订阅文档超过 8 MiB".into());
    }
    let lower = xml.to_ascii_lowercase();
    if lower.contains("<!doctype") || lower.contains("<!entity") {
        return Err("RSS 不允许外部实体/DTD".into());
    }
    let mut reader = Reader::from_str(xml);
    reader.config_mut().trim_text(false);
    let mut feed = ParsedFeed::default();
    let mut current: Option<MutableArticle> = None;
    let mut in_author = false;
    let mut feed_alternate = String::new();
    let mut text_stack: Vec<String> = Vec::new();
    loop {
        match reader.read_event() {
            Ok(Event::Start(event)) => {
                let tag = local_name(event.name().as_ref());
                text_stack.push(String::new());
                match tag.as_str() {
                    "item" | "entry" => current = Some(MutableArticle::default()),
                    "author" | "creator" => in_author = true,
                    _ => handle_element_attrs(&tag, &event, current.as_mut(), &mut feed_alternate),
                }
            }
            Ok(Event::Empty(event)) => {
                let tag = local_name(event.name().as_ref());
                handle_element_attrs(&tag, &event, current.as_mut(), &mut feed_alternate);
            }
            Ok(Event::Text(text)) => {
                if let Some(current) = text_stack.last_mut() {
                    let raw = String::from_utf8_lossy(text.as_ref());
                    let decoded = quick_xml::escape::unescape(&raw)
                        .map(|x| x.into_owned())
                        .unwrap_or_else(|_| raw.to_string());
                    current.push_str(&decoded);
                }
            }
            Ok(Event::CData(text)) => {
                if let Some(current) = text_stack.last_mut() {
                    current.push_str(&String::from_utf8_lossy(text.as_ref()));
                }
            }
            Ok(Event::End(event)) => {
                let tag = local_name(event.name().as_ref());
                let text = if text_stack.is_empty() {
                    String::new()
                } else {
                    text_stack.pop().unwrap_or_default()
                };
                let parent_text = text.clone();
                match tag.as_str() {
                    "title" => {
                        if let Some(article) = current.as_mut() {
                            article.title = text;
                        } else if feed.title.is_empty() {
                            feed.title = text;
                        }
                    }
                    "link" => {
                        if let Some(article) = current.as_mut() {
                            if article.link.is_empty() {
                                article.link = text;
                            }
                        } else if feed.site_url.is_empty() {
                            feed.site_url = text;
                        }
                    }
                    "guid" | "id" => {
                        if let Some(article) = current.as_mut() {
                            article.id = text;
                        }
                    }
                    "name" => {
                        if in_author {
                            if let Some(article) = current.as_mut() {
                                article.author = text;
                            }
                        }
                    }
                    "author" | "creator" => {
                        if let Some(article) = current.as_mut() {
                            if article.author.is_empty() {
                                article.author = text;
                            }
                        }
                        in_author = false;
                    }
                    "pubdate" | "published" => {
                        if let Some(article) = current.as_mut() {
                            article.published_at_ms = parse_date(&text);
                        }
                    }
                    "updated" | "modified" | "time" => {
                        if let Some(article) = current.as_mut() {
                            article.updated_at_ms = parse_date(&text);
                        }
                    }
                    "category" => {
                        if let Some(article) = current.as_mut() {
                            if !text.trim().is_empty() {
                                article.tags.push(text);
                            }
                        }
                    }
                    "image" => {
                        if let Some(article) = current.as_mut() {
                            if article.cover.is_empty() {
                                article.cover = text;
                            }
                        }
                    }
                    "description" | "summary" => {
                        if let Some(article) = current.as_mut() {
                            if article.cover.is_empty() {
                                article.cover = first_image(&text);
                            }
                            article.summary = text;
                        }
                    }
                    "encoded" | "content" => {
                        if let Some(article) = current.as_mut() {
                            if !text.trim().is_empty() {
                                article.content = text.clone();
                            }
                            if article.cover.is_empty() {
                                article.cover = first_image(&text);
                            }
                        }
                    }
                    "url" => {
                        if current.is_none() && feed.icon.is_empty() {
                            feed.icon = text;
                        }
                    }
                    "item" | "entry" => {
                        if let Some(article) = current.take().and_then(|a| a.build(source_url)) {
                            feed.articles.push(article);
                        }
                        if feed.articles.len() > MAX_ARTICLES {
                            return Err("订阅文章超过 5000 条".into());
                        }
                    }
                    _ => {}
                }
                if let Some(parent) = text_stack.last_mut() {
                    parent.push_str(&parent_text);
                }
            }
            Ok(Event::Eof) => break,
            Err(error) => return Err(format!("RSS XML 解析失败：{error}")),
            _ => {}
        }
    }
    let site = if feed.site_url.is_empty() {
        feed_alternate
    } else {
        feed.site_url
    };
    Ok((
        feed.title.trim().chars().take(2000).collect(),
        safe_url(&site, source_url),
        safe_url(&feed.icon, source_url),
        feed.articles,
    ))
}

fn handle_element_attrs(
    tag: &str,
    event: &quick_xml::events::BytesStart<'_>,
    current: Option<&mut MutableArticle>,
    feed_alternate: &mut String,
) {
    match tag {
        "link" => {
            let mut href = String::new();
            let mut rel = String::new();
            for attr in event.attributes().flatten() {
                let key = local_name(attr.key.as_ref());
                let value = String::from_utf8_lossy(attr.value.as_ref()).to_string();
                match key.as_str() {
                    "href" => href = value,
                    "rel" => rel = value.to_ascii_lowercase(),
                    _ => {}
                }
            }
            if (rel.is_empty() || rel == "alternate") && !href.trim().is_empty() {
                if let Some(article) = current {
                    article.alternate_link = href;
                } else {
                    *feed_alternate = href;
                }
            }
        }
        "thumbnail" | "content" | "enclosure" => {
            if let Some(article) = current {
                let mut candidate = String::new();
                let mut kind = String::new();
                let mut medium = String::new();
                for attr in event.attributes().flatten() {
                    let key = local_name(attr.key.as_ref());
                    let value = String::from_utf8_lossy(attr.value.as_ref()).to_string();
                    match key.as_str() {
                        "url" => candidate = value,
                        "type" => kind = value,
                        "medium" => medium = value,
                        _ => {}
                    }
                }
                if !candidate.is_empty()
                    && (tag == "thumbnail"
                        || (tag == "enclosure" && kind.starts_with("image/"))
                        || medium == "image"
                        || kind.starts_with("image/"))
                {
                    article.cover = candidate;
                }
            }
        }
        "category" => {
            if let Some(article) = current {
                for attr in event.attributes().flatten() {
                    let key = local_name(attr.key.as_ref());
                    if key == "term" {
                        let value = String::from_utf8_lossy(attr.value.as_ref()).trim().to_string();
                        if !value.is_empty() {
                            article.tags.push(value);
                        }
                    }
                }
            }
        }
        _ => {}
    }
}

fn local_name(raw: &[u8]) -> String {
    String::from_utf8_lossy(raw)
        .rsplit(':')
        .next()
        .unwrap_or("")
        .to_ascii_lowercase()
}

fn safe_url(raw: &str, base: &str) -> String {
    let value = raw.trim();
    if value.is_empty() {
        return String::new();
    }
    let parsed = Url::parse(base)
        .ok()
        .and_then(|b| b.join(&value.replace(' ', "%20")).ok())
        .or_else(|| Url::parse(value).ok());
    let Some(url) = parsed else {
        return String::new();
    };
    if !matches!(url.scheme(), "http" | "https")
        || url.cannot_be_a_base()
        || !url.username().is_empty()
        || url.password().is_some()
    {
        return String::new();
    }
    let Some(host) = url.host_str() else {
        return String::new();
    };
    if is_blocked_private_host(host) {
        String::new()
    } else {
        url.to_string()
    }
}

fn parse_date(raw: &str) -> i64 {
    let value = raw.trim();
    DateTime::parse_from_rfc2822(value)
        .or_else(|_| DateTime::parse_from_rfc3339(value))
        .map(|d| d.timestamp_millis())
        .unwrap_or(0)
}

fn first_image(html: &str) -> String {
    let document = scraper::Html::parse_fragment(html);
    let selector = scraper::Selector::parse("img[src]").unwrap();
    document
        .select(&selector)
        .next()
        .and_then(|e| e.attr("src"))
        .unwrap_or("")
        .to_string()
}

#[derive(Default)]
struct RssState {
    feeds: BTreeMap<String, RssFeedRecord>,
    articles: BTreeMap<String, RssArticle>,
    tombstones: BTreeMap<String, i64>,
}

pub struct RssStore {
    dir: PathBuf,
    state: Mutex<RssState>,
}

impl RssStore {
    pub fn open(data_dir: &Path) -> Result<Self, String> {
        let dir = data_dir.join("novels").join("rss");
        std::fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
        let state = read_state(&dir)?;
        Ok(Self {
            dir,
            state: Mutex::new(state),
        })
    }

    pub fn reload(&self) -> Result<(), String> {
        *self.state.lock() = read_state(&self.dir)?;
        Ok(())
    }

    pub fn list(&self, p: &Value) -> Value {
        let state = self.state.lock();
        let feed_id = str_param(p, "feedId");
        let group = str_param(p, "group");
        let filter = str_param(p, "filter");
        let query = str_param(p, "query").to_lowercase();
        let page = p.get("page").and_then(|v| v.as_i64()).unwrap_or(1).max(1) as usize;
        let page_size = p
            .get("pageSize")
            .and_then(|v| v.as_i64())
            .unwrap_or(50)
            .clamp(1, 500) as usize;
        let mut rows: Vec<RssArticle> = state
            .articles
            .values()
            .filter(|article| {
                (feed_id.is_empty() || article.feed_id == feed_id)
                    && (group.is_empty()
                        || state
                            .feeds
                            .get(&article.feed_id)
                            .is_some_and(|f| f.groups.contains(&group)))
                    && match filter.as_str() {
                        "unread" => !article.read,
                        "starred" => article.starred,
                        "readLater" => article.read_later,
                        _ => true,
                    }
                    && (query.is_empty()
                        || [
                            article.title.clone(),
                            article.summary.clone(),
                            article.author.clone(),
                            article.tags.join(" "),
                        ]
                        .join(" ")
                        .to_lowercase()
                        .contains(&query))
            })
            .cloned()
            .collect();
        rows.sort_by(|a, b| {
            b.published_at_ms
                .cmp(&a.published_at_ms)
                .then_with(|| b.id.cmp(&a.id))
        });
        let total = rows.len();
        let items: Vec<RssArticle> = rows
            .into_iter()
            .skip((page - 1) * page_size)
            .take(page_size)
            .collect();
        let mut feeds: Vec<RssFeedRecord> = state.feeds.values().cloned().collect();
        feeds.sort_by(|a, b| {
            a.name
                .to_lowercase()
                .cmp(&b.name.to_lowercase())
                .then_with(|| a.id.cmp(&b.id))
        });
        let groups: Vec<String> = feeds
            .iter()
            .flat_map(|f| f.groups.clone())
            .collect::<HashSet<_>>()
            .into_iter()
            .collect();
        json!({"feeds": feeds, "items": items, "groups": groups, "page": page, "hasMore": page * page_size < total, "total": total})
    }

    pub fn upsert_feed(&self, feed: RssFeedRecord) -> Result<(), String> {
        if feed.id.trim().is_empty() || feed.name.trim().is_empty() || feed.url.trim().is_empty() {
            return Err("订阅 ID、名称和 URL 不能为空".into());
        }
        let mut state = self.state.lock();
        state.tombstones.remove(&feed.id);
        state.feeds.insert(feed.id.clone(), feed);
        persist(&self.dir, &state)
    }

    pub fn upsert_articles(&self, feed_id: &str, rows: Vec<RssArticle>) -> Result<usize, String> {
        let mut state = self.state.lock();
        if !state.feeds.contains_key(feed_id) {
            return Err("订阅不存在".into());
        }
        let mut added = 0;
        for mut article in rows.into_iter().take(MAX_ARTICLES) {
            if article.id.is_empty() || article.title.is_empty() || article.link.is_empty() {
                continue;
            }
            article.feed_id = feed_id.to_string();
            if let Some(old) = state.articles.get(&article.id) {
                article.read = old.read;
                article.starred = old.starred;
                article.read_later = old.read_later;
                article.state_updated_at_ms = old.state_updated_at_ms;
            } else {
                added += 1;
            }
            state.articles.insert(article.id.clone(), article);
        }
        persist(&self.dir, &state)?;
        Ok(added)
    }

    pub fn article(&self, id: &str) -> Option<RssArticle> {
        self.state.lock().articles.get(id).cloned()
    }

    pub fn set_state(&self, id: &str, field: &str, value: bool) -> Result<RssArticle, String> {
        let mut state = self.state.lock();
        let article = state
            .articles
            .get_mut(id)
            .ok_or_else(|| "文章不存在".to_string())?;
        match field {
            "read" => article.read = value,
            "starred" => article.starred = value,
            "readLater" => article.read_later = value,
            _ => return Err("不支持的文章状态".into()),
        }
        article.state_updated_at_ms = Utc::now().timestamp_millis();
        let out = article.clone();
        persist(&self.dir, &state)?;
        Ok(out)
    }

    pub fn mark_read(&self, p: &Value) -> Result<usize, String> {
        let feed_id = str_param(p, "feedId");
        let group = str_param(p, "group");
        let query = str_param(p, "query").to_lowercase();
        let mut state = self.state.lock();
        let now = Utc::now().timestamp_millis();
        let matching_feeds: HashSet<String> = if group.is_empty() {
            HashSet::new()
        } else {
            state
                .feeds
                .iter()
                .filter(|(_, f)| f.groups.contains(&group))
                .map(|(id, _)| id.clone())
                .collect()
        };
        let mut count = 0;
        for article in state.articles.values_mut() {
            if article.read {
                continue;
            }
            if !feed_id.is_empty() && article.feed_id != feed_id {
                continue;
            }
            if !group.is_empty() && !matching_feeds.contains(&article.feed_id) {
                continue;
            }
            if !query.is_empty()
                && ![
                    article.title.as_str(),
                    article.summary.as_str(),
                    article.author.as_str(),
                    &article.tags.join(" "),
                ]
                .join(" ")
                .to_lowercase()
                .contains(&query)
            {
                continue;
            }
            article.read = true;
            article.state_updated_at_ms = now;
            count += 1;
        }
        persist(&self.dir, &state)?;
        Ok(count)
    }

    pub fn remove_feed(&self, id: &str) -> Result<bool, String> {
        let mut state = self.state.lock();
        let removed = state.feeds.remove(id).is_some();
        state.articles.retain(|_, article| article.feed_id != id);
        state
            .tombstones
            .insert(id.to_string(), Utc::now().timestamp_millis());
        persist(&self.dir, &state)?;
        Ok(removed)
    }
}

fn str_param(p: &Value, key: &str) -> String {
    p.get(key)
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .trim()
        .to_string()
}

fn read_state(dir: &Path) -> Result<RssState, String> {
    Ok(RssState {
        feeds: read_rows(&dir.join("subscriptions.json"), "feeds")?
            .into_iter()
            .map(|row: RssFeedRecord| (row.id.clone(), row))
            .collect(),
        articles: read_rows(&dir.join("articles.json"), "articles")?
            .into_iter()
            .map(|row: RssArticle| (row.id.clone(), row))
            .collect(),
        tombstones: read_rows::<Value>(&dir.join("tombstones.json"), "tombstones")?
            .into_iter()
            .filter_map(|row| {
                Some((
                    row.get("feedId")?.as_str()?.to_string(),
                    row.get("deletedAtMs")?.as_i64().unwrap_or(0),
                ))
            })
            .collect(),
    })
}

fn read_rows<T: for<'de> Deserialize<'de>>(path: &Path, key: &str) -> Result<Vec<T>, String> {
    let Ok(bytes) = std::fs::read(path) else {
        return Ok(Vec::new());
    };
    if bytes.len() > 32 * 1024 * 1024 {
        return Err("RSS 备份超过 32 MiB".into());
    }
    let root: Value = serde_json::from_slice(&bytes).map_err(|e| format!("{}：{e}", path.display()))?;
    serde_json::from_value(root.get(key).cloned().unwrap_or_else(|| json!([]))).map_err(|e| e.to_string())
}

fn persist(dir: &Path, state: &RssState) -> Result<(), String> {
    let feeds: Vec<&RssFeedRecord> = state.feeds.values().collect();
    let articles: Vec<&RssArticle> = state.articles.values().collect();
    let tombstones: Vec<Value> = state
        .tombstones
        .iter()
        .map(|(id, ts)| json!({"feedId": id, "deletedAtMs": ts}))
        .collect();
    write_json(
        &dir.join("subscriptions.json"),
        &json!({"version": 1, "feeds": feeds}),
    )?;
    write_json(
        &dir.join("articles.json"),
        &json!({"version": 1, "articles": articles}),
    )?;
    write_json(
        &dir.join("tombstones.json"),
        &json!({"version": 1, "tombstones": tombstones}),
    )?;
    Ok(())
}

fn write_json(path: &Path, value: &Value) -> Result<(), String> {
    let bytes = serde_json::to_vec_pretty(value).map_err(|e| e.to_string())?;
    let tmp = path.with_extension("json.tmp");
    std::fs::write(&tmp, bytes).map_err(|e| e.to_string())?;
    if path.exists() {
        std::fs::remove_file(path).map_err(|e| e.to_string())?;
    }
    std::fs::rename(tmp, path).map_err(|e| e.to_string())
}

pub fn local_feed_id(url: &str) -> String {
    format!("rss:{}", URL_SAFE_NO_PAD.encode(url.trim().as_bytes()))
}
pub fn plugin_feed_id(plugin_id: &str, id: &str) -> String {
    format!("plugin:{plugin_id}:{}", URL_SAFE_NO_PAD.encode(id.as_bytes()))
}
pub fn article_id(prefix: &str, id: &str) -> String {
    format!("{prefix}:{}", URL_SAFE_NO_PAD.encode(id.as_bytes()))
}

pub fn local_archive_files(data_dir: &Path) -> Value {
    let root = data_dir.join("novels").join("rss");
    let mut files = serde_json::Map::new();
    for name in ["subscriptions.json", "articles.json", "tombstones.json"] {
        if let Ok(bytes) = std::fs::read(root.join(name)) {
            files.insert(
                format!("rss/{name}"),
                json!(base64::engine::general_purpose::STANDARD.encode(bytes)),
            );
        }
    }
    Value::Object(files)
}

pub fn apply_archive_files(data_dir: &Path, value: Option<&Value>) -> Result<usize, String> {
    let Some(files) = value.and_then(|v| v.as_object()) else {
        return Ok(0);
    };
    let mut applied = 0;
    for (path, content) in files {
        if !matches!(
            path.as_str(),
            "rss/subscriptions.json" | "rss/articles.json" | "rss/tombstones.json"
        ) {
            continue;
        }
        let encoded = content
            .as_str()
            .ok_or_else(|| "RSS 文件内容不是 base64".to_string())?;
        let bytes = base64::engine::general_purpose::STANDARD
            .decode(encoded)
            .map_err(|e| e.to_string())?;
        if bytes.len() > 32 * 1024 * 1024 {
            return Err("RSS 备份超过 32 MiB".into());
        }
        let target = data_dir.join("novels").join(path);
        if let Some(parent) = target.parent() {
            std::fs::create_dir_all(parent).map_err(|e| e.to_string())?;
        }
        let incoming: Value =
            serde_json::from_slice(&bytes).map_err(|e| format!("RSS {path} JSON 无效：{e}"))?;
        let current = std::fs::read(&target)
            .ok()
            .and_then(|raw| serde_json::from_slice(&raw).ok())
            .unwrap_or_else(|| json!({}));
        let merged = merge_archive_file(path, current, incoming)?;
        write_json(&target, &merged)?;
        applied += 1;
    }
    Ok(applied)
}

fn merge_archive_file(path: &str, current: Value, incoming: Value) -> Result<Value, String> {
    let (key, identity) = match path {
        "rss/subscriptions.json" => ("feeds", "id"),
        "rss/articles.json" => ("articles", "id"),
        "rss/tombstones.json" => ("tombstones", "feedId"),
        _ => return Err("不支持的 RSS 文件".into()),
    };
    let mut rows: BTreeMap<String, Value> = current
        .get(key)
        .and_then(|v| v.as_array())
        .cloned()
        .unwrap_or_default()
        .into_iter()
        .filter_map(|row| {
            let id = row.get(identity).and_then(|v| v.as_str())?.to_string();
            Some((id, row))
        })
        .collect();
    for remote in incoming
        .get(key)
        .and_then(|v| v.as_array())
        .cloned()
        .unwrap_or_default()
    {
        let Some(id) = remote
            .get(identity)
            .and_then(|v| v.as_str())
            .filter(|v| !v.is_empty())
            .map(str::to_string)
        else {
            continue;
        };
        let next = match rows.get(&id) {
            None => remote,
            Some(local) if path == "rss/articles.json" => merge_article(local, &remote),
            Some(local) => {
                if timestamp(&remote, "updatedAtMs").max(timestamp(&remote, "deletedAtMs"))
                    >= timestamp(local, "updatedAtMs").max(timestamp(local, "deletedAtMs"))
                {
                    remote
                } else {
                    local.clone()
                }
            }
        };
        rows.insert(id.to_string(), next);
    }
    Ok(json!({"version": 1, key: rows.into_values().collect::<Vec<_>>()}))
}

fn merge_article(local: &Value, remote: &Value) -> Value {
    let metadata = if timestamp(remote, "updatedAtMs") >= timestamp(local, "updatedAtMs") {
        remote
    } else {
        local
    };
    let state = if timestamp(remote, "stateUpdatedAtMs") >= timestamp(local, "stateUpdatedAtMs") {
        remote
    } else {
        local
    };
    let mut merged = metadata.clone();
    if let Some(map) = merged.as_object_mut() {
        map.insert(
            "content".into(),
            local.get("content").cloned().unwrap_or_else(|| json!("")),
        );
        for key in ["read", "starred", "readLater", "stateUpdatedAtMs"] {
            map.insert(
                key.into(),
                state.get(key).cloned().unwrap_or_else(|| {
                    if key == "stateUpdatedAtMs" {
                        json!(0)
                    } else {
                        json!(false)
                    }
                }),
            );
        }
    }
    merged
}

fn timestamp(value: &Value, key: &str) -> i64 {
    value.get(key).and_then(|v| v.as_i64()).unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_rss_atom_cover_tags_and_rich_content() {
        let xml = r#"<rss><channel><title>示例频道</title><link>https://example.com/</link><item><guid>a1</guid><title>第一篇文章</title><link>/a1</link><dc:creator xmlns:dc="x">作者甲</dc:creator><category>AI</category><category>硬件</category><image>https://img.example.com/cover.jpg</image><pubDate>Tue, 14 Nov 2023 22:13:20 GMT</pubDate><description><![CDATA[<p>摘要</p>]]></description><content:encoded xmlns:content="x"><![CDATA[<article><p>完整正文</p><img src="https://img.example.com/a.jpg"></article>]]></content:encoded></item></channel></rss>"#;
        let (title, site, _, articles) = parse_feed(xml, "https://example.com/feed").unwrap();
        assert_eq!(title, "示例频道");
        assert_eq!(site, "https://example.com/");
        let first = articles.single();
        assert_eq!(first.id, "a1");
        assert_eq!(first.link, "https://example.com/a1");
        assert_eq!(first.author, "作者甲");
        assert_eq!(first.cover, "https://img.example.com/cover.jpg");
        assert!(first.content.contains("完整正文"));
        assert!(first.tags.contains(&"AI".into()));
    }

    #[test]
    fn parses_atom_self_closing_links_media_and_categories() {
        let xml = r#"<feed xmlns="http://www.w3.org/2005/Atom" xmlns:media="http://search.yahoo.com/mrss/"><title>Atom 源</title><link href="https://atom.example.com/" rel="alternate"/><entry><id>tag:example:1</id><title>Atom 文章</title><link href="/posts/1" rel="alternate"/><category term="Rust"/><media:thumbnail url="https://img.example.com/atom.png"/><updated>2025-01-02T03:04:05Z</updated><summary>Atom 摘要</summary></entry></feed>"#;
        let (title, site, _, articles) = parse_feed(xml, "https://atom.example.com/feed.xml").unwrap();
        assert_eq!(title, "Atom 源");
        assert_eq!(site, "https://atom.example.com/");
        let first = articles.single();
        assert_eq!(first.id, "tag:example:1");
        assert_eq!(first.link, "https://atom.example.com/posts/1");
        assert_eq!(first.cover, "https://img.example.com/atom.png");
        assert!(first.tags.contains(&"Rust".into()));
    }

    #[test]
    fn mark_read_updates_more_than_500_articles() {
        let dir = std::env::temp_dir().join(format!("idj-rss-bulk-{}", uuid::Uuid::new_v4()));
        let store = RssStore::open(&dir).unwrap();
        store
            .upsert_feed(RssFeedRecord {
                id: "feed".into(),
                name: "批量频道".into(),
                url: "https://example.com/bulk".into(),
                ..Default::default()
            })
            .unwrap();
        let rows: Vec<RssArticle> = (0..520)
            .map(|i| RssArticle {
                id: format!("a{i}"),
                title: format!("文章 {i}"),
                link: format!("https://example.com/a/{i}"),
                ..Default::default()
            })
            .collect();
        assert_eq!(store.upsert_articles("feed", rows).unwrap(), 520);
        assert_eq!(store.mark_read(&json!({"feedId": "feed"})).unwrap(), 520);
        assert_eq!(store.list(&json!({"filter": "unread"}))["total"], 0);
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn rejects_doctype_and_private_links() {
        assert!(parse_feed("<!DOCTYPE x><rss/>", "https://example.com").is_err());
        let (_, _, _, rows) = parse_feed(
            "<rss><channel><item><title>不安全</title><link>http://127.0.0.1/a</link></item></channel></rss>",
            "https://example.com/feed",
        )
        .unwrap();
        assert_eq!(rows[0].link, "");
    }

    #[test]
    fn store_filters_and_states_survive_reopen() {
        let dir = std::env::temp_dir().join(format!("idj-rss-{}", uuid::Uuid::new_v4()));
        let store = RssStore::open(&dir).unwrap();
        let feed = RssFeedRecord {
            id: "feed".into(),
            name: "频道".into(),
            url: "https://example.com/feed".into(),
            groups: vec!["科技".into()],
            ..Default::default()
        };
        store.upsert_feed(feed).unwrap();
        let article = RssArticle {
            id: "a".into(),
            title: "文章".into(),
            link: "https://example.com/a".into(),
            tags: vec!["AI".into()],
            ..Default::default()
        };
        assert_eq!(store.upsert_articles("feed", vec![article]).unwrap(), 1);
        store.set_state("a", "starred", true).unwrap();
        assert_eq!(store.mark_read(&json!({"group": "科技"})).unwrap(), 1);
        drop(store);
        let reopened = RssStore::open(&dir).unwrap();
        let list = reopened.list(&json!({"filter": "unread"}));
        assert_eq!(list["total"], 0);
        assert!(reopened.article("a").unwrap().starred);
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn sync_files_merge_newer_state_without_losing_content() {
        let dir = std::env::temp_dir().join(format!("idj-rss-sync-{}", uuid::Uuid::new_v4()));
        let articles = dir.join("novels/rss/articles.json");
        std::fs::create_dir_all(articles.parent().unwrap()).unwrap();
        write_json(&articles, &json!({"version": 1, "articles": [{"id": "a", "feedId": "f", "title": "旧标题", "link": "https://example.com/a", "content": "本地正文", "read": false, "updatedAtMs": 1, "stateUpdatedAtMs": 1}]})).unwrap();
        let remote = json!({"rss/articles.json": base64::engine::general_purpose::STANDARD.encode(serde_json::to_vec(&json!({"version": 1, "articles": [{"id": "a", "feedId": "f", "title": "新标题", "link": "https://example.com/a", "read": true, "updatedAtMs": 2, "stateUpdatedAtMs": 2}]})).unwrap())});
        assert_eq!(apply_archive_files(&dir, Some(&remote)).unwrap(), 1);
        let store = RssStore::open(&dir).unwrap();
        let article = store.article("a").unwrap();
        assert_eq!(article.title, "新标题");
        assert_eq!(article.content, "本地正文");
        assert!(article.read);
        let files = local_archive_files(&dir);
        assert!(files["rss/articles.json"].is_string());
        let _ = std::fs::remove_dir_all(dir);
    }

    trait Single<T> {
        fn single(self) -> T;
    }
    impl<T> Single<T> for Vec<T> {
        fn single(mut self) -> T {
            assert_eq!(self.len(), 1);
            self.remove(0)
        }
    }
}
