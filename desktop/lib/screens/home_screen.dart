import 'dart:io';
import 'package:file_picker/file_picker.dart';
import 'package:material_ui/material_ui.dart';
import '../core/app_controller.dart';
import '../core/models.dart';
import '../theme/doodle_kit.dart';
import '../theme/idj_theme.dart';
import '../theme/motion_kit.dart';
import '../theme/skeleton_kit.dart';
import '../widgets/desktop_chrome.dart';
import '../widgets/hero_poster_module.dart';
import 'detail_actor_screens.dart';

class HomeScreen extends StatefulWidget {
  final AppController ctrl;
  const HomeScreen({super.key, required this.ctrl});

  @override
  State<HomeScreen> createState() => _HomeScreenState();
}

class _HomeScreenState extends State<HomeScreen> {
  final _quickUrlCtrl = TextEditingController();
  final _scrollCtrl = ScrollController();
  int _heroIdx = 0;
  final ValueNotifier<bool> _showBackToTop = ValueNotifier<bool>(false);

  @override
  void initState() {
    super.initState();
    _scrollCtrl.addListener(_onScroll);
  }

  void _onScroll() {
    if (!_scrollCtrl.hasClients) return;
    final showTop = _scrollCtrl.offset > 420;
    if (showTop != _showBackToTop.value) {
      _showBackToTop.value = showTop;
    }
    if (_scrollCtrl.position.pixels > _scrollCtrl.position.maxScrollExtent - 360) {
      widget.ctrl.loadMoreHome();
    }
  }

  @override
  void dispose() {
    _showBackToTop.dispose();
    _scrollCtrl.dispose();
    _quickUrlCtrl.dispose();
    super.dispose();
  }

  Future<void> _pickLocalPluginOrBackup() async {
    final res = await FilePicker.platform.pickFiles(
      type: Platform.isMacOS ? FileType.any : FileType.custom,
      allowedExtensions: Platform.isMacOS ? null : ['idjplugin', 'idjbackup', 'json', 'txt', 'js', 'm3u', 'm3u8', 'mp4', 'mkv'],
    );
    final path = res?.files.single.path;
    if (path != null) {
      await widget.ctrl.handleDroppedFile(path);
    }
  }

  String _shortCatLabel(CategoryDef cat, bool hasGroups) =>
      hasGroups ? cat.shortDisplayName : cat.name;

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    final ctrl = widget.ctrl;
    final sources = ctrl.videoSources;
    // Same window-derived metrics the shell sizes the titlebar/rail with,
    // so the frozen folder strip sits exactly under the titlebar.
    final metrics = IdjLayout.of(context);

    if (sources.isEmpty) {
      if (ctrl.allVideoSources.isNotEmpty) {
        return _buildAllSourcesFoldedState(c, ctrl, metrics);
      }
      return _buildCleanEmptyShell(context, c, ctrl, metrics);
    }

    final heroPicks = ctrl.homeItems.take(5).toList();
    final heroSrcName = ctrl.videoSources
        .where((s) => s.$1 == ctrl.activeSourceId)
        .map((s) => s.$2)
        .firstOrNull;
    final safeHeroIdx = heroPicks.isEmpty ? 0 : (_heroIdx % heroPicks.length);
    final groups = ctrl.homeGroups;
    final subCats = ctrl.visibleHomeSubCategories;
    final activeCat = subCats.where((e) => e.id == ctrl.activeCategoryId).firstOrNull ?? subCats.firstOrNull;
    final isRankBoard = activeCat?.isRank == true;

    return LayoutBuilder(
      builder: (context, box) {
        final cols = box.maxWidth >= 1360 ? 6 : (box.maxWidth >= 1040 ? 5 : 4);
        // Continue-watching covers stay compact: 6 small cards visible
        // (5/4 on narrower windows), the rest reachable by scrolling right.
        final continueCols = box.maxWidth >= 1200 ? 6 : (box.maxWidth >= 900 ? 5 : 4);
        final continueContentW = box.maxWidth - metrics.contentLeft - metrics.contentRight;
        final continueCardW = (continueContentW - (continueCols - 1) * 12) / continueCols;
        final continueCardH = continueCardW / 1.65;
        final activeFolder = ctrl.activeHomeFolder;
        final folderItem = activeFolder == null
            ? null
            : ctrl.homeTopBarItems.where((x) => x.kind == 'folder' && x.id == activeFolder.id).firstOrNull;
        // Frozen folder strip: the folder member bar lives OUTSIDE the
        // scrolling list, pinned directly under the (adaptive-height)
        // titlebar, so it never scrolls away and never overlaps the bar.
        // Column: titlebar spacer / folder strip / Expanded scroll content.
        return Column(
          children: [
            SizedBox(height: metrics.titlebarHeight),
            if (folderItem != null && folderItem.members.isNotEmpty)
              _buildFolderStrip(context, c, ctrl, folderItem, metrics),
            Expanded(
              child: Stack(
                children: [
                  CustomScrollView(
              controller: _scrollCtrl,
              slivers: [
            // Full-bleed Ambient Cinema Hero Stage + Crisp Native-Ratio Portrait Poster Deck
            SliverToBoxAdapter(
              child: HeroPosterModule(
                picks: heroPicks,
                activeIdx: safeHeroIdx,
                viewportWidth: box.maxWidth,
                leftInset: metrics.contentLeft,
                sourceName: heroSrcName,
                loading: ctrl.loadingHome,
                showEmptyStage: true,
                onSelect: (i) => setState(() => _heroIdx = i),
                onPlay: ctrl.openMedia,
                onOpenDetail: ctrl.openDetail,
                isFavorited: (item) => ctrl.isFavorited(item.sid),
                onToggleFavorite: ctrl.toggleFavoriteItem,
              ),
            ),

            // Grouped Board Tabs (e.g. 全部 / 真人剧 / 漫剧 / AI剧) + Quick Jump to 筛选 & 剧星榜
            if (groups.isNotEmpty || ctrl.filterCapablePlugins.isNotEmpty || ctrl.peopleRankPlugins.isNotEmpty)
              SliverToBoxAdapter(
                child: Padding(
                  padding: EdgeInsets.fromLTRB(metrics.contentLeft, 14, metrics.contentRight, 4),
                  child: Row(
                    children: [
                      if (groups.isNotEmpty)
                        Expanded(
                          child: HorizontalWheelScrollView(
                            height: 42,
                            child: IdjSlidingCapsuleTabs(
                              itemCount: groups.length,
                              selectedIndex: groups.indexOf(ctrl.activeHomeGroup ?? groups.first).clamp(0, groups.length - 1),
                              height: 34,
                              spacing: 6,
                              capsuleColor: c.accentSoft,
                              capsuleBorderColor: c.accentLine,
                              itemBuilder: (idx, on) {
                                final g = groups[idx];
                                return MouseRegion(
                                  cursor: SystemMouseCursors.click,
                                  child: GestureDetector(
                                    behavior: HitTestBehavior.opaque,
                                    onTap: () {
                                      setState(() => _heroIdx = 0);
                                      ctrl.selectHomeGroup(g);
                                    },
                                    child: Container(
                                      height: 34,
                                      padding: const EdgeInsets.symmetric(horizontal: 14),
                                      alignment: Alignment.center,
                                      child: Text(
                                        g,
                                        style: TextStyle(
                                          color: on ? c.text : c.secondary,
                                          fontSize: 13.5,
                                          fontWeight: on ? FontWeight.w800 : FontWeight.w600,
                                        ),
                                      ),
                                    ),
                                  ),
                                );
                              },
                            ),
                          ),
                        )
                      else
                        const Spacer(),
                      if (ctrl.filterCapablePlugins.isNotEmpty) ...[
                        const SizedBox(width: 8),
                        YMControlSurface(
                          radius: 999,
                          height: 32,
                          padding: const EdgeInsets.symmetric(horizontal: 12),
                          onTap: () {
                            ctrl.setDiscoverMode(1);
                            ctrl.setTab(NavTab.discover);
                          },
                          child: Row(
                            mainAxisSize: MainAxisSize.min,
                            children: [
                              Icon(Icons.tune_rounded, size: 14, color: c.accent),
                              const SizedBox(width: 5),
                              Text('多维筛选', style: TextStyle(color: c.text, fontSize: 12.5, fontWeight: FontWeight.w600)),
                            ],
                          ),
                        ),
                      ],
                      if (ctrl.peopleRankPlugins.isNotEmpty) ...[
                        const SizedBox(width: 8),
                        YMControlSurface(
                          radius: 999,
                          height: 32,
                          padding: const EdgeInsets.symmetric(horizontal: 12),
                          onTap: () {
                            ctrl.setDiscoverMode(2);
                            ctrl.setTab(NavTab.discover);
                          },
                          child: Row(
                            mainAxisSize: MainAxisSize.min,
                            children: [
                              Icon(Icons.workspace_premium_rounded, size: 14, color: c.accentWarm),
                              const SizedBox(width: 5),
                              Text('剧星榜', style: TextStyle(color: c.text, fontSize: 12.5, fontWeight: FontWeight.w600)),
                            ],
                          ),
                        ),
                      ],
                    ],
                  ),
                ),
              ),

            // Sub-category / Board chips (热播 / 推荐 / 新剧 / 热搜 / 必看 / 收藏 / 臻果 / 预约)
            if (subCats.isNotEmpty)
              SliverToBoxAdapter(
                child: Padding(
                  padding: EdgeInsets.fromLTRB(metrics.contentLeft, 10, metrics.contentRight, 4),
                  child: HorizontalWheelScrollView(
                    height: 36,
                    child: Row(
                      children: List.generate(subCats.length, (i) {
                        final cat = subCats[i];
                        final active = activeCat?.id == cat.id;
                        return Padding(
                          padding: EdgeInsets.only(right: i < subCats.length - 1 ? 8 : 0),
                          child: YMControlSurface(
                            radius: 999,
                            focused: active,
                            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 7),
                            onTap: () {
                              setState(() => _heroIdx = 0);
                              ctrl.selectHomeCategory(cat.id);
                            },
                            child: Text(
                              _shortCatLabel(cat, groups.isNotEmpty),
                              style: TextStyle(
                                color: active ? c.accent : c.secondary,
                                fontSize: 13,
                                fontWeight: active ? FontWeight.w700 : FontWeight.w500,
                              ),
                            ),
                          ),
                        );
                      }),
                    ),
                  ),
                ),
              ),

            // Continue Watching strip
            if (ctrl.history.isNotEmpty)
              SliverToBoxAdapter(
                child: Padding(
                  padding: EdgeInsets.fromLTRB(metrics.contentLeft, 22, metrics.contentRight, 8),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      YMDoodleSectionHeader(
                        title: '继续观看',
                        note: '${ctrl.history.length} 部记录',
                        trailing: MouseRegion(
                          cursor: SystemMouseCursors.click,
                          child: GestureDetector(
                            onTap: () => ctrl.setTab(NavTab.plugins),
                            child: Text('全部历史 →', style: TextStyle(color: c.secondary, fontSize: 12.5)),
                          ),
                        ),
                      ),
                      const SizedBox(height: 14),
                      // All history entries in one row: wheel / drag /
                      // edge arrows scroll right past the visible cards.
                      HorizontalWheelScrollView(
                        height: continueCardH,
                        padding: EdgeInsets.zero,
                        child: Row(
                          children: [
                            for (int i = 0; i < ctrl.history.length; i++) ...[
                              if (i > 0) const SizedBox(width: 12),
                              SizedBox(
                                width: continueCardW,
                                height: continueCardH,
                                child: _ContinueCard(
                                  item: ctrl.history[i],
                                  onTap: () {
                                    final h = ctrl.history[i];
                                    ctrl.openMedia(MediaItem(
                                      id: h.sid.contains(':') ? h.sid.split(':').sublist(1).join(':') : h.sid,
                                      pluginId: h.pluginId,
                                      title: h.title,
                                      cover: h.cover,
                                    ));
                                  },
                                ),
                              ),
                            ],
                          ],
                        ),
                      ),
                    ],
                  ),
                ),
              ),

            // Poster Wall Header
            SliverToBoxAdapter(
              child: Padding(
                padding: EdgeInsets.fromLTRB(metrics.contentLeft, 16, metrics.contentRight, 12),
                child: YMDoodleSectionHeader(
                  title: activeCat?.name ?? '精选片库',
                  note: ctrl.homeItems.isNotEmpty ? '${ctrl.homeItems.length} 部' : null,
                ),
              ),
            ),

            if (ctrl.loadingHome)
              SliverToBoxAdapter(
                child: YMPosterGridSkeleton(
                  columns: cols,
                  count: cols * 2,
                  aspectRatio: 0.57,
                  padding: EdgeInsets.fromLTRB(metrics.contentLeft, 0, metrics.contentRight, 48),
                ),
              )
            else if (ctrl.homeError != null)
              SliverToBoxAdapter(
                child: Padding(
                  padding: EdgeInsets.fromLTRB(metrics.contentLeft, 20, metrics.contentRight, 40),
                  child: YMControlSurface(
                    radius: 16,
                    padding: const EdgeInsets.all(20),
                    child: Builder(
                      builder: (context) {
                        final err = ctrl.homeError!;
                        final activePl = ctrl.plugins.where((p) => p.id == ctrl.activeSourceId).firstOrNull;
                        final showCookieBtn = activePl != null &&
                            activePl.supportsCookieImport &&
                            (err.contains('E_CF_REQUIRED') || err.contains('Cloudflare'));
                        return Row(
                          children: [
                            Icon(Icons.error_outline, color: c.danger, size: 20),
                            const SizedBox(width: 12),
                            Expanded(
                              child: Text(err, style: TextStyle(color: c.text, fontSize: 13.5)),
                            ),
                            if (showCookieBtn) ...[
                              const SizedBox(width: 10),
                              YMAsyncButton(
                                label: '导入 Cookie',
                                icon: Icons.cookie_outlined,
                                focused: true,
                                height: 34,
                                onPressed: () async {
                                  final ok = await showDialog<bool>(
                                    context: context,
                                    builder: (_) => QrLoginDialog(
                                      ctrl: ctrl,
                                      pluginId: activePl.id,
                                      pluginName: activePl.name,
                                      allowsLogin: activePl.allowsLogin,
                                      supportsQr: activePl.supportsQrLogin,
                                      loginUrl: activePl.resolvedLoginUrl,
                                    ),
                                  );
                                  if (ok == true && ctrl.activeSourceId != null) {
                                    await ctrl.selectHomeSource(ctrl.activeSourceId!);
                                  }
                                },
                              ),
                            ],
                            const SizedBox(width: 10),
                            YMAsyncButton(
                              label: '重试',
                              loadingLabel: '加载中…',
                              focused: !showCookieBtn,
                              height: 34,
                              loading: ctrl.loadingHome,
                              onPressed: () async {
                                if (ctrl.activeSourceId != null) {
                                  await ctrl.selectHomeSource(ctrl.activeSourceId!);
                                }
                              },
                            ),
                          ],
                        );
                      },
                    ),
                  ),
                ),
              )
            else ...[
              SliverPadding(
                padding: EdgeInsets.fromLTRB(metrics.contentLeft, 0, metrics.contentRight, 24),
                sliver: SliverGrid(
                  delegate: SliverChildBuilderDelegate(
                    (_, i) => MediaPosterCard(
                      item: ctrl.homeItems[i],
                      rank: isRankBoard ? (ctrl.homeItems[i].rank ?? (i + 1)) : null,
                      onTap: () => ctrl.openDetail(ctrl.homeItems[i]),
                    ),
                    childCount: ctrl.homeItems.length,
                  ),
                  gridDelegate: SliverGridDelegateWithFixedCrossAxisCount(
                    crossAxisCount: cols,
                    crossAxisSpacing: 16,
                    mainAxisSpacing: 22,
                    childAspectRatio: 0.57,
                  ),
                ),
              ),
              SliverToBoxAdapter(
                child: Padding(
                  padding: EdgeInsets.fromLTRB(metrics.contentLeft, 4, metrics.contentRight, 108),
                  child: Center(
                    child: ctrl.loadingMoreHome
                        ? const YMLoadMoreSkeletonPill(label: '正在加载更多剧集…')
                        : ctrl.homeHasMore
                            ? YMControlSurface(
                                radius: 999,
                                padding: const EdgeInsets.symmetric(horizontal: 22, vertical: 10),
                                onTap: ctrl.loadMoreHome,
                                child: Text('加载更多剧集', style: TextStyle(color: c.text, fontSize: 13, fontWeight: FontWeight.w600)),
                              )
                            : Text(
                                ctrl.homeItems.isEmpty ? '当前分类暂无剧集' : '已加载全部内容',
                                style: TextStyle(color: c.tertiary, fontSize: 12),
                              ),
                  ),
                ),
              ),
            ],
          ],
        ),
            Positioned(
              right: 26,
              bottom: 26,
              child: Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  ValueListenableBuilder<bool>(
                    valueListenable: _showBackToTop,
                    builder: (_, showTop, _) => AnimatedSwitcher(
                      duration: const Duration(milliseconds: 220),
                      transitionBuilder: (child, anim) => FadeTransition(
                        opacity: anim,
                        child: ScaleTransition(scale: Tween<double>(begin: 0.84, end: 1.0).animate(anim), child: child),
                      ),
                      child: showTop
                          ? Padding(
                              key: const ValueKey('backToTop'),
                              padding: const EdgeInsets.only(bottom: 10),
                              child: YMControlSurface(
                                radius: 999,
                                width: 44,
                                height: 44,
                                tooltip: '返回顶部',
                                onTap: () {
                                  if (_scrollCtrl.hasClients) {
                                    _scrollCtrl.animateTo(
                                      0,
                                      duration: const Duration(milliseconds: 280),
                                      curve: Curves.easeOutCubic,
                                    );
                                  }
                                },
                                child: Center(
                                  child: Icon(Icons.vertical_align_top_rounded, size: 20, color: c.text),
                                ),
                              ),
                            )
                          : const SizedBox.shrink(key: ValueKey('noBackToTop')),
                    ),
                  ),
                  YMControlSurface(
                    radius: 999,
                    width: 44,
                    height: 44,
                    tooltip: '刷新列表',
                    onTap: () {
                      if (_scrollCtrl.hasClients) {
                        _scrollCtrl.animateTo(
                          0,
                          duration: const Duration(milliseconds: 240),
                          curve: Curves.easeOutCubic,
                        );
                      }
                      final catId = activeCat?.id ?? ctrl.activeCategoryId;
                      if (catId != null && catId.isNotEmpty) {
                        ctrl.selectHomeCategory(catId);
                      } else if (ctrl.activeSourceId != null) {
                        ctrl.selectHomeSource(ctrl.activeSourceId!);
                      }
                    },
                    child: Center(
                      child: ctrl.loadingHome
                          ? SizedBox(
                              width: 17,
                              height: 17,
                              child: CircularProgressIndicator(strokeWidth: 2, color: c.text),
                            )
                          : Icon(Icons.refresh_rounded, size: 20, color: c.text),
                    ),
                  ),
                ],
              ),
            ),
                ],
              ),
            ),
          ],
        );
      },
    );
  }

  /// Active-folder member strip, frozen directly under the titlebar.
  /// Opaque mode-following background, left edge aligned with the
  /// titlebar logo's left edge, horizontal scrolling
  /// retained; remembers the last active source, right-click member menu.
  Widget _buildFolderStrip(
    BuildContext context,
    IdjColors c,
    AppController ctrl,
    ({String kind, String id, String label, int count, String icon, List<(String, String, String)> members}) folderItem,
    IdjLayoutMetrics metrics,
  ) {
    final w = metrics.size.width;
    return DecoratedBox(
      decoration: BoxDecoration(
        color: c.bg,
        border: Border(bottom: BorderSide(color: c.hairline)),
      ),
      child: Padding(
        padding: EdgeInsets.fromLTRB(
          metrics.logoLeft,
          metrics.folderStripTopPadding,
          metrics.contentRight,
          metrics.folderStripBottomPadding,
        ),
        child: HorizontalWheelScrollView(
          height: metrics.folderStripInnerHeight,
          child: Row(
            mainAxisAlignment: MainAxisAlignment.start,
            children: [
              Container(
                padding: const EdgeInsets.only(right: 10),
                child: Row(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Icon(Icons.folder_open_rounded, size: 16, color: c.accent),
                    const SizedBox(width: 5),
                    ConstrainedBox(
                      constraints: BoxConstraints(maxWidth: (w * 0.16).clamp(110.0, 200.0)),
                      child: Text(
                        '${folderItem.label}:',
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(
                          color: c.text,
                          fontSize: metrics.folderFontSize,
                          fontWeight: IdjLayout.folderFontWeight,
                        ),
                      ),
                    ),
                  ],
                ),
              ),
              ...folderItem.members.map((m) {
                final mOn = ctrl.activeSourceId == m.$1;
                return Padding(
                  padding: const EdgeInsets.only(right: 7),
                  child: GestureDetector(
                    onSecondaryTapDown: (d) async {
                      final act = await showIdjCornerMenu<String>(
                        context: context,
                        globalPosition: d.globalPosition,
                        backgroundColor: c.elevated,
                        borderColor: c.hairline,
                        entries: [
                          IdjCornerMenuEntry(
                            value: 'out',
                            child: Text('移出文件夹到顶栏', style: TextStyle(color: c.text, fontSize: 12.8)),
                          ),
                          const IdjCornerMenuEntry(
                            value: 'disable',
                            child: Text('停用该片源', style: TextStyle(color: Color(0xFFFF453A), fontSize: 12.8)),
                          ),
                        ],
                      );
                      if (act == 'out') {
                        await ctrl.removeSourceFromHomeFolder(m.$1);
                      } else if (act == 'disable') {
                        await ctrl.disableSourceById(m.$1);
                      }
                    },
                    child: YMControlSurface(
                      radius: 999,
                      focused: mOn,
                      padding: EdgeInsets.symmetric(horizontal: (w * 0.01).clamp(10.0, 13.0), vertical: 6),
                      onTap: () {
                        setState(() => _heroIdx = 0);
                        ctrl.selectSourceInFolder(folderItem.id, m.$1);
                      },
                      child: ConstrainedBox(
                        constraints: BoxConstraints(maxWidth: (w * 0.16).clamp(110.0, 200.0)),
                        child: Text(
                          m.$2,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: TextStyle(
                            color: mOn ? c.accent : c.secondary,
                            fontSize: 12.5,
                            fontWeight: mOn ? FontWeight.w700 : FontWeight.w500,
                          ),
                        ),
                      ),
                    ),
                  ),
                );
              }),
              YMControlSurface(
                radius: 999,
                padding: const EdgeInsets.symmetric(horizontal: 11, vertical: 6),
                onTap: () {
                  ctrl.editingHomeFolderId = folderItem.id;
                  ctrl.setSourceManageOpen(true);
                },
                child: Text('+ 管理组', style: TextStyle(color: c.secondary, fontSize: 12, fontWeight: FontWeight.w600)),
              ),
            ],
          ),
        ),
      ),
    );
  }

  Widget _buildAllSourcesFoldedState(IdjColors c, AppController ctrl, IdjLayoutMetrics metrics) {
    return Padding(
      padding: EdgeInsets.only(top: metrics.titlebarHeight, left: metrics.contentLeft),
      child: Center(
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 460),
        child: YMDockSurface(
          radius: 20,
          padding: const EdgeInsets.all(26),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              Icon(Icons.visibility_off_outlined, color: c.accent, size: 34),
              const SizedBox(height: 12),
              Text('已收起全部首页顶栏片源',
                  style: TextStyle(color: c.text, fontSize: 17, fontWeight: FontWeight.w800)),
              const SizedBox(height: 6),
              Text(
                '当前共安装 ${ctrl.allVideoSources.length} 个片源，全局搜索仍可正常使用；你可以随时恢复或挑选常驻片源。',
                textAlign: TextAlign.center,
                style: TextStyle(color: c.secondary, fontSize: 13, height: 1.5),
              ),
              const SizedBox(height: 18),
              Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  YMControlSurface(
                    radius: 999,
                    focused: true,
                    padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 9),
                    onTap: ctrl.showAllHomeSources,
                    child: Text('恢复全部显示', style: TextStyle(color: c.accent, fontSize: 13, fontWeight: FontWeight.w700)),
                  ),
                  const SizedBox(width: 10),
                  YMControlSurface(
                    radius: 999,
                    padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 9),
                    onTap: () => ctrl.setSourceManageOpen(true),
                    child: Text('打开顶部管理', style: TextStyle(color: c.text, fontSize: 13, fontWeight: FontWeight.w600)),
                  ),
                ],
              ),
            ],
          ),
        ),
      ),
      ),
    );
  }

  Widget _buildCleanEmptyShell(BuildContext context, IdjColors c, AppController ctrl, IdjLayoutMetrics metrics) {
    return Stack(
      children: [
        Positioned(
          top: 0,
          left: 0,
          right: 0,
          height: 360,
          child: DecoratedBox(
            decoration: BoxDecoration(
              gradient: RadialGradient(
                center: const Alignment(-0.4, -0.85),
                radius: 1.2,
                colors: [c.ambientStart, c.ambientMid, c.bg.withValues(alpha: 0.0)],
              ),
            ),
          ),
        ),
        Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 680),
            child: Padding(
              padding: EdgeInsets.fromLTRB(metrics.contentLeft + 20, metrics.titlebarHeight, 48, 48),
              child: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    children: [
                      ClipRRect(
                        borderRadius: BorderRadius.circular(9),
                        child: Image.asset('assets/app_icon.png', width: 44, height: 44),
                      ),
                      const SizedBox(width: 14),
                      Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            'X短剧 桌面版',
                            style: TextStyle(
                              color: c.text,
                              fontSize: 28,
                              fontWeight: FontWeight.w800,
                              letterSpacing: -0.5,
                            ),
                          ),
                          const SizedBox(height: 2),
                          Text(
                            '纯净插件驱动空壳  ·  支持拖拽导入插件、订阅源、备份或本地视频',
                            style: TextStyle(color: c.secondary, fontSize: 13.5),
                          ),
                        ],
                      ),
                    ],
                  ),
                  const SizedBox(height: 28),
                  Row(
                    children: [
                      Expanded(
                        child: YMTextField(
                          controller: _quickUrlCtrl,
                          placeholder: '粘贴订阅地址 / .idjplugin / MusicFree / M3U 链接',
                          leadingIcon: Icons.link_rounded,
                          onSubmitted: (v) async {
                            final ok = await ctrl.importUrlSmart(v);
                            if (ok) _quickUrlCtrl.clear();
                          },
                        ),
                      ),
                      const SizedBox(width: 10),
                      ImportActionButton(
                        ctrl: ctrl,
                        label: '立即导入',
                        onTap: () async {
                          final ok = await ctrl.importUrlSmart(_quickUrlCtrl.text);
                          if (ok) _quickUrlCtrl.clear();
                        },
                      ),
                    ],
                  ),
                  if (ctrl.importingSource) ...[
                    const SizedBox(height: 10),
                    Text(
                      ctrl.importingElapsedSec >= 8
                          ? '${ctrl.importingStatusText}（${ctrl.importingElapsedSec}s · 当前网络较慢，正在等待响应…）'
                          : '${ctrl.importingStatusText}（${ctrl.importingElapsedSec}s）',
                      style: TextStyle(color: c.accent, fontSize: 12.5, fontWeight: FontWeight.w600),
                    ),
                  ],
                  const SizedBox(height: 16),
                  Wrap(
                    spacing: 10,
                    runSpacing: 10,
                    children: [
                      YMAsyncButton(
                        label: '选择本地插件 / 备份 / 视频',
                        loadingLabel: '正在解析导入…',
                        icon: Icons.folder_open_rounded,
                        radius: 12,
                        height: 40,
                        loading: ctrl.importingSource,
                        padding: const EdgeInsets.symmetric(horizontal: 14),
                        onPressed: _pickLocalPluginOrBackup,
                      ),
                      YMControlSurface(
                        radius: 12,
                        padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
                        onTap: () => ctrl.setTab(NavTab.plugins),
                        child: Row(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            Icon(Icons.tune_rounded, size: 16, color: c.secondary),
                            const SizedBox(width: 7),
                            Text('打开片源与设置', style: TextStyle(color: c.text, fontSize: 13, fontWeight: FontWeight.w600)),
                          ],
                        ),
                      ),
                    ],
                  ),
                ],
              ),
            ),
          ),
        ),
      ],
    );
  }
}

class _ContinueCard extends StatelessWidget {
  final WatchProgress item;
  final VoidCallback onTap;

  const _ContinueCard({required this.item, required this.onTap});

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    final coverCacheWidth = (320 * MediaQuery.devicePixelRatioOf(context)).round();
    return RepaintBoundary(
      child: MouseRegion(
        cursor: SystemMouseCursors.click,
        child: GestureDetector(
          onTap: onTap,
          child: ClipRRect(
            borderRadius: BorderRadius.circular(14),
            child: Stack(
              fit: StackFit.expand,
              children: [
                if (item.cover.isNotEmpty)
                  Image.network(
                    item.cover,
                    cacheWidth: coverCacheWidth,
                    fit: BoxFit.cover,
                    gaplessPlayback: true,
                    errorBuilder: (_, _, _) => Container(color: c.surface),
                  )
                else
                  Container(color: c.surface),
              DecoratedBox(
                decoration: BoxDecoration(
                  gradient: LinearGradient(
                    begin: Alignment.topCenter,
                    end: Alignment.bottomCenter,
                    colors: [Colors.transparent, Colors.black.withValues(alpha: 0.85)],
                  ),
                ),
              ),
              Positioned(
                left: 10,
                right: 10,
                bottom: 9,
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Text(
                      item.title,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(color: Colors.white, fontSize: 13.5, fontWeight: FontWeight.w700),
                    ),
                    const SizedBox(height: 2),
                    Text(
                      item.epTitle ?? '第 ${item.ep} 集',
                      style: const TextStyle(color: Color(0xCCFFFFFF), fontSize: 11.5),
                    ),
                  ],
                ),
              ),
              Positioned(
                left: 0,
                right: 0,
                bottom: 0,
                height: 3,
                child: FractionallySizedBox(
                  alignment: Alignment.centerLeft,
                  widthFactor: item.ratio.clamp(0.08, 1.0),
                  child: Container(color: c.accent),
                ),
              ),
            ],
          ),
        ),
      ),
    ),
    );
  }
}
