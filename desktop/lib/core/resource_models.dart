class RssFeedInfo {
  final String id;
  final String name;
  final String url;
  final String icon;
  final List<String> groups;
  final String pluginId;

  const RssFeedInfo({required this.id, required this.name, required this.url, this.icon = '', this.groups = const [], this.pluginId = ''});

  factory RssFeedInfo.fromJson(Map<String, dynamic> json) => RssFeedInfo(
        id: json['id']?.toString() ?? '', name: json['name']?.toString() ?? '', url: json['url']?.toString() ?? '',
        icon: json['icon']?.toString() ?? '', groups: (json['groups'] as List?)?.map((e) => e.toString()).toList() ?? const [],
        pluginId: json['pluginId']?.toString() ?? '',
      );
}

class RssArticleInfo {
  final String id;
  final String feedId;
  final String title;
  final String link;
  final String author;
  final int publishedAtMs;
  final String summary;
  final String content;
  final String cover;
  final List<String> tags;
  final bool read;
  final bool starred;
  final bool readLater;

  const RssArticleInfo({
    required this.id, required this.feedId, required this.title, required this.link,
    this.author = '', this.publishedAtMs = 0, this.summary = '', this.content = '', this.cover = '',
    this.tags = const [], this.read = false, this.starred = false, this.readLater = false,
  });

  factory RssArticleInfo.fromJson(Map<String, dynamic> json) => RssArticleInfo(
        id: json['id']?.toString() ?? '', feedId: json['feedId']?.toString() ?? '', title: json['title']?.toString() ?? '',
        link: json['link']?.toString() ?? '', author: json['author']?.toString() ?? '',
        publishedAtMs: (json['publishedAtMs'] as num?)?.toInt() ?? 0, summary: json['summary']?.toString() ?? '',
        content: json['content']?.toString() ?? '', cover: json['cover']?.toString() ?? '',
        tags: (json['tags'] as List?)?.map((e) => e.toString()).toList() ?? const [],
        read: json['read'] == true, starred: json['starred'] == true, readLater: json['readLater'] == true,
      );

  String get plainSummary => plainHtml(summary);
}

class DesktopToolInfo {
  final String pluginId;
  final String pluginName;
  final String id;
  final String name;
  final String description;
  final String category;
  final String mode;
  final Map<String, dynamic> recipe;
  final List<String> tags;
  final List<String> keywords;

  const DesktopToolInfo({required this.pluginId, required this.pluginName, required this.id, required this.name,
    this.description = '', this.category = '', this.mode = 'recipe', this.recipe = const {}, this.tags = const [], this.keywords = const []});

  String get key => '$pluginId:$id';

  factory DesktopToolInfo.fromJson(String pluginId, String pluginName, Map<String, dynamic> json) => DesktopToolInfo(
        pluginId: pluginId, pluginName: pluginName, id: json['id']?.toString() ?? '', name: json['name']?.toString() ?? '',
        description: json['description']?.toString() ?? '', category: json['category']?.toString() ?? '',
        mode: json['mode']?.toString() ?? 'recipe', recipe: (json['recipe'] as Map?)?.cast<String, dynamic>() ?? const {},
        tags: (json['tags'] as List?)?.map((e) => e.toString()).toList() ?? const [],
        keywords: (json['keywords'] as List?)?.map((e) => e.toString()).toList() ?? const [],
      );

  bool matches(String query) {
    final q = query.trim().toLowerCase();
    return q.isEmpty || [name, description, category, pluginName, ...tags, ...keywords].join(' ').toLowerCase().contains(q);
  }
}

class ToolHistoryInfo {
  final String key;
  final String summary;
  final int createdAtMs;
  const ToolHistoryInfo({required this.key, required this.summary, required this.createdAtMs});
  factory ToolHistoryInfo.fromJson(Map<String, dynamic> json) => ToolHistoryInfo(
        key: json['key']?.toString() ?? '', summary: json['summary']?.toString() ?? '', createdAtMs: (json['createdAtMs'] as num?)?.toInt() ?? 0,
      );
}

class RssContentBlock {
  final String kind;
  final String text;
  final String url;
  const RssContentBlock(this.kind, {this.text = '', this.url = ''});
}

List<RssContentBlock> parseRssBlocks(String html, {String baseUrl = ''}) {
  if (html.trim().isEmpty) return const [];
  final pattern = RegExp(
    r"""<img\b[^>]*?\bsrc\s*=\s*["']([^"']+)["'][^>]*>|<(p|h[1-6]|li|blockquote|pre|tr)\b[^>]*>([\s\S]*?)</\2\s*>""",
    caseSensitive: false,
  );
  final blocks = <RssContentBlock>[];
  for (final match in pattern.allMatches(html)) {
    final image = match.group(1);
    if (image != null) {
      final resolved = safeResourceUrl(image, baseUrl);
      if (resolved.isNotEmpty) blocks.add(RssContentBlock('image', url: resolved));
      continue;
    }
    final kind = match.group(2)?.toLowerCase() ?? 'p';
    final text = plainHtml(match.group(3) ?? '');
    if (text.isNotEmpty) blocks.add(RssContentBlock(kind, text: text));
  }
  if (blocks.isEmpty && plainHtml(html).isNotEmpty) return [RssContentBlock('p', text: plainHtml(html))];
  return blocks.take(2000).toList();
}

String plainHtml(String raw) {
  final text = raw.replaceAll(RegExp(r'<(script|style|noscript)\b[^>]*>[\s\S]*?</\1>', caseSensitive: false), '')
      .replaceAll(RegExp(r'<br\s*/?>', caseSensitive: false), '\n')
      .replaceAll(RegExp(r'<[^>]+>'), ' ')
      .replaceAll(RegExp(r'[ \t\r\f]+'), ' ')
      .replaceAll(RegExp(r' *\n *'), '\n')
      .trim();
  return text.replaceAll('&lt;', '<').replaceAll('&gt;', '>')
      .replaceAll('&quot;', '"').replaceAll('&#39;', "'").replaceAll('&apos;', "'").replaceAll('&amp;', '&');
}

String safeResourceUrl(String raw, String baseUrl) {
  try {
    final uri = Uri.parse(baseUrl).resolve(raw.trim());
    if (!(uri.isScheme('https') || uri.isScheme('http')) || !uri.hasAuthority || uri.userInfo.isNotEmpty) return '';
    final host = uri.host.toLowerCase();
    if (host == 'localhost' || host.endsWith('.local') || host.startsWith('127.') || host == '::1') return '';
    return uri.toString();
  } catch (_) {
    return '';
  }
}
