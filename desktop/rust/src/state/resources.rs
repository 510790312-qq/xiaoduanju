use super::CoreEngine;
use crate::models::PluginType;
use crate::plugin_runtime::invoke_idj1;
use crate::rss::{article_id, local_feed_id, parse_feed, plugin_feed_id, RssArticle, RssFeedRecord};
use crate::security::{is_blocked_private_host, DomainPolicy};
use crate::tool::execute_recipe;
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine as _};
use chrono::Utc;
use serde_json::{json, Map, Value};
use url::Url;

impl CoreEngine {
    pub(super) async fn rss_add(
        &self,
        url: &str,
        name: &str,
        groups: Vec<String>,
    ) -> Result<Value, (String, String)> {
        let id = local_feed_id(url);
        let (title, site, icon, articles) = parse_feed(&fetch_public_text(url, MAX_RSS_BYTES).await?, url)
            .map_err(|e| ("E_PARSE".into(), e))?;
        let feed = RssFeedRecord {
            id: id.clone(),
            name: if name.trim().is_empty() {
                if title.is_empty() {
                    url.to_string()
                } else {
                    title
                }
            } else {
                name.trim().to_string()
            },
            url: url.to_string(),
            site_url: site,
            icon,
            groups: groups
                .into_iter()
                .map(|x| x.trim().chars().take(200).collect::<String>())
                .filter(|x| !x.is_empty())
                .collect(),
            updated_at_ms: Utc::now().timestamp_millis(),
            ..Default::default()
        };
        self.rss.upsert_feed(feed).map_err(internal)?;
        let rows = articles
            .into_iter()
            .map(|article| RssArticle {
                id: article_id(&id, &article.id),
                feed_id: id.clone(),
                ..article
            })
            .collect();
        let added = self.rss.upsert_articles(&id, rows).map_err(internal)?;
        Ok(json!({"id": id, "added": added}))
    }

    pub(super) async fn rss_plugin_add(&self, plugin_id: &str) -> Result<Value, (String, String)> {
        let (plugin, script, dir) = self.load_plugin_bundle(plugin_id)?;
        if plugin.manifest.kind != PluginType::Rss {
            return Err(("E_UNSUPPORTED".into(), "插件不是 RSS 阅读类型".into()));
        }
        let raw = invoke_idj1(plugin, script, dir, "feeds".into(), json!({}), self.log_sink()).await?;
        let groups = raw
            .get("groups")
            .and_then(|v| v.as_array())
            .cloned()
            .unwrap_or_default();
        let mut count = 0;
        for row in raw
            .get("feeds")
            .and_then(|v| v.as_array())
            .cloned()
            .unwrap_or_default()
            .into_iter()
            .take(500)
        {
            let remote_id = row.get("id").and_then(|v| v.as_str()).unwrap_or("").trim();
            let name = row.get("name").and_then(|v| v.as_str()).unwrap_or("").trim();
            let url = public_url(row.get("url").and_then(|v| v.as_str()).unwrap_or(""));
            if remote_id.is_empty() || name.is_empty() || url.is_empty() {
                continue;
            }
            let group_id = row.get("groupId").and_then(|v| v.as_str()).unwrap_or("");
            let group = groups
                .iter()
                .find(|g| g.get("id").and_then(|v| v.as_str()) == Some(group_id))
                .and_then(|g| g.get("name"))
                .and_then(|v| v.as_str())
                .unwrap_or("");
            self.rss
                .upsert_feed(RssFeedRecord {
                    id: plugin_feed_id(plugin_id, remote_id),
                    name: name.to_string(),
                    url,
                    site_url: String::new(),
                    icon: public_url(row.get("icon").and_then(|v| v.as_str()).unwrap_or("")),
                    groups: if group.is_empty() {
                        vec![]
                    } else {
                        vec![group.to_string()]
                    },
                    plugin_id: plugin_id.to_string(),
                    updated_at_ms: Utc::now().timestamp_millis(),
                })
                .map_err(internal)?;
            count += 1;
        }
        Ok(json!({"count": count}))
    }

    pub(super) async fn rss_refresh(&self, selected: &str) -> Result<Value, (String, String)> {
        let feeds = self
            .rss
            .list(&json!({"pageSize": 1}))
            .get("feeds")
            .and_then(|v| v.as_array())
            .cloned()
            .unwrap_or_default();
        let mut succeeded = 0;
        let mut added = 0;
        let mut failures = Vec::new();
        for value in feeds {
            let feed: RssFeedRecord = match serde_json::from_value(value) {
                Ok(v) => v,
                Err(_) => continue,
            };
            if !selected.is_empty() && feed.id != selected {
                continue;
            }
            let result = if feed.plugin_id.is_empty() {
                self.refresh_rss_direct(&feed).await
            } else {
                self.refresh_rss_plugin(&feed).await
            };
            match result {
                Ok(count) => {
                    succeeded += 1;
                    added += count;
                }
                Err((_, message)) => {
                    failures.push(json!({"feedId": feed.id, "name": feed.name, "message": message}))
                }
            }
        }
        Ok(json!({"succeeded": succeeded, "failed": failures, "newArticles": added}))
    }

    pub(super) async fn rss_open(&self, id: &str) -> Result<Value, (String, String)> {
        let mut article = self
            .rss
            .article(id)
            .ok_or_else(|| ("E_NOT_FOUND".into(), "文章不存在".into()))?;
        if article.content.is_empty() && !article.link.is_empty() {
            let html = fetch_public_text(&article.link, MAX_RSS_BYTES).await?;
            article.content = extract_article(&html, &article.link);
            self.rss
                .upsert_articles(&article.feed_id, vec![article.clone()])
                .map_err(internal)?;
        }
        Ok(json!(self.rss.set_state(id, "read", true).map_err(internal)?))
    }

    async fn refresh_rss_direct(&self, feed: &RssFeedRecord) -> Result<usize, (String, String)> {
        let (_, _, _, articles) = parse_feed(&fetch_public_text(&feed.url, MAX_RSS_BYTES).await?, &feed.url)
            .map_err(|e| ("E_PARSE".into(), e))?;
        let rows = articles
            .into_iter()
            .map(|article| RssArticle {
                id: article_id(&feed.id, &article.id),
                feed_id: feed.id.clone(),
                ..article
            })
            .collect();
        self.rss.upsert_articles(&feed.id, rows).map_err(internal)
    }

    async fn refresh_rss_plugin(&self, feed: &RssFeedRecord) -> Result<usize, (String, String)> {
        let remote_feed = decode_plugin_id(&feed.plugin_id, &feed.id)
            .ok_or_else(|| ("E_PARSE".into(), "插件订阅 ID 无效".into()))?;
        let (plugin, script, dir) = self.load_plugin_bundle(&feed.plugin_id)?;
        let mut page = 1;
        let mut cursor = String::new();
        let mut total = 0;
        let mut seen = std::collections::HashSet::new();
        while page <= 20 {
            let raw = invoke_idj1(
                plugin.clone(),
                script.clone(),
                dir.clone(),
                "articles".into(),
                json!({"feedId": remote_feed, "page": page, "cursor": cursor, "filter": "all", "query": ""}),
                self.log_sink(),
            )
            .await?;
            let rows: Vec<RssArticle> = raw
                .get("items")
                .and_then(|v| v.as_array())
                .cloned()
                .unwrap_or_default()
                .into_iter()
                .filter_map(|value| {
                    let mut article: RssArticle = serde_json::from_value(value).ok()?;
                    if article.id.trim().is_empty()
                        || article.title.trim().is_empty()
                        || public_url(&article.link).is_empty()
                    {
                        return None;
                    }
                    article.id = article_id(&feed.id, &article.id);
                    article.feed_id = feed.id.clone();
                    article.cover = public_url(&article.cover);
                    Some(article)
                })
                .collect();
            let empty = rows.is_empty();
            total += self.rss.upsert_articles(&feed.id, rows).map_err(internal)?;
            if empty || !raw.get("hasMore").and_then(|v| v.as_bool()).unwrap_or(false) {
                break;
            }
            let next = raw
                .get("nextCursor")
                .and_then(|v| v.as_str())
                .filter(|v| !v.is_empty())
                .map(str::to_string)
                .unwrap_or_else(|| (page + 1).to_string());
            if !seen.insert(next.clone()) {
                break;
            }
            cursor = next;
            page += 1;
        }
        Ok(total)
    }

    pub(super) async fn tool_catalog(&self, plugin_id: &str) -> Result<Value, (String, String)> {
        let (plugin, script, dir) = self.load_plugin_bundle(plugin_id)?;
        if plugin.manifest.kind != PluginType::Tool {
            return Err(("E_UNSUPPORTED".into(), "插件不是工具类型".into()));
        }
        invoke_idj1(plugin, script, dir, "catalog".into(), json!({}), self.log_sink()).await
    }

    pub(super) async fn tool_execute(
        &self,
        plugin_id: &str,
        tool_id: &str,
        values: Map<String, Value>,
    ) -> Result<Value, (String, String)> {
        let (plugin, script, dir) = self.load_plugin_bundle(plugin_id)?;
        if plugin.manifest.kind != PluginType::Tool {
            return Err(("E_UNSUPPORTED".into(), "插件不是工具类型".into()));
        }
        let catalog = invoke_idj1(
            plugin.clone(),
            script,
            dir,
            "catalog".into(),
            json!({}),
            self.log_sink(),
        )
        .await?;
        let tool = catalog
            .get("tools")
            .and_then(|v| v.as_array())
            .and_then(|rows| {
                rows.iter()
                    .find(|row| row.get("id").and_then(|v| v.as_str()) == Some(tool_id))
            })
            .cloned()
            .ok_or_else(|| ("E_NOT_FOUND".into(), "工具不存在".into()))?;
        if tool.get("mode").and_then(|v| v.as_str()).unwrap_or("recipe") != "recipe" {
            return Err(("E_UNSUPPORTED".into(), "PC 当前支持 Recipe 工具".into()));
        }
        let recipe = tool
            .get("recipe")
            .cloned()
            .ok_or_else(|| ("E_PARSE".into(), "工具缺少 recipe".into()))?;
        let mut domains = plugin.manifest.permissions.http.clone();
        domains.extend(plugin.extra_domains.clone());
        let result = execute_recipe(&recipe, &values, DomainPolicy::new(&domains)).await?;
        let summary = result
            .get("components")
            .and_then(|v| v.as_array())
            .map(|rows| {
                rows.iter()
                    .filter_map(|row| {
                        row.get("props")
                            .and_then(|p| p.get("text"))
                            .and_then(|v| v.as_str())
                    })
                    .collect::<Vec<_>>()
                    .join("\n")
            })
            .unwrap_or_default();
        let state = self
            .tools
            .record_result(&format!("{plugin_id}:{tool_id}"), &summary)
            .map_err(internal)?;
        Ok(json!({"result": result, "state": state}))
    }
}

const MAX_RSS_BYTES: usize = 8 * 1024 * 1024;

fn internal(error: String) -> (String, String) {
    ("E_INTERNAL".into(), error)
}

fn public_url(raw: &str) -> String {
    let Ok(url) = Url::parse(raw.trim()) else {
        return String::new();
    };
    if !matches!(url.scheme(), "http" | "https") || !url.username().is_empty() || url.password().is_some() {
        return String::new();
    }
    if url.host_str().is_some_and(is_blocked_private_host) {
        String::new()
    } else {
        url.to_string()
    }
}

async fn fetch_public_text(url: &str, limit: usize) -> Result<String, (String, String)> {
    if public_url(url).is_empty() {
        return Err(("E_PERMISSION".into(), "只允许公网 HTTP/HTTPS 地址".into()));
    }
    let client = crate::net_proxy::apply_proxy_policy(
        reqwest::Client::builder()
            .timeout(std::time::Duration::from_secs(30))
            .redirect(reqwest::redirect::Policy::custom(|attempt| {
                if attempt.previous().len() >= 10 || public_url(attempt.url().as_str()).is_empty() {
                    attempt.stop()
                } else {
                    attempt.follow()
                }
            })),
    )
    .build()
    .map_err(|e| ("E_INTERNAL".into(), e.to_string()))?;
    let response = client
        .get(url)
        .send()
        .await
        .map_err(|e| ("E_NETWORK".into(), e.to_string()))?;
    if !response.status().is_success() {
        return Err(("E_HTTP".into(), format!("HTTP {}", response.status())));
    }
    let bytes = response
        .bytes()
        .await
        .map_err(|e| ("E_NETWORK".into(), e.to_string()))?;
    if bytes.len() > limit {
        return Err(("E_LIMIT".into(), "响应超过大小限制".into()));
    }
    Ok(String::from_utf8_lossy(&bytes).to_string())
}

fn extract_article(html: &str, base: &str) -> String {
    let document = scraper::Html::parse_document(html);
    let selector = scraper::Selector::parse("article,main,body").unwrap();
    let _ = base;
    document
        .select(&selector)
        .max_by_key(|element| element.text().map(|x| x.len()).sum::<usize>())
        .map(|element| element.inner_html())
        .unwrap_or_else(|| html.to_string())
        .chars()
        .take(4 * 1024 * 1024)
        .collect()
}

fn decode_plugin_id(plugin_id: &str, value: &str) -> Option<String> {
    let prefix = format!("plugin:{plugin_id}:");
    let encoded = value.strip_prefix(&prefix)?;
    String::from_utf8(URL_SAFE_NO_PAD.decode(encoded).ok()?).ok()
}
