import 'dart:collection';
import 'dart:math' as math;
import 'dart:ui' as ui;
import 'package:flutter/scheduler.dart';
import 'package:material_ui/material_ui.dart';
import 'package:media_kit/media_kit.dart';
import '../core/models.dart';
import '../theme/idj_theme.dart';

/// Snapshot of player playback state read by [DanmakuOverlay] each frame.
class DanmakuPlaybackState {
  final Duration position;
  final bool playing;
  final bool buffering;
  final double rate;

  const DanmakuPlaybackState({
    required this.position,
    required this.playing,
    required this.buffering,
    this.rate = 1.0,
  });
}

/// Scheduled comment placed on the monotonic virtual stage timeline.
class ScheduledDanmaku {
  final int id;
  final String text;
  final Color color;
  final bool isHot;
  final double time;
  final double duration;
  final int lane;
  final double topY;
  final double textWidth;
  final double speed;
  final bool pinned;

  const ScheduledDanmaku({
    required this.id,
    required this.text,
    required this.color,
    required this.isHot,
    required this.time,
    required this.duration,
    required this.lane,
    required this.topY,
    required this.textWidth,
    required this.speed,
    required this.pinned,
  });
}

/// Pure, testable virtual stage timeline with per-lane clearance carry-over across seamless episodes.
class DanmakuStageTimeline {
  double stageOffset = 0.0;
  List<ScheduledDanmaku> entries = const [];
  double maxScheduledDuration = 18.0;
  List<double> laneTailClearAt = [];
  List<double> laneExitAt = [];
  List<double> pinnedClearAt = [];
  int _nextId = 1;

  static const _emojiMap = <String, String>{
    '[笑哭]': '😂',
    '[赞]': '👍',
    '[强]': '👍',
    '[捂脸]': '🤦',
    '[大哭]': '😭',
    '[泪奔]': '😭',
    '[流泪]': '😢',
    '[比心]': '🫶',
    '[爱心]': '❤️',
    '[狗头]': '🐶',
    '[玫瑰]': '🌹',
    '[色]': '😍',
    '[爱慕]': '🥰',
    '[呲牙]': '😁',
    '[偷笑]': '🤭',
    '[发怒]': '😠',
    '[惊呆]': '😲',
    '[惊讶]': '😮',
    '[鼓掌]': '👏',
    '[思考]': '🤔',
    '[好的]': '👌',
    '[灵机一动]': '💡',
    '[看]': '👀',
    '[吃瓜]': '🍉',
    '[打call]': '📣',
  };

  static String formatDanmakuText(String raw) {
    var s = raw.replaceAll(RegExp(r'[\r\n]+'), ' ').trim();
    if (s.contains('[')) {
      s = s.replaceAllMapped(RegExp(r'\[[^\]]{1,6}\]'), (m) => _emojiMap[m.group(0)] ?? m.group(0)!);
    }
    return s;
  }

  static Color resolveColor(String hex, bool isHot) {
    final cleaned = hex.trim().replaceFirst('#', '');
    if (cleaned.length == 6) {
      final parsed = int.tryParse(cleaned, radix: 16);
      if (parsed != null) {
        final col = Color(0xFF000000 | parsed);
        if (col == Colors.white && isHot) {
          return const Color(0xFFFFF3B0);
        }
        return col;
      }
    }
    return isHot ? const Color(0xFFFFF3B0) : Colors.white;
  }

  void reset() {
    stageOffset = 0.0;
    entries = const [];
    maxScheduledDuration = 18.0;
    laneTailClearAt = [];
    laneExitAt = [];
    pinnedClearAt = [];
  }

  /// Advances the virtual stage origin by [advanceBy] seconds while retaining still-in-flight
  /// comments and carrying over per-lane clearance timestamps so episode N+1 never collides with
  /// episode N's trailing comments.
  void advanceSeamless({
    required double advanceBy,
    required double currentStageClockSec,
  }) {
    if (advanceBy > 0) {
      stageOffset += advanceBy;
    }
    pruneExpired(currentStageClockSec);
  }

  void pruneExpired(double currentStageClockSec) {
    if (entries.isEmpty) return;
    final keepAfter = currentStageClockSec - 0.5;
    final retained = <ScheduledDanmaku>[];
    for (final e in entries) {
      if (e.time + e.duration > keepAfter) {
        retained.add(e);
      }
    }
    entries = retained;
  }

  void _ensureLaneArrays(int maxLanes, {required bool resetValues}) {
    if (resetValues || laneTailClearAt.isEmpty) {
      laneTailClearAt = List<double>.filled(maxLanes, -9999.0);
      laneExitAt = List<double>.filled(maxLanes, -9999.0);
      pinnedClearAt = List<double>.filled(maxLanes, -9999.0);
      return;
    }
    if (laneTailClearAt.length == maxLanes) return;
    final nextTail = List<double>.filled(maxLanes, -9999.0);
    final nextExit = List<double>.filled(maxLanes, -9999.0);
    final nextPinned = List<double>.filled(maxLanes, -9999.0);
    final copyLen = math.min(maxLanes, laneTailClearAt.length);
    for (int i = 0; i < copyLen; i++) {
      nextTail[i] = laneTailClearAt[i];
      nextExit[i] = laneExitAt[i];
      nextPinned[i] = pinnedClearAt[i];
    }
    laneTailClearAt = nextTail;
    laneExitAt = nextExit;
    pinnedClearAt = nextPinned;
  }

  List<ScheduledDanmaku> scheduleBatch({
    required List<DanmakuItem> items,
    required double width,
    required double height,
    required double fontSize,
    required double speedMult,
    required bool compact,
    required double Function(String cleanText, bool isHot) measureTextWidth,
    bool preserveExisting = false,
    double? currentStageClockSec,
  }) {
    if (width < 80 || height < 24) {
      if (!preserveExisting) {
        entries = const [];
        maxScheduledDuration = 18.0;
      }
      return entries;
    }

    final laneHeight = (fontSize * 1.44).ceilToDouble();
    final maxLanes = (height / laneHeight).floor().clamp(1, compact ? 4 : 24);
    _ensureLaneArrays(maxLanes, resetValues: !preserveExisting);

    final out = <ScheduledDanmaku>[];
    var maxDur = preserveExisting ? maxScheduledDuration : 12.0;

    if (preserveExisting && entries.isNotEmpty) {
      final keepAfter = (currentStageClockSec ?? stageOffset) - 0.5;
      for (final e in entries) {
        if (e.time + e.duration > keepAfter) {
          out.add(e);
          if (e.duration > maxDur) maxDur = e.duration;
        }
      }
    }

    if (items.isEmpty) {
      entries = out;
      maxScheduledDuration = maxDur;
      return entries;
    }

    final sorted = List<DanmakuItem>.from(items)..sort((a, b) => a.time.compareTo(b.time));

    final baseSpeed = (compact
            ? (width / 3.8).clamp(88.0, 145.0)
            : (width / 7.4).clamp(115.0, 260.0)) *
        speedMult;
    final horizontalGap = compact ? 22.0 : (fontSize * 1.8).clamp(32.0, 72.0);

    for (final dm in sorted) {
      final cleanText = formatDanmakuText(dm.text);
      if (cleanText.isEmpty) continue;
      final isHot = dm.likes >= 50;
      final tw = measureTextWidth(cleanText, isHot);
      final color = resolveColor(dm.color, isHot);
      final vTime = stageOffset + dm.time;

      if (dm.mode == 'top' || dm.mode == 'bottom') {
        int chosen = -1;
        for (int l = 0; l < maxLanes; l++) {
          if (vTime >= pinnedClearAt[l]) {
            chosen = l;
            break;
          }
        }
        if (chosen == -1) continue;
        final dur = (3.8 / speedMult).clamp(1.8, 7.5);
        if (dur > maxDur) maxDur = dur;
        pinnedClearAt[chosen] = vTime + dur + 0.15;
        out.add(ScheduledDanmaku(
          id: _nextId++,
          text: cleanText,
          color: color,
          isHot: isHot,
          time: vTime,
          duration: dur,
          lane: chosen,
          topY: chosen * laneHeight + 2.0,
          textWidth: tw,
          speed: 0.0,
          pinned: true,
        ));
        continue;
      }

      final lenBoost = 1.0 + (tw / width).clamp(0.0, 0.5) * 0.42;
      final speed = baseSpeed * lenBoost;
      final totalDist = width + tw + 16.0;
      final dur = totalDist / speed;
      if (dur > maxDur) maxDur = dur;
      final timeToEnterFully = (tw + horizontalGap) / speed;
      final timeToReachLeftEdge = width / speed;

      int chosen = -1;
      for (int l = 0; l < maxLanes; l++) {
        if (vTime >= laneTailClearAt[l] && (vTime + timeToReachLeftEdge) >= laneExitAt[l]) {
          chosen = l;
          break;
        }
      }
      if (chosen == -1) {
        continue;
      }

      laneTailClearAt[chosen] = vTime + timeToEnterFully;
      laneExitAt[chosen] = vTime + dur;
      out.add(ScheduledDanmaku(
        id: _nextId++,
        text: cleanText,
        color: color,
        isHot: isHot,
        time: vTime,
        duration: dur,
        lane: chosen,
        topY: chosen * laneHeight + 2.0,
        textWidth: tw,
        speed: speed,
        pinned: false,
      ));
    }

    if (preserveExisting) {
      out.sort((a, b) => a.time.compareTo(b.time));
    }
    entries = out;
    maxScheduledDuration = maxDur;
    return entries;
  }
}

/// High-FPS, collision-free, non-clamping Continuous Virtual Danmaku Stage.
/// - Pre-schedules fixed lanes per layout & item list so comments NEVER jump lanes mid-flight.
/// - Keeps a monotonic virtual stage clock across seamless episode auto-advances so ep N's in-flight
///   comments glide off naturally while ep N+1 inherits trailing lane clearance with zero blank gap.
/// - Uses a ValueNotifier-driven CustomPainter (zero widget tree rebuilds per frame!) anchored to libmpv stream position.
/// - Caches laid-out stroke & fill TextPainters in a bounded LRU keyed by stable entry id.
class DanmakuOverlay extends StatefulWidget {
  final List<DanmakuItem> items;
  final Player? player;
  final DanmakuPlaybackState Function()? playbackStateReader;
  final double opacity;
  final double fontSize;
  final double topAreaRatio;
  final double speed;
  final bool compact;
  final bool avoidSubtitles;
  final double? stageHeight;
  final String fontPreset;
  final int transitionSeq;
  final bool isSeamlessAdvance;
  final double previousEpisodeDurationSec;

  const DanmakuOverlay({
    super.key,
    required this.items,
    this.player,
    this.playbackStateReader,
    required this.opacity,
    required this.fontSize,
    required this.topAreaRatio,
    this.speed = 1.0,
    this.compact = false,
    this.avoidSubtitles = false,
    this.stageHeight,
    this.fontPreset = 'bundled',
    this.transitionSeq = 0,
    this.isSeamlessAdvance = false,
    this.previousEpisodeDurationSec = 0.0,
  }) : assert(player != null || playbackStateReader != null);

  /// Computes the danmaku overlay height within a video stage of [stageHeight].
  /// When [avoidSubtitles] is enabled, reserves the bottom ~18% of the stage as a subtitle-safe zone.
  static double computeStageAreaHeight(
    double stageHeight, {
    required double topAreaRatio,
    required bool avoidSubtitles,
    double topInset = 12.0,
  }) {
    if (stageHeight <= 0) return 0.0;
    final rawMax = (stageHeight - topInset * 2).clamp(48.0, stageHeight);
    final safeCeiling = avoidSubtitles
        ? (stageHeight * 0.82 - topInset).clamp(48.0, rawMax)
        : rawMax;
    final desired = stageHeight * topAreaRatio;
    final minH = math.min(96.0, safeCeiling);
    return desired.clamp(minH, safeCeiling);
  }

  @override
  State<DanmakuOverlay> createState() => _DanmakuOverlayState();
}

class _DanmakuOverlayState extends State<DanmakuOverlay> with SingleTickerProviderStateMixin {
  late final Ticker _ticker;
  final ValueNotifier<double> _clockNotifier = ValueNotifier<double>(0.0);
  final DanmakuStageTimeline _timeline = DanmakuStageTimeline();
  final _DanmakuPainterCache _painterCache = _DanmakuPainterCache();

  Duration _lastTickElapsed = Duration.zero;
  double _stageClockSec = 0.0;
  double _lastRawPlayerSec = -1.0;
  bool _awaitingPositionResetAfterSeamless = false;
  double _preSeamlessPlayerSec = 0.0;
  double _seamlessGuardElapsedSec = 0.0;

  // Schedule invalidation tracking
  bool _needsSchedule = true;
  bool _pendingPreserveExisting = false;
  double _scheduledWidth = 0;
  double _scheduledHeight = 0;
  double _scheduledFontSize = 0;
  double _scheduledSpeed = 0;
  bool _scheduledCompact = false;
  bool _scheduledAvoidSubtitles = false;
  String _scheduledFontPreset = '';

  /// Exposed for widget testing via State lookup without breaking encapsulation.
  @visibleForTesting
  DanmakuStageTimeline get debugTimeline => _timeline;

  @visibleForTesting
  double get debugStageClockSec => _stageClockSec;

  DanmakuPlaybackState _readPlaybackState() {
    if (widget.playbackStateReader != null) {
      return widget.playbackStateReader!();
    }
    final s = widget.player!.state;
    return DanmakuPlaybackState(
      position: s.position,
      playing: s.playing,
      buffering: s.buffering,
      rate: s.rate,
    );
  }

  @override
  void initState() {
    super.initState();
    final initialSec = _readPlaybackState().position.inMilliseconds / 1000.0;
    _stageClockSec = initialSec;
    _lastRawPlayerSec = initialSec;
    _clockNotifier.value = _stageClockSec;
    _ticker = createTicker(_onTick)..start();
  }

  @override
  void didUpdateWidget(covariant DanmakuOverlay oldWidget) {
    super.didUpdateWidget(oldWidget);
    final seqChanged = widget.transitionSeq != oldWidget.transitionSeq;
    final itemsChanged =
        !identical(oldWidget.items, widget.items) || oldWidget.items.length != widget.items.length;

    if (seqChanged) {
      if (widget.isSeamlessAdvance) {
        final advanceBy = widget.previousEpisodeDurationSec > 0
            ? widget.previousEpisodeDurationSec
            : math.max(0.0, _stageClockSec - _timeline.stageOffset);
        _timeline.advanceSeamless(
          advanceBy: advanceBy,
          currentStageClockSec: _stageClockSec,
        );
        // Keep stage clock strictly monotonic across ep N -> ep N+1 boundary.
        _stageClockSec = math.max(_stageClockSec, _timeline.stageOffset);
        _clockNotifier.value = _stageClockSec;
        _awaitingPositionResetAfterSeamless = true;
        _preSeamlessPlayerSec = _lastRawPlayerSec;
        _seamlessGuardElapsedSec = 0.0;
        _pendingPreserveExisting = true;
        _needsSchedule = true;
        if (_scheduledWidth >= 80 && _scheduledHeight >= 24) {
          _ensureSchedule(_scheduledWidth, _scheduledHeight);
        }
      } else {
        // Manual episode switch / jump / new drama: clear cleanly and start at t = 0.
        _timeline.reset();
        _painterCache.clear();
        _awaitingPositionResetAfterSeamless = false;
        _seamlessGuardElapsedSec = 0.0;
        _stageClockSec = 0.0;
        _lastRawPlayerSec = _readPlaybackState().position.inMilliseconds / 1000.0;
        _clockNotifier.value = 0.0;
        _pendingPreserveExisting = false;
        _needsSchedule = true;
        if (_scheduledWidth >= 80 && _scheduledHeight >= 24) {
          _ensureSchedule(_scheduledWidth, _scheduledHeight);
        }
      }
      return;
    }

    if (itemsChanged) {
      // Async danmaku arrived for the current episode (preserve any in-flight comments from seamless ep N).
      _pendingPreserveExisting = oldWidget.items.isEmpty && widget.items.isNotEmpty;
      _needsSchedule = true;
      if (_scheduledWidth >= 80 && _scheduledHeight >= 24) {
        _ensureSchedule(_scheduledWidth, _scheduledHeight);
      }
    }
  }

  void _onTick(Duration elapsed) {
    if (!mounted) return;
    final dtSec = _lastTickElapsed == Duration.zero
        ? 0.0
        : (elapsed - _lastTickElapsed).inMicroseconds / 1000000.0;
    _lastTickElapsed = elapsed;

    final state = _readPlaybackState();
    final playerSec = state.position.inMilliseconds / 1000.0;
    final playing = state.playing && !state.buffering;

    if (_awaitingPositionResetAfterSeamless) {
      _seamlessGuardElapsedSec += dtSec > 0 ? dtSec : 0.0;
      final hasReset = playerSec < 2.5 ||
          (_preSeamlessPlayerSec > 3.0 && playerSec < _preSeamlessPlayerSec - 1.0) ||
          _seamlessGuardElapsedSec > 1.5;
      if (hasReset) {
        _awaitingPositionResetAfterSeamless = false;
        _lastRawPlayerSec = playerSec;
      }
    }

    if (!_awaitingPositionResetAfterSeamless && (playerSec - _lastRawPlayerSec).abs() > 0.001) {
      final virtualPlayerSec = _timeline.stageOffset + playerSec;
      final drift = (virtualPlayerSec - _stageClockSec).abs();
      if (drift > 0.35 || !playing) {
        _stageClockSec = virtualPlayerSec;
      } else {
        // Gentle pull towards authoritative media position so animations never stutter
        _stageClockSec += (virtualPlayerSec - _stageClockSec) * 0.25;
      }
      _lastRawPlayerSec = playerSec;
    }

    if (playing && dtSec > 0 && dtSec < 0.25) {
      final rate = state.rate > 0 ? state.rate : 1.0;
      _stageClockSec += dtSec * rate;
    }

    // Repaint ONLY the CustomPaint layer when playhead moved (0 widget rebuilds; 0 repaints while paused).
    if ((_stageClockSec - _clockNotifier.value).abs() > 1e-4) {
      _clockNotifier.value = _stageClockSec;
    }
  }

  @override
  void dispose() {
    _ticker.dispose();
    _painterCache.clear();
    _clockNotifier.dispose();
    super.dispose();
  }

  double get _effectiveFontSize {
    final base = widget.fontSize.clamp(kDanmakuMinFontSize, kDanmakuMaxFontSize);
    return widget.compact ? (base * 0.65).clamp(13.0, 22.0) : base;
  }

  double get _effectiveSpeed => widget.speed.clamp(kDanmakuMinSpeed, kDanmakuMaxSpeed);

  double _effectiveScheduleHeight(double boxHeight) {
    if (!widget.avoidSubtitles) return boxHeight;
    if (widget.stageHeight != null && widget.stageHeight! > 0) {
      final ceiling = (widget.stageHeight! * 0.82 - 12.0).clamp(48.0, boxHeight);
      return math.min(boxHeight, ceiling);
    }
    // Standalone overlay occupying the full viewport: reserve bottom 18% for subtitles.
    return (boxHeight * 0.82).clamp(24.0, boxHeight);
  }

  void _ensureSchedule(double width, double rawHeight) {
    final height = _effectiveScheduleHeight(rawHeight);
    final fontSize = _effectiveFontSize;
    final speedMult = _effectiveSpeed;
    final layoutChanged = (_scheduledWidth - width).abs() >= 4.0 ||
        (_scheduledHeight - height).abs() >= 4.0 ||
        (_scheduledFontSize - fontSize).abs() >= 0.2 ||
        (_scheduledSpeed - speedMult).abs() >= 0.01 ||
        _scheduledCompact != widget.compact ||
        _scheduledAvoidSubtitles != widget.avoidSubtitles ||
        _scheduledFontPreset != widget.fontPreset;

    if (!_needsSchedule && !layoutChanged) {
      return;
    }

    final preserveExisting = !layoutChanged && _pendingPreserveExisting;
    _needsSchedule = false;
    _pendingPreserveExisting = false;
    _scheduledWidth = width;
    _scheduledHeight = height;
    _scheduledFontSize = fontSize;
    _scheduledSpeed = speedMult;
    _scheduledCompact = widget.compact;
    _scheduledAvoidSubtitles = widget.avoidSubtitles;
    _scheduledFontPreset = widget.fontPreset;

    if (layoutChanged) {
      // Visual style / viewport changed: cached TextPainters must be rebuilt.
      _painterCache.clear();
    }

    final fontFamily = IdjFonts.primarySans(widget.fontPreset);
    final fallbacks = IdjFonts.sansFallback(widget.fontPreset);
    final measurer = TextPainter(textDirection: ui.TextDirection.ltr, maxLines: 1);

    _timeline.scheduleBatch(
      items: widget.items,
      width: width,
      height: height,
      fontSize: fontSize,
      speedMult: speedMult,
      compact: widget.compact,
      preserveExisting: preserveExisting,
      currentStageClockSec: _stageClockSec,
      measureTextWidth: (cleanText, isHot) {
        final style = TextStyle(
          fontSize: fontSize,
          fontWeight: isHot ? FontWeight.w800 : FontWeight.w700,
          fontFamily: fontFamily,
          fontFamilyFallback: fallbacks,
          height: 1.15,
        );
        measurer.text = TextSpan(text: cleanText, style: style);
        measurer.layout();
        return measurer.width;
      },
    );

    measurer.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return IgnorePointer(
      child: LayoutBuilder(
        builder: (_, box) {
          final w = box.maxWidth;
          final h = box.maxHeight;
          _ensureSchedule(w, h);
          return ClipRect(
            child: Opacity(
              opacity: widget.opacity.clamp(0.15, 1.0),
              child: RepaintBoundary(
                child: CustomPaint(
                  size: Size(w, h),
                  painter: _DanmakuPainter(
                    clock: _clockNotifier,
                    entries: _timeline.entries,
                    maxDuration: _timeline.maxScheduledDuration,
                    painterCache: _painterCache,
                    fontSize: _effectiveFontSize,
                    fontFamily: IdjFonts.primarySans(widget.fontPreset),
                    fontFallback: IdjFonts.sansFallback(widget.fontPreset),
                    compact: widget.compact,
                  ),
                ),
              ),
            ),
          );
        },
      ),
    );
  }
}

class _CachedDanmakuPainters {
  final TextPainter stroke;
  final TextPainter fill;

  const _CachedDanmakuPainters(this.stroke, this.fill);

  void dispose() {
    stroke.dispose();
    fill.dispose();
  }
}

class _DanmakuPainterCache {
  static const int _maxEntries = 160;
  final LinkedHashMap<int, _CachedDanmakuPainters> _map = LinkedHashMap<int, _CachedDanmakuPainters>();

  _CachedDanmakuPainters getOrBuild({
    required ScheduledDanmaku entry,
    required double fontSize,
    required String fontFamily,
    required List<String> fontFallback,
    required Paint strokePaint,
  }) {
    final key = entry.id;
    final existing = _map.remove(key);
    if (existing != null) {
      _map[key] = existing;
      return existing;
    }

    final weight = entry.isHot ? FontWeight.w800 : FontWeight.w700;
    final stroke = TextPainter(
      textDirection: ui.TextDirection.ltr,
      maxLines: 1,
      text: TextSpan(
        text: entry.text,
        style: TextStyle(
          fontSize: fontSize,
          fontWeight: weight,
          fontFamily: fontFamily,
          fontFamilyFallback: fontFallback,
          height: 1.15,
          foreground: strokePaint,
        ),
      ),
    )..layout();

    final fill = TextPainter(
      textDirection: ui.TextDirection.ltr,
      maxLines: 1,
      text: TextSpan(
        text: entry.text,
        style: TextStyle(
          fontSize: fontSize,
          fontWeight: weight,
          fontFamily: fontFamily,
          fontFamilyFallback: fontFallback,
          height: 1.15,
          color: entry.color,
        ),
      ),
    )..layout();

    final pair = _CachedDanmakuPainters(stroke, fill);
    if (_map.length >= _maxEntries) {
      final oldestKey = _map.keys.first;
      _map.remove(oldestKey)?.dispose();
    }
    _map[key] = pair;
    return pair;
  }

  void clear() {
    for (final v in _map.values) {
      v.dispose();
    }
    _map.clear();
  }
}

class _DanmakuPainter extends CustomPainter {
  final ValueNotifier<double> clock;
  final List<ScheduledDanmaku> entries;
  final double maxDuration;
  final _DanmakuPainterCache painterCache;
  final double fontSize;
  final String fontFamily;
  final List<String> fontFallback;
  final bool compact;

  _DanmakuPainter({
    required this.clock,
    required this.entries,
    required this.maxDuration,
    required this.painterCache,
    required this.fontSize,
    required this.fontFamily,
    required this.fontFallback,
    required this.compact,
  }) : super(repaint: clock);

  @override
  void paint(Canvas canvas, Size size) {
    if (entries.isEmpty || size.width <= 0 || size.height <= 0) return;

    final nowSec = clock.value;
    // Binary search for first entry that could still be alive using actual max scheduled duration
    int lo = 0;
    int hi = entries.length;
    final cutoff = nowSec - (maxDuration + 1.0);
    while (lo < hi) {
      final mid = (lo + hi) >> 1;
      if (entries[mid].time < cutoff) {
        lo = mid + 1;
      } else {
        hi = mid;
      }
    }

    final strokePaint = Paint()
      ..style = PaintingStyle.stroke
      ..strokeWidth = compact ? (fontSize * 0.14).clamp(2.2, 3.4) : (fontSize * 0.14).clamp(2.6, 5.2)
      ..strokeJoin = StrokeJoin.round
      ..color = const Color(0xE0000000);

    for (int i = lo; i < entries.length; i++) {
      final e = entries[i];
      if (e.time > nowSec) break;
      final elapsed = nowSec - e.time;
      if (elapsed < 0 || elapsed > e.duration) continue;

      final double x;
      if (e.pinned) {
        x = ((size.width - e.textWidth) * 0.5).clamp(8.0, size.width);
      } else {
        // Pure unclamped linear travel from right edge (+width) off the left edge (-textWidth)!
        x = size.width - elapsed * e.speed;
        if (x + e.textWidth < -2.0 || x > size.width + 2.0) continue;
      }

      if (e.topY + fontSize * 1.3 > size.height) continue;

      final cached = painterCache.getOrBuild(
        entry: e,
        fontSize: fontSize,
        fontFamily: fontFamily,
        fontFallback: fontFallback,
        strokePaint: strokePaint,
      );
      final pos = Offset(x, e.topY);
      cached.stroke.paint(canvas, pos);
      cached.fill.paint(canvas, pos);
    }
  }

  @override
  bool shouldRepaint(covariant _DanmakuPainter oldDelegate) =>
      !identical(oldDelegate.entries, entries) ||
      oldDelegate.fontSize != fontSize ||
      oldDelegate.fontFamily != fontFamily ||
      oldDelegate.maxDuration != maxDuration;
}
