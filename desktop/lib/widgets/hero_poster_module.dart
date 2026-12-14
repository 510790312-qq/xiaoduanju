import 'dart:ui';
import 'package:material_ui/material_ui.dart';
import '../core/models.dart';
import '../theme/doodle_kit.dart';
import '../theme/idj_theme.dart';
import '../theme/motion_kit.dart';
import '../theme/skeleton_kit.dart';

/// 焦点推荐海报模块：首页与 TVBox 点播共用同一份实现，保证样式、
/// 尺寸（296 高、主海报 162x238 + 级联预览）与交互（圆点/级联海报
/// 切换、主海报进详情、立即播放、详情与选集、收藏）完全一致。
/// 数据由调用方传入已加载列表的前几条，本组件不发任何请求；
/// [picks] 为空且不在加载时默认不显示（TVBox 无封面数据时隐藏），
/// 首页传 [showEmptyStage] 保留空舞台氛围背景。
class HeroPosterModule extends StatelessWidget {
  final List<MediaItem> picks;
  final int activeIdx;
  final double viewportWidth;
  final double leftInset;
  final String? sourceName;
  final bool loading;
  final bool showEmptyStage;
  final ValueChanged<int> onSelect;
  final ValueChanged<MediaItem> onPlay;
  final ValueChanged<MediaItem> onOpenDetail;
  final bool Function(MediaItem item) isFavorited;
  final ValueChanged<MediaItem> onToggleFavorite;

  const HeroPosterModule({
    super.key,
    required this.picks,
    required this.activeIdx,
    required this.viewportWidth,
    required this.leftInset,
    this.sourceName,
    this.loading = false,
    this.showEmptyStage = false,
    required this.onSelect,
    required this.onPlay,
    required this.onOpenDetail,
    required this.isFavorited,
    required this.onToggleFavorite,
  });

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    final srcName = sourceName;
    final activeIdx = picks.isEmpty ? 0 : this.activeIdx % picks.length;
    if (picks.isEmpty && !loading && !showEmptyStage) {
      return const SizedBox.shrink();
    }
    final item = picks.isEmpty ? null : picks[activeIdx];
    final totalPicks = picks.length;
    final showCascade = viewportWidth >= 1060 && totalPicks >= 2;
    final showThird = viewportWidth >= 1220 && totalPicks >= 3;
    final next1 = totalPicks >= 2 ? picks[(activeIdx + 1) % totalPicks] : null;
    final next2 = totalPicks >= 3 ? picks[(activeIdx + 2) % totalPicks] : null;

    return SizedBox(
      height: 296,
      child: Stack(
        fit: StackFit.expand,
        children: [
          // 1) Silky 50px Gaussian-blurred Ambient Cinema Glow (extracts color mood, ZERO upscaled pixelation!)
          if (item != null && item.cover.isNotEmpty)
            ClipRect(
              child: Transform.scale(
                scale: 1.18,
                child: ImageFiltered(
                  imageFilter: ImageFilter.blur(sigmaX: 52, sigmaY: 52),
                  child: Opacity(
                    opacity: c.dark ? 0.44 : 0.16,
                    child: Image.network(
                      item.cover,
                      fit: BoxFit.cover,
                      filterQuality: FilterQuality.low,
                      errorBuilder: (_, _, _) => const SizedBox.shrink(),
                    ),
                  ),
                ),
              ),
            )
          else
            Container(
              decoration: BoxDecoration(
                gradient: RadialGradient(
                  center: const Alignment(-0.4, -0.7),
                  radius: 1.25,
                  colors: [c.ambientStart, c.ambientMid, c.bg],
                ),
              ),
            ),

          // Seamless vertical & horizontal editorial vignette into page background
          DecoratedBox(
            decoration: BoxDecoration(
              gradient: LinearGradient(
                begin: Alignment.topCenter,
                end: Alignment.bottomCenter,
                colors: [
                  c.bg.withValues(alpha: c.dark ? 0.62 : 0.74),
                  c.bg.withValues(alpha: c.dark ? 0.26 : 0.46),
                  c.bg.withValues(alpha: c.dark ? 0.78 : 0.90),
                  c.bg,
                  c.bg,
                ],
                stops: const [0.0, 0.30, 0.72, 0.92, 1.0],
              ),
            ),
          ),
          DecoratedBox(
            decoration: BoxDecoration(
              gradient: LinearGradient(
                begin: Alignment.centerLeft,
                end: Alignment.centerRight,
                colors: [
                  c.bg.withValues(alpha: 0.88),
                  c.bg.withValues(alpha: 0.35),
                  c.bg.withValues(alpha: 0.0),
                ],
                stops: const [0.0, 0.52, 1.0],
              ),
            ),
          ),

          // 2) Editorial Left Info + Crisp Native 2:3 Portrait Poster Deck on Right
          if (item != null)
            Positioned(
              left: leftInset,
              right: (viewportWidth * 0.025).clamp(20.0, 36.0),
              top: 8,
              bottom: 20,
              child: Row(
                crossAxisAlignment: CrossAxisAlignment.end,
                children: [
                  // Left editorial column
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      mainAxisAlignment: MainAxisAlignment.end,
                      children: [
                        // Editorial kicker pill
                        Row(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            Container(
                              padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
                              decoration: BoxDecoration(
                                color: c.accent.withValues(alpha: c.dark ? 0.16 : 0.14),
                                borderRadius: BorderRadius.circular(999),
                                border: Border.all(color: c.accent.withValues(alpha: 0.42)),
                              ),
                              child: Row(
                                mainAxisSize: MainAxisSize.min,
                                children: [
                                  Icon(Icons.local_fire_department_rounded, size: 13, color: c.accent),
                                  const SizedBox(width: 4),
                                  Text(
                                    '焦点推荐 #${activeIdx + 1}',
                                    style: TextStyle(
                                      color: c.accent,
                                      fontSize: 11.5,
                                      fontWeight: FontWeight.w800,
                                      fontFamily: IdjFonts.mono, fontFamilyFallback: IdjFonts.monoFallback,
                                    ),
                                  ),
                                ],
                              ),
                            ),
                            if (srcName != null && srcName.isNotEmpty) ...[
                              const SizedBox(width: 8),
                              Text(
                                srcName,
                                style: TextStyle(color: c.secondary, fontSize: 12, fontWeight: FontWeight.w600),
                              ),
                            ],
                          ],
                        ),
                        const SizedBox(height: 12),
                        Text(
                          item.title,
                          maxLines: 2,
                          overflow: TextOverflow.ellipsis,
                          style: TextStyle(
                            color: c.text,
                            fontSize: 30,
                            height: 1.15,
                            fontWeight: FontWeight.w800,
                            letterSpacing: -0.5,
                          ),
                        ),
                        const SizedBox(height: 10),
                        Wrap(
                          spacing: 10,
                          runSpacing: 6,
                          crossAxisAlignment: WrapCrossAlignment.center,
                          children: [
                            if (item.score != null && item.score!.isNotEmpty)
                              Text(
                                '${item.score} 分',
                                style: TextStyle(color: c.accentWarm, fontSize: 13.5, fontWeight: FontWeight.w800),
                              ),
                            if (item.displayMeta.isNotEmpty)
                              Text(item.displayMeta, style: TextStyle(color: c.secondary, fontSize: 13)),
                            ...item.tags.take(3).map(
                              (tag) => Container(
                                padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
                                decoration: BoxDecoration(
                                  color: c.text.withValues(alpha: 0.08),
                                  borderRadius: BorderRadius.circular(999),
                                ),
                                child: Text(tag, style: TextStyle(color: c.secondary, fontSize: 11.5)),
                              ),
                            ),
                          ],
                        ),
                        const SizedBox(height: 18),
                        Row(
                          children: [
                            MouseRegion(
                              cursor: SystemMouseCursors.click,
                              child: GestureDetector(
                                onTap: () => onPlay(item),
                                child: ClipRRect(
                                  borderRadius: BorderRadius.circular(999),
                                  child: Container(
                                    height: 42,
                                    color: c.text,
                                    child: Stack(
                                      alignment: Alignment.center,
                                      children: [
                                        Padding(
                                          padding: const EdgeInsets.symmetric(horizontal: 22),
                                          child: Row(
                                            mainAxisSize: MainAxisSize.min,
                                            children: [
                                              Icon(
                                                item.kind == 'comic'
                                                    ? Icons.menu_book_rounded
                                                    : Icons.play_arrow_rounded,
                                                color: c.bg,
                                                size: 20,
                                              ),
                                              const SizedBox(width: 6),
                                              Text(
                                                item.kind == 'comic' ? '开始阅读' : '立即播放',
                                                style: TextStyle(color: c.bg, fontSize: 14, fontWeight: FontWeight.w800),
                                              ),
                                            ],
                                          ),
                                        ),
                                        Positioned(
                                          left: 0,
                                          right: 0,
                                          bottom: 0,
                                          height: 3.5,
                                          child: FractionallySizedBox(
                                            alignment: Alignment.centerLeft,
                                            widthFactor: 0.42,
                                            child: Container(color: c.accent),
                                          ),
                                        ),
                                      ],
                                    ),
                                  ),
                                ),
                              ),
                            ),
                            const SizedBox(width: 10),
                            Builder(
                              builder: (btnCtx) => YMControlSurface(
                                radius: 999,
                                height: 42,
                                padding: const EdgeInsets.symmetric(horizontal: 18),
                                onTap: () {
                                  IdjMotionOrigin.captureDetail(
                                    btnCtx,
                                    borderRadius: 21.0,
                                    coverUrl: item.cover,
                                    title: item.title,
                                  );
                                  onOpenDetail(item);
                                },
                                child: Center(
                                  widthFactor: 1.0,
                                  child: Text(
                                    '详情与选集',
                                    style: TextStyle(color: c.text, fontSize: 13.5, fontWeight: FontWeight.w700),
                                  ),
                                ),
                              ),
                            ),
                            const SizedBox(width: 10),
                            YMControlSurface(
                              circle: true,
                              width: 42,
                              height: 42,
                              tooltip: isFavorited(item) ? '取消收藏' : '加入收藏',
                              onTap: () => onToggleFavorite(item),
                              child: Icon(
                                isFavorited(item) ? Icons.favorite : Icons.favorite_border,
                                size: 19,
                                color: isFavorited(item) ? c.favorite : c.text,
                              ),
                            ),
                            if (totalPicks > 1) ...[
                              const SizedBox(width: 18),
                              Row(
                                mainAxisSize: MainAxisSize.min,
                                children: List.generate(totalPicks, (i) {
                                  final on = i == activeIdx;
                                  return MouseRegion(
                                    cursor: SystemMouseCursors.click,
                                    child: GestureDetector(
                                      onTap: () => onSelect(i),
                                      child: AnimatedContainer(
                                        duration: const Duration(milliseconds: 180),
                                        width: on ? 22 : 7,
                                        height: 7,
                                        margin: const EdgeInsets.symmetric(horizontal: 3),
                                        decoration: BoxDecoration(
                                          color: on ? c.accent : c.text.withValues(alpha: 0.25),
                                          borderRadius: BorderRadius.circular(999),
                                        ),
                                      ),
                                    ),
                                  );
                                }),
                              ),
                            ],
                          ],
                        ),
                      ],
                    ),
                  ),

                  const SizedBox(width: 28),

                  // Right: Razor-sharp Native 2:3 Portrait Poster Spotlight + Cascading Preview Cards!
                  Row(
                    crossAxisAlignment: CrossAxisAlignment.end,
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      _HeroPosterCard(
                        item: item,
                        width: 162,
                        height: 238,
                        active: true,
                        badge: '#${activeIdx + 1}',
                        onTap: () => onOpenDetail(item),
                      ),
                      if (showCascade && next1 != null) ...[
                        const SizedBox(width: 12),
                        _HeroPosterCard(
                          item: next1,
                          width: 118,
                          height: 174,
                          active: false,
                          opacity: 0.84,
                          badge: '#${((activeIdx + 1) % totalPicks) + 1}',
                          onTap: () => onSelect((activeIdx + 1) % totalPicks),
                        ),
                      ],
                      if (showThird && next2 != null) ...[
                        const SizedBox(width: 10),
                        _HeroPosterCard(
                          item: next2,
                          width: 96,
                          height: 142,
                          active: false,
                          opacity: 0.56,
                          badge: '#${((activeIdx + 2) % totalPicks) + 1}',
                          onTap: () => onSelect((activeIdx + 2) % totalPicks),
                        ),
                      ],
                    ],
                  ),
                ],
              ),
            )
          else if (loading)
            Positioned(
              left: leftInset,
              right: (viewportWidth * 0.025).clamp(20.0, 36.0),
              top: 8,
              bottom: 20,
              child: const YMShimmerScope(
                child: Row(
                  crossAxisAlignment: CrossAxisAlignment.end,
                  children: [
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        mainAxisAlignment: MainAxisAlignment.end,
                        children: [
                          YMSkeletonBox(width: 118, height: 24, radius: 999),
                          SizedBox(height: 14),
                          YMSkeletonBox(width: 340, height: 32, radius: 10),
                          SizedBox(height: 12),
                          YMSkeletonBox(width: 220, height: 16, radius: 6),
                          SizedBox(height: 20),
                          Row(
                            children: [
                              YMSkeletonBox(width: 124, height: 42, radius: 999),
                              SizedBox(width: 10),
                              YMSkeletonBox(width: 110, height: 42, radius: 999),
                            ],
                          ),
                        ],
                      ),
                    ),
                    SizedBox(width: 28),
                    YMSkeletonBox(width: 162, height: 238, radius: 16, subtleBorder: true),
                    SizedBox(width: 12),
                    YMSkeletonBox(width: 118, height: 174, radius: 14, subtleBorder: true),
                  ],
                ),
              ),
            ),
        ],
      ),
    );
  }
}

class _HeroPosterCard extends StatefulWidget {
  final MediaItem item;
  final double width;
  final double height;
  final bool active;
  final double opacity;
  final String badge;
  final VoidCallback onTap;

  const _HeroPosterCard({
    required this.item,
    required this.width,
    required this.height,
    required this.active,
    this.opacity = 1.0,
    required this.badge,
    required this.onTap,
  });

  @override
  State<_HeroPosterCard> createState() => _HeroPosterCardState();
}

class _HeroPosterCardState extends State<_HeroPosterCard> {
  bool _hover = false;

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    final radius = widget.active ? 16.0 : 13.0;
    final reduced = IdjMotion.isReducedMotion(context);
    return MouseRegion(
      cursor: SystemMouseCursors.click,
      onEnter: (_) => setState(() => _hover = true),
      onExit: (_) => setState(() => _hover = false),
      child: GestureDetector(
        onTap: () {
          if (widget.active) {
            IdjMotionOrigin.captureDetail(
              context,
              borderRadius: radius,
              coverUrl: widget.item.cover,
              title: widget.item.title,
            );
          }
          widget.onTap();
        },
        child: AnimatedOpacity(
          duration: reduced ? IdjMotion.reducedFade : const Duration(milliseconds: 180),
          opacity: _hover ? 1.0 : widget.opacity,
          child: AnimatedScale(
            duration: reduced ? Duration.zero : const Duration(milliseconds: 180),
            curve: IdjMotion.continuityCurve,
            scale: (!reduced && _hover) ? 1.035 : 1.0,
            child: Container(
              width: widget.width,
              height: widget.height,
              decoration: BoxDecoration(
                borderRadius: BorderRadius.circular(radius),
                border: Border.all(
                  color: widget.active
                      ? c.accent.withValues(alpha: 0.72)
                      : (_hover ? c.text.withValues(alpha: 0.35) : c.hairline),
                  width: widget.active ? 1.6 : 1.0,
                ),
                boxShadow: [
                  BoxShadow(
                    color: Colors.black.withValues(
                      alpha: c.dark
                          ? (widget.active ? 0.50 : 0.32)
                          : (widget.active ? 0.16 : 0.10),
                    ),
                    blurRadius: widget.active ? (c.dark ? 26 : 16) : (c.dark ? 14 : 10),
                    offset: Offset(0, c.dark ? 10 : 6),
                  ),
                ],
              ),
              child: ClipRRect(
                borderRadius: BorderRadius.circular(radius - 1),
                child: Stack(
                  fit: StackFit.expand,
                  children: [
                    if (widget.item.cover.isNotEmpty)
                      Image.network(
                        widget.item.cover,
                        fit: BoxFit.cover,
                        filterQuality: FilterQuality.high,
                        errorBuilder: (_, _, _) => Container(
                          color: c.surface,
                          alignment: Alignment.center,
                          child: Icon(Icons.movie_outlined, color: c.tertiary, size: 28),
                        ),
                      )
                    else
                      Container(color: c.surface),
                    Positioned(
                      top: 8,
                      left: 8,
                      child: Container(
                        padding: const EdgeInsets.symmetric(horizontal: 7, vertical: 3),
                        decoration: BoxDecoration(
                          color: widget.active ? c.accent : Colors.black.withValues(alpha: 0.65),
                          borderRadius: BorderRadius.circular(999),
                        ),
                        child: Text(
                          widget.badge,
                          style: TextStyle(
                            color: widget.active ? c.onAccent : Colors.white,
                            fontSize: 10.5,
                            fontWeight: FontWeight.w800,
                            fontFamily: IdjFonts.mono, fontFamilyFallback: IdjFonts.monoFallback,
                          ),
                        ),
                      ),
                    ),
                    if (!widget.active)
                      Positioned(
                        left: 0,
                        right: 0,
                        bottom: 0,
                        child: Container(
                          padding: const EdgeInsets.fromLTRB(8, 22, 8, 8),
                          decoration: const BoxDecoration(
                            gradient: LinearGradient(
                              begin: Alignment.topCenter,
                              end: Alignment.bottomCenter,
                              colors: [Colors.transparent, Color(0xD90A0A0C)],
                            ),
                          ),
                          child: Text(
                            widget.item.title,
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: const TextStyle(
                              color: Colors.white,
                              fontSize: 11,
                              fontWeight: FontWeight.w700,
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
      ),
    );
  }
}
