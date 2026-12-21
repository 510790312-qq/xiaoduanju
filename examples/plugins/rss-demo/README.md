# RSS 契约示例

这是 idj1 `type: "rss"` 的可运行参考实现。`feeds` 返回固定演示目录；`articles`、`article` 和 `search` 通过受白名单限制的 `host.http` 读取共享 JSON 夹具。真实插件可把这里替换为自己的站点 API，但必须保持文章 ID 稳定、时间为 Unix 毫秒，并正确返回 `hasMore`。

测试宿主把 `https://example.com/rss/articles.json` 映射到 `shared/rss/articles.json`。示例内容为本项目自有测试文本，不是实际第三方资讯。
