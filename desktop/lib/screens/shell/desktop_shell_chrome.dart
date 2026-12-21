part of '../desktop_shell.dart';

extension _DesktopShellChromeExt on _DesktopShellState {
  Widget _buildTopTitlebar(IdjColors c, AppController ctrl, bool inPlayer, IdjLayoutMetrics metrics) {
    final sources = ctrl.videoSources;
    final topItems = ctrl.homeTopBarItems;
    final allSources = ctrl.allVideoSources;
    final hiddenCount = (allSources.length - sources.length).clamp(0, 999);
    final showHomeSourceBar =
        ctrl.activeTab == NavTab.home &&
        ctrl.inspectingDetail == null &&
        ctrl.inspectingActor == null &&
        allSources.isNotEmpty;
    // TVBox 页顶栏不显示全局搜索栏，其余页面保留（Ctrl+K 不受影响）。
    final showGlobalSearch = ctrl.activeTab != NavTab.tvbox;
    // TVBox 页的点播/直播切换移到顶栏 logo 旁（同一行、logo 右侧），
    // 页面内容整体上挪填补原按钮行；其他页顶栏不变。TVBox 未启用时
    // 页面只有启用提示、详情/演员浮层盖住页面时也不显示，避免切到
    // 看不见的面板。沉浸模式下整个顶栏本就不渲染。
    final showTvBoxModeToggle =
        ctrl.activeTab == NavTab.tvbox &&
        ctrl.settings.enableTvbox &&
        ctrl.inspectingDetail == null &&
        ctrl.inspectingActor == null;
    final w = metrics.size.width;
    // Small-window degradation: secondary text drops out first, then the
    // search pill collapses to an icon; the source/folder strip always
    // keeps its horizontal scrolling instead of squeezing its labels.
    final compact = metrics.compact;
    final veryCompact = metrics.veryCompact;

    // Opaque nav bar: background follows light/dark mode so content scrolling
    // underneath never shows through. Height/widths are window-derived
    // (see IdjLayoutMetrics), never fixed: the bar shrinks on small windows
    // and keeps its breathing space on large ones.
    // No bottom hairline: the bar blends straight into the frozen folder
    // strip / content below it.
    return DecoratedBox(
      decoration: BoxDecoration(color: c.bg),
      child: Stack(
        fit: StackFit.expand,
        children: [
          WindowDragSurface(ctrl: ctrl),
          Container(
            // macOS left inset reserves room for the OS traffic lights.
            padding: EdgeInsets.only(
              left: metrics.logoLeft,
              right: Platform.isMacOS ? (w * 0.014).clamp(12.0, 18.0) : (w * 0.008).clamp(8.0, 10.0),
            ),
            alignment: Alignment.center,
            child: Row(
              children: [
                ClipRRect(
                  borderRadius: BorderRadius.circular(metrics.logoSize * 0.2),
                  child: Image.asset('assets/app_icon.png', width: metrics.logoSize, height: metrics.logoSize),
                ),
                if (!veryCompact) ...[
                  SizedBox(width: metrics.navGap),
                  Text(
                    'X短剧',
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(color: c.text, fontSize: metrics.titleFontSize, fontWeight: FontWeight.w800),
                  ),
                ],
                SizedBox(width: metrics.navGap + 4),
                if (showTvBoxModeToggle) ...[
                  // 点播/直播：与 TVBox 页共用 tvBoxModeController 状态
                  // （手动选择/自动切换/持久化逻辑不变）。小窗逐级收窄
                  // （152→132→112，应用名已在 veryCompact 隐藏、搜索栏
                  // 本页不占位），两段标签始终完整可点、不与右侧主题/
                  // 窗口按钮重叠，中间 Spacer 吸收剩余宽度变化。
                  AnimatedBuilder(
                    animation: tvBoxModeController,
                    builder: (_, _) => SizedBox(
                      width: veryCompact ? 112 : (compact ? 132 : 152),
                      child: YMSegmentedTabs(
                        labels: const ['点播', '直播'],
                        selectedIndex: tvBoxEffectiveMode(ctrl),
                        onChanged: (i) => tvBoxSetMode(ctrl, i),
                        height: metrics.controlHeight,
                      ),
                    ),
                  ),
                  SizedBox(width: metrics.navGap + 4),
                  // 站点搜索框 + 刷新按钮：搜索框在点播/直播切换旁边
                  // 同行，刷新紧跟搜索框后面（原在点播面板右下）。
                  // 状态/回调经 tvBoxSearchController 桥与 TVBox 页
                  // 共享。搜索框加宽（420→300→200 随窗收窄）且按
                  // 剩余宽度再压缩，不挤压右侧按钮。直播模式下仅
                  // 直播源多于 8 个时显示搜索框（筛选框），点播无
                  // 站点时两者都不显示。
                  // 必须用 Expanded（tight）占满中间剩余宽度：上一版
                  // Flexible（loose）+ Spacer 平分剩余空间，搜索框
                  // 只占 260、未用满的分配额留在行尾，右上整块
                  // （继续播放→关闭）被顶离右缘留大片空白。此处
                  // Expanded 吃掉全部剩余宽度、内容左对齐，右侧
                  // 控件贴窗口右缘；下方 else 的 Spacer 在 TVBox 页
                  // 不再添加（见 showTvBoxModeToggle 判断）。
                  Expanded(
                    child: AnimatedBuilder(
                      animation: tvBoxSearchController,
                      builder: (_, _) {
                        final showSearch = tvBoxSearchController.visible;
                        final showRefresh = tvBoxSearchController.refreshVisible;
                        if (!showSearch && !showRefresh) return const SizedBox.shrink();
                        return LayoutBuilder(
                          builder: (_, constraints) {
                            final gap = metrics.navGap + 4;
                            // 刷新/清除搜索按钮预留宽（含内边距与图标）。
                            const refreshReserve = 84.0;
                            final maxSearch = veryCompact ? 200.0 : (compact ? 300.0 : 420.0);
                            var searchWidth = constraints.maxWidth;
                            if (showRefresh) searchWidth -= gap + refreshReserve;
                            // 小窗可压缩到剩余宽度，不与右侧按钮重叠；
                            // 下限 0 防极窄时负宽溢出（Expanded 已先
                            // 给右侧控件留位，实际不会压到这么窄）。
                            searchWidth = searchWidth.clamp(0.0, maxSearch);
                            return Row(
                              children: [
                                if (showSearch)
                                  SizedBox(
                                    width: searchWidth,
                                    child: YMTextField(
                                      controller: tvBoxSearchController.textController,
                                      placeholder: tvBoxSearchController.placeholder,
                                      leadingIcon: Icons.search_rounded,
                                      onSubmitted: tvBoxSearchController.submit,
                                      onChanged: tvBoxSearchController.changed,
                                    ),
                                  ),
                                if (showSearch && showRefresh) SizedBox(width: gap),
                                if (showRefresh)
                                  YMControlSurface(
                                    radius: 999,
                                    height: metrics.controlHeight,
                                    padding: const EdgeInsets.symmetric(horizontal: 12),
                                    tooltip: tvBoxSearchController.clearSearch ? '清除搜索' : '刷新当前站点',
                                    onTap: tvBoxSearchController.refresh,
                                    child: tvBoxSearchController.clearSearch
                                        ? Text(
                                            '清除搜索',
                                            maxLines: 1,
                                            style: TextStyle(color: c.secondary, fontSize: 12.5),
                                          )
                                        : Row(
                                            mainAxisSize: MainAxisSize.min,
                                            children: [
                                              Icon(Icons.refresh_rounded, size: 15, color: c.secondary),
                                              const SizedBox(width: 4),
                                              Text(
                                                '刷新',
                                                maxLines: 1,
                                                style: TextStyle(color: c.secondary, fontSize: 12.5),
                                              ),
                                            ],
                                          ),
                                  ),
                              ],
                            );
                          },
                        );
                      },
                    ),
                  ),
                  SizedBox(width: metrics.navGap + 4),
                ],
                // Source channels on Home (direct mouse-wheel horizontal scroll + left/right arrows + Manage modal!)
                if (showHomeSourceBar) ...[
                  Expanded(
                    child: topItems.isEmpty
                        ? Align(
                            alignment: Alignment.centerLeft,
                            child: Text(
                              '已收起全部 $hiddenCount 个片源',
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                              style: TextStyle(color: c.tertiary, fontSize: 12.5),
                            ),
                          )
                        : HorizontalWheelScrollView(
                            height: metrics.sourceBarHeight,
                            child: IdjSlidingCapsuleTabs(
                              itemCount: topItems.length,
                              selectedIndex: topItems.indexWhere(
                                (it) => it.kind == 'folder'
                                    ? it.members.any((m) => m.$1 == ctrl.activeSourceId)
                                    : ctrl.activeSourceId == it.id,
                              ),
                              height: metrics.tabHeight,
                              spacing: 6,
                              capsuleColor: c.accentSoft,
                              capsuleBorderColor: c.accentLine,
                              itemBuilder: (idx, on) {
                                final it = topItems[idx];
                                final isFolder = it.kind == 'folder';
                                return GestureDetector(
                                  behavior: HitTestBehavior.opaque,
                                  onSecondaryTapDown: (details) =>
                                      _showTopBarContextMenu(context, c, ctrl, details.globalPosition, it),
                                  onTap: () {
                                    if (isFolder) {
                                      if (on) {
                                        ctrl.editingHomeFolderId = it.id;
                                        ctrl.setSourceManageOpen(true);
                                      } else {
                                        ctrl.selectHomeFolder(it.id);
                                      }
                                    } else {
                                      ctrl.selectHomeSource(it.id);
                                    }
                                  },
                                  child: MouseRegion(
                                    cursor: SystemMouseCursors.click,
                                    child: Container(
                                      height: metrics.tabHeight,
                                      padding: EdgeInsets.symmetric(horizontal: (w * 0.009).clamp(8.0, 12.0)),
                                      alignment: Alignment.center,
                                      child: isFolder
                                          ? Row(
                                              mainAxisSize: MainAxisSize.min,
                                              children: [
                                                Icon(
                                                  _folderIconData(it.icon),
                                                  size: (metrics.folderFontSize + 1).clamp(15.0, 16.0),
                                                  color: on ? c.accent : c.secondary,
                                                ),
                                                const SizedBox(width: 5),
                                                ConstrainedBox(
                                                  constraints: BoxConstraints(maxWidth: (w * 0.13).clamp(90.0, 160.0)),
                                                  child: Text(
                                                    it.label,
                                                    maxLines: 1,
                                                    overflow: TextOverflow.ellipsis,
                                                    style: TextStyle(
                                                      color: on ? c.text : c.secondary,
                                                      fontSize: metrics.folderFontSize,
                                                      fontWeight: IdjLayout.folderFontWeight,
                                                    ),
                                                  ),
                                                ),
                                                const SizedBox(width: 5),
                                                Container(
                                                  padding: const EdgeInsets.symmetric(horizontal: 5.5, vertical: 1),
                                                  decoration: BoxDecoration(
                                                    color: on ? c.accent : c.surface,
                                                    borderRadius: BorderRadius.circular(999),
                                                  ),
                                                  child: Text(
                                                    '${it.count}',
                                                    style: IdjFonts.monoStyle(
                                                      color: on ? c.onAccent : c.secondary,
                                                      fontSize: 10.5,
                                                      fontWeight: FontWeight.w800,
                                                    ),
                                                  ),
                                                ),
                                              ],
                                            )
                                          : ConstrainedBox(
                                              constraints: BoxConstraints(maxWidth: (w * 0.16).clamp(110.0, 200.0)),
                                              child: Text(
                                                it.label,
                                                maxLines: 1,
                                                overflow: TextOverflow.ellipsis,
                                                style: TextStyle(
                                                  color: on ? c.text : c.secondary,
                                                  fontSize: metrics.sourceFontSize,
                                                  fontWeight: on ? FontWeight.w800 : FontWeight.w600,
                                                ),
                                              ),
                                            ),
                                    ),
                                  ),
                                );
                              },
                            ),
                          ),
                  ),
                  SizedBox(width: metrics.navGap),
                  YMControlSurface(
                    radius: 999,
                    height: metrics.controlHeight - 4,
                    focused: hiddenCount > 0,
                    padding: EdgeInsets.symmetric(horizontal: veryCompact ? 8 : 10),
                    tooltip: '顶部片源管理：排序、置顶、收起隐藏（滚轮可直接横滑源栏）',
                    onTap: () => ctrl.setSourceManageOpen(true),
                    child: Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        Icon(Icons.tune_rounded, size: 13.5, color: hiddenCount > 0 ? c.accent : c.secondary),
                        if (!veryCompact) ...[
                          const SizedBox(width: 4),
                          Text(
                            hiddenCount > 0 ? '管理 ($hiddenCount隐)' : '管理',
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: TextStyle(
                              color: hiddenCount > 0 ? c.accent : c.secondary,
                              fontSize: 12,
                              fontWeight: FontWeight.w600,
                            ),
                          ),
                        ],
                      ],
                    ),
                  ),
                  SizedBox(width: metrics.navGap + 2),
                ] else if (!showTvBoxModeToggle)
                  // TVBox 页中间已由搜索框的 Expanded 占满剩余宽度，
                  // 再加 Spacer 会平分空间并把右上控件顶离右缘。
                  const Spacer(),

                // Unified Right Controls (YMControlSurface — zero discordant glass pills!)
                if (!inPlayer) ...[
                  if (ctrl.floatingVideoActive) ...[
                    YMControlSurface(
                      radius: 999,
                      height: metrics.controlHeight,
                      focused: true,
                      padding: const EdgeInsets.symmetric(horizontal: 12),
                      tooltip: '独立悬浮窗播放中 — 点击无缝回到主窗口',
                      onTap: ctrl.restoreFloatingVideoToMain,
                      child: Row(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          Icon(Icons.picture_in_picture_alt_rounded, size: 15, color: c.accent),
                          if (!veryCompact) ...[
                            const SizedBox(width: 6),
                            ConstrainedBox(
                              constraints: BoxConstraints(maxWidth: (w * 0.18).clamp(110.0, 160.0)),
                              child: Text(
                                '悬浮窗 · ${ctrl.activeDetail?.title ?? ctrl.activeLiveChannelTitle ?? "播放中"}',
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                                style: TextStyle(color: c.accent, fontSize: 12.5, fontWeight: FontWeight.w700),
                              ),
                            ),
                            if (!compact) ...[
                              const SizedBox(width: 6),
                              Text('回主窗', style: TextStyle(color: c.secondary, fontSize: 11.5)),
                            ],
                          ],
                        ],
                      ),
                    ),
                    SizedBox(width: metrics.navGap),
                    YMControlSurface(
                      circle: true,
                      width: metrics.controlHeight - 2,
                      height: metrics.controlHeight - 2,
                      tooltip: '关闭独立悬浮窗',
                      onTap: ctrl.closeFloatingVideo,
                      child: Icon(Icons.close_rounded, size: 15, color: c.secondary),
                    ),
                    SizedBox(width: metrics.navGap + 2),
                  ] else if (ctrl.hasActiveVideo) ...[
                    YMControlSurface(
                      radius: 999,
                      height: metrics.controlHeight,
                      padding: const EdgeInsets.symmetric(horizontal: 12),
                      tooltip: '回到正在播放的画面',
                      onTap: () => ctrl.setTab(NavTab.player),
                      child: Row(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          Icon(Icons.play_circle_outline_rounded, size: 15, color: c.accent),
                          if (!veryCompact) ...[
                            const SizedBox(width: 5),
                            Text(
                              '继续播放',
                              style: TextStyle(color: c.text, fontSize: 12.5, fontWeight: FontWeight.w600),
                            ),
                          ],
                        ],
                      ),
                    ),
                    SizedBox(width: metrics.navGap + 2),
                  ],
                  // TVBox 页不显示全局搜索栏（Ctrl+K 命令面板仍可用）；
                  // 隐藏时连同其右侧间距一起去掉，主题/窗口按钮自然右对齐，不留空洞。
                  if (showGlobalSearch) ...[
                    if (veryCompact)
                      YMControlSurface(
                        circle: true,
                        width: metrics.controlHeight,
                        height: metrics.controlHeight,
                        tooltip: '搜索剧集、歌曲',
                        onTap: () {
                          _cmdOpenedByKeyboard = false;
                          ctrl.ensureHotSearchLoaded();
                          ctrl.setCommandPalette(true);
                        },
                        child: Center(
                          child: YMTabIcon(glyph: YMTabGlyph.search, size: 14, colorOverride: c.secondary),
                        ),
                      )
                    else
                      YMControlSurface(
                        radius: 999,
                        height: metrics.controlHeight,
                        width: metrics.searchWidth,
                        padding: const EdgeInsets.symmetric(horizontal: 12),
                        onTap: () {
                          _cmdOpenedByKeyboard = false;
                          ctrl.ensureHotSearchLoaded();
                          ctrl.setCommandPalette(true);
                        },
                        child: Row(
                          children: [
                            YMTabIcon(glyph: YMTabGlyph.search, size: 14, colorOverride: c.secondary),
                            const SizedBox(width: 8),
                            Expanded(
                              child: Text(
                                '搜索剧集、歌曲',
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                                style: TextStyle(color: c.tertiary, fontSize: 12.5),
                              ),
                            ),
                            if (!compact)
                              Text(
                                Platform.isMacOS ? '⌘K' : 'Ctrl+K',
                                style: IdjFonts.monoStyle(color: c.secondary, fontSize: 10.5),
                              ),
                          ],
                        ),
                      ),
                    SizedBox(width: metrics.navGap + 2),
                  ],
                  YMControlSurface(
                    circle: true,
                    width: metrics.controlHeight,
                    height: metrics.controlHeight,
                    tooltip: c.dark ? '切到暖纸昼光' : '切到深黑曜石',
                    onTap: () => ctrl.toggleTheme(
                      currentPlatformBrightness: MediaQuery.platformBrightnessOf(context),
                    ),
                    child: Icon(
                      c.dark ? Icons.wb_sunny_outlined : Icons.dark_mode_outlined,
                      size: 16,
                      color: c.text,
                    ),
                  ),
                ],
                if (!Platform.isMacOS) ...[
                  SizedBox(width: metrics.navGap + 2),
                  Container(width: 1, height: (metrics.controlHeight * 0.53).clamp(14.0, 18.0), color: c.hairline),
                  const SizedBox(width: 6),
                  WindowCaptionButtons(ctrl: ctrl, buttonSize: metrics.controlHeight - 2),
                ],
              ],
            ),
          ),
        ],
      ),
    );
  }

  YMTabGlyph _railGlyphFor(NavTab tab) => switch (tab) {
    NavTab.home => YMTabGlyph.home,
    NavTab.discover => YMTabGlyph.discover,
    NavTab.tvbox => YMTabGlyph.tvbox,
    NavTab.comic => YMTabGlyph.comic,
    NavTab.novel => YMTabGlyph.novel,
    NavTab.music => YMTabGlyph.music,
    NavTab.telegram => YMTabGlyph.telegram,
    NavTab.rss => YMTabGlyph.novel,
    NavTab.tools => YMTabGlyph.discover,
    NavTab.plugins => YMTabGlyph.profile,
    NavTab.player => YMTabGlyph.home,
  };

  Widget _buildFloatingRail(IdjColors c, AppController ctrl, IdjLayoutMetrics metrics) {
    final orderedTabs = ctrl.orderedVisibleNavTabs();
    final items = <(NavTab, YMTabGlyph, String)>[
      for (final tab in orderedTabs) (tab, _railGlyphFor(tab), ctrl.navTabLabel(tab)),
    ];
    final expanded = ctrl.railExpanded;
    final selectedIdx = items.indexWhere((it) => it.$1 == ctrl.activeTab);
    // Collapsed width follows the window (clamped); expanded width is
    // sized to the longest label so it hugs its content. Item height
    // additionally fits the item count into the height below the
    // titlebar, so a short window shrinks items instead of overflowing
    // or covering the bar.
    final railWidth = expanded
        ? metrics.railExpandedWidthFor(
            items.map((it) => it.$3),
            // Merge the ambient style so measurement uses the app font
            // family/fallbacks and the selected (bold) weight.
            DefaultTextStyle.of(context).style.merge(
              TextStyle(fontSize: metrics.railLabelFontSize, fontWeight: FontWeight.w700),
            ),
            textScaler: MediaQuery.textScalerOf(context),
          )
        : metrics.railWidthCollapsed;
    final itemHeight = metrics.railItemHeightFor(items.length);
    final itemMargin = metrics.railItemMarginFor(items.length);
    return YMDockSurface(
      radius: (railWidth / 2).clamp(22.0, 28.0),
      padding: const EdgeInsets.symmetric(vertical: 8, horizontal: 6),
      child: SizedBox(
        width: railWidth,
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            IdjSlidingCapsuleRail(
              itemCount: items.length,
              selectedIndex: selectedIdx,
              expanded: expanded,
              itemHeight: itemHeight,
              itemVerticalMargin: itemMargin,
              capsuleColor: c.text.withValues(alpha: 0.11),
              capsuleBorderColor: c.accentLine.withValues(alpha: 0.32),
              itemBuilder: (idx, active) {
                final it = items[idx];
                return MouseRegion(
                  cursor: SystemMouseCursors.click,
                  child: Tooltip(
                    message: expanded ? '' : it.$3,
                    child: GestureDetector(
                      behavior: HitTestBehavior.opaque,
                      onTap: () => ctrl.handleRailTabTap(it.$1),
                      child: Container(
                        height: itemHeight,
                        padding: EdgeInsets.symmetric(
                          horizontal: expanded ? IdjLayoutMetrics.railItemHorizontalPadding : 0,
                        ),
                        child: Row(
                          mainAxisAlignment: expanded ? MainAxisAlignment.start : MainAxisAlignment.center,
                          children: [
                            YMTabIcon(glyph: it.$2, size: metrics.railIconSize, active: active),
                            if (expanded) ...[
                              const SizedBox(width: IdjLayoutMetrics.railIconLabelGap),
                              Expanded(
                                child: Text(
                                  it.$3,
                                  maxLines: 1,
                                  softWrap: false,
                                  overflow: TextOverflow.ellipsis,
                                  style: TextStyle(
                                    color: active ? c.accent : c.text,
                                    fontSize: metrics.railLabelFontSize,
                                    fontWeight: active ? FontWeight.w700 : FontWeight.w500,
                                  ),
                                ),
                              ),
                            ],
                          ],
                        ),
                      ),
                    ),
                  ),
                );
              },
            ),
            const SizedBox(height: 6),
            Divider(color: c.hairline, height: 1, indent: 8, endIndent: 8),
            const SizedBox(height: 6),
            MouseRegion(
              cursor: SystemMouseCursors.click,
              child: GestureDetector(
                onTap: ctrl.toggleRailExpanded,
                child: SizedBox(
                  height: 32,
                  child: Icon(
                    expanded ? Icons.chevron_left_rounded : Icons.chevron_right_rounded,
                    color: c.secondary,
                    size: 18,
                  ),
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildDraggableMiniMusicDock(IdjColors c, AppController ctrl, Size bounds) {
    final t = ctrl.currentTrack!;
    final autoCompact = ctrl.activeTab == NavTab.comic;
    final collapsed = _miniBarManualCollapsed || autoCompact;
    final dockW = collapsed ? 54.0 : 452.0;
    final dockH = collapsed ? 54.0 : 60.0;
    final maxX = (bounds.width - dockW - 16).clamp(16.0, bounds.width);
    final maxY = (bounds.height - dockH - 14).clamp(56.0, bounds.height);
    final raw = _miniBarOffset ?? Offset(maxX - 8, maxY - 2);
    final left = raw.dx.clamp(16.0, maxX);
    final top = raw.dy.clamp(56.0, maxY);
    final avatarCachePx = (54 * MediaQuery.devicePixelRatioOf(context)).round();

    return Positioned(
      left: left,
      top: top,
      child: GestureDetector(
        onPanUpdate: (details) {
          _rebuild(() {
            final cur = _miniBarOffset ?? Offset(left, top);
            _miniBarOffset = Offset(
              (cur.dx + details.delta.dx).clamp(16.0, maxX),
              (cur.dy + details.delta.dy).clamp(56.0, maxY),
            );
          });
        },
        child: AnimatedSwitcher(
          duration: const Duration(milliseconds: 200),
          switchInCurve: Curves.easeOutCubic,
          child: collapsed
              ? Tooltip(
                  key: const ValueKey('mini_collapsed'),
                  message: '${t.title} · 拖动移动位置 / 点击展开音乐条 / 双击打开全屏播放',
                  child: MouseRegion(
                    cursor: SystemMouseCursors.grab,
                    child: GestureDetector(
                      onTap: () {
                        if (autoCompact) {
                          ctrl.setMusicNowPlayingOpen(true);
                        } else {
                          _rebuild(() => _miniBarManualCollapsed = false);
                        }
                      },
                      onDoubleTap: () => ctrl.setMusicNowPlayingOpen(true),
                      child: Container(
                        width: 54,
                        height: 54,
                        padding: const EdgeInsets.all(3),
                        decoration: BoxDecoration(
                          color: c.dockBg,
                          shape: BoxShape.circle,
                          border: Border.all(
                            color: ctrl.musicPlaying ? c.accent : c.hairline,
                            width: ctrl.musicPlaying ? 1.8 : 1.0,
                          ),
                          boxShadow: [
                            BoxShadow(
                              color: Colors.black.withValues(alpha: 0.34),
                              blurRadius: 16,
                              offset: const Offset(0, 6),
                            ),
                          ],
                        ),
                        child: Stack(
                          fit: StackFit.expand,
                          children: [
                            ClipOval(
                              child: t.cover.isNotEmpty
                                  ? Image.network(
                                      t.cover,
                                      cacheWidth: avatarCachePx,
                                      cacheHeight: avatarCachePx,
                                      fit: BoxFit.cover,
                                      gaplessPlayback: true,
                                      errorBuilder: (_, _, _) => Container(
                                        color: c.surface,
                                        child: Icon(Icons.music_note_rounded, color: c.accent, size: 22),
                                      ),
                                    )
                                  : Container(
                                      color: c.surface,
                                      child: Icon(Icons.music_note_rounded, color: c.accent, size: 22),
                                    ),
                            ),
                            Align(
                              alignment: Alignment.bottomRight,
                              child: Container(
                                width: 18,
                                height: 18,
                                decoration: BoxDecoration(color: c.accent, shape: BoxShape.circle),
                                child: Icon(
                                  ctrl.musicPlaying ? Icons.graphic_eq_rounded : Icons.play_arrow_rounded,
                                  color: c.onAccent,
                                  size: 12,
                                ),
                              ),
                            ),
                          ],
                        ),
                      ),
                    ),
                  ),
                )
              : CodaDesktopMiniPlayerPill(
                  key: const ValueKey('mini_expanded'),
                  colors: c,
                  ctrl: ctrl,
                  track: t,
                  onExpand: () => ctrl.setMusicNowPlayingOpen(true),
                  onCollapse: () => _rebuild(() => _miniBarManualCollapsed = true),
                ),
        ),
      ),
    );
  }

  IconData _folderIconData(String icon) => switch (icon) {
    'bolt' => Icons.bolt_rounded,
    'film' => Icons.movie_rounded,
    'live' => Icons.live_tv_rounded,
    'server' => Icons.dns_rounded,
    'comic' => Icons.auto_stories_rounded,
    'sparkles' => Icons.auto_awesome_rounded,
    _ => Icons.folder_rounded,
  };

  Future<void> _showTopBarContextMenu(
    BuildContext context,
    IdjColors c,
    AppController ctrl,
    Offset pos,
    ({String kind, String id, String label, int count, String icon, List<(String, String, String)> members}) item,
  ) async {
    final isFolder = item.kind == 'folder';
    final folders = ctrl.settings.homeFolders;
    final res = await showIdjCornerMenu<String>(
      context: context,
      globalPosition: Offset(pos.dx, pos.dy + 6),
      backgroundColor: c.elevated,
      borderColor: c.hairline,
      entries: isFolder
          ? <IdjCornerMenuEntry<String>>[
              IdjCornerMenuEntry(
                value: 'edit_folder',
                child: Row(
                  children: [
                    Icon(Icons.edit_note_rounded, size: 17, color: c.secondary),
                    const SizedBox(width: 9),
                    Text('编辑文件夹', style: TextStyle(color: c.text, fontSize: 13)),
                  ],
                ),
              ),
              IdjCornerMenuEntry(
                value: 'edit_folder',
                child: Row(
                  children: [
                    Icon(Icons.add_circle_outline_rounded, size: 16, color: c.secondary),
                    const SizedBox(width: 9),
                    Text('添加 / 移出片源', style: TextStyle(color: c.text, fontSize: 13)),
                  ],
                ),
              ),
              IdjCornerMenuEntry(
                value: 'search_folder',
                child: Row(
                  children: [
                    Icon(Icons.search_rounded, size: 16, color: c.accent),
                    const SizedBox(width: 9),
                    Text('仅在此文件夹搜剧', style: TextStyle(color: c.text, fontSize: 13)),
                  ],
                ),
              ),
              IdjCornerMenuEntry(
                value: 'disable_folder',
                child: Row(
                  children: [
                    Icon(Icons.pause_circle_outline_rounded, size: 16, color: c.secondary),
                    const SizedBox(width: 9),
                    Text('整组停用片源', style: TextStyle(color: c.text, fontSize: 13)),
                  ],
                ),
              ),
              IdjCornerMenuEntry(
                value: 'pin_top',
                child: Row(
                  children: [
                    Icon(Icons.push_pin_outlined, size: 16, color: c.secondary),
                    const SizedBox(width: 9),
                    Text('置顶此文件夹', style: TextStyle(color: c.text, fontSize: 13)),
                  ],
                ),
              ),
              const IdjCornerMenuEntry.divider(),
              const IdjCornerMenuEntry(
                value: 'dissolve_folder',
                child: Row(
                  children: [
                    Icon(Icons.delete_outline_rounded, size: 16, color: Color(0xFFFF453A)),
                    SizedBox(width: 9),
                    Text(
                      '解散文件夹',
                      style: TextStyle(color: Color(0xFFFF453A), fontSize: 13, fontWeight: FontWeight.w600),
                    ),
                  ],
                ),
              ),
            ]
          : <IdjCornerMenuEntry<String>>[
              IdjCornerMenuEntry(
                value: 'pin_top',
                child: Row(
                  children: [
                    Icon(Icons.push_pin_outlined, size: 16, color: c.secondary),
                    const SizedBox(width: 9),
                    Text('置顶到最前', style: TextStyle(color: c.text, fontSize: 13)),
                  ],
                ),
              ),
              ...folders.map(
                (f) => IdjCornerMenuEntry(
                  value: 'move_to:${f.id}',
                  child: Row(
                    children: [
                      Icon(Icons.folder_outlined, size: 16, color: c.accent),
                      const SizedBox(width: 9),
                      Expanded(
                        child: Text(
                          '加入「${f.name}」(${f.sourceKeys.length})',
                          style: TextStyle(color: c.text, fontSize: 12.8),
                        ),
                      ),
                    ],
                  ),
                ),
              ),
              IdjCornerMenuEntry(
                value: 'new_folder_with_src',
                child: Row(
                  children: [
                    Icon(Icons.create_new_folder_outlined, size: 16, color: c.accent),
                    const SizedBox(width: 9),
                    Text(
                      '新建文件夹并移入…',
                      style: TextStyle(color: c.accent, fontSize: 13, fontWeight: FontWeight.w600),
                    ),
                  ],
                ),
              ),
              IdjCornerMenuEntry(
                value: 'rename_alias',
                child: Row(
                  children: [
                    Icon(Icons.edit_outlined, size: 16, color: c.secondary),
                    const SizedBox(width: 9),
                    Text('修改顶栏短别名', style: TextStyle(color: c.text, fontSize: 13)),
                  ],
                ),
              ),
              IdjCornerMenuEntry(
                value: 'fold_src',
                child: Row(
                  children: [
                    Icon(Icons.visibility_off_outlined, size: 16, color: c.secondary),
                    const SizedBox(width: 9),
                    Text('仅从顶栏收起 (保留搜剧)', style: TextStyle(color: c.text, fontSize: 13)),
                  ],
                ),
              ),
              const IdjCornerMenuEntry.divider(),
              const IdjCornerMenuEntry(
                value: 'disable_src',
                child: Row(
                  children: [
                    Icon(Icons.pause_circle_outline_rounded, size: 16, color: Color(0xFFFF453A)),
                    SizedBox(width: 9),
                    Text(
                      '停用该片源',
                      style: TextStyle(color: Color(0xFFFF453A), fontSize: 13, fontWeight: FontWeight.w600),
                    ),
                  ],
                ),
              ),
            ],
    );

    if (res == null || !context.mounted) return;
    if (res == 'edit_folder') {
      ctrl.editingHomeFolderId = item.id;
      ctrl.setSourceManageOpen(true);
    } else if (res == 'search_folder') {
      ctrl.setSearchPluginFilter('folder:${item.id}');
      ctrl.setCommandPalette(true);
    } else if (res == 'disable_folder') {
      await ctrl.disableFolderSourcesBatch(item.id);
    } else if (res == 'pin_top') {
      await ctrl.pinTopBarToken(isFolder ? 'folder:${item.id}' : item.id);
    } else if (res == 'dissolve_folder') {
      await ctrl.dissolveHomeFolder(item.id);
      ctrl.showToast('已解散「${item.label}」，片源已放回顶栏');
    } else if (res.startsWith('move_to:')) {
      final fid = res.substring('move_to:'.length);
      await ctrl.moveSourceToHomeFolder(item.id, fid);
      ctrl.showToast('已移入文件夹');
    } else if (res == 'new_folder_with_src') {
      final created = await ctrl.createHomeFolder(name: '精选分组', sourceIds: [item.id]);
      ctrl.editingHomeFolderId = created.id;
      ctrl.setSourceManageOpen(true);
    } else if (res == 'rename_alias') {
      _promptRenameAlias(context, c, ctrl, item.id, item.label);
    } else if (res == 'fold_src') {
      await ctrl.setHomeSourceHidden(item.id, true);
      ctrl.showToast('已从顶栏收起「${item.label}」（全局搜索仍可用）');
    } else if (res == 'disable_src') {
      await ctrl.disableSourceById(item.id);
    }
  }

  Future<void> _promptRenameAlias(
    BuildContext context,
    IdjColors c,
    AppController ctrl,
    String sourceId,
    String currentLabel,
  ) async {
    final textCtrl = TextEditingController(text: ctrl.settings.homeAliases[sourceId] ?? currentLabel);
    await showDialog<void>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: c.elevated,
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.circular(18),
          side: BorderSide(color: c.hairline),
        ),
        title: Text(
          '修改顶栏短别名',
          style: TextStyle(color: c.text, fontSize: 16, fontWeight: FontWeight.w800),
        ),
        content: SizedBox(
          width: 340,
          child: YMTextField(controller: textCtrl, placeholder: '输入短别名（留空恢复原名）…', leadingIcon: Icons.edit_outlined),
        ),
        actions: [
          TextButton(
            onPressed: () {
              ctrl.setHomeSourceAlias(sourceId, null);
              Navigator.of(ctx).pop();
            },
            child: Text('恢复原名', style: TextStyle(color: c.secondary)),
          ),
          TextButton(
            onPressed: () {
              ctrl.setHomeSourceAlias(sourceId, textCtrl.text);
              Navigator.of(ctx).pop();
            },
            child: Text(
              '保存',
              style: TextStyle(color: c.accent, fontWeight: FontWeight.w700),
            ),
          ),
        ],
      ),
    );
  }
}
