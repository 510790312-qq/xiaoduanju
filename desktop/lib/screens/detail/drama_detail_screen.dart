part of '../detail_actor_screens.dart';

/// 42:58 Cinema Detail Page matching Direction 1 Obsidian Doodle & STV/Views/DramaDetailView.swift.
class DramaDetailScreen extends StatefulWidget {
  final AppController ctrl;
  final MediaDetail? initialDetail;
  const DramaDetailScreen({super.key, required this.ctrl, this.initialDetail});

  @override
  State<DramaDetailScreen> createState() => _DramaDetailScreenState();
}

class _DramaDetailScreenState extends State<DramaDetailScreen> {
  int _selectedLine = 0;
  int _selectedGroup = 0;
  static const int _groupSize = 30;
  MediaDetail? _retainedDetail;

  @override
  void initState() {
    super.initState();
    _retainedDetail = widget.ctrl.inspectingDetail ?? widget.initialDetail;
  }

  @override
  void didUpdateWidget(covariant DramaDetailScreen oldWidget) {
    super.didUpdateWidget(oldWidget);
    final live = widget.ctrl.inspectingDetail ?? widget.initialDetail;
    if (live != null) _retainedDetail = live;
  }

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    final ctrl = widget.ctrl;
    final liveDetail = ctrl.inspectingDetail;
    if (liveDetail != null) _retainedDetail = liveDetail;
    final detail = liveDetail ?? widget.initialDetail ?? _retainedDetail;
    if (detail == null) return const SizedBox.shrink();

    final lines = detail.lines;
    final safeLine = _selectedLine < lines.length ? _selectedLine : 0;
    final eps = lines.isNotEmpty ? lines[safeLine].episodes : const <EpisodeItem>[];
    final groupCount = eps.isEmpty ? 0 : ((eps.length + _groupSize - 1) ~/ _groupSize);
    final safeGroup = _selectedGroup < groupCount ? _selectedGroup : 0;
    final startIdx = safeGroup * _groupSize;
    final endIdx = (startIdx + _groupSize).clamp(0, eps.length);
    final historyItem = ctrl.history.where((h) => h.sid == detail.sid).firstOrNull;
    // 同分类其他影片（TVBox 网格进入时传入当前分类列表），排除当前条目。
    final relatedItems = ctrl.detailRelatedItems.where((e) => e.sid != detail.sid).toList();
    final isFav = ctrl.isFavorited(detail.sid);

    return Container(
      color: c.bg,
      child: Stack(
        fit: StackFit.expand,
        children: [
          // Diffused full-bleed ambient poster aura
          if (detail.cover.isNotEmpty)
            Positioned(
              top: 0,
              left: 0,
              right: 0,
              height: 460,
              child: ImageFiltered(
                imageFilter: ImageFilter.blur(sigmaX: 52, sigmaY: 52),
                child: Opacity(
                  opacity: ctrl.settings.darkMode ? 0.24 : 0.14,
                  child: Image.network(
                    detail.cover,
                    fit: BoxFit.cover,
                    errorBuilder: (_, _, _) => const SizedBox.shrink(),
                  ),
                ),
              ),
            ),
          Positioned.fill(
            child: DecoratedBox(
              decoration: BoxDecoration(
                gradient: LinearGradient(
                  begin: Alignment.topCenter,
                  end: Alignment.bottomCenter,
                  colors: [c.bg.withValues(alpha: 0.45), c.bg.withValues(alpha: 0.92), c.bg],
                  stops: const [0.0, 0.48, 0.78],
                ),
              ),
            ),
          ),

          // Main 42:58 Split Layout
          Padding(
            padding: EdgeInsets.fromLTRB(IdjLayout.contentLeft, IdjLayout.contentTop, IdjLayout.contentRightWide, 28),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                // Top Back Bar
                Row(
                  children: [
                    YMControlSurface(
                      radius: 999,
                      height: 36,
                      padding: const EdgeInsets.symmetric(horizontal: 14),
                      onTap: ctrl.closeOverlays,
                      child: Row(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          Icon(Icons.arrow_back_rounded, size: 16, color: c.text),
                          const SizedBox(width: 6),
                          Text(
                            '返回',
                            style: TextStyle(color: c.text, fontSize: 13, fontWeight: FontWeight.w600),
                          ),
                        ],
                      ),
                    ),
                    const SizedBox(width: 12),
                    if (ctrl.loadingDetail) const YMCrayonWave(active: true, width: 20, height: 10),
                    const Spacer(),
                    if (detail.episodeLabel.isNotEmpty)
                      Text(
                        detail.episodeLabel,
                        style: TextStyle(
                          color: c.secondary,
                          fontSize: 12.5,
                          fontFamily: IdjFonts.mono,
                          fontFamilyFallback: IdjFonts.monoFallback,
                        ),
                      ),
                  ],
                ),
                const SizedBox(height: 22),

                // 42:58 Body
                Expanded(
                  child: Row(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      // Left 42% Sticky Poster + Play CTA + Stats
                      SizedBox(
                        width: 310,
                        child: SingleChildScrollView(
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              AspectRatio(
                                aspectRatio: 2 / 3,
                                child: ClipRRect(
                                  borderRadius: BorderRadius.circular(18),
                                  child: detail.cover.isNotEmpty
                                      ? Image.network(
                                          detail.cover,
                                          fit: BoxFit.cover,
                                          gaplessPlayback: true,
                                          errorBuilder: (_, _, _) => Container(color: c.surface),
                                        )
                                      : Container(
                                          color: c.surface,
                                          alignment: Alignment.center,
                                          child: Icon(Icons.movie_outlined, color: c.tertiary, size: 42),
                                        ),
                                ),
                              ),
                              const SizedBox(height: 18),
                              Row(
                                children: [
                                  if (detail.blocks.isEmpty && detail.nestedItems.isEmpty) ...[
                                    Expanded(
                                      child: MouseRegion(
                                        cursor: SystemMouseCursors.click,
                                        child: GestureDetector(
                                          onTap: eps.isEmpty
                                              ? null
                                              : () => ctrl.playFromDetail(
                                                  detail,
                                                  lineIndex: safeLine,
                                                  episodeIndex: historyItem?.epIndex ?? 0,
                                                ),
                                          child: ClipRRect(
                                            borderRadius: BorderRadius.circular(999),
                                            child: Container(
                                              height: 46,
                                              color: eps.isEmpty ? c.surface : c.text,
                                              child: Stack(
                                                alignment: Alignment.center,
                                                children: [
                                                  Row(
                                                    mainAxisAlignment: MainAxisAlignment.center,
                                                    children: [
                                                      Icon(
                                                        Icons.play_arrow_rounded,
                                                        color: eps.isEmpty ? c.tertiary : c.bg,
                                                        size: 22,
                                                      ),
                                                      const SizedBox(width: 6),
                                                      Text(
                                                        historyItem != null
                                                            ? '继续第 ${historyItem.ep} 集'
                                                            : (eps.isEmpty ? '正在获取分集…' : '立即播放'),
                                                        style: TextStyle(
                                                          color: eps.isEmpty ? c.tertiary : c.bg,
                                                          fontSize: 14.5,
                                                          fontWeight: FontWeight.w800,
                                                        ),
                                                      ),
                                                    ],
                                                  ),
                                                  if (historyItem != null && historyItem.ratio > 0)
                                                    Positioned(
                                                      left: 0,
                                                      right: 0,
                                                      bottom: 0,
                                                      height: 3.5,
                                                      child: FractionallySizedBox(
                                                        alignment: Alignment.centerLeft,
                                                        widthFactor: historyItem.ratio.clamp(0.08, 1.0),
                                                        child: Container(color: c.accent),
                                                      ),
                                                    ),
                                                ],
                                              ),
                                            ),
                                          ),
                                        ),
                                      ),
                                    ),
                                    const SizedBox(width: 10),
                                  ],
                                  YMControlSurface(
                                    circle: true,
                                    width: 46,
                                    height: 46,
                                    tooltip: isFav ? '取消收藏' : '加入收藏',
                                    onTap: () => ctrl.toggleFavorite(detail),
                                    child: Icon(
                                      isFav ? Icons.favorite_rounded : Icons.favorite_border_rounded,
                                      color: isFav ? c.favorite : c.text,
                                      size: 20,
                                    ),
                                  ),
                                  if (ctrl.switchableSourcesFor(detail.pluginId).isNotEmpty) ...[
                                    const SizedBox(width: 10),
                                    YMControlSurface(
                                      circle: true,
                                      width: 46,
                                      height: 46,
                                      tooltip: '换源（搜索其他片源同名剧集）',
                                      onTap: () => showDialog<void>(
                                        context: context,
                                        builder: (_) => _SwitchSourceDialog(ctrl: ctrl, detail: detail),
                                      ),
                                      child: Icon(Icons.swap_horiz_rounded, color: c.text, size: 20),
                                    ),
                                  ],
                                ],
                              ),
                              const SizedBox(height: 16),
                              // Inline Metrics Row
                              Wrap(
                                spacing: 22,
                                runSpacing: 10,
                                children: [
                                  if (detail.rating > 0)
                                    _StatBadge(
                                      label: '评分',
                                      value: detail.rating.toStringAsFixed(1),
                                      valueColor: c.accentWarm,
                                    ),
                                  if (detail.hotText.isNotEmpty)
                                    _StatBadge(label: '热度', value: formatCnCount(detail.hotText), valueColor: c.accent),
                                  if (detail.totalEps > 0)
                                    _StatBadge(label: '集数', value: '${detail.totalEps} 集', valueColor: c.text),
                                  if (detail.favoriteCount > 0)
                                    _StatBadge(
                                      label: '追剧',
                                      value: formatCnCount('${detail.favoriteCount}'),
                                      valueColor: c.text,
                                    ),
                                ],
                              ),
                            ],
                          ),
                        ),
                      ),
                      const SizedBox(width: 36),

                      // Right 58% Scrollable Metadata, Cast, Seasons & Episode Matrix
                      Expanded(
                        child: ListView(
                          padding: const EdgeInsets.only(bottom: 72),
                          children: [
                            Row(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                Expanded(
                                  child: Text(
                                    detail.title,
                                    style: TextStyle(
                                      color: c.text,
                                      fontSize: 30,
                                      fontWeight: FontWeight.w800,
                                      letterSpacing: -0.5,
                                    ),
                                  ),
                                ),
                                const SizedBox(width: 12),
                                if (ctrl.switchableSourcesFor(detail.pluginId).isNotEmpty) ...[
                                  YMControlSurface(
                                    radius: 999,
                                    height: 32,
                                    padding: const EdgeInsets.symmetric(horizontal: 12),
                                    tooltip: '切换到其他已启用片源的同名剧集',
                                    onTap: () => showDialog<void>(
                                      context: context,
                                      builder: (_) => _SwitchSourceDialog(ctrl: ctrl, detail: detail),
                                    ),
                                    child: Row(
                                      mainAxisSize: MainAxisSize.min,
                                      children: [
                                        Icon(Icons.swap_horiz_rounded, size: 14, color: c.accent),
                                        const SizedBox(width: 4),
                                        Text(
                                          '换源',
                                          style: TextStyle(color: c.text, fontSize: 12, fontWeight: FontWeight.w600),
                                        ),
                                      ],
                                    ),
                                  ),
                                  const SizedBox(width: 8),
                                ],
                                YMControlSurface(
                                  radius: 999,
                                  height: 32,
                                  padding: const EdgeInsets.symmetric(horizontal: 12),
                                  tooltip: '搜索同名/同系列剧集',
                                  onTap: () => ctrl.openSearch(detail.title, pluginId: detail.pluginId),
                                  child: Row(
                                    mainAxisSize: MainAxisSize.min,
                                    children: [
                                      Icon(Icons.search_rounded, size: 14, color: c.accent),
                                      const SizedBox(width: 4),
                                      Text(
                                        '搜全系列',
                                        style: TextStyle(color: c.text, fontSize: 12, fontWeight: FontWeight.w600),
                                      ),
                                    ],
                                  ),
                                ),
                              ],
                            ),
                            if (detail.tags.isNotEmpty || (detail.author != null && detail.author!.isNotEmpty)) ...[
                              const SizedBox(height: 10),
                              Wrap(
                                spacing: 8,
                                runSpacing: 6,
                                children: [
                                  if (detail.author != null && detail.author!.isNotEmpty)
                                    Text(
                                      detail.author!,
                                      style: TextStyle(color: c.accent, fontSize: 13, fontWeight: FontWeight.w700),
                                    ),
                                  ...detail.tags.map(
                                    (t) => Text('#$t', style: TextStyle(color: c.secondary, fontSize: 13)),
                                  ),
                                ],
                              ),
                            ],
                            if (detail.nestedItems.isNotEmpty) ...[
                              const SizedBox(height: 18),
                              _RichNestedListSection(items: detail.nestedItems, ctrl: ctrl),
                            ] else if (detail.blocks.isNotEmpty) ...[
                              const SizedBox(height: 18),
                              _RichDetailBlocksSection(detail: detail, ctrl: ctrl),
                            ] else if (detail.desc.isNotEmpty) ...[
                              const SizedBox(height: 16),
                              Text(detail.desc, style: TextStyle(color: c.secondary, fontSize: 14, height: 1.72)),
                            ],
                            if (ctrl.detailError != null) ...[
                              const SizedBox(height: 16),
                              Text('详情加载异常：${ctrl.detailError}', style: TextStyle(color: c.danger, fontSize: 13)),
                            ],

                            // Multi-Season Switcher
                            if (detail.seasons.length > 1) ...[
                              const SizedBox(height: 24),
                              const YMDoodleSectionHeader(title: '系列与多季'),
                              const SizedBox(height: 12),
                              Wrap(
                                spacing: 8,
                                runSpacing: 8,
                                children: detail.seasons.map((s) {
                                  final isCurrent = s.id == detail.id;
                                  return YMControlSurface(
                                    radius: 999,
                                    focused: isCurrent,
                                    padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 8),
                                    onTap: isCurrent ? null : () => ctrl.openDetail(s),
                                    child: Text(
                                      s.title,
                                      style: TextStyle(
                                        color: isCurrent ? c.accent : c.text,
                                        fontSize: 13,
                                        fontWeight: isCurrent ? FontWeight.w700 : FontWeight.w500,
                                      ),
                                    ),
                                  );
                                }).toList(),
                              ),
                            ],

                            // Clickable Cast Row (`cast`) -> ActorProfileScreen if `person` supported, else source-scoped search!
                            if (detail.cast.isNotEmpty) ...[
                              const SizedBox(height: 24),
                              YMDoodleSectionHeader(title: '主演阵容', note: '${detail.cast.length} 位'),
                              const SizedBox(height: 12),
                              HorizontalWheelScrollView(
                                height: 108,
                                arrowTopOffset: 18,
                                child: Row(
                                  children: List.generate(detail.cast.length, (i) {
                                    final actor = detail.cast[i];
                                    final canPerson = actor.id.isNotEmpty && ctrl.pluginSupportsPerson(detail.pluginId);
                                    return Padding(
                                      padding: EdgeInsets.only(right: i < detail.cast.length - 1 ? 14 : 0),
                                      child: MouseRegion(
                                        cursor: SystemMouseCursors.click,
                                        child: Tooltip(
                                          message: canPerson ? '查看演员主页' : '搜索「${actor.name}」相关作品',
                                          child: Builder(
                                            builder: (chipCtx) => GestureDetector(
                                              onTap: () {
                                                if (canPerson) {
                                                  IdjMotionOrigin.captureActor(
                                                    chipCtx,
                                                    borderRadius: 999.0,
                                                    avatarUrl: actor.avatar,
                                                    name: actor.name,
                                                  );
                                                  ctrl.openActorProfile(
                                                    detail.pluginId,
                                                    actor.id,
                                                    fallbackName: actor.name,
                                                  );
                                                } else {
                                                  ctrl.openSearch(actor.name, pluginId: detail.pluginId);
                                                }
                                              },
                                              child: SizedBox(
                                                width: 76,
                                                child: Column(
                                                  children: [
                                                    Container(
                                                      width: 60,
                                                      height: 60,
                                                      decoration: BoxDecoration(
                                                        shape: BoxShape.circle,
                                                        color: c.surface,
                                                        border: Border.all(
                                                          color: c.text.withValues(alpha: 0.22),
                                                          width: 1.5,
                                                        ),
                                                      ),
                                                      child: ClipOval(
                                                        child: actor.avatar.isNotEmpty
                                                            ? Image.network(
                                                                actor.avatar,
                                                                fit: BoxFit.cover,
                                                                errorBuilder: (_, _, _) => _AvatarInitial(actor.name),
                                                              )
                                                            : _AvatarInitial(actor.name),
                                                      ),
                                                    ),
                                                    const SizedBox(height: 6),
                                                    Text(
                                                      actor.name,
                                                      maxLines: 1,
                                                      overflow: TextOverflow.ellipsis,
                                                      style: TextStyle(
                                                        color: c.text,
                                                        fontSize: 12,
                                                        fontWeight: FontWeight.w600,
                                                      ),
                                                    ),
                                                    if (actor.role.isNotEmpty)
                                                      Text(
                                                        actor.role,
                                                        maxLines: 1,
                                                        overflow: TextOverflow.ellipsis,
                                                        style: TextStyle(color: c.tertiary, fontSize: 10.5),
                                                      ),
                                                  ],
                                                ),
                                              ),
                                            ),
                                          ),
                                        ),
                                      ),
                                    );
                                  }),
                                ),
                              ),
                            ] else if (detail.actors.isNotEmpty) ...[
                              const SizedBox(height: 22),
                              YMDoodleSectionHeader(title: '演员表', note: '点击搜作品'),
                              const SizedBox(height: 10),
                              Wrap(
                                spacing: 8,
                                runSpacing: 8,
                                children: detail.actors.take(16).map((name) {
                                  return YMControlSurface(
                                    radius: 999,
                                    padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
                                    onTap: () => ctrl.openSearch(name, pluginId: detail.pluginId),
                                    child: Text(name, style: TextStyle(color: c.text, fontSize: 12.5)),
                                  );
                                }).toList(),
                              ),
                            ],

                            // Play Lines & Grouped Episode Matrix
                            if (detail.blocks.isEmpty && detail.nestedItems.isEmpty) ...[
                              if (ctrl.loadingDetail && lines.isEmpty)
                                const YMDetailBodySkeleton()
                              else if (lines.isNotEmpty) ...[
                                const SizedBox(height: 24),
                                YMDoodleSectionHeader(title: '选集播放', note: '共 ${eps.length} 集'),
                                if (lines.length > 1) ...[
                                  const SizedBox(height: 12),
                                  Wrap(
                                    spacing: 8,
                                    runSpacing: 8,
                                    children: List.generate(lines.length, (i) {
                                      final on = i == safeLine;
                                      return YMControlSurface(
                                        radius: 999,
                                        focused: on,
                                        padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 7),
                                        onTap: () => setState(() {
                                          _selectedLine = i;
                                          _selectedGroup = 0;
                                        }),
                                        child: Text(
                                          lines[i].name,
                                          style: TextStyle(
                                            color: on ? c.accent : c.secondary,
                                            fontSize: 12.5,
                                            fontWeight: on ? FontWeight.w700 : FontWeight.w500,
                                          ),
                                        ),
                                      );
                                    }),
                                  ),
                                ],
                                if (groupCount > 1) ...[
                                  const SizedBox(height: 12),
                                  HorizontalWheelScrollView(
                                    height: 34,
                                    child: Row(
                                      children: List.generate(groupCount, (g) {
                                        final lo = g * _groupSize + 1;
                                        final hi = ((g + 1) * _groupSize).clamp(1, eps.length);
                                        final on = g == safeGroup;
                                        return Padding(
                                          padding: EdgeInsets.only(right: g < groupCount - 1 ? 8 : 0),
                                          child: YMControlSurface(
                                            radius: 999,
                                            focused: on,
                                            padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
                                            onTap: () => setState(() => _selectedGroup = g),
                                            child: Text(
                                              '$lo-$hi',
                                              style: TextStyle(
                                                color: on ? c.accent : c.secondary,
                                                fontSize: 12,
                                                fontFamily: IdjFonts.mono,
                                                fontFamilyFallback: IdjFonts.monoFallback,
                                                fontWeight: on ? FontWeight.w700 : FontWeight.w500,
                                              ),
                                            ),
                                          ),
                                        );
                                      }),
                                    ),
                                  ),
                                ],
                                const SizedBox(height: 14),
                                GridView.builder(
                                  shrinkWrap: true,
                                  physics: const NeverScrollableScrollPhysics(),
                                  itemCount: endIdx - startIdx,
                                  gridDelegate: const SliverGridDelegateWithMaxCrossAxisExtent(
                                    maxCrossAxisExtent: 92,
                                    mainAxisExtent: 38,
                                    crossAxisSpacing: 8,
                                    mainAxisSpacing: 8,
                                  ),
                                  itemBuilder: (_, offset) {
                                    final idx = startIdx + offset;
                                    final ep = eps[idx];
                                    final watched = historyItem != null && historyItem.epIndex == idx;
                                    return YMControlSurface(
                                      radius: 10,
                                      focused: watched,
                                      padding: const EdgeInsets.symmetric(horizontal: 8),
                                      onTap: () => ctrl.playFromDetail(detail, lineIndex: safeLine, episodeIndex: idx),
                                      child: Center(
                                        child: Text(
                                          ep.name,
                                          maxLines: 1,
                                          overflow: TextOverflow.ellipsis,
                                          style: TextStyle(
                                            color: watched ? c.accent : c.text,
                                            fontSize: 12.5,
                                            fontWeight: watched ? FontWeight.w800 : FontWeight.w500,
                                          ),
                                        ),
                                      ),
                                    );
                                  },
                                ),
                              ],
                            ],

                            // 同分类其他影片：选集播放模块下方，海报横滑行，
                            // 点击进对应详情（同分类列表随之保留）。无数据不显示。
                            if (relatedItems.isNotEmpty) ...[
                              const SizedBox(height: 28),
                              YMDoodleSectionHeader(
                                title: '同分类其他影片',
                                note: ctrl.detailRelatedNote.isNotEmpty
                                    ? '${ctrl.detailRelatedNote} · ${relatedItems.length} 部'
                                    : '${relatedItems.length} 部',
                              ),
                              const SizedBox(height: 12),
                              HorizontalWheelScrollView(
                                height: 196,
                                child: Row(
                                  crossAxisAlignment: CrossAxisAlignment.start,
                                  children: [
                                    for (final rel in relatedItems)
                                      Padding(
                                        padding: const EdgeInsets.only(right: 12),
                                        child: MouseRegion(
                                          cursor: SystemMouseCursors.click,
                                          child: GestureDetector(
                                            onTap: () => ctrl.openDetail(
                                              rel,
                                              relatedItems: ctrl.detailRelatedItems,
                                              relatedNote: ctrl.detailRelatedNote,
                                            ),
                                            child: SizedBox(
                                              width: 118,
                                              child: Column(
                                                crossAxisAlignment: CrossAxisAlignment.start,
                                                children: [
                                                  ClipRRect(
                                                    borderRadius: BorderRadius.circular(12),
                                                    child: Stack(
                                                      children: [
                                                        Container(width: 118, height: 158, color: c.surface),
                                                        if (rel.cover.isNotEmpty)
                                                          Image.network(
                                                            rel.cover,
                                                            width: 118,
                                                            height: 158,
                                                            fit: BoxFit.cover,
                                                            errorBuilder: (_, _, _) => const SizedBox.shrink(),
                                                          )
                                                        else
                                                          SizedBox(
                                                            width: 118,
                                                            height: 158,
                                                            child: Center(
                                                              child: Icon(
                                                                Icons.movie_outlined,
                                                                color: c.tertiary,
                                                                size: 28,
                                                              ),
                                                            ),
                                                          ),
                                                        if (rel.remarks.isNotEmpty)
                                                          Positioned(
                                                            left: 6,
                                                            bottom: 6,
                                                            child: Container(
                                                              padding: const EdgeInsets.symmetric(
                                                                horizontal: 6,
                                                                vertical: 2,
                                                              ),
                                                              decoration: BoxDecoration(
                                                                color: Colors.black.withValues(alpha: 0.55),
                                                                borderRadius: BorderRadius.circular(6),
                                                              ),
                                                              child: Text(
                                                                rel.remarks,
                                                                maxLines: 1,
                                                                overflow: TextOverflow.ellipsis,
                                                                style: const TextStyle(
                                                                  color: Colors.white,
                                                                  fontSize: 10.5,
                                                                ),
                                                              ),
                                                            ),
                                                          ),
                                                      ],
                                                    ),
                                                  ),
                                                  const SizedBox(height: 6),
                                                  Text(
                                                    rel.title,
                                                    maxLines: 1,
                                                    overflow: TextOverflow.ellipsis,
                                                    style: TextStyle(
                                                      color: c.text,
                                                      fontSize: 12.5,
                                                      fontWeight: FontWeight.w600,
                                                    ),
                                                  ),
                                                ],
                                              ),
                                            ),
                                          ),
                                        ),
                                      ),
                                  ],
                                ),
                              ),
                            ],
                          ],
                        ),
                      ),
                    ],
                  ),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }
}

class _RichNestedListSection extends StatelessWidget {
  final List<MediaItem> items;
  final AppController ctrl;

  const _RichNestedListSection({required this.items, required this.ctrl});

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: items.map((item) {
        final meta = item.remarks.isNotEmpty ? item.remarks : item.displayMeta;
        return Padding(
          padding: const EdgeInsets.only(bottom: 10),
          child: YMControlSurface(
            radius: 14,
            padding: const EdgeInsets.all(10),
            onTap: () => ctrl.openDetail(item),
            child: Row(
              children: [
                if (item.cover.isNotEmpty) ...[
                  ClipRRect(
                    borderRadius: BorderRadius.circular(10),
                    child: Image.network(
                      item.cover,
                      width: 112,
                      height: 70,
                      fit: BoxFit.cover,
                      errorBuilder: (_, _, _) => Container(width: 112, height: 70, color: c.surface),
                    ),
                  ),
                  const SizedBox(width: 12),
                ],
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        item.title,
                        maxLines: 2,
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(color: c.text, fontSize: 14.5, fontWeight: FontWeight.w700),
                      ),
                      if (meta.isNotEmpty) ...[
                        const SizedBox(height: 5),
                        Text(
                          meta,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: TextStyle(color: c.secondary, fontSize: 12),
                        ),
                      ],
                    ],
                  ),
                ),
                Icon(Icons.chevron_right_rounded, color: c.tertiary, size: 18),
              ],
            ),
          ),
        );
      }).toList(),
    );
  }
}

class _RichDetailBlocksSection extends StatelessWidget {
  final MediaDetail detail;
  final AppController ctrl;

  const _RichDetailBlocksSection({required this.detail, required this.ctrl});

  void _openLightbox(BuildContext context, String url) {
    showDialog<void>(
      context: context,
      barrierColor: Colors.black.withValues(alpha: 0.88),
      builder: (ctx) => Stack(
        children: [
          GestureDetector(
            onTap: () => Navigator.of(ctx).pop(),
            child: Center(
              child: InteractiveViewer(minScale: 0.8, maxScale: 4.0, child: Image.network(url, fit: BoxFit.contain)),
            ),
          ),
          Positioned(
            top: 24,
            right: 24,
            child: YMControlSurface(
              circle: true,
              width: 40,
              height: 40,
              onMedia: true,
              tooltip: '关闭预览',
              onTap: () => Navigator.of(ctx).pop(),
              child: const Icon(Icons.close_rounded, color: Colors.white, size: 20),
            ),
          ),
        ],
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: detail.blocks.map((block) {
        if (block.type == 'text') {
          final text = block.text ?? '';
          if (text.isEmpty) return const SizedBox.shrink();
          return Padding(
            padding: EdgeInsets.only(top: block.isHeading ? 8 : 0, bottom: 12),
            child: SelectableText(
              text,
              style: TextStyle(
                color: block.isHeading ? c.text : c.secondary,
                fontSize: block.isHeading ? 18 : 14.5,
                fontWeight: block.isHeading ? FontWeight.w800 : FontWeight.w400,
                height: block.isHeading ? 1.4 : 1.75,
              ),
            ),
          );
        }
        if (block.type == 'image') {
          final u = block.url ?? '';
          if (u.isEmpty) return const SizedBox.shrink();
          return Padding(
            padding: const EdgeInsets.only(bottom: 14),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                MouseRegion(
                  cursor: SystemMouseCursors.click,
                  child: GestureDetector(
                    onTap: () => _openLightbox(context, u),
                    child: ClipRRect(
                      borderRadius: BorderRadius.circular(14),
                      child: Container(
                        constraints: const BoxConstraints(maxHeight: 460),
                        width: double.infinity,
                        color: c.surface,
                        child: Image.network(
                          u,
                          fit: BoxFit.contain,
                          errorBuilder: (_, _, _) => SizedBox(
                            height: 180,
                            child: Center(child: Icon(Icons.broken_image_outlined, color: c.tertiary, size: 28)),
                          ),
                        ),
                      ),
                    ),
                  ),
                ),
                if (block.caption != null && block.caption!.isNotEmpty) ...[
                  const SizedBox(height: 6),
                  Text(block.caption!, style: TextStyle(color: c.tertiary, fontSize: 12)),
                ],
              ],
            ),
          );
        }
        if (block.type == 'video') {
          final poster = (block.poster != null && block.poster!.isNotEmpty) ? block.poster! : detail.cover;
          final fmt = (block.format ?? 'mp4').toUpperCase();
          return Padding(
            padding: const EdgeInsets.only(bottom: 16),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                MouseRegion(
                  cursor: SystemMouseCursors.click,
                  child: GestureDetector(
                    onTap: () => ctrl.playDirectBlockVideo(detail, block),
                    child: AspectRatio(
                      aspectRatio: 16 / 9,
                      child: ClipRRect(
                        borderRadius: BorderRadius.circular(14),
                        child: Stack(
                          fit: StackFit.expand,
                          children: [
                            if (poster.isNotEmpty)
                              Image.network(
                                poster,
                                fit: BoxFit.cover,
                                errorBuilder: (_, _, _) => Container(color: c.surface),
                              )
                            else
                              Container(color: c.surface),
                            Container(color: Colors.black.withValues(alpha: 0.30)),
                            Center(
                              child: Container(
                                width: 60,
                                height: 60,
                                decoration: BoxDecoration(
                                  shape: BoxShape.circle,
                                  color: Colors.black.withValues(alpha: 0.56),
                                  border: Border.all(color: Colors.white.withValues(alpha: 0.4), width: 1.2),
                                ),
                                child: const Icon(Icons.play_arrow_rounded, color: Colors.white, size: 34),
                              ),
                            ),
                            Positioned(
                              top: 10,
                              right: 10,
                              child: Container(
                                padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
                                decoration: BoxDecoration(
                                  color: Colors.black.withValues(alpha: 0.62),
                                  borderRadius: BorderRadius.circular(999),
                                ),
                                child: Text(
                                  fmt,
                                  style: const TextStyle(
                                    color: Colors.white,
                                    fontSize: 10.5,
                                    fontWeight: FontWeight.w800,
                                  ),
                                ),
                              ),
                            ),
                          ],
                        ),
                      ),
                    ),
                  ),
                ),
                if (block.caption != null && block.caption!.isNotEmpty) ...[
                  const SizedBox(height: 6),
                  Text(block.caption!, style: TextStyle(color: c.secondary, fontSize: 12.5)),
                ],
              ],
            ),
          );
        }
        return const SizedBox.shrink();
      }).toList(),
    );
  }
}

class _StatBadge extends StatelessWidget {
  final String label;
  final String value;
  final Color valueColor;

  const _StatBadge({required this.label, required this.value, required this.valueColor});

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      mainAxisSize: MainAxisSize.min,
      children: [
        Text(label, style: TextStyle(color: c.tertiary, fontSize: 11)),
        const SizedBox(height: 2),
        Text(
          value,
          style: TextStyle(
            color: valueColor,
            fontSize: 14.5,
            fontWeight: FontWeight.w800,
            fontFamily: IdjFonts.mono,
            fontFamilyFallback: IdjFonts.monoFallback,
          ),
        ),
      ],
    );
  }
}

class _AvatarInitial extends StatelessWidget {
  final String name;
  const _AvatarInitial(this.name);

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    return Container(
      color: c.accentSoft,
      alignment: Alignment.center,
      child: Text(
        name.isNotEmpty ? name.substring(0, 1) : '?',
        style: TextStyle(color: c.accent, fontSize: 20, fontWeight: FontWeight.w800),
      ),
    );
  }
}
