import 'dart:async';
import 'dart:io';
import 'package:flutter/gestures.dart';
import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:media_kit_video/media_kit_video.dart';
import '../core/app_controller.dart';
import '../core/models.dart';
import '../theme/doodle_kit.dart';
import '../theme/idj_theme.dart';
import '../theme/skeleton_kit.dart';
import '../widgets/desktop_chrome.dart';
import '../widgets/hero_poster_module.dart';
import '../widgets/pc_management_dialogs.dart';

// ==================== 1. TVBox & Live TV (with Fullscreen Immersive Theater Mode) ====================

/// Site-picker categories in display order: (kind group, label).
/// Only kinds present in the selected config are shown; each carries
/// a persisted show/hide checkbox (settings `tvboxHiddenKinds`).
const _kPickerKinds = <(String, String)>[
  ('jar', 'JAR'),
  ('cms', 'CMS'),
  ('t4', 'T4'),
  ('js', 'JS'),
  ('py', 'PY'),
  ('unsupported', '不支持'),
  ('live', '直播'),
];

/// Picker kind group for a site (CMS XML/JSON merge into one CMS).
String _pickerKindOf(MacCmsSite site) => switch (site.kind) {
  'cms-xml' || 'cms-json' => 'cms',
  't4' => 't4',
  'jar' => 'jar',
  'js' => 'js',
  'py' => 'py',
  _ => 'unsupported',
};

/// One site-picker speed-probe result: status is
/// pending | ok | timeout | fail | none (no measurable address).
class _SiteProbe {
  final String status;
  final int? ms;
  const _SiteProbe(this.status, [this.ms]);
}

// ==================== 点播 / 直播 mode (shared with the shell titlebar) ====================
//
// The 点播/直播 toggle lives in the desktop shell titlebar (next to the
// logo, TVBox page only), while the panes it switches live in
// [TvBoxScreen]. The manual pick therefore cannot stay private to the
// screen state: it is held here so both sides read/write the same value.
// `null` = no manual pick yet for the current config: follow the
// persisted setting, auto-switching when one side is empty (Android
// parity). Picking a side persists it via settings `tvboxMode` exactly
// as before; switching/importing a config resets back to auto.
class TvBoxModeController extends ChangeNotifier {
  int? _manualMode;

  int? get manualMode => _manualMode;

  void setManualMode(int mode) {
    if (_manualMode == mode) return;
    _manualMode = mode;
    notifyListeners();
  }

  void resetToAuto() {
    if (_manualMode == null) return;
    _manualMode = null;
    notifyListeners();
  }
}

/// Singleton bridge between the titlebar toggle and [TvBoxScreen].
final tvBoxModeController = TvBoxModeController();

/// Legacy entries imported before config ownership was recorded and
/// not attributable to a single config.
bool tvBoxHasLegacy(AppController ctrl) =>
    ctrl.maccmsSites.any((s) => s.belongsToConfig(kTvboxLegacyConfigId)) ||
    ctrl.liveSources.any((l) => l.belongsToConfig(kTvboxLegacyConfigId));

/// The config whose content is shown: the persisted selection when
/// still valid, else the first imported config, else the legacy
/// entry. Only this config's sites/live lists are displayed.
String? tvBoxSelectedConfigId(AppController ctrl) {
  final saved = ctrl.settings.tvboxConfigId;
  if (saved == kTvboxLegacyConfigId && tvBoxHasLegacy(ctrl)) return saved;
  if (ctrl.tvboxConfigs.any((c) => c.id == saved)) return saved;
  if (ctrl.tvboxConfigs.isNotEmpty) return ctrl.tvboxConfigs.first.id;
  if (tvBoxHasLegacy(ctrl)) return kTvboxLegacyConfigId;
  return null;
}

/// Visible 点播 sites of the selected config only: config-hidden
/// sites stay out, adult sites only behind the adult gate (Android
/// `visibleSites` parity).
List<MacCmsSite> tvBoxVodSites(AppController ctrl) {
  final configId = tvBoxSelectedConfigId(ctrl);
  if (configId == null) return const [];
  return ctrl.maccmsSites
      .where(
        (s) =>
            s.belongsToConfig(configId) &&
            !s.hide &&
            (!s.adult || ctrl.settings.showAdult),
      )
      .toList();
}

/// Sites of the selected config withheld by the hiding rule
/// (adult sites while the adult gate is closed; config-hidden
/// sites are not counted). Android `hiddenSites` parity: the
/// config card total and the visible list differ by this many,
/// so surfaces say so instead of looking like a failed import.
int tvBoxHiddenSiteCount(AppController ctrl) {
  if (ctrl.settings.showAdult) return 0;
  final configId = tvBoxSelectedConfigId(ctrl);
  if (configId == null) return 0;
  return ctrl.maccmsSites
      .where((s) => s.belongsToConfig(configId) && s.adult && !s.hide)
      .length;
}

/// Live lists of the selected config only.
List<LivePlaylistSource> tvBoxLiveSources(AppController ctrl) {
  final configId = tvBoxSelectedConfigId(ctrl);
  if (configId == null) return const [];
  return ctrl.liveSources.where((l) => l.belongsToConfig(configId)).toList();
}

/// Effective 点播 (0) / 直播 (1) mode: the manual pick when there is
/// one, else the persisted choice auto-switching away from an empty
/// side. Callers that already computed the site/live lists pass their
/// lengths to avoid recomputing them.
int tvBoxEffectiveMode(
  AppController ctrl, {
  int? vodSiteCount,
  int? liveSourceCount,
}) {
  final manual = tvBoxModeController.manualMode;
  var mode = manual ?? ctrl.settings.tvboxMode;
  if (manual == null) {
    final vodEmpty = (vodSiteCount ?? tvBoxVodSites(ctrl).length) == 0;
    final liveEmpty = (liveSourceCount ?? tvBoxLiveSources(ctrl).length) == 0;
    if (mode == 0 && vodEmpty && !liveEmpty) mode = 1;
    if (mode == 1 && liveEmpty && !vodEmpty) mode = 0;
  }
  return mode;
}

/// Manual 点播/直播 pick from either the titlebar toggle or the site
/// picker: remember it for this config and persist it. The settings
/// update notifies the controller, so shell and screen both rebuild.
void tvBoxSetMode(AppController ctrl, int mode) {
  tvBoxModeController.setManualMode(mode);
  tvBoxSearchController.clearText();
  unawaited(ctrl.updateSettings(ctrl.settings.copyWith(tvboxMode: mode)));
}

/// Site search box shared with the shell titlebar: the search field
/// sits next to the 点播/直播 toggle (titlebar), while the panes it
/// drives live in [TvBoxScreen]. The screen reconfigures placeholder
/// and callbacks on every build; the titlebar renders the field when
/// [visible]. Notifications are deferred to after the frame because
/// configure() runs during the screen's build.
class TvBoxSearchController extends ChangeNotifier {
  final TextEditingController textController = TextEditingController();
  bool _visible = false;
  String _placeholder = '搜索…';
  // 刷新按钮跟在顶栏搜索框后面（原在点播面板右下）；搜索结果态下
  // 同一位置换成「清除搜索」，语义与原按钮一致。
  bool _refreshVisible = false;
  bool _clearSearch = false;
  void Function(String)? _onSubmitted;
  void Function(String)? _onChanged;
  void Function()? _onRefresh;
  bool _notifyScheduled = false;

  bool get visible => _visible;
  String get placeholder => _placeholder;
  bool get refreshVisible => _refreshVisible;
  bool get clearSearch => _clearSearch;

  void configure({
    required bool visible,
    required String placeholder,
    void Function(String)? onSubmitted,
    void Function(String)? onChanged,
    bool refreshVisible = false,
    bool clearSearch = false,
    void Function()? onRefresh,
  }) {
    _onSubmitted = onSubmitted;
    _onChanged = onChanged;
    _onRefresh = onRefresh;
    if (_visible == visible &&
        _placeholder == placeholder &&
        _refreshVisible == refreshVisible &&
        _clearSearch == clearSearch) {
      return;
    }
    _visible = visible;
    _placeholder = placeholder;
    _refreshVisible = refreshVisible;
    _clearSearch = clearSearch;
    if (_notifyScheduled) return;
    _notifyScheduled = true;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _notifyScheduled = false;
      notifyListeners();
    });
  }

  void submit(String value) => _onSubmitted?.call(value);
  void changed(String value) => _onChanged?.call(value);
  void refresh() => _onRefresh?.call();
  void clearText() => textController.clear();
}

/// Singleton bridge between the titlebar search box and [TvBoxScreen].
final tvBoxSearchController = TvBoxSearchController();

class TvBoxScreen extends StatefulWidget {
  final AppController ctrl;
  const TvBoxScreen({super.key, required this.ctrl});

  @override
  State<TvBoxScreen> createState() => _TvBoxScreenState();
}

class _TvBoxScreenState extends State<TvBoxScreen> {
  final _focusNode = FocusNode();
  int _selectedSourceIdx = 0;
  String? _selectedGroup;
  String _sourceQuery = '';
  String? _loadingLiveId;
  TvChannel? _playingChannel;
  // 点播 / 直播 mode lives in [tvBoxModeController]: the toggle sits in
  // the shell titlebar, outside this screen's state.
  String? _vodSiteKey;
  final _vodScrollCtrl = ScrollController();
  List<CategoryDef> _vodCategories = const [];
  List<MediaItem> _vodItems = const [];
  String? _vodCatId;
  String _vodQuery = '';
  int _vodPage = 1;
  bool _vodHasMore = false;
  bool _vodLoading = false;
  bool _vodLoadingMore = false;
  String? _vodError;
  String? _vodLoadedKey;
  int _vodHeroIdx = 0;
  int _vodGen = 0;
  bool _immersiveHudVisible = true;
  bool _immersiveChannelDrawer = false;
  Timer? _hudTimer;
  // Site-picker speed test: results keyed by site key / 'live:<id>',
  // kept on the screen so closing/reopening the picker keeps them.
  final Map<String, _SiteProbe> _probeResults = {};
  int _probeGen = 0;
  // Config import stamps (importedAtMs) last seen per config id, and
  // configs refreshed/re-imported since: their derived page content
  // (categories, list, search results, probe results, live group)
  // must be dropped and reloaded even when the current site key is
  // unchanged, or the page keeps showing the pre-refresh download.
  final Map<String, int> _configStamps = {};
  final Set<String> _dirtyConfigs = {};
  bool _configRefreshScheduled = false;
  bool _probeRunning = false;
  int _probeDone = 0;
  int _probeTotal = 0;

  @override
  void initState() {
    super.initState();
    // A live source imported earlier may have no channels loaded yet
    // (only the first one is fetched eagerly at import time).
    _vodScrollCtrl.addListener(() {
      if (!_vodScrollCtrl.hasClients || _vodLoading || _vodLoadingMore || !_vodHasMore) return;
      final pos = _vodScrollCtrl.position;
      if (pos.pixels > pos.maxScrollExtent - 600) {
        final site = _currentVodSite(widget.ctrl);
        if (site != null) unawaited(_loadMoreVod(site));
      }
    });
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted) return;
      final sources = _liveSources(widget.ctrl);
      if (sources.isEmpty) return;
      final src = sources.first;
      if (src.channels.isEmpty && (src.url?.isNotEmpty ?? false)) {
        unawaited(_loadLiveSource(src.id));
      }
    });
  }

  @override
  void dispose() {
    _hudTimer?.cancel();
    _vodScrollCtrl.dispose();
    _focusNode.dispose();
    super.dispose();
  }

  Future<void> _loadLiveSource(String id) async {
    if (_loadingLiveId == id) return;
    setState(() => _loadingLiveId = id);
    try {
      await widget.ctrl.loadLiveSource(id);
    } finally {
      if (mounted && _loadingLiveId == id) {
        setState(() => _loadingLiveId = null);
      }
    }
  }

  void _selectLiveSource(int idx, LivePlaylistSource src) {
    setState(() {
      _selectedSourceIdx = idx;
      _selectedGroup = null;
    });
    if (src.channels.isEmpty && (src.url?.isNotEmpty ?? false)) {
      unawaited(_loadLiveSource(src.id));
    }
  }


  // ==================== Selected config ====================

  // Selected-config helpers are top-level ([tvBoxHasLegacy] etc.) so
  // the shell titlebar toggle resolves the same effective mode.
  bool _hasLegacy(AppController ctrl) => tvBoxHasLegacy(ctrl);

  String? _selectedConfigId(AppController ctrl) => tvBoxSelectedConfigId(ctrl);

  String _configName(AppController ctrl, String? configId) {
    if (configId == kTvboxLegacyConfigId) return '旧数据';
    final cfg = ctrl.tvboxConfigs.where((c) => c.id == configId).firstOrNull;
    if (cfg == null) return '';
    return cfg.name.isEmpty ? '未命名配置' : cfg.name;
  }

  void _selectConfig(String configId) {
    final ctrl = widget.ctrl;
    if (_selectedConfigId(ctrl) == configId) return;
    // Re-apply 点播/直播 auto-switch for this config.
    tvBoxModeController.resetToAuto();
    setState(() {
      _selectedSourceIdx = 0;
      _selectedGroup = null;
      // Keep the current 点播 site only when it also belongs to the
      // newly selected config; otherwise the pane reloads its first
      // supported site.
      final belongs = ctrl.maccmsSites.any(
        (s) => s.key == _vodSiteKey && s.belongsToConfig(configId),
      );
      if (!belongs) {
        _vodSiteKey = null;
        _vodLoadedKey = null;
        _vodItems = const [];
        _vodCategories = const [];
        _vodCatId = null;
        _vodError = null;
        _vodQuery = '';
        tvBoxSearchController.clearText();
      }
    });
    unawaited(ctrl.updateSettings(ctrl.settings.copyWith(tvboxConfigId: configId)));
    final sources = ctrl.liveSources.where((l) => l.belongsToConfig(configId)).toList();
    if (sources.isNotEmpty &&
        sources.first.channels.isEmpty &&
        (sources.first.url?.isNotEmpty ?? false)) {
      unawaited(_loadLiveSource(sources.first.id));
    }
  }

  /// Live lists of the selected config only.
  List<LivePlaylistSource> _liveSources(AppController ctrl) => tvBoxLiveSources(ctrl);

  /// Detects a config refresh / re-import (its importedAtMs moved)
  /// during build and schedules dropping the derived page content.
  /// Only the selected config's content is on screen; a refreshed
  /// background config is marked dirty and reset when selected.
  void _checkConfigRefresh(AppController ctrl) {
    for (final cfg in ctrl.tvboxConfigs) {
      final seen = _configStamps[cfg.id];
      _configStamps[cfg.id] = cfg.importedAtMs;
      if (seen != null && seen != cfg.importedAtMs) {
        _dirtyConfigs.add(cfg.id);
      }
    }
    final configId = _selectedConfigId(ctrl);
    if (configId == null ||
        !_dirtyConfigs.contains(configId) ||
        _configRefreshScheduled) {
      return;
    }
    _configRefreshScheduled = true;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _configRefreshScheduled = false;
      if (!mounted) return;
      _applyConfigRefresh();
    });
  }

  void _applyConfigRefresh() {
    final ctrl = widget.ctrl;
    final configId = _selectedConfigId(ctrl);
    if (configId != null) _dirtyConfigs.remove(configId);
    // Invalidate in-flight loads so a pre-refresh result cannot
    // write the old content back over the cleared page.
    _vodGen++;
    _probeGen++;
    setState(() {
      _vodLoadedKey = null;
      _vodItems = const [];
      _vodCategories = const [];
      _vodCatId = null;
      _vodQuery = '';
      _vodPage = 1;
      _vodHasMore = false;
      _vodLoading = false;
      _vodLoadingMore = false;
      _vodError = null;
      _vodHeroIdx = 0;
      _selectedGroup = null;
      _probeResults.clear();
      _probeRunning = false;
      // Selected site deleted by the refresh: fall back to the
      // config's first supported site on reload.
      if (_vodSiteKey != null &&
          !_vodSites(ctrl).any((site) => site.key == _vodSiteKey)) {
        _vodSiteKey = null;
      }
    });
    tvBoxSearchController.clearText();
    // Reload the current site right away in 点播 mode (even though
    // its key is unchanged); in 直播 mode the refreshed channels
    // already arrive with the snapshot, and the 点播 pane reloads
    // on entry because _vodLoadedKey was cleared.
    final site = _currentVodSite(ctrl);
    if (site != null && tvBoxEffectiveMode(ctrl) == 0) {
      unawaited(_loadVodHome(site));
    }
    final sources = _liveSources(ctrl);
    if (sources.isNotEmpty &&
        sources.first.channels.isEmpty &&
        (sources.first.url?.isNotEmpty ?? false)) {
      unawaited(_loadLiveSource(sources.first.id));
    }
  }

  // ==================== 点播 (VOD) ====================

  /// Visible 点播 sites of the selected config only.
  List<MacCmsSite> _vodSites(AppController ctrl) => tvBoxVodSites(ctrl);

  MacCmsSite? _currentVodSite(AppController ctrl) {
    final sites = _vodSites(ctrl);
    final key = _vodSiteKey ?? ctrl.settings.tvboxSiteKey;
    return sites.where((s) => s.key == key && s.supported).firstOrNull ??
        sites.where((s) => s.supported).firstOrNull;
  }

  void _setMode(int mode) {
    if (tvBoxModeController.manualMode == mode) return;
    // Shared with the titlebar toggle; the settings update inside
    // notifies the controller, rebuilding this screen with the pane.
    tvBoxSetMode(widget.ctrl, mode);
  }

  void _selectVodSite(MacCmsSite site) {
    if (!site.supported) {
      widget.ctrl.showToast(site.unsupportedReason ?? '该站点类型桌面端暂不支持');
      return;
    }
    setState(() {
      _vodSiteKey = site.key;
      _vodQuery = '';
      tvBoxSearchController.clearText();
    });
    unawaited(widget.ctrl.updateSettings(widget.ctrl.settings.copyWith(tvboxSiteKey: site.key)));
    unawaited(_loadVodHome(site));
  }

  void _resetVodScroll() {
    if (_vodScrollCtrl.hasClients) _vodScrollCtrl.jumpTo(0);
  }

  /// 焦点海报数据：复用当前已加载列表（站点推荐/当前分类）前 5 条
  /// 有封面者，不额外发请求；无封面数据时为空，海报模块不显示。
  List<MediaItem> _vodHeroPicks() {
    final seen = <String>{};
    final picks = <MediaItem>[];
    for (final item in _vodItems) {
      if (item.cover.isEmpty || !seen.add(item.id)) continue;
      picks.add(item);
      if (picks.length >= 5) break;
    }
    return picks;
  }

  String get _vodRelatedNote => _vodQuery.isNotEmpty
      ? '搜索结果'
      : _vodCategories.where((cat) => cat.id == _vodCatId).firstOrNull?.name ?? '';

  Future<void> _loadVodHome(MacCmsSite site) async {
    final ctrl = widget.ctrl;
    if (ctrl.core == null) return;
    final gen = ++_vodGen;
    _resetVodScroll();
    setState(() {
      _vodLoading = true;
      _vodError = null;
      _vodQuery = '';
      _vodPage = 1;
      _vodHasMore = false;
      _vodHeroIdx = 0;
    });
    try {
      final res = await ctrl.core!.invoke('plugin.home', {'pluginId': site.key})
          as Map<String, dynamic>;
      if (!mounted || gen != _vodGen) return;
      final cats = ((res['categories'] as List?) ?? const [])
          .map((e) => CategoryDef.fromJson(Map<String, dynamic>.from(e as Map)))
          .toList();
      final items = ((res['items'] as List?) ?? const [])
          .map((e) => MediaItem.fromJson(Map<String, dynamic>.from(e as Map)))
          .toList();
      setState(() {
        _vodCategories = cats;
        _vodItems = items;
        _vodCatId = cats.firstOrNull?.id;
        _vodLoadedKey = site.key;
        _vodHasMore = items.isNotEmpty && cats.isNotEmpty;
      });
      if (items.isEmpty && cats.isNotEmpty) {
        await _loadVodCategory(site, cats.first.id, gen: gen);
      }
    } catch (e) {
      if (!mounted || gen != _vodGen) return;
      setState(() {
        _vodError = e.toString();
        _vodItems = const [];
        _vodLoadedKey = site.key;
      });
    } finally {
      if (mounted && gen == _vodGen) setState(() => _vodLoading = false);
    }
  }

  Future<void> _loadVodCategory(MacCmsSite site, String catId, {int? gen}) async {
    final ctrl = widget.ctrl;
    if (ctrl.core == null) return;
    final g = gen ?? ++_vodGen;
    if (gen == null) _resetVodScroll();
    setState(() {
      _vodCatId = catId;
      _vodQuery = '';
      _vodPage = 1;
      _vodLoading = true;
      _vodError = null;
      _vodHeroIdx = 0;
    });
    try {
      final res = await ctrl.core!.invoke('plugin.category', {
        'pluginId': site.key,
        'categoryId': catId,
        'page': 1,
      }) as Map<String, dynamic>;
      if (!mounted || g != _vodGen) return;
      setState(() {
        _vodItems = ((res['items'] as List?) ?? const [])
            .map((e) => MediaItem.fromJson(Map<String, dynamic>.from(e as Map)))
            .toList();
        _vodHasMore = res['hasMore'] == true;
      });
    } catch (e) {
      if (!mounted || g != _vodGen) return;
      setState(() {
        _vodError = e.toString();
        _vodItems = const [];
      });
    } finally {
      if (mounted && g == _vodGen) setState(() => _vodLoading = false);
    }
  }

  Future<void> _searchVod(MacCmsSite site, String query) async {
    final ctrl = widget.ctrl;
    final q = query.trim();
    if (ctrl.core == null || q.isEmpty) return;
    if (!site.searchable) {
      ctrl.showToast('「${site.name}」不参与搜索');
      return;
    }
    final gen = ++_vodGen;
    _resetVodScroll();
    setState(() {
      _vodQuery = q;
      _vodPage = 1;
      _vodLoading = true;
      _vodError = null;
      _vodHeroIdx = 0;
    });
    try {
      final res = await ctrl.core!.invoke('plugin.search', {
        'pluginId': site.key,
        'keyword': q,
        'page': 1,
      }) as Map<String, dynamic>;
      if (!mounted || gen != _vodGen) return;
      setState(() {
        _vodItems = ((res['items'] as List?) ?? const [])
            .map((e) => MediaItem.fromJson(Map<String, dynamic>.from(e as Map)))
            .toList();
        _vodHasMore = res['hasMore'] == true;
      });
    } catch (e) {
      if (!mounted || gen != _vodGen) return;
      setState(() {
        _vodError = e.toString();
        _vodItems = const [];
      });
    } finally {
      if (mounted && gen == _vodGen) setState(() => _vodLoading = false);
    }
  }

  Future<void> _loadMoreVod(MacCmsSite site) async {
    final ctrl = widget.ctrl;
    if (ctrl.core == null || _vodLoadingMore || !_vodHasMore) return;
    final gen = _vodGen;
    final nextPage = _vodPage + 1;
    setState(() => _vodLoadingMore = true);
    try {
      final res = _vodQuery.isNotEmpty
          ? await ctrl.core!.invoke('plugin.search', {
              'pluginId': site.key,
              'keyword': _vodQuery,
              'page': nextPage,
            }) as Map<String, dynamic>
          : await ctrl.core!.invoke('plugin.category', {
              'pluginId': site.key,
              'categoryId': _vodCatId ?? '__latest__',
              'page': nextPage,
            }) as Map<String, dynamic>;
      if (!mounted || gen != _vodGen) return;
      final added = ((res['items'] as List?) ?? const [])
          .map((e) => MediaItem.fromJson(Map<String, dynamic>.from(e as Map)))
          .toList();
      final seen = _vodItems.map((e) => e.id).toSet();
      final fresh = added.where((e) => !seen.contains(e.id)).toList();
      setState(() {
        _vodItems = [..._vodItems, ...fresh];
        _vodPage = nextPage;
        _vodHasMore = res['hasMore'] == true && fresh.isNotEmpty;
      });
    } catch (e) {
      if (mounted) ctrl.showToast('加载更多失败：$e');
    } finally {
      if (mounted) setState(() => _vodLoadingMore = false);
    }
  }

  Future<void> _openAddLiveDialog() async {
    final imported = await showDialog<bool>(
      context: context,
      builder: (_) => AddLiveSourceDialog(ctrl: widget.ctrl),
    );
    if (imported != true || !mounted) return;
    // The imported config is already the selected one; reset the
    // per-config selections and load its first live list right away
    // so a successful import is immediately visible.
    tvBoxModeController.resetToAuto();
    setState(() {
      _selectedSourceIdx = 0;
      _selectedGroup = null;
      _vodSiteKey = null;
      _vodLoadedKey = null;
      _vodItems = const [];
      _vodCategories = const [];
      _vodError = null;
    });
    final sources = _liveSources(widget.ctrl);
    if (sources.isNotEmpty) {
      _selectLiveSource(0, sources.first);
    }
  }

  void _flashHud() {
    if (!_immersiveHudVisible) {
      setState(() => _immersiveHudVisible = true);
    }
    _hudTimer?.cancel();
    _hudTimer = Timer(const Duration(seconds: 3), () {
      if (mounted && widget.ctrl.tvImmersive && !_immersiveChannelDrawer) {
        setState(() => _immersiveHudVisible = false);
      }
    });
  }

  void _enterImmersive() {
    widget.ctrl.setTvImmersive(true);
    _focusNode.requestFocus();
    _flashHud();
  }

  void _exitImmersive() {
    _hudTimer?.cancel();
    setState(() {
      _immersiveChannelDrawer = false;
      _immersiveHudVisible = true;
    });
    widget.ctrl.setTvImmersive(false);
  }

  void _zapChannel(List<TvChannel> channels, int delta) {
    if (channels.isEmpty) return;
    final curIdx = _playingChannel == null
        ? -1
        : channels.indexWhere((ch) => ch.url == _playingChannel!.url);
    final nextIdx = curIdx < 0
        ? 0
        : (curIdx + delta + channels.length) % channels.length;
    final target = channels[nextIdx];
    setState(() => _playingChannel = target);
    widget.ctrl.playLiveChannel(target);
    _flashHud();
  }

  KeyEventResult _handleKey(FocusNode node, KeyEvent event, List<TvChannel> filtered) {
    if (event is! KeyDownEvent) return KeyEventResult.ignored;
    final key = event.logicalKey;
    if (key == LogicalKeyboardKey.keyF) {
      if (widget.ctrl.tvImmersive) {
        _exitImmersive();
      } else if (_playingChannel != null) {
        _enterImmersive();
      }
      return KeyEventResult.handled;
    } else if (key == LogicalKeyboardKey.escape && widget.ctrl.tvImmersive) {
      if (_immersiveChannelDrawer) {
        setState(() => _immersiveChannelDrawer = false);
      } else {
        _exitImmersive();
      }
      return KeyEventResult.handled;
    } else if (key == LogicalKeyboardKey.keyC && widget.ctrl.tvImmersive) {
      setState(() => _immersiveChannelDrawer = !_immersiveChannelDrawer);
      _flashHud();
      return KeyEventResult.handled;
    } else if (key == LogicalKeyboardKey.arrowUp && widget.ctrl.tvImmersive) {
      _zapChannel(filtered, -1);
      return KeyEventResult.handled;
    } else if (key == LogicalKeyboardKey.arrowDown && widget.ctrl.tvImmersive) {
      _zapChannel(filtered, 1);
      return KeyEventResult.handled;
    } else if (key == LogicalKeyboardKey.space && _playingChannel != null) {
      widget.ctrl.videoPlayer.playOrPause();
      _flashHud();
      return KeyEventResult.handled;
    } else if (key == LogicalKeyboardKey.keyM && _playingChannel != null) {
      widget.ctrl.toggleVideoMute();
      _flashHud();
      return KeyEventResult.handled;
    } else if ((key == LogicalKeyboardKey.equal || key == LogicalKeyboardKey.numpadAdd) &&
        _playingChannel != null) {
      widget.ctrl.stepVideoVolume(0.05);
      _flashHud();
      return KeyEventResult.handled;
    } else if ((key == LogicalKeyboardKey.minus || key == LogicalKeyboardKey.numpadSubtract) &&
        _playingChannel != null) {
      widget.ctrl.stepVideoVolume(-0.05);
      _flashHud();
      return KeyEventResult.handled;
    }
    return KeyEventResult.ignored;
  }

  IconData _volumeIcon(double vol, bool muted) {
    if (muted || vol <= 0.001) return Icons.volume_off_rounded;
    if (vol < 0.5) return Icons.volume_down_rounded;
    return Icons.volume_up_rounded;
  }

  /// One imported-config card in the strip: tap selects the config
  /// (only its content shows below), refresh/delete act on it alone.
  Widget _buildConfigCard(
    IdjColors c,
    AppController ctrl, {
    required String id,
    required String name,
    required String summary,
    required bool selected,
    required VoidCallback? onRefresh,
  }) {
    final legacy = id == kTvboxLegacyConfigId;
    return YMControlSurface(
      radius: 14,
      height: 50,
      focused: selected,
      padding: const EdgeInsets.symmetric(horizontal: 12),
      tooltip: selected ? '当前配置' : '切换到该配置',
      onTap: () => _selectConfig(id),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Icon(
            legacy ? Icons.history_rounded : Icons.description_outlined,
            size: 18,
            color: selected ? c.accent : c.secondary,
          ),
          const SizedBox(width: 8),
          Column(
            mainAxisAlignment: MainAxisAlignment.center,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  Text(
                    name,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(
                      color: selected ? c.accent : c.text,
                      fontSize: 12.5,
                      fontWeight: selected ? FontWeight.w800 : FontWeight.w700,
                    ),
                  ),
                  if (selected) ...[
                    const SizedBox(width: 4),
                    Icon(Icons.check_circle_rounded, size: 13, color: c.accent),
                  ],
                ],
              ),
              Text(
                summary,
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: TextStyle(color: c.tertiary, fontSize: 11),
              ),
            ],
          ),
          if (onRefresh != null) ...[
            const SizedBox(width: 8),
            GestureDetector(
              onTap: onRefresh,
              child: Tooltip(
                message: '刷新该订阅配置',
                child: Icon(Icons.refresh_rounded, size: 15, color: c.secondary),
              ),
            ),
          ],
          const SizedBox(width: 6),
          GestureDetector(
            onTap: () => ctrl.removeTvboxConfig(id),
            child: Tooltip(
              message: legacy ? '清除旧数据（未归属的站点/直播源）' : '删除该配置及其站点/直播源',
              child: Icon(Icons.close_rounded, size: 15, color: c.tertiary),
            ),
          ),
        ],
      ),
    );
  }

  /// Menu-button site picker: lists the selected config's 点播 sites
  /// (grouped by kind) and live lists; picking one switches to its
  /// content. The category row above the list carries a show/hide
  /// checkbox per kind present in this config (persisted, default all
  /// shown), and the 测速 button probes every currently displayed
  /// entry's domain via the Rust core (5s timeout, 8 at a time) —
  /// picking a site stays possible while a probe run is in flight.
  Future<void> _openSitePicker(IdjColors c, AppController ctrl) async {
    var query = '';
    var dialogOpen = true;
    final hidden = {...ctrl.settings.tvboxHiddenKinds};
    final searchCtrl = TextEditingController();

    await showDialog<void>(
      context: context,
      builder: (dialogContext) {
        return ListenableBuilder(
          listenable: ctrl,
          builder: (dialogContext, _) {
            return StatefulBuilder(
              builder: (dialogContext, setDialogState) {
                void refresh() {
                  if (dialogOpen) setDialogState(() {});
                }

                // Recomputed on every rebuild (the dialog listens to the
                // controller below) so switching / refreshing / deleting
                // an imported config inside the menu updates the site
                // list in place.
                final sites = _vodSites(ctrl);
                final liveSources = _liveSources(ctrl);
                final configId = _selectedConfigId(ctrl);
                final currentSiteKey = _currentVodSite(ctrl)?.key;
                final currentLiveIdx = liveSources.isEmpty
                    ? -1
                    : _selectedSourceIdx.clamp(0, liveSources.length - 1);
                // Categories actually present in this config, with counts.
                final kindCounts = <String, int>{};
                for (final s in sites) {
                  kindCounts.update(_pickerKindOf(s), (v) => v + 1, ifAbsent: () => 1);
                }
                if (liveSources.isNotEmpty) kindCounts['live'] = liveSources.length;
                final categories = [
                  for (final (kind, label) in _kPickerKinds)
                    if ((kindCounts[kind] ?? 0) > 0) (kind, label, kindCounts[kind]!),
                ];

                void toggleKind(String kind) {
                  setDialogState(() {
                    if (hidden.contains(kind)) {
                      hidden.remove(kind);
                    } else {
                      hidden.add(kind);
                    }
                  });
                  final ordered = [
                    for (final (k, _) in _kPickerKinds)
                      if (hidden.contains(k)) k,
                  ];
                  unawaited(
                    ctrl.updateSettings(
                      ctrl.settings.copyWith(tvboxHiddenKinds: ordered),
                    ),
                  );
                }

                final q = query.trim().toLowerCase();
                final shownSites = sites
                    .where(
                      (s) =>
                          !hidden.contains(_pickerKindOf(s)) &&
                          (q.isEmpty || s.name.toLowerCase().contains(q)),
                    )
                    .toList();
                final shownLives = <(int, LivePlaylistSource)>[
                  for (int i = 0; i < liveSources.length; i++)
                    if (!hidden.contains('live') &&
                        (q.isEmpty || liveSources[i].name.toLowerCase().contains(q)))
                      (i, liveSources[i]),
                ];
                final grouped = <String, List<MacCmsSite>>{};
                for (final s in shownSites) {
                  grouped.putIfAbsent(_pickerKindOf(s), () => []).add(s);
                }
                final hiddenPresent = categories.where((e) => hidden.contains(e.$1)).length;
                final hiddenSites = tvBoxHiddenSiteCount(ctrl);
                final probeTargets = <(String, Map<String, dynamic>)>[
                  for (final s in shownSites) (s.key, {'key': s.key}),
                  for (final (_, src) in shownLives) ('live:${src.id}', {'liveId': src.id}),
                ];

                return Dialog(
                  backgroundColor: Colors.transparent,
                  child: YMDockSurface(
                    radius: 24,
                    padding: const EdgeInsets.all(24),
                    child: SizedBox(
                      width: 560,
                      child: Column(
                        mainAxisSize: MainAxisSize.min,
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Row(
                            children: [
                              Container(
                                width: 36,
                                height: 36,
                                decoration: BoxDecoration(
                                  color: c.accentSoft,
                                  borderRadius: BorderRadius.circular(11),
                                ),
                                child: Icon(Icons.menu_rounded, color: c.accent, size: 20),
                              ),
                              const SizedBox(width: 12),
                              Expanded(
                                child: Column(
                                  crossAxisAlignment: CrossAxisAlignment.start,
                                  children: [
                                    Text(
                                      '选择要观看的网站',
                                      style: TextStyle(
                                        color: c.text,
                                        fontSize: 17,
                                        fontWeight: FontWeight.w800,
                                      ),
                                    ),
                                    Text(
                                      configId == null
                                          ? '尚未导入配置'
                                          : '当前配置「${_configName(ctrl, configId)}」· ${sites.length} 个站点 · ${liveSources.length} 个直播列表${hiddenPresent > 0 ? ' · 已隐藏 $hiddenPresent 类' : ''}',
                                      maxLines: 1,
                                      overflow: TextOverflow.ellipsis,
                                      style: TextStyle(color: c.secondary, fontSize: 11.5),
                                    ),
                                  ],
                                ),
                              ),
                              IconButton(
                                visualDensity: VisualDensity.compact,
                                onPressed: () => Navigator.of(dialogContext).pop(),
                                icon: Icon(Icons.close_rounded, color: c.secondary, size: 20),
                              ),
                            ],
                          ),
                          const SizedBox(height: 14),
                          // 已导入配置移到菜单内、搜索框上方：点卡片
                          // 切换配置（只显示该配置内容），刷新/删除
                          // 仍在卡片上；切换后下方站点列表即时更新。
                          Text(
                            '已导入配置（点击切换，只显示该配置的内容）',
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: TextStyle(
                              color: c.secondary,
                              fontSize: 12,
                              fontWeight: FontWeight.w800,
                            ),
                          ),
                          const SizedBox(height: 6),
                          if (ctrl.tvboxConfigs.isEmpty && !_hasLegacy(ctrl))
                            Text(
                              '尚未导入配置，请用页面上的导入入口添加',
                              style: TextStyle(color: c.tertiary, fontSize: 12),
                            )
                          else
                            HorizontalWheelScrollView(
                              height: 52,
                              child: Row(
                                children: [
                                  for (final cfg in ctrl.tvboxConfigs)
                                    Padding(
                                      padding: const EdgeInsets.only(right: 8),
                                      child: _buildConfigCard(
                                        c,
                                        ctrl,
                                        id: cfg.id,
                                        name: cfg.name.isEmpty ? '未命名配置' : cfg.name,
                                        summary: cfg.summary,
                                        selected: configId == cfg.id,
                                        onRefresh: cfg.hasUrl
                                            ? () => ctrl.refreshTvboxConfig(cfg.id)
                                            : null,
                                      ),
                                    ),
                                  if (_hasLegacy(ctrl))
                                    Padding(
                                      padding: const EdgeInsets.only(right: 8),
                                      child: _buildConfigCard(
                                        c,
                                        ctrl,
                                        id: kTvboxLegacyConfigId,
                                        name: '旧数据（未归属）',
                                        summary:
                                            '${ctrl.maccmsSites.where((s) => s.belongsToConfig(kTvboxLegacyConfigId)).length} 个站点 · ${ctrl.liveSources.where((l) => l.belongsToConfig(kTvboxLegacyConfigId)).length} 个直播源 · 刷新各配置可自动归属',
                                        selected: configId == kTvboxLegacyConfigId,
                                        onRefresh: null,
                                      ),
                                    ),
                                ],
                              ),
                            ),
                          const SizedBox(height: 12),
                          Row(
                            children: [
                              Expanded(
                                child: YMTextField(
                                  controller: searchCtrl,
                                  placeholder: '搜索网站 / 直播列表…',
                                  leadingIcon: Icons.search_rounded,
                                  onChanged: (v) => setDialogState(() => query = v),
                                ),
                              ),
                              const SizedBox(width: 10),
                              _probeButton(
                                c,
                                enabled: _probeRunning || probeTargets.isNotEmpty,
                                onTap: () {
                                  if (_probeRunning) {
                                    _stopSiteProbe(refresh);
                                  } else {
                                    unawaited(_runSiteProbe(probeTargets, refresh));
                                  }
                              },
                            ),
                          ],
                        ),
                        if (hiddenSites > 0) ...[
                          const SizedBox(height: 10),
                          Text(
                            '另有 $hiddenSites 个站点按隐藏规则未显示',
                            style: TextStyle(color: c.secondary, fontSize: 12),
                          ),
                        ],
                        if (categories.isNotEmpty) ...[
                          const SizedBox(height: 12),
                          Wrap(
                            spacing: 8,
                            runSpacing: 8,
                            children: [
                              for (final (kind, label, count) in categories)
                                _kindChip(
                                  c,
                                  label: label,
                                  count: count,
                                  shown: !hidden.contains(kind),
                                  onTap: () => toggleKind(kind),
                                ),
                            ],
                          ),
                        ],
                        const SizedBox(height: 10),
                        if (shownSites.isEmpty && shownLives.isEmpty)
                          Padding(
                            padding: const EdgeInsets.symmetric(vertical: 28),
                            child: Center(
                              child: Text(
                                sites.isEmpty && liveSources.isEmpty
                                    ? '当前配置暂无可选择的网站，请先导入 TVBox 配置'
                                    : q.isEmpty
                                        ? '已隐藏全部类型，勾选上方分类即可显示'
                                        : '没有匹配「$query」的网站${hiddenPresent > 0 ? '（部分类型已隐藏）' : ''}',
                                style: TextStyle(color: c.secondary, fontSize: 13),
                              ),
                            ),
                          )
                        else
                          ConstrainedBox(
                            constraints: const BoxConstraints(maxHeight: 420),
                            child: ListView(
                              shrinkWrap: true,
                              children: [
                                for (final (kind, label) in _kPickerKinds)
                                  if (kind != 'live' && (grouped[kind]?.isNotEmpty ?? false)) ...[
                                    Padding(
                                      padding: const EdgeInsets.only(top: 6, bottom: 6),
                                      child: Text(
                                        '$label · ${grouped[kind]!.length}',
                                        style: TextStyle(
                                          color: c.secondary,
                                          fontSize: 12,
                                          fontWeight: FontWeight.w800,
                                        ),
                                      ),
                                    ),
                                    for (final site in grouped[kind]!)
                                      ListTile(
                                        dense: true,
                                        contentPadding: const EdgeInsets.symmetric(horizontal: 8),
                                        leading: Icon(
                                          site.key == currentSiteKey
                                              ? Icons.check_circle_rounded
                                              : Icons.language_rounded,
                                          size: 17,
                                          color: site.key == currentSiteKey
                                              ? c.accent
                                              : site.supported
                                                  ? c.secondary
                                                  : c.tertiary,
                                        ),
                                        title: Row(
                                          children: [
                                            Flexible(
                                              child: Text(
                                                site.name,
                                                maxLines: 1,
                                                overflow: TextOverflow.ellipsis,
                                                style: TextStyle(
                                                  color: !site.supported
                                                      ? c.tertiary
                                                      : site.key == currentSiteKey
                                                          ? c.accent
                                                          : c.text,
                                                  fontSize: 13.5,
                                                  fontWeight: site.key == currentSiteKey
                                                      ? FontWeight.w800
                                                      : FontWeight.w500,
                                                ),
                                              ),
                                            ),
                                            _probeLabel(c, site.key),
                                          ],
                                        ),
                                        trailing: Container(
                                          padding: const EdgeInsets.symmetric(
                                            horizontal: 5,
                                            vertical: 1,
                                          ),
                                          decoration: BoxDecoration(
                                            color: (site.supported ? c.accent : c.danger)
                                                .withValues(alpha: 0.14),
                                            borderRadius: BorderRadius.circular(4),
                                          ),
                                          child: Text(
                                            site.kindBadge,
                                            style: TextStyle(
                                              color: site.supported ? c.accent : c.danger,
                                              fontSize: 10,
                                              fontWeight: FontWeight.w800,
                                            ),
                                          ),
                                        ),
                                        onTap: () {
                                          if (!site.supported) {
                                            ctrl.showToast(
                                              site.unsupportedReason ?? '该站点类型桌面端暂不支持',
                                            );
                                            return;
                                          }
                                          Navigator.of(dialogContext).pop();
                                          _setMode(0);
                                          _selectVodSite(site);
                                        },
                                      ),
                                  ],
                                if (shownLives.isNotEmpty) ...[
                                  Padding(
                                    padding: const EdgeInsets.only(top: 10, bottom: 6),
                                    child: Text(
                                      '直播 · ${shownLives.length}',
                                      style: TextStyle(
                                        color: c.secondary,
                                        fontSize: 12,
                                        fontWeight: FontWeight.w800,
                                      ),
                                    ),
                                  ),
                                  for (final (idx, src) in shownLives)
                                    ListTile(
                                      dense: true,
                                      contentPadding: const EdgeInsets.symmetric(horizontal: 8),
                                      leading: Icon(
                                        idx == currentLiveIdx
                                            ? Icons.check_circle_rounded
                                            : Icons.live_tv_rounded,
                                        size: 17,
                                        color: idx == currentLiveIdx ? c.accent : c.secondary,
                                      ),
                                      title: Row(
                                        children: [
                                          Flexible(
                                            child: Text(
                                              src.channels.isNotEmpty
                                                  ? '${src.name} (${src.channels.length})'
                                                  : src.name,
                                              maxLines: 1,
                                              overflow: TextOverflow.ellipsis,
                                              style: TextStyle(
                                                color: idx == currentLiveIdx ? c.accent : c.text,
                                                fontSize: 13.5,
                                                fontWeight: idx == currentLiveIdx
                                                    ? FontWeight.w800
                                                    : FontWeight.w500,
                                              ),
                                            ),
                                          ),
                                          _probeLabel(c, 'live:${src.id}'),
                                        ],
                                      ),
                                      trailing: Container(
                                        padding: const EdgeInsets.symmetric(
                                          horizontal: 5,
                                          vertical: 1,
                                        ),
                                        decoration: BoxDecoration(
                                          color: c.accent.withValues(alpha: 0.14),
                                          borderRadius: BorderRadius.circular(4),
                                        ),
                                        child: Text(
                                          '直播',
                                          style: TextStyle(
                                            color: c.accent,
                                            fontSize: 10,
                                            fontWeight: FontWeight.w800,
                                          ),
                                        ),
                                      ),
                                      onTap: () {
                                        Navigator.of(dialogContext).pop();
                                        _setMode(1);
                                        _selectLiveSource(idx, src);
                                      },
                                    ),
                                ],
                              ],
                            ),
                          ),
                      ],
                    ),
                  ),
                ),
              );
              },
            );
          },
        );
      },
    );
    dialogOpen = false;
    searchCtrl.dispose();
  }

  /// Category chip with a show/hide checkbox: checked shows that kind
  /// in the picker list, unchecked hides it (persisted by the caller).
  Widget _kindChip(
    IdjColors c, {
    required String label,
    required int count,
    required bool shown,
    required VoidCallback onTap,
  }) {
    return Tooltip(
      message: shown ? '取消勾选后隐藏 $label 类网站' : '勾选后显示 $label 类网站',
      child: MouseRegion(
        cursor: SystemMouseCursors.click,
        child: GestureDetector(
          onTap: onTap,
          child: Container(
            padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
            decoration: BoxDecoration(
              color: shown ? c.accentSoft : c.controlBg,
              borderRadius: BorderRadius.circular(999),
              border: Border.all(color: shown ? c.accentLine : c.hairline),
            ),
            child: Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                Container(
                  width: 16,
                  height: 16,
                  decoration: BoxDecoration(
                    color: shown ? c.accent : Colors.transparent,
                    borderRadius: BorderRadius.circular(4.5),
                    border: Border.all(color: shown ? c.accent : c.tertiary, width: 1.4),
                  ),
                  child: shown
                      ? Icon(Icons.check_rounded, size: 12, color: c.onAccent)
                      : null,
                ),
                const SizedBox(width: 7),
                Text(
                  label,
                  style: TextStyle(
                    color: shown ? c.text : c.tertiary,
                    fontSize: 12.5,
                    fontWeight: FontWeight.w700,
                  ),
                ),
                const SizedBox(width: 5),
                Text(
                  '$count',
                  style: TextStyle(color: c.tertiary, fontSize: 11, fontWeight: FontWeight.w600),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }

  /// 测速 button: idle / running (done/total, tap to stop) / re-run.
  Widget _probeButton(IdjColors c, {required bool enabled, required VoidCallback onTap}) {
    final label = _probeRunning
        ? '测速中 $_probeDone/$_probeTotal · 停止'
        : _probeResults.isEmpty
            ? '测速'
            : '重新测速';
    return Tooltip(
      message: '对当前显示的网站测速（域名连通性，单个 5 秒超时）',
      child: MouseRegion(
        cursor: enabled ? SystemMouseCursors.click : SystemMouseCursors.basic,
        child: GestureDetector(
          onTap: enabled ? onTap : null,
          child: Opacity(
            opacity: enabled ? 1 : 0.45,
            child: Container(
              padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
              decoration: BoxDecoration(
                color: _probeRunning ? c.accent : c.accentSoft,
                borderRadius: BorderRadius.circular(999),
                border: Border.all(color: c.accentLine),
              ),
              child: Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  if (_probeRunning)
                    SizedBox(
                      width: 14,
                      height: 14,
                      child: CircularProgressIndicator(strokeWidth: 2, color: c.onAccent),
                    )
                  else
                    Icon(Icons.speed_rounded, size: 16, color: c.accent),
                  const SizedBox(width: 6),
                  Text(
                    label,
                    style: TextStyle(
                      color: _probeRunning ? c.onAccent : c.accent,
                      fontSize: 13,
                      fontWeight: FontWeight.w800,
                    ),
                  ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }

  /// Probe result shown right after a site/live name: `123ms`, or
  /// 失败 / 超时 / — (no measurable address); a spinner while pending.
  Widget _probeLabel(IdjColors c, String id) {
    final r = _probeResults[id];
    if (r == null) return const SizedBox.shrink();
    final Widget child = switch (r.status) {
      'pending' => SizedBox(
          width: 11,
          height: 11,
          child: CircularProgressIndicator(strokeWidth: 1.8, color: c.accent),
        ),
      'ok' => Text(
          '${r.ms ?? 0}ms',
          style: TextStyle(
            color: (r.ms ?? 0) < 300
                ? c.ok
                : (r.ms ?? 0) < 1000
                    ? c.accentWarm
                    : c.danger,
            fontSize: 11.5,
            fontWeight: FontWeight.w800,
          ),
        ),
      'timeout' => Text(
          '超时',
          style: TextStyle(color: c.danger, fontSize: 11.5, fontWeight: FontWeight.w700),
        ),
      'none' => Text(
          '—',
          style: TextStyle(color: c.tertiary, fontSize: 11.5, fontWeight: FontWeight.w700),
        ),
      _ => Text(
          '失败',
          style: TextStyle(color: c.danger, fontSize: 11.5, fontWeight: FontWeight.w700),
        ),
    };
    return Padding(padding: const EdgeInsets.only(left: 8), child: child);
  }

  /// Probes every target (site key / live id) through the Rust core
  /// with at most 8 in flight; each probe times out at 5s in Rust
  /// (8s guard here). Results land in [_probeResults] progressively
  /// and [refresh] repaints the picker; selecting a site meanwhile
  /// just closes the dialog and the run keeps filling the map.
  Future<void> _runSiteProbe(
    List<(String, Map<String, dynamic>)> targets,
    void Function() refresh,
  ) async {
    final core = widget.ctrl.core;
    if (core == null) {
      widget.ctrl.showToast('核心未就绪，无法测速');
      return;
    }
    final gen = ++_probeGen;
    _probeRunning = true;
    _probeDone = 0;
    _probeTotal = targets.length;
    for (final (id, _) in targets) {
      _probeResults[id] = const _SiteProbe('pending');
    }
    refresh();
    var next = 0;
    Future<void> worker() async {
      while (gen == _probeGen) {
        final i = next++;
        if (i >= targets.length) return;
        final (id, params) = targets[i];
        _SiteProbe result;
        try {
          final res = await core
              .invoke('tvbox.probe_site', params)
              .timeout(const Duration(seconds: 8));
          final map = res is Map ? res : const <String, dynamic>{};
          result = _SiteProbe(
            (map['status'] ?? 'fail').toString(),
            (map['latencyMs'] as num?)?.toInt(),
          );
        } on TimeoutException {
          result = const _SiteProbe('timeout');
        } catch (_) {
          result = const _SiteProbe('fail');
        }
        if (gen != _probeGen) return;
        _probeResults[id] = result;
        _probeDone++;
        refresh();
      }
    }

    final workers = targets.length < 8 ? targets.length : 8;
    await Future.wait([for (var i = 0; i < workers; i++) worker()]);
    if (gen == _probeGen) {
      _probeRunning = false;
      refresh();
    }
  }

  /// Stops the current probe run: in-flight results are discarded
  /// (generation check) and pending spinners are cleared.
  void _stopSiteProbe(void Function() refresh) {
    _probeGen++;
    _probeRunning = false;
    _probeResults.removeWhere((_, r) => r.status == 'pending');
    refresh();
  }

  /// 点播网站条：与 ☰ 菜单图标同一行（页面顶部），左缘对齐顶栏
  /// logo 左缘（外层 Padding 给 logoLeft），横滑选站。横滑箭头为
  /// 覆盖层、不占布局，初始位置第一个站点即贴对齐线。
  Widget _buildVodSiteStrip(IdjColors c, AppController ctrl, List<MacCmsSite> sites) {
    final site = _currentVodSite(ctrl);
    return HorizontalWheelScrollView(
      height: 34,
      child: Row(
        children: [
          for (final s in sites)
            Padding(
              padding: const EdgeInsets.only(right: 8),
              child: YMControlSurface(
                radius: 999,
                height: 32,
                focused: site?.key == s.key,
                padding: const EdgeInsets.symmetric(horizontal: 12),
                onTap: () => _selectVodSite(s),
                child: Row(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Text(
                      s.name,
                      style: TextStyle(
                        color: !s.supported
                            ? c.tertiary
                            : site?.key == s.key
                                ? c.accent
                                : c.text,
                        fontSize: 12.5,
                        fontWeight: site?.key == s.key ? FontWeight.w700 : FontWeight.w500,
                      ),
                    ),
                    const SizedBox(width: 6),
                    Container(
                      padding: const EdgeInsets.symmetric(horizontal: 5, vertical: 1),
                      decoration: BoxDecoration(
                        color: (s.supported ? c.accent : c.danger).withValues(alpha: 0.14),
                        borderRadius: BorderRadius.circular(4),
                      ),
                      child: Text(
                        s.kindBadge,
                        style: TextStyle(
                          color: s.supported ? c.accent : c.danger,
                          fontSize: 10,
                          fontWeight: FontWeight.w800,
                        ),
                      ),
                    ),
                  ],
                ),
              ),
            ),
        ],
      ),
    );
  }

  Widget _buildVodPane(IdjColors c, AppController ctrl, List<MacCmsSite> sites, IdjLayoutMetrics metrics) {
    if (sites.isEmpty) {
      final configId = _selectedConfigId(ctrl);
      final hasAdultHidden =
          configId != null &&
          ctrl.maccmsSites.any(
            (s) => s.belongsToConfig(configId) && s.adult && !s.hide,
          ) &&
          !ctrl.settings.showAdult;
      return Padding(
        padding: EdgeInsets.only(left: metrics.contentLeft, right: metrics.contentRight, bottom: 24),
        child: Center(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              Text(
                hasAdultHidden
                  ? '当前配置的点播站点均为成人站点，已按成人内容开关隐藏'
                  : configId == null
                      ? '暂无点播站点，点击下方按钮导入 TVBox 配置，或直接拖入 .json 文件'
                      : '当前配置「${_configName(ctrl, configId)}」没有点播站点，可打开菜单切换其他配置，或再导入带 sites 的 TVBox 配置',
                style: TextStyle(color: c.secondary, fontSize: 14),
                textAlign: TextAlign.center,
              ),
              const SizedBox(height: 14),
              YMAsyncButton(
                label: '导入直播源 / TVBox',
                icon: Icons.add_rounded,
                filled: true,
                height: 38,
                onPressed: _openAddLiveDialog,
              ),
            ],
          ),
        ),
      );
    }

    final site = _currentVodSite(ctrl);
    if (site != null && _vodLoadedKey != site.key && !_vodLoading) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted && _vodLoadedKey != site.key && !_vodLoading) {
          unawaited(_loadVodHome(site));
        }
      });
    }

    if (site == null) {
      return Padding(
        padding: EdgeInsets.only(left: metrics.contentLeft, right: metrics.contentRight, bottom: 24),
        child: Center(
          child: Text(
            '当前配置没有桌面端可用的点播站点；\nCMS / T4 / JAR / Python / JS 站点可在桌面端直接浏览播放',
            textAlign: TextAlign.center,
            style: TextStyle(color: c.secondary, fontSize: 13.5, height: 1.6),
          ),
        ),
      );
    }

    // 网站条下方、分类/海报墙上方加首页同款焦点推荐海报模块
    // （共享 HeroPosterModule，样式尺寸交互与首页一致），数据取
    // 当前列表前 5 条有封面者，不额外发请求；搜索结果态不显示，
    // 无封面数据不显示。整页滚动，海报随页面滚走（同首页）。
    final heroPicks = _vodQuery.isEmpty ? _vodHeroPicks() : const <MediaItem>[];
    final showCats = _vodQuery.isEmpty && _vodCategories.isNotEmpty;
    return LayoutBuilder(
      builder: (_, box) {
        final contentW = box.maxWidth - metrics.contentLeft - metrics.contentRight;
        return CustomScrollView(
          controller: _vodScrollCtrl,
          slivers: [
            if (heroPicks.isNotEmpty)
              SliverToBoxAdapter(
                child: HeroPosterModule(
                  picks: heroPicks,
                  activeIdx: _vodHeroIdx,
                  viewportWidth: box.maxWidth,
                  leftInset: metrics.contentLeft,
                  sourceName: site.name,
                  onSelect: (i) => setState(() => _vodHeroIdx = i),
                  onPlay: ctrl.openMedia,
                  onOpenDetail: (item) => ctrl.openDetail(
                    item,
                    relatedItems: _vodItems,
                    relatedNote: _vodRelatedNote,
                  ),
                  isFavorited: (item) => ctrl.isFavorited(item.sid),
                  onToggleFavorite: ctrl.toggleFavoriteItem,
                ),
              ),
            if (showCats)
              SliverToBoxAdapter(
                child: Padding(
                  padding: EdgeInsets.fromLTRB(
                    metrics.contentLeft,
                    heroPicks.isNotEmpty ? 14 : 4,
                    metrics.contentRight,
                    12,
                  ),
                  child: HorizontalWheelScrollView(
                    height: 32,
                    child: Row(
                      children: [
                        for (final cat in _vodCategories)
                          Padding(
                            padding: const EdgeInsets.only(right: 6),
                            child: YMControlSurface(
                              radius: 999,
                              focused: cat.id == _vodCatId,
                              padding: const EdgeInsets.symmetric(horizontal: 11, vertical: 5),
                              onTap: () => _loadVodCategory(site, cat.id),
                              child: Text(
                                cat.name,
                                style: TextStyle(
                                  color: cat.id == _vodCatId ? c.accent : c.secondary,
                                  fontSize: 12,
                                ),
                              ),
                            ),
                          ),
                      ],
                    ),
                  ),
                ),
              ),
            ..._buildVodGridSlivers(
              c,
              ctrl,
              site,
              metrics,
              contentW,
              showCats ? 0 : (heroPicks.isNotEmpty ? 14 : 4),
            ),
          ],
        );
      },
    );
  }

  List<Widget> _buildVodGridSlivers(
    IdjColors c,
    AppController ctrl,
    MacCmsSite site,
    IdjLayoutMetrics metrics,
    double contentW,
    double topPadding,
  ) {
    if (_vodLoading && _vodItems.isEmpty) {
      return [
        SliverFillRemaining(
          hasScrollBody: false,
          child: Padding(
            padding: EdgeInsets.only(left: metrics.contentLeft, right: metrics.contentRight, bottom: 24),
            child: Center(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            const SizedBox(width: 22, height: 22, child: CircularProgressIndicator(strokeWidth: 2)),
            const SizedBox(height: 10),
            Text('正在加载「${site.name}」…', style: TextStyle(color: c.secondary, fontSize: 12.5)),
            if (site.kind == 'jar') ...[
              const SizedBox(height: 6),
              Text(
                '首次打开 JAR 站点需下载并转换，稍等片刻',
                style: TextStyle(color: c.tertiary, fontSize: 12),
              ),
            ],
          ],
        ),
            ),
          ),
        ),
      ];
    }
    if (_vodError != null && _vodItems.isEmpty) {
      return [
        SliverFillRemaining(
          hasScrollBody: false,
          child: Padding(
            padding: EdgeInsets.only(left: metrics.contentLeft, right: metrics.contentRight, bottom: 24),
            child: Center(
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 32),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              Icon(Icons.error_outline_rounded, size: 30, color: c.danger),
              const SizedBox(height: 10),
              Text(
                '「${site.name}」加载失败',
                style: TextStyle(color: c.text, fontSize: 14, fontWeight: FontWeight.w700),
              ),
              const SizedBox(height: 6),
              Text(
                _vodError!,
                textAlign: TextAlign.center,
                style: TextStyle(color: c.secondary, fontSize: 13, height: 1.5),
              ),
              const SizedBox(height: 12),
              YMAsyncButton(
                label: '重试',
                icon: Icons.refresh_rounded,
                height: 34,
                onPressed: () => _vodQuery.isNotEmpty ? _searchVod(site, _vodQuery) : _loadVodHome(site),
              ),
            ],
          ),
        ),
            ),
          ),
        ),
      ];
    }
    if (_vodItems.isEmpty) {
      final onlyLatest = _vodCategories.length <= 1;
      return [
        SliverFillRemaining(
          hasScrollBody: false,
          child: Padding(
            padding: EdgeInsets.only(left: metrics.contentLeft, right: metrics.contentRight, bottom: 24),
            child: Center(
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 32),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              Icon(Icons.inbox_outlined, size: 30, color: c.tertiary),
              const SizedBox(height: 10),
              Text(
                _vodQuery.isNotEmpty
                    ? '没有找到「$_vodQuery」'
                    : onlyLatest
                        ? '「${site.name}」没有返回分类和内容'
                        : '该分类下没有内容',
                style: TextStyle(color: c.text, fontSize: 14, fontWeight: FontWeight.w700),
              ),
              const SizedBox(height: 6),
              Text(
                _vodQuery.isNotEmpty
                    ? '换个关键词，或清除搜索回到首页'
                    : '站点可能已换线路或规则失效，可刷新配置后重试，或换一个站点',
                textAlign: TextAlign.center,
                style: TextStyle(color: c.secondary, fontSize: 12.5, height: 1.5),
              ),
              const SizedBox(height: 12),
              YMAsyncButton(
                label: '重新加载',
                icon: Icons.refresh_rounded,
                height: 34,
                onPressed: () => _vodQuery.isNotEmpty ? _searchVod(site, _vodQuery) : _loadVodHome(site),
              ),
            ],
          ),
        ),
            ),
          ),
        ),
      ];
    }
    final cols = (contentW / 168).floor().clamp(3, 9);
    return [
      SliverPadding(
        padding: EdgeInsets.fromLTRB(metrics.contentLeft, topPadding, metrics.contentRight, 24),
        sliver: SliverGrid(
          gridDelegate: SliverGridDelegateWithFixedCrossAxisCount(
            crossAxisCount: cols,
            crossAxisSpacing: 14,
            mainAxisSpacing: 16,
            childAspectRatio: 0.58,
          ),
          delegate: SliverChildBuilderDelegate(
            (_, i) {
            if (i >= _vodItems.length) {
              return Center(
                child: _vodLoadingMore
                    ? const SizedBox(width: 20, height: 20, child: CircularProgressIndicator(strokeWidth: 2))
                    : YMAsyncButton(
                        label: '加载更多',
                        height: 34,
                        onPressed: () => _loadMoreVod(site),
                      ),
              );
            }
            final item = _vodItems[i];
            return MouseRegion(
              cursor: SystemMouseCursors.click,
              child: GestureDetector(
                // 详情选集下方展示同分类其他影片：把当前分类列表
                // 一并传入（搜索结果时为搜索列表），详情页排除当前条目。
                onTap: () => ctrl.openDetail(
                  item,
                  relatedItems: _vodItems,
                  relatedNote: _vodRelatedNote,
                ),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Expanded(
                      child: ClipRRect(
                        borderRadius: BorderRadius.circular(12),
                        child: Stack(
                          fit: StackFit.expand,
                          children: [
                            Container(color: c.surface),
                            if (item.cover.isNotEmpty)
                              Image.network(
                                item.cover,
                                fit: BoxFit.cover,
                                errorBuilder: (_, _, _) => Center(
                                  child: Icon(Icons.movie_outlined, color: c.tertiary, size: 30),
                                ),
                              )
                            else
                              Center(child: Icon(Icons.movie_outlined, color: c.tertiary, size: 30)),
                            if (item.remarks.isNotEmpty)
                              Positioned(
                                left: 6,
                                bottom: 6,
                                child: Container(
                                  padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
                                  decoration: BoxDecoration(
                                    color: Colors.black.withValues(alpha: 0.55),
                                    borderRadius: BorderRadius.circular(6),
                                  ),
                                  child: Text(
                                    item.remarks,
                                    maxLines: 1,
                                    overflow: TextOverflow.ellipsis,
                                    style: const TextStyle(color: Colors.white, fontSize: 10.5),
                                  ),
                                ),
                              ),
                          ],
                        ),
                      ),
                    ),
                    const SizedBox(height: 6),
                    Text(
                      item.title,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(color: c.text, fontSize: 13, fontWeight: FontWeight.w600),
                    ),
                    if ((item.year ?? '').isNotEmpty || (item.score ?? '').isNotEmpty)
                      Text(
                        [item.year, item.score].where((e) => (e ?? '').isNotEmpty).join(' · '),
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(color: c.tertiary, fontSize: 11.5),
                      ),
                  ],
                ),
              ),
            );
            },
            childCount: _vodItems.length + (_vodHasMore || _vodLoadingMore ? 1 : 0),
          ),
        ),
      ),
    ];
  }

  /// 直播源条：与 ☰ 菜单图标同一行（页面顶部），左缘对齐顶栏
  /// logo 左缘（同点播网站条），横滑选源。
  Widget _buildLiveSourceStrip(IdjColors c, AppController ctrl, List<LivePlaylistSource> sources) {
    return HorizontalWheelScrollView(
      height: 34,
      child: Row(
        children: [
          for (int i = 0; i < sources.length; i++)
            if (_sourceQuery.isEmpty ||
                sources[i].name.toLowerCase().contains(_sourceQuery))
              Builder(
                builder: (_) {
                  final src = sources[i];
                  final on = i == _selectedSourceIdx.clamp(0, sources.length - 1);
                  final label = src.channels.isNotEmpty
                      ? '${src.name} (${src.channels.length})'
                      : src.name;
                  return Padding(
                    padding: const EdgeInsets.only(right: 8),
                    child: YMControlSurface(
                      radius: 999,
                      height: 32,
                      focused: on,
                      padding: const EdgeInsets.only(left: 12, right: 6),
                      onTap: () => _selectLiveSource(i, src),
                      child: Row(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          Text(
                            label,
                            style: TextStyle(
                              color: on ? c.accent : c.text,
                              fontSize: 12.5,
                              fontWeight: on ? FontWeight.w700 : FontWeight.w500,
                            ),
                          ),
                          const SizedBox(width: 4),
                          GestureDetector(
                            onTap: () async {
                              await ctrl.removeLiveSource(src.id);
                              if (mounted) {
                                setState(() {
                                  _selectedSourceIdx = 0;
                                  _selectedGroup = null;
                                });
                              }
                            },
                            child: Icon(Icons.close_rounded, size: 14, color: c.tertiary),
                          ),
                        ],
                      ),
                    ),
                  );
                },
              ),
        ],
      ),
    );
  }

  Widget _buildLivePane(
    IdjColors c,
    AppController ctrl,
    List<LivePlaylistSource> sources,
    LivePlaylistSource? liveSrc,
    List<String> groups,
    String? activeGroup,
    List<TvChannel> filtered,
    IdjLayoutMetrics metrics,
  ) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
            Expanded(
              child: liveSrc == null
                  ? Padding(
                      padding: EdgeInsets.only(left: metrics.contentLeft),
                      child: Center(
                        child: Column(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          Text(
                            _selectedConfigId(ctrl) == null
                                ? '暂无直播列表，点击下方按钮导入 M3U / TVBox 配置，或直接拖入 .m3u / .json 文件'
                                : '当前配置「${_configName(ctrl, _selectedConfigId(ctrl))}」没有直播列表，可打开菜单切换其他配置，或再导入 M3U / TVBox 直播配置',
                            style: TextStyle(color: c.secondary, fontSize: 14),
                          ),
                          const SizedBox(height: 14),
                          YMAsyncButton(
                            label: '导入直播源 / TVBox',
                            icon: Icons.live_tv_rounded,
                            filled: true,
                            height: 38,
                            onPressed: _openAddLiveDialog,
                          ),
                        ],
                        ),
                      ),
                    )
                  : Row(
                      children: [
                        // Left 300px Channel Groups + Channel List
                        SizedBox(
                          width: metrics.contentLeft + 300,
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              // 类目栏左缘对齐顶栏 logo、上贴直播源条
                              // （外层间距已收小）；频道列表仍避开左侧导航栏。
                              Padding(
                                padding: EdgeInsets.only(left: metrics.logoLeft),
                                child: HorizontalWheelScrollView(
                                height: 32,
                                child: Row(
                                  children: groups.map((g) {
                                    final on = g == activeGroup;
                                    return Padding(
                                      padding: const EdgeInsets.only(right: 6),
                                      child: YMControlSurface(
                                        radius: 999,
                                        focused: on,
                                        padding: const EdgeInsets.symmetric(horizontal: 11, vertical: 5),
                                        onTap: () => setState(() => _selectedGroup = g),
                                        child: Text(g, style: TextStyle(color: on ? c.accent : c.secondary, fontSize: 12)),
                                      ),
                                    );
                                  }).toList(),
                                ),
                                ),
                              ),
                              const SizedBox(height: 12),
                              Expanded(
                                child: Padding(
                                  padding: EdgeInsets.only(left: metrics.contentLeft),
                                  child: _loadingLiveId == liveSrc.id
                                    ? Center(
                                        child: Column(
                                          mainAxisSize: MainAxisSize.min,
                                          children: [
                                            const SizedBox(
                                              width: 22,
                                              height: 22,
                                              child: CircularProgressIndicator(strokeWidth: 2),
                                            ),
                                            const SizedBox(height: 10),
                                            Text(
                                              '正在加载「${liveSrc.name}」频道…',
                                              style: TextStyle(color: c.secondary, fontSize: 12.5),
                                            ),
                                          ],
                                        ),
                                      )
                                    : filtered.isEmpty && (liveSrc.url?.isNotEmpty ?? false)
                                        ? Center(
                                            child: Column(
                                              mainAxisSize: MainAxisSize.min,
                                              children: [
                                                Text(
                                                  '尚未加载该直播源频道',
                                                  style: TextStyle(color: c.secondary, fontSize: 13),
                                                ),
                                                const SizedBox(height: 10),
                                                YMAsyncButton(
                                                  label: '加载频道列表',
                                                  icon: Icons.refresh_rounded,
                                                  height: 34,
                                                  onPressed: () => _loadLiveSource(liveSrc.id),
                                                ),
                                              ],
                                            ),
                                          )
                                        : ListView.separated(
                                            itemCount: filtered.length,
                                            separatorBuilder: (_, _) => Divider(color: c.hairline, height: 1),
                                            itemBuilder: (_, i) {
                                              final ch = filtered[i];
                                              final on = _playingChannel?.url == ch.url;
                                              return ListTile(
                                                dense: true,
                                                contentPadding: const EdgeInsets.symmetric(horizontal: 8),
                                                title: Text(
                                                  ch.name,
                                                  maxLines: 1,
                                                  overflow: TextOverflow.ellipsis,
                                                  style: TextStyle(
                                                    color: on ? c.accent : c.text,
                                                    fontSize: 13.5,
                                                    fontWeight: on ? FontWeight.w700 : FontWeight.w500,
                                                  ),
                                                ),
                                                trailing: on
                                                    ? Icon(Icons.equalizer_rounded, color: c.accent, size: 17)
                                                    : null,
                                                onTap: () {
                                                  setState(() => _playingChannel = ch);
                                                  ctrl.playLiveChannel(ch);
                                                },
                                              );
                                            },
                                          ),
                                ),
                              ),
                            ],
                          ),
                        ),
                        const SizedBox(width: 18),
                        // Right Live Monitor Stage with 1-click Immersive Theater button!
                        Expanded(
                          child: ClipRRect(
                            borderRadius: BorderRadius.circular(18),
                            child: Container(
                              color: Colors.black,
                              child: _playingChannel == null
                                  ? Center(
                                      child: Text('点击左侧频道即刻预览直播（支持双击或按 F 进入沉浸剧场模式）',
                                          style: TextStyle(color: c.secondary, fontSize: 14)),
                                    )
                                  : Stack(
                                      fit: StackFit.expand,
                                      children: [
                                        GestureDetector(
                                          onDoubleTap: _enterImmersive,
                                          child: Video(controller: ctrl.videoController),
                                        ),
                                        Positioned(
                                          top: 14,
                                          right: 14,
                                          child: YMControlSurface(
                                            radius: 999,
                                            height: 34,
                                            onMedia: true,
                                            focused: true,
                                            padding: const EdgeInsets.symmetric(horizontal: 13),
                                            tooltip: '进入沉浸全屏看电视 (F)',
                                            onTap: _enterImmersive,
                                            child: Row(
                                              mainAxisSize: MainAxisSize.min,
                                              children: [
                                                Icon(Icons.fullscreen_rounded, size: 17, color: c.accent),
                                                const SizedBox(width: 5),
                                                Text('沉浸模式',
                                                    style: TextStyle(color: c.accent, fontSize: 12.5, fontWeight: FontWeight.w700)),
                                              ],
                                            ),
                                          ),
                                        ),
                                        Positioned(
                                          bottom: 14,
                                          right: 14,
                                          child: Builder(
                                            builder: (_) {
                                              final vol = ctrl.effectiveVideoVolume;
                                              final muted = ctrl.videoMuted || vol <= 0.001;
                                              final pct = (vol * 100).round();
                                              return YMDockSurface(
                                                radius: 999,
                                                padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
                                                child: Row(
                                                  mainAxisSize: MainAxisSize.min,
                                                  children: [
                                                    YMControlSurface(
                                                      circle: true,
                                                      width: 28,
                                                      height: 28,
                                                      tooltip: muted ? '取消静音 (M)' : '静音 (M)',
                                                      onTap: ctrl.toggleVideoMute,
                                                      child: Icon(
                                                        _volumeIcon(vol, muted),
                                                        size: 15,
                                                        color: muted ? c.accent : c.text,
                                                      ),
                                                    ),
                                                    const SizedBox(width: 4),
                                                    SizedBox(
                                                      width: 80,
                                                      child: SliderTheme(
                                                        data: SliderThemeData(
                                                          trackHeight: 3,
                                                          activeTrackColor: c.accent,
                                                          inactiveTrackColor: Colors.white.withValues(alpha: 0.24),
                                                          thumbColor: Colors.white,
                                                          thumbShape: const RoundSliderThumbShape(enabledThumbRadius: 5),
                                                          overlayShape: const RoundSliderOverlayShape(overlayRadius: 10),
                                                        ),
                                                        child: Slider(
                                                          value: vol,
                                                          onChanged: (v) => ctrl.setVideoVolume(v),
                                                          onChangeEnd: (v) => ctrl.setVideoVolume(v, persist: true),
                                                        ),
                                                      ),
                                                    ),
                                                    SizedBox(
                                                      width: 32,
                                                      child: Text(
                                                        '$pct%',
                                                        textAlign: TextAlign.right,
                                                        style: IdjFonts.monoStyle(color: c.secondary, fontSize: 11),
                                                      ),
                                                    ),
                                                  ],
                                                ),
                                              );
                                            },
                                          ),
                                        ),
                                      ],
                                    ),
                            ),
                          ),
                        ),
                      ],
                    ),
            ),
      ],
    );
  }

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    final ctrl = widget.ctrl;

    if (!ctrl.settings.enableTvbox) {
      return Center(
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 460),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              const YMTabIcon(glyph: YMTabGlyph.tvbox, size: 42, active: true),
              const SizedBox(height: 16),
              Text('TVBox 与直播模块默认关闭', style: TextStyle(color: c.text, fontSize: 19, fontWeight: FontWeight.w800)),
              const SizedBox(height: 8),
              Text(
                '与移动端 v1.0.3 保持一致，启用后可导入用户自己的 M3U 直播列表或 TVBox HTTPS 采集配置。',
                textAlign: TextAlign.center,
                style: TextStyle(color: c.secondary, fontSize: 13.5, height: 1.5),
              ),
              const SizedBox(height: 20),
              MouseRegion(
                cursor: SystemMouseCursors.click,
                child: GestureDetector(
                  onTap: () => ctrl.updateSettings(ctrl.settings.copyWith(enableTvbox: true)),
                  child: Container(
                    padding: const EdgeInsets.symmetric(horizontal: 22, vertical: 11),
                    decoration: BoxDecoration(color: c.accent, borderRadius: BorderRadius.circular(999)),
                    child: Text('启用 TVBox / 直播', style: TextStyle(color: c.onAccent, fontSize: 14, fontWeight: FontWeight.w800)),
                  ),
                ),
              ),
            ],
          ),
        ),
      );
    }

    _checkConfigRefresh(ctrl);
    final liveSources = _liveSources(ctrl);
    final liveSrc = liveSources.isNotEmpty
        ? liveSources[_selectedSourceIdx.clamp(0, liveSources.length - 1)]
        : null;
    final groups = liveSrc?.channels.map((ch) => ch.group).toSet().toList() ?? const <String>[];
    final activeGroup = _selectedGroup ?? groups.firstOrNull;
    final filtered = liveSrc == null
        ? const <TvChannel>[]
        : liveSrc.channels.where((ch) => activeGroup == null || ch.group == activeGroup).toList();

    // Fullscreen Immersive Live TV Theater
    if (ctrl.tvImmersive) {
      return Focus(
        focusNode: _focusNode,
        autofocus: true,
        onKeyEvent: (n, e) => _handleKey(n, e, filtered),
        child: MouseRegion(
          onHover: (_) => _flashHud(),
          child: Container(
            color: Colors.black,
            child: Stack(
              fit: StackFit.expand,
              children: [
                GestureDetector(
                  behavior: HitTestBehavior.opaque,
                  onTap: () {
                    if (_immersiveChannelDrawer) {
                      setState(() => _immersiveChannelDrawer = false);
                    } else {
                      setState(() => _immersiveHudVisible = !_immersiveHudVisible);
                      if (_immersiveHudVisible) _flashHud();
                    }
                  },
                  onDoubleTap: _exitImmersive,
                  child: Video(controller: ctrl.videoController, controls: NoVideoControls),
                ),

                // Top Immersive Drag & Action Bar
                Positioned(
                  top: 0,
                  left: 0,
                  right: 0,
                  child: IgnorePointer(
                    ignoring: !_immersiveHudVisible,
                    child: AnimatedOpacity(
                      opacity: _immersiveHudVisible ? 1.0 : 0.0,
                      duration: const Duration(milliseconds: 200),
                      child: Container(
                        height: 60,
                        decoration: BoxDecoration(
                          gradient: LinearGradient(
                            begin: Alignment.topCenter,
                            end: Alignment.bottomCenter,
                            colors: [Colors.black.withValues(alpha: 0.82), Colors.transparent],
                          ),
                        ),
                        child: Stack(
                          fit: StackFit.expand,
                          children: [
                            WindowDragSurface(ctrl: ctrl),
                            Padding(
                              padding: EdgeInsets.fromLTRB(Platform.isMacOS ? 78 : 18, 10, 14, 10),
                              child: Row(
                                children: [
                                  YMControlSurface(
                                    radius: 999,
                                    height: 34,
                                    onMedia: true,
                                    padding: const EdgeInsets.symmetric(horizontal: 13),
                                    onTap: _exitImmersive,
                                    child: const Row(
                                      mainAxisSize: MainAxisSize.min,
                                      children: [
                                        Icon(Icons.fullscreen_exit_rounded, color: Colors.white, size: 17),
                                        SizedBox(width: 5),
                                        Text('退出沉浸', style: TextStyle(color: Colors.white, fontSize: 12.5, fontWeight: FontWeight.w700)),
                                      ],
                                    ),
                                  ),
                                  const SizedBox(width: 12),
                                  Container(
                                    width: 7,
                                    height: 7,
                                    decoration: BoxDecoration(color: c.accent, shape: BoxShape.circle),
                                  ),
                                  const SizedBox(width: 8),
                                  Expanded(
                                    child: Text(
                                      _playingChannel != null
                                          ? '${_playingChannel!.name}  ·  ${_playingChannel!.group}'
                                          : '电视直播沉浸模式',
                                      maxLines: 1,
                                      overflow: TextOverflow.ellipsis,
                                      style: const TextStyle(color: Colors.white, fontSize: 15, fontWeight: FontWeight.w800),
                                    ),
                                  ),
                                  YMControlSurface(
                                    radius: 999,
                                    height: 34,
                                    onMedia: true,
                                    focused: _immersiveChannelDrawer,
                                    padding: const EdgeInsets.symmetric(horizontal: 13),
                                    tooltip: '展开/收起频道列表 (C)',
                                    onTap: () => setState(() => _immersiveChannelDrawer = !_immersiveChannelDrawer),
                                    child: Row(
                                      mainAxisSize: MainAxisSize.min,
                                      children: [
                                        Icon(Icons.list_rounded,
                                            color: _immersiveChannelDrawer ? c.accent : Colors.white, size: 17),
                                        const SizedBox(width: 5),
                                        Text(
                                          '频道 (${filtered.length})',
                                          style: TextStyle(
                                            color: _immersiveChannelDrawer ? c.accent : Colors.white,
                                            fontSize: 12.5,
                                            fontWeight: FontWeight.w700,
                                          ),
                                        ),
                                      ],
                                    ),
                                  ),
                                  if (!Platform.isMacOS) ...[
                                    const SizedBox(width: 10),
                                    WindowCaptionButtons(ctrl: ctrl, onMedia: true),
                                  ],
                                ],
                              ),
                            ),
                          ],
                        ),
                      ),
                    ),
                  ),
                ),

                // Bottom Immersive Control Pill
                Positioned(
                  left: 0,
                  right: 0,
                  bottom: 20,
                  child: IgnorePointer(
                    ignoring: !_immersiveHudVisible,
                    child: AnimatedOpacity(
                      opacity: _immersiveHudVisible ? 1.0 : 0.0,
                      duration: const Duration(milliseconds: 200),
                      child: Center(
                        child: YMDockSurface(
                          radius: 999,
                          padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 8),
                          child: Row(
                            mainAxisSize: MainAxisSize.min,
                            children: [
                              YMControlSurface(
                                radius: 999,
                                height: 32,
                                padding: const EdgeInsets.symmetric(horizontal: 11),
                                onTap: () => _zapChannel(filtered, -1),
                                child: Row(
                                  mainAxisSize: MainAxisSize.min,
                                  children: [
                                    Icon(Icons.keyboard_arrow_up_rounded, size: 17, color: c.text),
                                    const SizedBox(width: 2),
                                    Text('上一台', style: TextStyle(color: c.text, fontSize: 12)),
                                  ],
                                ),
                              ),
                              const SizedBox(width: 8),
                              StreamBuilder<bool>(
                                stream: ctrl.videoPlayer.stream.playing,
                                initialData: ctrl.videoPlayer.state.playing,
                                builder: (_, snap) {
                                  final playing = snap.data == true;
                                  return YMControlSurface(
                                    circle: true,
                                    width: 34,
                                    height: 34,
                                    focused: true,
                                    onTap: () => ctrl.videoPlayer.playOrPause(),
                                    child: Icon(
                                      playing ? Icons.pause_rounded : Icons.play_arrow_rounded,
                                      size: 19,
                                      color: c.accent,
                                    ),
                                  );
                                },
                              ),
                              const SizedBox(width: 8),
                              YMControlSurface(
                                radius: 999,
                                height: 32,
                                padding: const EdgeInsets.symmetric(horizontal: 11),
                                onTap: () => _zapChannel(filtered, 1),
                                child: Row(
                                  mainAxisSize: MainAxisSize.min,
                                  children: [
                                    Icon(Icons.keyboard_arrow_down_rounded, size: 17, color: c.text),
                                    const SizedBox(width: 2),
                                    Text('下一台', style: TextStyle(color: c.text, fontSize: 12)),
                                  ],
                                ),
                              ),
                              const SizedBox(width: 10),
                              Builder(
                                builder: (_) {
                                  final vol = ctrl.effectiveVideoVolume;
                                  final muted = ctrl.videoMuted || vol <= 0.001;
                                  final pct = (vol * 100).round();
                                  return Row(
                                    mainAxisSize: MainAxisSize.min,
                                    children: [
                                      YMControlSurface(
                                        circle: true,
                                        width: 32,
                                        height: 32,
                                        tooltip: muted ? '取消静音 (M)' : '静音 (M)',
                                        onTap: () {
                                          ctrl.toggleVideoMute();
                                          _flashHud();
                                        },
                                        child: Icon(
                                          _volumeIcon(vol, muted),
                                          size: 16,
                                          color: muted ? c.accent : c.text,
                                        ),
                                      ),
                                      const SizedBox(width: 4),
                                      SizedBox(
                                        width: 84,
                                        child: SliderTheme(
                                          data: SliderThemeData(
                                            trackHeight: 3,
                                            activeTrackColor: c.accent,
                                            inactiveTrackColor: Colors.white.withValues(alpha: 0.24),
                                            thumbColor: Colors.white,
                                            thumbShape: const RoundSliderThumbShape(enabledThumbRadius: 5.5),
                                            overlayShape: const RoundSliderOverlayShape(overlayRadius: 11),
                                          ),
                                          child: Slider(
                                            value: vol,
                                            onChanged: (v) {
                                              ctrl.setVideoVolume(v);
                                              _flashHud();
                                            },
                                            onChangeEnd: (v) => ctrl.setVideoVolume(v, persist: true),
                                          ),
                                        ),
                                      ),
                                      SizedBox(
                                        width: 32,
                                        child: Text(
                                          '$pct%',
                                          textAlign: TextAlign.right,
                                          style: IdjFonts.monoStyle(color: c.secondary, fontSize: 11),
                                        ),
                                      ),
                                    ],
                                  );
                                },
                              ),
                              const SizedBox(width: 10),
                              Text(
                                '↑↓ 换台 · M/± 音量 · C 频道 · Esc 退出',
                                style: IdjFonts.monoStyle(color: c.secondary, fontSize: 11),
                              ),
                            ],
                          ),
                        ),
                      ),
                    ),
                  ),
                ),

                // Slide-out Glass Channel Drawer over Immersive Live Video
                AnimatedPositioned(
                  duration: const Duration(milliseconds: 220),
                  curve: Curves.easeOutCubic,
                  top: 66,
                  bottom: 20,
                  right: _immersiveChannelDrawer ? 16 : -340,
                  width: 310,
                  child: YMDockSurface(
                    radius: 18,
                    padding: const EdgeInsets.all(14),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Row(
                          children: [
                            Text('直播频道切换', style: TextStyle(color: c.text, fontSize: 14.5, fontWeight: FontWeight.w800)),
                            const Spacer(),
                            IconButton(
                              visualDensity: VisualDensity.compact,
                              onPressed: () => setState(() => _immersiveChannelDrawer = false),
                              icon: Icon(Icons.close_rounded, color: c.secondary, size: 17),
                            ),
                          ],
                        ),
                        const SizedBox(height: 8),
                        HorizontalWheelScrollView(
                          height: 30,
                          child: Row(
                            children: groups.map((g) {
                              final on = g == activeGroup;
                              return Padding(
                                padding: const EdgeInsets.only(right: 6),
                                child: YMControlSurface(
                                  radius: 999,
                                  focused: on,
                                  padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
                                  onTap: () => setState(() => _selectedGroup = g),
                                  child: Text(g, style: TextStyle(color: on ? c.accent : c.secondary, fontSize: 11.5)),
                                ),
                              );
                            }).toList(),
                          ),
                        ),
                        const SizedBox(height: 10),
                        Expanded(
                          child: ListView.separated(
                            itemCount: filtered.length,
                            separatorBuilder: (_, _) => Divider(color: c.hairline, height: 1),
                            itemBuilder: (_, i) {
                              final ch = filtered[i];
                              final on = _playingChannel?.url == ch.url;
                              return ListTile(
                                dense: true,
                                contentPadding: const EdgeInsets.symmetric(horizontal: 8),
                                title: Text(
                                  ch.name,
                                  maxLines: 1,
                                  overflow: TextOverflow.ellipsis,
                                  style: TextStyle(
                                    color: on ? c.accent : c.text,
                                    fontSize: 13,
                                    fontWeight: on ? FontWeight.w800 : FontWeight.w500,
                                  ),
                                ),
                                trailing: on ? Icon(Icons.equalizer_rounded, color: c.accent, size: 16) : null,
                                onTap: () {
                                  setState(() => _playingChannel = ch);
                                  ctrl.playLiveChannel(ch);
                                },
                              );
                            },
                          ),
                        ),
                      ],
                    ),
                  ),
                ),
              ],
            ),
          ),
        ),
      );
    }

    // 点播 / 直播 effective mode: persisted choice, auto-switching when
    // one side is empty until the user picks manually (Android parity).
    // The toggle itself sits in the shell titlebar next to the logo
    // (TVBox page only) and shares this state via [tvBoxModeController].
    final vodSites = _vodSites(ctrl);
    final mode = tvBoxEffectiveMode(
      ctrl,
      vodSiteCount: vodSites.length,
      liveSourceCount: liveSources.length,
    );

    // Standard Split Channel-List + Preview Monitor Mode.
    // 已导入配置列表在 ☰ 菜单弹窗内（搜索框上方）；页面顶部一行是
    // 网站条（点播站点/直播源，横滑）+ ☰ 菜单入口 + 导入入口，
    // 当前源计数不再显示。站点搜索框在顶栏点播/直播切换旁
    // （tvBoxSearchController 桥），这里按模式配置其占位与回调。
    final vodSite = mode == 0 ? _currentVodSite(ctrl) : null;
    tvBoxSearchController.configure(
      visible: mode == 0 ? vodSite != null : liveSources.length > 8,
      placeholder: mode == 0
          ? (vodSite == null
                ? '搜索…'
                : vodSite.searchable
                    ? '搜索 ${vodSite.name}…'
                    : '「${vodSite.name}」不参与搜索')
          : '筛选 ${liveSources.length} 个直播源…',
      onSubmitted: mode == 0 && vodSite != null ? (v) => _searchVod(vodSite, v) : null,
      onChanged: mode == 1
          ? (v) {
              if (mounted) setState(() => _sourceQuery = v.trim().toLowerCase());
            }
          : null,
      // 刷新按钮在顶栏搜索框后面；搜索结果态同一位置为「清除搜索」。
      refreshVisible: mode == 0 && vodSite != null,
      clearSearch: _vodQuery.isNotEmpty,
      onRefresh: mode == 0 && vodSite != null
          ? () {
              if (_vodQuery.isNotEmpty) tvBoxSearchController.clearText();
              unawaited(_loadVodHome(vodSite));
            }
          : null,
    );
    final metrics = IdjLayout.of(context);
    return Focus(
      focusNode: _focusNode,
      onKeyEvent: (n, e) => _handleKey(n, e, filtered),
      child: Padding(
        // 左右/下缩进不在此处统一给：顶部网站条行左缘对齐顶栏
        // logo 左缘（metrics.logoLeft，与首页文件夹条同一对齐线）；
        // 点播海报模块全幅、分类/海报墙与直播频道/监视器在各自
        // 面板内用 contentLeft 避开左侧悬浮导航栏。
        padding: EdgeInsets.only(top: metrics.titlebarHeight + 2),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Padding(
              padding: EdgeInsets.only(left: metrics.logoLeft, right: IdjLayout.contentRight),
              child: Row(
                children: [
                  Expanded(
                    child: mode == 0
                        ? (vodSites.isEmpty
                              ? const SizedBox(height: 34)
                              : _buildVodSiteStrip(c, ctrl, vodSites))
                        : (liveSources.isEmpty
                              ? const SizedBox(height: 34)
                              : _buildLiveSourceStrip(c, ctrl, liveSources)),
                  ),
                  const SizedBox(width: 12),
                  YMControlSurface(
                    radius: 999,
                    width: 36,
                    height: 34,
                    tooltip: '选择要观看的网站',
                    onTap: () => _openSitePicker(c, ctrl),
                    child: Center(
                      child: Icon(Icons.menu_rounded, size: 18, color: c.text),
                    ),
                  ),
                  const SizedBox(width: 8),
                  // Small windows: import drops to 「导入」 (full text in
                  // the tooltip); ☰/导入 stay fixed-size and tappable.
                  YMAsyncButton(
                    label: metrics.veryCompact ? '导入' : '导入直播源 / TVBox',
                    tooltip: '导入直播源 / TVBox',
                    icon: Icons.add_rounded,
                    filled: true,
                    height: 34,
                    loading: ctrl.importingSource,
                    onPressed: _openAddLiveDialog,
                  ),
                ],
              ),
            ),
            if (mode == 0 && vodSites.isNotEmpty && tvBoxHiddenSiteCount(ctrl) > 0)
              Padding(
                padding: EdgeInsets.only(left: metrics.logoLeft, right: IdjLayout.contentRight, top: 6),
                child: Text(
                  '另有 ${tvBoxHiddenSiteCount(ctrl)} 个站点按隐藏规则未显示',
                  style: TextStyle(color: c.secondary, fontSize: 12),
                ),
              ),
            // 点播海报/直播类目栏上贴网站条，只留 4 间距。
            const SizedBox(height: 4),
            Expanded(
              child: mode == 0
                  ? _buildVodPane(c, ctrl, vodSites, metrics)
                  : Padding(
                      padding: const EdgeInsets.only(right: IdjLayout.contentRight, bottom: 24),
                      child: _buildLivePane(c, ctrl, liveSources, liveSrc, groups, activeGroup, filtered, metrics),
                    ),
            ),
          ],
        ),
      ),
    );
  }
}

// ==================== 2. Pro Desktop Comic Reader (Zero-Flash Lazy Loading, Auto-Play, Keyboard, Fullscreen) ====================

enum _ComicMode { single, dual, webtoon }

class ComicScreen extends StatefulWidget {
  final AppController ctrl;
  const ComicScreen({super.key, required this.ctrl});

  @override
  State<ComicScreen> createState() => _ComicScreenState();
}

class _ComicScreenState extends State<ComicScreen> {
  final _focusNode = FocusNode();
  final _pageCtrl = PageController();
  final _scrollCtrl = ScrollController();

  _ComicMode _mode = _ComicMode.single;
  int _currentPage = 0; // index of PageView (page or dual spread) or approximate webtoon page
  bool _autoPlaying = false;
  int _autoIntervalSec = 4; // 3 | 4 | 6 | 8 sec per page (or scroll speed in webtoon)
  Timer? _autoTimer;
  bool _showChapterDrawer = false;
  bool _hudVisible = true;
  Timer? _hudTimer;
  String _lastComicSid = '';
  String _lastChapterKey = '';
  int _maxWebtoonBuiltIdx = -1;
  final Set<String> _precachedUrls = {};
  DateTime _lastChapterJumpAt = DateTime.fromMillisecondsSinceEpoch(0);
  DateTime _lastWheelTurnAt = DateTime.fromMillisecondsSinceEpoch(0);

  @override
  void initState() {
    super.initState();
    _mode = widget.ctrl.comicDualPage ? _ComicMode.dual : _ComicMode.webtoon;
    _scrollCtrl.addListener(_onWebtoonScroll);
    HardwareKeyboard.instance.addHandler(_onHardwareKey);
  }

  @override
  void dispose() {
    HardwareKeyboard.instance.removeHandler(_onHardwareKey);
    _autoTimer?.cancel();
    _hudTimer?.cancel();
    _scrollCtrl.removeListener(_onWebtoonScroll);
    _scrollCtrl.dispose();
    _pageCtrl.dispose();
    _focusNode.dispose();
    super.dispose();
  }

  int _totalSlides(int imageCount) {
    if (imageCount <= 0) return 0;
    return _mode == _ComicMode.dual ? (imageCount / 2).ceil() : imageCount;
  }

  void _syncChapterChange() {
    final ctrl = widget.ctrl;
    final sid = ctrl.activeComic?.sid ?? '';
    if (sid != _lastComicSid) {
      _lastComicSid = sid;
      _showChapterDrawer = false;
      _precachedUrls.clear();
    }
    final key = '$sid:${ctrl.activeComicChapterIndex}:${ctrl.comicImages.length}';
    if (key != _lastChapterKey) {
      _lastChapterKey = key;
      _currentPage = 0;
      _maxWebtoonBuiltIdx = -1;
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (!mounted) return;
        if (_pageCtrl.hasClients) _pageCtrl.jumpToPage(0);
        if (_scrollCtrl.hasClients) _scrollCtrl.jumpTo(0);
        _prefetchWindow(0);
      });
    }
  }

  void _prefetchWindow(int slideIdx) {
    final ctrl = widget.ctrl;
    final imgs = ctrl.comicImages;
    if (imgs.isEmpty || !mounted) return;
    // Start strictly AFTER the currently visible page/spread:
    // Dual-page slideIdx displays [slideIdx*2, slideIdx*2+1], so next unshown image is (slideIdx+1)*2.
    final nextStart = _mode == _ComicMode.dual ? (slideIdx + 1) * 2 : slideIdx + 1;
    final rustLookahead = _mode == _ComicMode.webtoon ? 10 : 8;
    final decodeLookahead = _mode == _ComicMode.webtoon ? 5 : 4;

    if (nextStart < imgs.length) {
      // 1) Warm Rust proxy LRU byte cache (downloads + stripe descrambling off UI thread)
      final endRust = (nextStart + rustLookahead).clamp(0, imgs.length);
      final batch = <String>[];
      for (int i = nextStart; i < endRust; i++) {
        final u = imgs[i].displayUrl;
        if (u.isNotEmpty) batch.add(u);
      }
      ctrl.prefetchComicImages(batch);

      // 2) Pre-decode next 4-5 images into Flutter ImageCache for instant 0ms turns
      final endDecode = (nextStart + decodeLookahead).clamp(0, imgs.length);
      for (int i = nextStart; i < endDecode; i++) {
        final u = imgs[i].displayUrl;
        if (u.isNotEmpty && !_precachedUrls.contains(u)) {
          if (_precachedUrls.length > 240) _precachedUrls.clear();
          _precachedUrls.add(u);
          unawaited(
            precacheImage(NetworkImage(u), context).catchError((_) {
              _precachedUrls.remove(u);
            }),
          );
        }
      }
    }

    // 3) Preload next chapter's page list + first 6 images when nearing the end of current chapter
    final remaining = imgs.length - nextStart;
    if (remaining <= 6 || (imgs.isNotEmpty && nextStart * 5 >= imgs.length * 3)) {
      unawaited(ctrl.prefetchNextComicChapter(lookaheadPages: 6));
    }
  }

  void _onWebtoonScroll() {
    if (_mode != _ComicMode.webtoon || !_scrollCtrl.hasClients) return;
    final imgs = widget.ctrl.comicImages;
    if (imgs.isEmpty) return;
    final max = _scrollCtrl.position.maxScrollExtent;
    if (max <= 0) return;
    final approx = ((_scrollCtrl.offset / max) * (imgs.length - 1)).round().clamp(0, imgs.length - 1);
    if (approx != _currentPage) {
      setState(() => _currentPage = approx);
      _prefetchWindow(approx);
    }
  }

  void _flashHud() {
    if (!_hudVisible) setState(() => _hudVisible = true);
    _hudTimer?.cancel();
    if (widget.ctrl.comicImmersive) {
      _hudTimer = Timer(const Duration(seconds: 3), () {
        if (mounted && widget.ctrl.comicImmersive && !_showChapterDrawer) {
          setState(() => _hudVisible = false);
        }
      });
    }
  }

  void _jumpChapter(int delta, {bool fromRepeat = false}) {
    final ctrl = widget.ctrl;
    if (ctrl.loadingComic || ctrl.activeComic == null) return;
    final now = DateTime.now();
    final minGapMs = fromRepeat ? 900 : 380;
    if (now.difference(_lastChapterJumpAt).inMilliseconds < minGapMs) return;
    final nextIdx = ctrl.activeComicChapterIndex + delta;
    final chLen = ctrl.activeComic!.chapters.length;
    if (nextIdx < 0) {
      ctrl.showToast('已经是第一话第一页');
      return;
    }
    if (nextIdx >= chLen) {
      _stopAutoPlay();
      ctrl.showToast('已经是最后一话');
      return;
    }
    _lastChapterJumpAt = now;
    ctrl.loadComicChapter(nextIdx);
  }

  void _goToSlide(int target, {bool fromRepeat = false}) {
    final ctrl = widget.ctrl;
    if (ctrl.loadingComic) return;
    final total = _totalSlides(ctrl.comicImages.length);
    if (total <= 0) {
      if (target > 0) {
        _jumpChapter(1, fromRepeat: fromRepeat);
      } else if (target < 0) {
        _jumpChapter(-1, fromRepeat: fromRepeat);
      }
      return;
    }
    if (target < 0) {
      _jumpChapter(-1, fromRepeat: fromRepeat);
      return;
    }
    if (target >= total) {
      _jumpChapter(1, fromRepeat: fromRepeat);
      return;
    }
    setState(() => _currentPage = target);
    if (_mode != _ComicMode.webtoon && _pageCtrl.hasClients) {
      _pageCtrl.animateToPage(
        target,
        duration: const Duration(milliseconds: 220),
        curve: Curves.easeOutCubic,
      );
    }
    _prefetchWindow(target);
  }

  void _stepPage(int delta, {bool fromRepeat = false}) {
    final ctrl = widget.ctrl;
    if (ctrl.loadingComic) return;
    if (_mode == _ComicMode.webtoon) {
      if (!_scrollCtrl.hasClients) {
        if (delta > 0) {
          _jumpChapter(1, fromRepeat: fromRepeat);
        } else if (delta < 0) {
          _jumpChapter(-1, fromRepeat: fromRepeat);
        }
        return;
      }
      final pos = _scrollCtrl.position;
      final max = pos.maxScrollExtent;
      if (delta > 0 && (max <= 2 || pos.pixels >= max - 24)) {
        _jumpChapter(1, fromRepeat: fromRepeat);
        return;
      }
      if (delta < 0 && pos.pixels <= 24) {
        _jumpChapter(-1, fromRepeat: fromRepeat);
        return;
      }
      final next = (pos.pixels + delta * 520.0).clamp(0.0, max);
      _scrollCtrl.animateTo(
        next,
        duration: const Duration(milliseconds: 200),
        curve: Curves.easeOutCubic,
      );
      return;
    }
    _goToSlide(_currentPage + delta, fromRepeat: fromRepeat);
  }

  void _toggleAutoPlay() {
    if (_autoPlaying) {
      _stopAutoPlay();
    } else {
      _startAutoPlay();
    }
  }

  void _startAutoPlay() {
    _autoTimer?.cancel();
    setState(() => _autoPlaying = true);
    if (_mode == _ComicMode.webtoon) {
      // Smooth 30fps auto-scroll in webtoon mode
      _autoTimer = Timer.periodic(const Duration(milliseconds: 33), (_) {
        if (!mounted || !_scrollCtrl.hasClients) return;
        final speedPx = switch (_autoIntervalSec) {
          3 => 4.2,
          4 => 2.8,
          6 => 1.8,
          _ => 1.2,
        };
        final max = _scrollCtrl.position.maxScrollExtent;
        if (_scrollCtrl.offset >= max - 2) {
          final chLen = widget.ctrl.activeComic?.chapters.length ?? 0;
          if (widget.ctrl.activeComicChapterIndex + 1 < chLen) {
            _jumpChapter(1);
          } else {
            _stopAutoPlay();
          }
          return;
        }
        _scrollCtrl.jumpTo((_scrollCtrl.offset + speedPx).clamp(0.0, max));
      });
    } else {
      _autoTimer = Timer.periodic(Duration(seconds: _autoIntervalSec), (_) {
        if (!mounted) return;
        _goToSlide(_currentPage + 1);
      });
    }
    widget.ctrl.showToast(_mode == _ComicMode.webtoon ? '已开启自动滚屏（空格暂停）' : '已开启自动翻页：每 ${_autoIntervalSec}s 翻页');
  }

  void _stopAutoPlay() {
    _autoTimer?.cancel();
    _autoTimer = null;
    if (_autoPlaying) {
      setState(() => _autoPlaying = false);
    }
  }

  void _cycleAutoSpeed() {
    const opts = [3, 4, 6, 8];
    final next = opts[(opts.indexOf(_autoIntervalSec) + 1) % opts.length];
    setState(() => _autoIntervalSec = next);
    if (_autoPlaying) _startAutoPlay();
  }

  void _setMode(_ComicMode next) {
    final wasAuto = _autoPlaying;
    _stopAutoPlay();
    setState(() {
      _mode = next;
      _currentPage = 0;
    });
    widget.ctrl.setComicDualPage(next == _ComicMode.dual);
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted) return;
      if (_pageCtrl.hasClients) _pageCtrl.jumpToPage(0);
      _maxWebtoonBuiltIdx = -1;
      _prefetchWindow(0);
      if (wasAuto) _startAutoPlay();
    });
  }

  bool _onHardwareKey(KeyEvent event) {
    if (event is! KeyDownEvent && event is! KeyRepeatEvent) return false;
    if (!mounted) return false;
    final ctrl = widget.ctrl;
    if (ctrl.activeTab != NavTab.comic || ctrl.activeComic == null) return false;
    if (ctrl.commandPaletteOpen ||
        ctrl.sourceManageOpen ||
        ctrl.musicNowPlayingOpen ||
        ctrl.showOnboarding ||
        ctrl.inspectingDetail != null ||
        ctrl.inspectingActor != null) {
      return false;
    }
    if (HardwareKeyboard.instance.isMetaPressed ||
        HardwareKeyboard.instance.isControlPressed) {
      return false;
    }
    final focusWidget = FocusManager.instance.primaryFocus?.context?.widget;
    if (focusWidget is EditableText) return false;

    final isRepeat = event is KeyRepeatEvent;
    final key = event.logicalKey;
    final rtl = _mode == _ComicMode.dual && ctrl.comicRtl;

    if (key == LogicalKeyboardKey.arrowRight || key == LogicalKeyboardKey.keyD) {
      _stepPage(rtl ? -1 : 1, fromRepeat: isRepeat);
      return true;
    } else if (key == LogicalKeyboardKey.arrowLeft || key == LogicalKeyboardKey.keyA) {
      _stepPage(rtl ? 1 : -1, fromRepeat: isRepeat);
      return true;
    } else if (key == LogicalKeyboardKey.arrowDown ||
        key == LogicalKeyboardKey.keyS ||
        key == LogicalKeyboardKey.pageDown) {
      _stepPage(1, fromRepeat: isRepeat);
      return true;
    } else if (key == LogicalKeyboardKey.arrowUp ||
        key == LogicalKeyboardKey.keyW ||
        key == LogicalKeyboardKey.pageUp) {
      _stepPage(-1, fromRepeat: isRepeat);
      return true;
    } else if (!isRepeat && key == LogicalKeyboardKey.space) {
      _toggleAutoPlay();
      return true;
    } else if (!isRepeat && key == LogicalKeyboardKey.bracketLeft) {
      _jumpChapter(-1);
      return true;
    } else if (!isRepeat && key == LogicalKeyboardKey.bracketRight) {
      _jumpChapter(1);
      return true;
    } else if (!isRepeat && key == LogicalKeyboardKey.keyF) {
      ctrl.setComicImmersive(!ctrl.comicImmersive);
      _flashHud();
      return true;
    } else if (!isRepeat && key == LogicalKeyboardKey.escape) {
      if (_showChapterDrawer) {
        setState(() => _showChapterDrawer = false);
      } else if (ctrl.comicImmersive) {
        ctrl.setComicImmersive(false);
        setState(() => _hudVisible = true);
      } else {
        _stopAutoPlay();
        ctrl.closeComic();
      }
      return true;
    }
    return false;
  }

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    final ctrl = widget.ctrl;
    final detail = ctrl.activeComic;

    if (detail == null) {
      final comicSources = ctrl.comicPlugins;
      return Center(
        child: Padding(
          padding: EdgeInsets.fromLTRB(IdjLayout.contentLeft, 24, IdjLayout.contentRightWide, 24),
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 680),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                const YMTabIcon(glyph: YMTabGlyph.comic, size: 42, active: true),
                const SizedBox(height: 16),
                Text('宽屏漫画阅览室', style: TextStyle(color: c.text, fontSize: 20, fontWeight: FontWeight.w800)),
                const SizedBox(height: 8),
                Text(
                  '选择下方任意漫画源进入书库，点开漫画即可使用单页、日漫双页或懒加载条漫阅览。',
                  textAlign: TextAlign.center,
                  style: TextStyle(color: c.secondary, fontSize: 13.5),
                ),
                if (comicSources.isNotEmpty) ...[
                  const SizedBox(height: 18),
                  Wrap(
                    spacing: 8,
                    runSpacing: 8,
                    alignment: WrapAlignment.center,
                    children: comicSources.map((p) {
                      return YMControlSurface(
                        radius: 999,
                        padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 8),
                        onTap: () {
                          ctrl.setTab(NavTab.home);
                          ctrl.selectHomeSource(p.id);
                        },
                        child: Text(
                          p.name,
                          style: TextStyle(color: c.text, fontSize: 13, fontWeight: FontWeight.w600),
                        ),
                      );
                    }).toList(),
                  ),
                ],
                const SizedBox(height: 18),
                YMControlSurface(
                  radius: 999,
                  padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 9),
                  onTap: () => ctrl.setTab(NavTab.home),
                  child: Text('返回首页挑漫画', style: TextStyle(color: c.accent, fontSize: 13, fontWeight: FontWeight.w700)),
                ),
              ],
            ),
          ),
        ),
      );
    }

    _syncChapterChange();
    final chapter = detail.chapters.elementAtOrNull(ctrl.activeComicChapterIndex);
    final totalSlides = _totalSlides(ctrl.comicImages.length);
    final safeSlide = totalSlides > 0 ? _currentPage.clamp(0, totalSlides - 1) : 0;
    final immersive = ctrl.comicImmersive;
    final showChrome = !immersive || _hudVisible || _showChapterDrawer;

    return Focus(
      focusNode: _focusNode,
      child: MouseRegion(
        onHover: (_) {
          if (immersive) _flashHud();
        },
        child: Container(
          color: immersive ? const Color(0xFF070709) : c.bg,
          child: Stack(
            fit: StackFit.expand,
            children: [
              // Main Lazy Comic Stage (smoothly yields right margin when chapter drawer opens)
              AnimatedPadding(
                duration: const Duration(milliseconds: 220),
                curve: Curves.easeOutCubic,
                padding: EdgeInsets.fromLTRB(
                  immersive ? 12 : 88,
                  immersive ? 10 : 104,
                  _showChapterDrawer ? 318 : (immersive ? 12 : 24),
                  immersive ? 10 : 76,
                ),
                child: ctrl.loadingComic
                    ? YMComicPagesSkeleton(dualPage: _mode == _ComicMode.dual)
                    : ctrl.comicImages.isEmpty
                        ? Center(
                            child: ConstrainedBox(
                              constraints: const BoxConstraints(maxWidth: 460),
                              child: Column(
                                mainAxisSize: MainAxisSize.min,
                                children: [
                                  Text(
                                    ctrl.comicError ?? '当前章节暂无图片',
                                    textAlign: TextAlign.center,
                                    style: TextStyle(color: c.secondary, fontSize: 14),
                                  ),
                                  const SizedBox(height: 12),
                                  YMControlSurface(
                                    radius: 999,
                                    padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 7),
                                    onTap: () {
                                      if (detail.chapters.isEmpty) {
                                        ctrl.openComic(
                                          MediaItem(
                                            id: detail.id,
                                            pluginId: detail.pluginId,
                                            title: detail.title,
                                            cover: detail.cover,
                                            kind: 'comic',
                                          ),
                                          forceRefresh: true,
                                        );
                                      } else {
                                        ctrl.loadComicChapter(ctrl.activeComicChapterIndex, forceRefresh: true);
                                      }
                                    },
                                    child: Text('重新加载', style: TextStyle(color: c.accent, fontSize: 12.5, fontWeight: FontWeight.w700)),
                                  ),
                                ],
                              ),
                            ),
                          )
                        : _buildComicCanvas(c, ctrl, totalSlides),
              ),

              // Top Floating Reader Header (Back / Title / Chapter Picker / Fullscreen / Win Captions)
              Positioned(
                top: immersive ? 0 : 52,
                left: immersive ? 0 : 88,
                right: immersive ? 0 : 24,
                child: IgnorePointer(
                  ignoring: !showChrome,
                  child: AnimatedOpacity(
                    opacity: showChrome ? 1.0 : 0.0,
                    duration: const Duration(milliseconds: 180),
                    child: Container(
                      height: immersive ? 52 : 44,
                      decoration: immersive
                          ? BoxDecoration(
                              gradient: LinearGradient(
                                begin: Alignment.topCenter,
                                end: Alignment.bottomCenter,
                                colors: [Colors.black.withValues(alpha: 0.85), Colors.transparent],
                              ),
                            )
                          : null,
                      child: Stack(
                        fit: StackFit.expand,
                        children: [
                          if (immersive) WindowDragSurface(ctrl: ctrl),
                          Padding(
                            padding: EdgeInsets.only(
                              left: immersive && Platform.isMacOS ? 76 : (immersive ? 16 : 0),
                              right: immersive ? 12 : 0,
                            ),
                            child: Row(
                              children: [
                                YMControlSurface(
                                  radius: 999,
                                  height: 34,
                                  onMedia: immersive,
                                  padding: const EdgeInsets.symmetric(horizontal: 12),
                                  tooltip: '退出漫画返回上一页 (Esc)',
                                  onTap: () {
                                    _stopAutoPlay();
                                    ctrl.closeComic();
                                  },
                                  child: Row(
                                    mainAxisSize: MainAxisSize.min,
                                    children: [
                                      Icon(Icons.chevron_left_rounded,
                                          size: 18, color: immersive ? Colors.white : c.text),
                                      const SizedBox(width: 2),
                                      Text('返回',
                                          style: TextStyle(
                                            color: immersive ? Colors.white : c.text,
                                            fontSize: 12.5,
                                            fontWeight: FontWeight.w700,
                                          )),
                                    ],
                                  ),
                                ),
                                const SizedBox(width: 12),
                                Expanded(
                                  child: Row(
                                    children: [
                                      Flexible(
                                        child: Text(
                                          '${detail.title}  ·  ${chapter?.name ?? "第 ${ctrl.activeComicChapterIndex + 1} 话"}',
                                          maxLines: 1,
                                          overflow: TextOverflow.ellipsis,
                                          style: TextStyle(
                                            color: immersive ? Colors.white : c.text,
                                            fontSize: 14,
                                            fontWeight: FontWeight.w800,
                                          ),
                                        ),
                                      ),
                                      if (totalSlides > 0) ...[
                                        const SizedBox(width: 10),
                                        Container(
                                          padding: const EdgeInsets.symmetric(horizontal: 9, vertical: 3),
                                          decoration: BoxDecoration(
                                            color: c.accentSoft,
                                            borderRadius: BorderRadius.circular(999),
                                          ),
                                          child: Text(
                                            '${safeSlide + 1} / $totalSlides',
                                            style: IdjFonts.monoStyle(
                                              color: c.accent,
                                              fontSize: 11.5,
                                              fontWeight: FontWeight.w800,
                                            ),
                                          ),
                                        ),
                                      ],
                                    ],
                                  ),
                                ),
                                YMControlSurface(
                                  radius: 999,
                                  height: 32,
                                  onMedia: immersive,
                                  focused: _showChapterDrawer,
                                  padding: const EdgeInsets.symmetric(horizontal: 11),
                                  onTap: () => setState(() => _showChapterDrawer = !_showChapterDrawer),
                                  child: Row(
                                    mainAxisSize: MainAxisSize.min,
                                    children: [
                                      Icon(Icons.menu_book_rounded,
                                          size: 14.5,
                                          color: _showChapterDrawer
                                              ? c.accent
                                              : (immersive ? Colors.white : c.text)),
                                      const SizedBox(width: 5),
                                      Text(
                                        '目录 (${detail.chapters.length})',
                                        style: TextStyle(
                                          color: _showChapterDrawer
                                              ? c.accent
                                              : (immersive ? Colors.white : c.text),
                                          fontSize: 12,
                                          fontWeight: FontWeight.w600,
                                        ),
                                      ),
                                    ],
                                  ),
                                ),
                                const SizedBox(width: 8),
                                YMControlSurface(
                                  radius: 999,
                                  height: 32,
                                  onMedia: immersive,
                                  focused: immersive,
                                  padding: const EdgeInsets.symmetric(horizontal: 11),
                                  tooltip: immersive ? '退出全屏沉浸 (F / Esc)' : '全屏沉浸阅读 (F)',
                                  onTap: () {
                                    ctrl.setComicImmersive(!immersive);
                                    _flashHud();
                                  },
                                  child: Row(
                                    mainAxisSize: MainAxisSize.min,
                                    children: [
                                      Icon(
                                        immersive ? Icons.fullscreen_exit_rounded : Icons.fullscreen_rounded,
                                        size: 16,
                                        color: immersive ? c.accent : c.text,
                                      ),
                                      const SizedBox(width: 4),
                                      Text(
                                        immersive ? '退出全屏' : '全屏',
                                        style: TextStyle(
                                          color: immersive ? c.accent : c.text,
                                          fontSize: 12,
                                          fontWeight: FontWeight.w700,
                                        ),
                                      ),
                                    ],
                                  ),
                                ),
                                if (immersive && !Platform.isMacOS) ...[
                                  const SizedBox(width: 10),
                                  WindowCaptionButtons(ctrl: ctrl, onMedia: true),
                                ],
                              ],
                            ),
                          ),
                        ],
                      ),
                    ),
                  ),
                ),
              ),

              // Bottom Floating Reader Dock (Prev/Next Page & Chapter, Auto-Play, Reading Mode, Keyboard Hint)
              Positioned(
                bottom: 16,
                left: 0,
                right: 0,
                child: IgnorePointer(
                  ignoring: !showChrome,
                  child: AnimatedOpacity(
                    opacity: showChrome ? 1.0 : 0.0,
                    duration: const Duration(milliseconds: 180),
                    child: Center(
                      child: YMDockSurface(
                        radius: 999,
                        padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 7),
                        child: Row(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            YMControlSurface(
                              radius: 999,
                              height: 30,
                              padding: const EdgeInsets.symmetric(horizontal: 10),
                              tooltip: '上一话 ([)',
                              onTap: () => ctrl.loadComicChapter(ctrl.activeComicChapterIndex - 1),
                              child: Center(widthFactor: 1.0, child: Text('上一话', style: TextStyle(color: c.text, fontSize: 12))),
                            ),
                            const SizedBox(width: 6),
                            YMControlSurface(
                              circle: true,
                              width: 30,
                              height: 30,
                              tooltip: (_mode == _ComicMode.dual && ctrl.comicRtl)
                                  ? '上一页 (→ / ↑ / PgUp)'
                                  : '上一页 (← / ↑ / PgUp)',
                              onTap: () => _stepPage(-1),
                              child: Icon(Icons.chevron_left_rounded, size: 18, color: c.text),
                            ),
                            const SizedBox(width: 6),
                            YMControlSurface(
                              radius: 999,
                              height: 30,
                              focused: _autoPlaying,
                              padding: const EdgeInsets.symmetric(horizontal: 11),
                              tooltip: '自动翻页 / 自动滚屏 (Space)',
                              onTap: _toggleAutoPlay,
                              child: Row(
                                mainAxisSize: MainAxisSize.min,
                                children: [
                                  Icon(
                                    _autoPlaying ? Icons.pause_rounded : Icons.play_arrow_rounded,
                                    size: 15,
                                    color: _autoPlaying ? c.accent : c.text,
                                  ),
                                  const SizedBox(width: 4),
                                  Text(
                                    _autoPlaying ? '暂停自动' : '自动播放',
                                    style: TextStyle(
                                      color: _autoPlaying ? c.accent : c.text,
                                      fontSize: 12,
                                      fontWeight: FontWeight.w700,
                                    ),
                                  ),
                                ],
                              ),
                            ),
                            const SizedBox(width: 4),
                            YMControlSurface(
                              radius: 999,
                              height: 30,
                              padding: const EdgeInsets.symmetric(horizontal: 9),
                              tooltip: '点击切换自动播放速度',
                              onTap: _cycleAutoSpeed,
                              child: Center(
                                widthFactor: 1.0,
                                child: Text(
                                  '${_autoIntervalSec}s',
                                  style: IdjFonts.monoStyle(color: c.secondary, fontSize: 11.5, fontWeight: FontWeight.w700),
                                ),
                              ),
                            ),
                            const SizedBox(width: 6),
                            YMControlSurface(
                              circle: true,
                              width: 30,
                              height: 30,
                              tooltip: (_mode == _ComicMode.dual && ctrl.comicRtl)
                                  ? '下一页 (← / ↓ / PgDn)'
                                  : '下一页 (→ / ↓ / PgDn)',
                              onTap: () => _stepPage(1),
                              child: Icon(Icons.chevron_right_rounded, size: 18, color: c.text),
                            ),
                            const SizedBox(width: 10),
                            YMSegmentedTabs(
                              labels: const ['单页', '双页', '条漫'],
                              selectedIndex: _mode.index,
                              onChanged: (i) => _setMode(_ComicMode.values[i]),
                              height: 30,
                            ),
                            if (_mode == _ComicMode.dual) ...[
                              const SizedBox(width: 6),
                              YMControlSurface(
                                radius: 999,
                                height: 30,
                                padding: const EdgeInsets.symmetric(horizontal: 9),
                                tooltip: '切换日漫右翻/左翻方向',
                                onTap: () => ctrl.setComicRtl(!ctrl.comicRtl),
                                child: Center(
                                  widthFactor: 1.0,
                                  child: Text(
                                    ctrl.comicRtl ? '日漫 RTL' : '左→右',
                                    style: TextStyle(color: c.secondary, fontSize: 11.5, fontWeight: FontWeight.w600),
                                  ),
                                ),
                              ),
                            ],
                            const SizedBox(width: 8),
                            YMControlSurface(
                              radius: 999,
                              height: 30,
                              focused: true,
                              padding: const EdgeInsets.symmetric(horizontal: 10),
                              tooltip: '下一话 (])',
                              onTap: () => ctrl.loadComicChapter(ctrl.activeComicChapterIndex + 1),
                              child: Center(
                                widthFactor: 1.0,
                                child: Text('下一话', style: TextStyle(color: c.accent, fontSize: 12, fontWeight: FontWeight.w700)),
                              ),
                            ),
                          ],
                        ),
                      ),
                    ),
                  ),
                ),
              ),

              // Slide-out Chapter Directory Drawer
              AnimatedPositioned(
                duration: const Duration(milliseconds: 220),
                curve: Curves.easeOutCubic,
                top: immersive ? 58 : 102,
                bottom: 72,
                right: _showChapterDrawer ? 20 : -320,
                width: 286,
                child: YMDockSurface(
                  radius: 18,
                  padding: const EdgeInsets.all(14),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Row(
                        children: [
                          Text('章节目录 (${detail.chapters.length})',
                              style: TextStyle(color: c.text, fontSize: 14, fontWeight: FontWeight.w800)),
                          const Spacer(),
                          IconButton(
                            visualDensity: VisualDensity.compact,
                            onPressed: () => setState(() => _showChapterDrawer = false),
                            icon: Icon(Icons.close_rounded, color: c.secondary, size: 17),
                          ),
                        ],
                      ),
                      const SizedBox(height: 8),
                      Expanded(
                        child: ListView.separated(
                          itemCount: detail.chapters.length,
                          separatorBuilder: (_, _) => Divider(color: c.hairline, height: 1),
                          itemBuilder: (_, i) {
                            final ch = detail.chapters[i];
                            final on = i == ctrl.activeComicChapterIndex;
                            return ListTile(
                              dense: true,
                              contentPadding: const EdgeInsets.symmetric(horizontal: 8),
                              title: Text(
                                ch.name,
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                                style: TextStyle(
                                  color: on ? c.accent : c.text,
                                  fontSize: 13,
                                  fontWeight: on ? FontWeight.w800 : FontWeight.w500,
                                ),
                              ),
                              trailing: on ? Icon(Icons.check_rounded, color: c.accent, size: 16) : null,
                              onTap: () {
                                setState(() => _showChapterDrawer = false);
                                ctrl.loadComicChapter(i);
                              },
                            );
                          },
                        ),
                      ),
                    ],
                  ),
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }

  Widget _buildComicCanvas(IdjColors c, AppController ctrl, int totalSlides) {
    if (_mode == _ComicMode.webtoon) {
      // Lazy-loaded vertical webtoon with FIXED minimum placeholder height so ListView
      // NEVER mounts or fires requests for the whole book at once (eliminates flashing & spoilers!)
      return Center(
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 820),
          child: ListView.builder(
            controller: _scrollCtrl,
            scrollCacheExtent: const ScrollCacheExtent.pixels(2600),
            addAutomaticKeepAlives: false,
            itemCount: ctrl.comicImages.length,
            itemBuilder: (_, i) {
              if (i > _maxWebtoonBuiltIdx) {
                _maxWebtoonBuiltIdx = i;
                WidgetsBinding.instance.addPostFrameCallback((_) {
                  if (mounted) _prefetchWindow(i);
                });
              }
              return _LazyComicPage(
                key: ValueKey('comic_wt_${ctrl.activeComicChapterIndex}_$i'),
                url: ctrl.comicImages[i].displayUrl,
                pageNumber: i + 1,
                webtoon: true,
              );
            },
          ),
        ),
      );
    }

    // Single-Page or Dual-Page spread inside PageView.builder: strictly loads visible slide + 2 ahead!
    return Listener(
      onPointerSignal: (sig) {
        if (sig is PointerScrollEvent) {
          final now = DateTime.now();
          if (now.difference(_lastWheelTurnAt).inMilliseconds < 220) return;
          if (sig.scrollDelta.dy > 36) {
            _lastWheelTurnAt = now;
            _goToSlide(_currentPage + 1);
          } else if (sig.scrollDelta.dy < -36) {
            _lastWheelTurnAt = now;
            _goToSlide(_currentPage - 1);
          }
        }
      },
      child: Stack(
        fit: StackFit.expand,
        children: [
          PageView.builder(
            controller: _pageCtrl,
            reverse: _mode == _ComicMode.dual && ctrl.comicRtl,
            itemCount: totalSlides,
            onPageChanged: (idx) {
              setState(() => _currentPage = idx);
              _prefetchWindow(idx);
            },
            itemBuilder: (_, slideIdx) {
              if (_mode == _ComicMode.single) {
                return Center(
                  child: _LazyComicPage(
                    key: ValueKey('comic_sp_${ctrl.activeComicChapterIndex}_$slideIdx'),
                    url: ctrl.comicImages[slideIdx].displayUrl,
                    pageNumber: slideIdx + 1,
                    webtoon: false,
                  ),
                );
              }
              final first = ctrl.comicImages[slideIdx * 2];
              final second = slideIdx * 2 + 1 < ctrl.comicImages.length
                  ? ctrl.comicImages[slideIdx * 2 + 1]
                  : null;
              final leftImg = ctrl.comicRtl ? second : first;
              final rightImg = ctrl.comicRtl ? first : second;
              return Row(
                mainAxisAlignment: MainAxisAlignment.center,
                children: [
                  if (leftImg != null)
                    Expanded(
                      child: Align(
                        alignment: Alignment.centerRight,
                        child: _LazyComicPage(
                          key: ValueKey('comic_dp_${ctrl.activeComicChapterIndex}_${slideIdx}_L'),
                          url: leftImg.displayUrl,
                          pageNumber: slideIdx * 2 + (ctrl.comicRtl ? 2 : 1),
                          webtoon: false,
                        ),
                      ),
                    ),
                  if (leftImg != null && rightImg != null) const SizedBox(width: 6),
                  if (rightImg != null)
                    Expanded(
                      child: Align(
                        alignment: Alignment.centerLeft,
                        child: _LazyComicPage(
                          key: ValueKey('comic_dp_${ctrl.activeComicChapterIndex}_${slideIdx}_R'),
                          url: rightImg.displayUrl,
                          pageNumber: slideIdx * 2 + (ctrl.comicRtl ? 1 : 2),
                          webtoon: false,
                        ),
                      ),
                    ),
                ],
              );
            },
          ),
          // Subtle click-to-turn zones on left/right edges
          Positioned(
            left: 0,
            top: 64,
            bottom: 64,
            width: 84,
            child: MouseRegion(
              cursor: SystemMouseCursors.click,
              child: GestureDetector(
                behavior: HitTestBehavior.translucent,
                onTap: () => _goToSlide(_currentPage + (_mode == _ComicMode.dual && ctrl.comicRtl ? 1 : -1)),
              ),
            ),
          ),
          Positioned(
            right: 0,
            top: 64,
            bottom: 64,
            width: 84,
            child: MouseRegion(
              cursor: SystemMouseCursors.click,
              child: GestureDetector(
                behavior: HitTestBehavior.translucent,
                onTap: () => _goToSlide(_currentPage + (_mode == _ComicMode.dual && ctrl.comicRtl ? -1 : 1)),
              ),
            ),
          ),
        ],
      ),
    );
  }
}

/// Fixed-placeholder lazy comic page image: prevents height=0 collapse in ListView so
/// Flutter never floods all 60 pages concurrently or flashes out-of-order pages!
class _LazyComicPage extends StatelessWidget {
  final String url;
  final int pageNumber;
  final bool webtoon;

  const _LazyComicPage({
    super.key,
    required this.url,
    required this.pageNumber,
    required this.webtoon,
  });

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    final img = Image.network(
      url,
      fit: webtoon ? BoxFit.fitWidth : BoxFit.contain,
      gaplessPlayback: true,
      filterQuality: FilterQuality.medium,
      frameBuilder: (_, child, frame, wasSync) {
        if (wasSync || frame != null) {
          return child;
        }
        return _buildPlaceholder(c);
      },
      loadingBuilder: (_, child, progress) {
        if (progress == null) return child;
        return _buildPlaceholder(c, progress: progress);
      },
      errorBuilder: (_, _, _) => Container(
        height: webtoon ? 420 : double.infinity,
        color: c.surface,
        alignment: Alignment.center,
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(Icons.broken_image_outlined, color: c.tertiary, size: 28),
            const SizedBox(height: 6),
            Text('第 $pageNumber 页加载失败', style: TextStyle(color: c.tertiary, fontSize: 12.5)),
          ],
        ),
      ),
    );
    if (webtoon) {
      return Padding(
        padding: const EdgeInsets.only(bottom: 4),
        child: img,
      );
    }
    return img;
  }

  Widget _buildPlaceholder(IdjColors c, {ImageChunkEvent? progress}) {
    final pct = (progress != null && (progress.expectedTotalBytes ?? 0) > 0)
        ? ((progress.cumulativeBytesLoaded / progress.expectedTotalBytes!) * 100).round()
        : null;
    return Container(
      height: webtoon ? 920 : 620,
      width: webtoon ? double.infinity : 460,
      color: c.surface.withValues(alpha: 0.65),
      alignment: Alignment.center,
      child: Column(
        mainAxisSize: MainAxisSize.min,
        children: [
          YMSkeletonBox(width: 140, height: 12, radius: 999),
          const SizedBox(height: 12),
          Text(
            pct != null ? '第 $pageNumber 页 · $pct%' : '正在加载第 $pageNumber 页…',
            style: IdjFonts.monoStyle(color: c.tertiary, fontSize: 12),
          ),
        ],
      ),
    );
  }
}
