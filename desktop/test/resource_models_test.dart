import 'package:flutter_test/flutter_test.dart';
import 'package:iduanju_desktop/core/resource_models.dart';

void main() {
  test('RSS models and rich blocks preserve text, tags and image order', () {
    final article = RssArticleInfo.fromJson({
      'id': 'a', 'feedId': 'f', 'title': '文章', 'link': 'https://example.com/a',
      'summary': '<p>摘要</p>', 'tags': ['AI', '硬件'], 'read': true,
    });
    expect(article.plainSummary, '摘要');
    expect(article.tags, ['AI', '硬件']);
    final blocks = parseRssBlocks(
      '<article><p>前文</p><img src="https://img.example.com/a.jpg"><h2>标题</h2><blockquote>引用</blockquote><pre>code</pre></article>',
      baseUrl: article.link,
    );
    expect(blocks.map((it) => it.kind), ['p', 'image', 'h2', 'blockquote', 'pre']);
    expect(blocks[1].url, 'https://img.example.com/a.jpg');
    expect(blocks[2].text, '标题');
  });

  test('tool model searches metadata and category', () {
    const tool = DesktopToolInfo(
      pluginId: 'p', pluginName: '隐私插件', id: 'lookup', name: '隐私查询',
      description: 'IP 查询', category: 'query', tags: ['网络'], keywords: ['privacy'],
    );
    expect(tool.key, 'p:lookup');
    expect(tool.matches('隐私'), isTrue);
    expect(tool.matches('网络'), isTrue);
    expect(tool.matches('不存在'), isFalse);
    expect(safeResourceUrl('http://127.0.0.1/private', ''), isEmpty);
  });
}
