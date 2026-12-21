import 'dart:async';

import 'package:material_ui/material_ui.dart';

import '../core/app_controller.dart';
import '../core/resource_models.dart';
import '../theme/doodle_kit.dart';
import '../theme/idj_theme.dart';
import '../widgets/desktop_resource_page.dart';

class RssScreen extends StatefulWidget {
  final AppController ctrl;
  const RssScreen({super.key, required this.ctrl});
  @override
  State<RssScreen> createState() => _RssScreenState();
}

class _RssScreenState extends State<RssScreen> {
  final _search = TextEditingController();
  @override
  void dispose() { _search.dispose(); super.dispose(); }

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    final ctrl = widget.ctrl;
    return DesktopResourcePage(
      child: ColoredBox(
      color: c.bg,
      child: Column(
        children: [
          Padding(
            padding: const EdgeInsets.fromLTRB(20, 16, 20, 10),
            child: Row(children: [
              Text('RSS 阅读', style: TextStyle(color: c.text, fontSize: 24, fontWeight: FontWeight.w800)),
              const Spacer(),
              _action('全部已读', Icons.done_all_rounded, ctrl.markRssVisibleRead),
              _action('订阅', Icons.rss_feed_rounded, () => _manageFeeds(ctrl)),
              _action('添加', Icons.add_rounded, () => _addFeed(ctrl)),
              _action('刷新', Icons.refresh_rounded, ctrl.refreshRss),
            ]),
          ),
          if (ctrl.rssError != null) Padding(
            padding: const EdgeInsets.symmetric(horizontal: 20, vertical: 4),
            child: Text(ctrl.rssError!, style: TextStyle(color: c.danger)),
          ),
          Expanded(
            child: ctrl.rssFeeds.isEmpty
                ? _empty(c, ctrl)
                : Row(children: [
                    SizedBox(width: 390, child: _articleList(c, ctrl)),
                    VerticalDivider(width: 1, color: c.hairline),
                    Expanded(child: _reader(c, ctrl)),
                  ]),
          ),
        ],
      ),
      ),
    );
  }

  Widget _empty(IdjColors c, AppController ctrl) => Center(
        child: Column(mainAxisSize: MainAxisSize.min, children: [
          Icon(Icons.rss_feed_rounded, color: c.accent, size: 44),
          const SizedBox(height: 16),
          Text('订阅你的信息源', style: TextStyle(color: c.text, fontSize: 22, fontWeight: FontWeight.w800)),
          const SizedBox(height: 8),
          Text('支持 RSS、Atom 和 idj1 阅读插件', style: TextStyle(color: c.secondary)),
          const SizedBox(height: 20),
          _action('添加 RSS / Atom', Icons.add_rounded, () => _addFeed(ctrl)),
          if (ctrl.plugins.any((p) => p.enabled && p.type == 'rss')) ...[
            const SizedBox(height: 10),
            _action('从阅读插件导入', Icons.extension_rounded, () => _addPlugin(ctrl)),
          ],
        ]),
      );

  Widget _articleList(IdjColors c, AppController ctrl) {
    return Column(children: [
      Padding(
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 4),
        child: TextField(
          controller: _search,
          onChanged: ctrl.setRssQuery,
          decoration: InputDecoration(
            hintText: '搜索标题、摘要、作者或标签', prefixIcon: const Icon(Icons.search_rounded),
            filled: true, fillColor: c.surface, border: OutlineInputBorder(borderRadius: BorderRadius.circular(16), borderSide: BorderSide.none),
          ),
        ),
      ),
      if (ctrl.rssGroups.isNotEmpty) SizedBox(
        height: 42,
        child: ListView(padding: const EdgeInsets.symmetric(horizontal: 16), scrollDirection: Axis.horizontal, children: [
          _chip('全部分组', ctrl.rssGroup == null, () => ctrl.selectRssGroup(null)),
          for (final group in ctrl.rssGroups) _chip(group, ctrl.rssGroup == group, () => ctrl.selectRssGroup(group)),
        ]),
      ),
      Padding(
        padding: const EdgeInsets.all(12),
        child: Wrap(spacing: 7, children: [
          for (final item in [('all', '全部'), ('unread', '未读'), ('starred', '收藏'), ('readLater', '稍后读')])
            _chip(item.$2, ctrl.rssFilter == item.$1, () => ctrl.setRssFilter(item.$1)),
        ]),
      ),
      Expanded(
        child: ctrl.rssArticles.isEmpty
            ? Center(child: Text(ctrl.loadingRss ? '正在加载…' : '没有符合条件的文章', style: TextStyle(color: c.secondary)))
            : ListView.separated(
                padding: const EdgeInsets.fromLTRB(14, 0, 14, 20),
                itemCount: ctrl.rssArticles.length,
                separatorBuilder: (_, _) => const SizedBox(height: 10),
                itemBuilder: (context, index) {
                  final article = ctrl.rssArticles[index];
                  final feed = ctrl.rssFeeds.where((it) => it.id == article.feedId).map((it) => it.name).firstOrNull ?? '';
                  final selected = ctrl.rssArticle?.id == article.id;
                  return YMControlSurface(
                    radius: 16, focused: selected, onTap: () => unawaited(ctrl.openRssArticle(article.id)),
                    padding: const EdgeInsets.all(13),
                    child: Row(crossAxisAlignment: CrossAxisAlignment.start, children: [
                      Expanded(
                        child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                          Row(children: [
                            if (!article.read) Container(width: 7, height: 7, decoration: BoxDecoration(color: c.accent, shape: BoxShape.circle)),
                            if (!article.read) const SizedBox(width: 7),
                            Expanded(child: Text(article.title, maxLines: 2, overflow: TextOverflow.ellipsis,
                                style: TextStyle(color: article.read ? c.secondary : c.text, fontSize: 15, fontWeight: FontWeight.w700))),
                          ]),
                          if (article.plainSummary.isNotEmpty) Padding(
                            padding: const EdgeInsets.only(top: 5),
                            child: Text(article.plainSummary, maxLines: 2, overflow: TextOverflow.ellipsis, style: TextStyle(color: c.secondary, fontSize: 12)),
                          ),
                          Padding(
                            padding: const EdgeInsets.only(top: 7),
                            child: Text([feed, article.author, _date(article.publishedAtMs)].where((it) => it.isNotEmpty).join(' · '),
                                maxLines: 1, overflow: TextOverflow.ellipsis, style: TextStyle(color: c.tertiary, fontSize: 10.5)),
                          ),
                        ]),
                      ),
                      if (article.cover.isNotEmpty) Padding(
                        padding: const EdgeInsets.only(left: 10),
                        child: ClipRRect(borderRadius: BorderRadius.circular(10), child: Image.network(article.cover, width: 74, height: 74, fit: BoxFit.cover,
                            errorBuilder: (_, _, _) => ColoredBox(color: c.surface))),
                      ),
                    ]),
                  );
                },
              ),
      ),
    ]);
  }

  Widget _reader(IdjColors c, AppController ctrl) {
    final article = ctrl.rssArticle;
    if (article == null) return Center(child: Text('选择文章开始阅读', style: TextStyle(color: c.secondary)));
    final blocks = parseRssBlocks(article.content.isEmpty ? article.summary : article.content, baseUrl: article.link);
    return ListView(
      padding: const EdgeInsets.symmetric(horizontal: 34, vertical: 20),
      children: [
        Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 820),
            child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
              Text(article.title, style: TextStyle(color: c.text, fontSize: 28, height: 1.35, fontWeight: FontWeight.w800)),
              const SizedBox(height: 10),
              Text([article.author, _date(article.publishedAtMs)].where((it) => it.isNotEmpty).join(' · '), style: TextStyle(color: c.secondary)),
              if (article.tags.isNotEmpty) Padding(padding: const EdgeInsets.only(top: 8), child: Text(article.tags.join(' · '), style: TextStyle(color: c.accent))),
              const SizedBox(height: 12),
              Row(children: [
                _action(article.starred ? '已收藏' : '收藏', article.starred ? Icons.star_rounded : Icons.star_border_rounded,
                    () => ctrl.setRssArticleState('starred', !article.starred)),
                _action(article.readLater ? '已稍后读' : '稍后读', Icons.bookmark_border_rounded,
                    () => ctrl.setRssArticleState('readLater', !article.readLater)),
                _action('打开原文', Icons.open_in_new_rounded, () => ctrl.openExternalUrl(article.link)),
              ]),
              if (article.cover.isNotEmpty) Padding(
                padding: const EdgeInsets.symmetric(vertical: 18),
                child: ClipRRect(borderRadius: BorderRadius.circular(16), child: Image.network(article.cover, fit: BoxFit.cover,
                    errorBuilder: (_, _, _) => ColoredBox(color: c.surface))),
              ),
              for (final block in blocks) ..._block(c, block),
              if (blocks.isEmpty) Text('正文为空，可打开原文阅读。', style: TextStyle(color: c.secondary)),
            ]),
          ),
        ),
      ],
    );
  }

  List<Widget> _block(IdjColors c, RssContentBlock block) {
    if (block.kind == 'image') {
      return [Padding(padding: const EdgeInsets.symmetric(vertical: 10), child: Image.network(block.url, fit: BoxFit.fitWidth,
          errorBuilder: (_, _, _) => const SizedBox.shrink()))];
    }
    final heading = RegExp(r'h[1-6]').hasMatch(block.kind);
    final quote = block.kind == 'blockquote';
    final code = block.kind == 'pre';
    return [Padding(
      padding: const EdgeInsets.symmetric(vertical: 7),
      child: Container(
        decoration: quote ? BoxDecoration(color: c.surface, borderRadius: BorderRadius.circular(12)) : null,
        padding: quote || code ? const EdgeInsets.all(14) : EdgeInsets.zero,
        child: SelectableText(
          block.kind == 'li' ? '• ${block.text}' : block.text,
          style: TextStyle(color: quote ? c.secondary : c.text, fontSize: heading ? 22 : 17, height: 1.75,
              fontWeight: heading ? FontWeight.w800 : FontWeight.w400, fontFamily: code ? 'IdjMono' : null),
        ),
      ),
    )];
  }

  Future<void> _addFeed(AppController ctrl) async {
    final url = TextEditingController();
    final name = TextEditingController();
    final groups = TextEditingController();
    await showDialog(context: context, builder: (context) => AlertDialog(
      title: const Text('添加 RSS / Atom'),
      content: Column(mainAxisSize: MainAxisSize.min, children: [
        TextField(controller: url, decoration: const InputDecoration(labelText: '订阅地址', hintText: 'https://example.com/feed.xml')),
        TextField(controller: name, decoration: const InputDecoration(labelText: '名称（可选）')),
        TextField(controller: groups, decoration: const InputDecoration(labelText: '分组（逗号分隔）')),
      ]),
      actions: [TextButton(onPressed: () => Navigator.pop(context), child: const Text('取消')), FilledButton(onPressed: () {
        ctrl.addRss(url.text.trim(), name: name.text.trim(), groups: groups.text.split(RegExp(r'[,，]')).map((e) => e.trim()).where((e) => e.isNotEmpty).toList());
        Navigator.pop(context);
      }, child: const Text('添加'))],
    ));
    url.dispose(); name.dispose(); groups.dispose();
  }

  Future<void> _manageFeeds(AppController ctrl) async {
    await showDialog(context: context, builder: (context) => AlertDialog(
      title: const Text('订阅管理'),
      content: SizedBox(width: 580, child: ListView(shrinkWrap: true, children: [
        ListTile(leading: const Icon(Icons.all_inclusive_rounded), title: const Text('全部订阅'), onTap: () { ctrl.selectRssFeed(null); Navigator.pop(context); }),
        for (final feed in ctrl.rssFeeds) ListTile(
          leading: const Icon(Icons.rss_feed_rounded), title: Text(feed.name),
          subtitle: Text([feed.pluginId.isEmpty ? 'RSS / Atom' : '阅读插件', ...feed.groups, feed.url].join(' · '), maxLines: 2),
          onTap: () { ctrl.selectRssFeed(feed.id); Navigator.pop(context); },
          trailing: IconButton(tooltip: '删除', icon: const Icon(Icons.delete_outline_rounded), onPressed: () { ctrl.removeRssFeed(feed.id); Navigator.pop(context); }),
        ),
      ])),
      actions: [TextButton(onPressed: () => Navigator.pop(context), child: const Text('完成'))],
    ));
  }

  Future<void> _addPlugin(AppController ctrl) async {
    final plugins = ctrl.plugins.where((it) => it.enabled && it.type == 'rss').toList();
    await showDialog(context: context, builder: (context) => AlertDialog(
      title: const Text('RSS 阅读插件'),
      content: Column(mainAxisSize: MainAxisSize.min, children: [
        for (final plugin in plugins) ListTile(title: Text(plugin.name), subtitle: Text(plugin.id), onTap: () { ctrl.addRssPlugin(plugin.id); Navigator.pop(context); }),
      ]),
    ));
  }

  Widget _chip(String label, bool selected, VoidCallback onTap) => Padding(
    padding: const EdgeInsets.only(right: 6),
    child: YMControlSurface(radius: 999, focused: selected, onTap: onTap, padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 7),
      child: Text(label, style: TextStyle(color: selected ? context.idj.accent : context.idj.secondary, fontSize: 12))),
  );

  Widget _action(String label, IconData icon, VoidCallback onTap) => Padding(
    padding: const EdgeInsets.only(left: 7),
    child: YMControlSurface(radius: 999, onTap: onTap, padding: const EdgeInsets.symmetric(horizontal: 11, vertical: 8),
      child: Row(mainAxisSize: MainAxisSize.min, children: [Icon(icon, size: 16, color: context.idj.secondary), const SizedBox(width: 5), Text(label, style: TextStyle(color: context.idj.text, fontSize: 12))])),
  );

  String _date(int ms) {
    if (ms <= 0) return '';
    final d = DateTime.fromMillisecondsSinceEpoch(ms).toLocal();
    return '${d.year}-${d.month.toString().padLeft(2, '0')}-${d.day.toString().padLeft(2, '0')}';
  }
}
