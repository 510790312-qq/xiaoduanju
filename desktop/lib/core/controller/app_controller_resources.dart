part of '../app_controller.dart';

extension AppControllerResources on AppController {
  Future<void> ensureResourcesLoaded() async {
    await Future.wait([loadRss(), loadTools()]);
  }

  Future<void> loadRss() async {
    final bridge = core;
    if (bridge == null || loadingRss) return;
    loadingRss = true;
    rssError = null;
    notifyListeners();
    try {
      await bridge.invoke('rss.reload');
      final raw = await bridge.invoke('rss.list', {
        'feedId': rssFeedId, 'group': rssGroup, 'filter': rssFilter, 'query': rssQuery, 'pageSize': 500,
      });
      final map = (raw as Map).cast<String, dynamic>();
      rssFeeds = (map['feeds'] as List? ?? const []).whereType<Map>().map((e) => RssFeedInfo.fromJson(e.cast<String, dynamic>())).toList();
      rssGroups = (map['groups'] as List? ?? const []).map((e) => e.toString()).toList();
      rssArticles = (map['items'] as List? ?? const []).whereType<Map>().map((e) => RssArticleInfo.fromJson(e.cast<String, dynamic>())).toList();
      if (rssArticle != null) {
        rssArticle = rssArticles.where((it) => it.id == rssArticle!.id).firstOrNull ?? rssArticle;
      }
    } catch (e) {
      rssError = e.toString();
    } finally {
      loadingRss = false;
      notifyListeners();
    }
  }

  void selectRssFeed(String? id) {
    rssFeedId = id;
    rssGroup = null;
    unawaited(loadRss());
  }

  void selectRssGroup(String? group) {
    rssGroup = group;
    rssFeedId = null;
    unawaited(loadRss());
  }

  void setRssFilter(String value) {
    rssFilter = value;
    unawaited(loadRss());
  }

  void setRssQuery(String value) {
    rssQuery = value;
    unawaited(loadRss());
  }

  Future<void> addRss(String url, {String name = '', List<String> groups = const []}) async {
    await _runRss(() => core!.invoke('rss.add', {'url': url, 'name': name, 'groups': groups}));
  }

  Future<void> addRssPlugin(String pluginId) async {
    await _runRss(() => core!.invoke('rss.plugin_add', {'pluginId': pluginId}));
  }

  Future<void> refreshRss() async {
    await _runRss(() => core!.invoke('rss.refresh', {'feedId': rssFeedId ?? ''}));
  }

  Future<void> removeRssFeed(String id) async {
    await _runRss(() => core!.invoke('rss.remove', {'id': id}));
    if (rssFeedId == id) rssFeedId = null;
    if (rssArticle != null && rssArticle!.feedId == id) rssArticle = null;
    await loadRss();
  }

  Future<void> openRssArticle(String id) async {
    rssArticle = rssArticles.where((it) => it.id == id).firstOrNull;
    notifyListeners();
    try {
      final raw = await core!.invoke('rss.open', {'id': id});
      rssArticle = RssArticleInfo.fromJson((raw as Map).cast<String, dynamic>());
      await loadRss();
    } catch (e) {
      rssError = e.toString();
      notifyListeners();
    }
  }

  Future<void> setRssArticleState(String field, bool value) async {
    final article = rssArticle;
    if (article == null) return;
    try {
      final raw = await core!.invoke('rss.state', {'id': article.id, 'field': field, 'value': value});
      rssArticle = RssArticleInfo.fromJson((raw as Map).cast<String, dynamic>());
      await loadRss();
    } catch (e) {
      rssError = e.toString();
      notifyListeners();
    }
  }

  Future<void> markRssVisibleRead() async {
    try {
      await core!.invoke('rss.mark_read', {'feedId': rssFeedId, 'group': rssGroup, 'query': rssQuery});
      await loadRss();
    } catch (e) {
      rssError = e.toString();
      notifyListeners();
    }
  }

  Future<void> loadTools() async {
    final bridge = core;
    if (bridge == null) return;
    try {
      final installed = plugins.where((it) => it.enabled && it.type == 'tool');
      final entries = <DesktopToolInfo>[];
      for (final plugin in installed) {
        try {
          final raw = await bridge.invoke('tool.catalog', {'pluginId': plugin.id});
          final tools = ((raw as Map)['tools'] as List? ?? const []);
          entries.addAll(tools.whereType<Map>().map((it) => DesktopToolInfo.fromJson(plugin.id, plugin.name, it.cast<String, dynamic>())));
        } catch (_) {}
      }
      entries.sort((a, b) {
        final ai = toolRecent.indexOf(a.key);
        final bi = toolRecent.indexOf(b.key);
        return (ai < 0 ? 1000 : ai).compareTo(bi < 0 ? 1000 : bi);
      });
      toolEntries = entries;
      await _loadToolState();
    } catch (e) {
      toolError = e.toString();
      notifyListeners();
    }
  }

  Future<void> openTool(DesktopToolInfo tool) async {
    activeTool = tool;
    toolValues = {};
    toolResultComponents = [];
    toolError = null;
    final inputs = (tool.recipe['inputs'] as List? ?? const []);
    for (final input in inputs.whereType<Map>()) {
      final id = input['id']?.toString() ?? '';
      if (id.isNotEmpty) toolValues[id] = input['default'];
    }
    notifyListeners();
    try {
      await core!.invoke('tool.open', {'key': tool.key});
      await _loadToolState();
    } catch (e) {
      toolError = e.toString();
      notifyListeners();
    }
  }

  void closeTool() {
    activeTool = null;
    toolResultComponents = [];
    toolError = null;
    notifyListeners();
  }

  void setToolValue(String id, dynamic value) {
    toolValues = Map<String, dynamic>.of(toolValues)..[id] = value;
    notifyListeners();
  }

  Future<void> executeActiveTool() async {
    final tool = activeTool;
    if (tool == null || runningTool) return;
    runningTool = true;
    toolError = null;
    notifyListeners();
    try {
      final raw = await core!.invoke('tool.execute', {'pluginId': tool.pluginId, 'toolId': tool.id, 'values': toolValues});
      final map = (raw as Map).cast<String, dynamic>();
      final result = (map['result'] as Map).cast<String, dynamic>();
      toolResultComponents = (result['components'] as List? ?? const []).whereType<Map>().map((it) => it.cast<String, dynamic>()).toList();
      _applyToolState(map['state']);
    } catch (e) {
      toolError = e.toString();
    } finally {
      runningTool = false;
      notifyListeners();
    }
  }

  Future<void> toggleToolFavorite(String key) async {
    try {
      _applyToolState(await core!.invoke('tool.favorite', {'key': key, 'enabled': !toolFavorites.contains(key)}));
      notifyListeners();
    } catch (e) {
      toolError = e.toString();
      notifyListeners();
    }
  }

  Future<void> clearToolHistory({bool recent = false}) async {
    try {
      _applyToolState(await core!.invoke('tool.clear', recent ? {'recent': true} : {'history': true}));
      notifyListeners();
    } catch (e) {
      toolError = e.toString();
      notifyListeners();
    }
  }

  Future<void> _loadToolState() async {
    _applyToolState(await core!.invoke('tool.state'));
    notifyListeners();
  }

  void _applyToolState(dynamic raw) {
    final map = (raw as Map).cast<String, dynamic>();
    toolFavorites = (map['favorites'] as List? ?? const []).map((e) => e.toString()).toSet();
    toolRecent = (map['recent'] as List? ?? const []).map((e) => e.toString()).toList();
    toolHistory = (map['history'] as List? ?? const []).whereType<Map>().map((it) => ToolHistoryInfo.fromJson(it.cast<String, dynamic>())).toList();
  }

  Future<void> _runRss(Future<dynamic> Function() action) async {
    if (loadingRss) return;
    loadingRss = true;
    rssError = null;
    notifyListeners();
    var succeeded = false;
    try {
      await action();
      succeeded = true;
    } catch (e) {
      rssError = e.toString();
    } finally {
      loadingRss = false;
      notifyListeners();
    }
    if (succeeded) await loadRss();
  }
}
