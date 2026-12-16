import 'dart:io';
import 'dart:math' as math;
import 'dart:ui';
import 'package:flutter/gestures.dart';
import 'package:material_ui/material_ui.dart';
import '../core/app_controller.dart';
import '../core/models.dart';
import '../theme/doodle_kit.dart';
import '../theme/idj_theme.dart';
import '../theme/motion_kit.dart';
import '../widgets/desktop_chrome.dart';

const Color _kCodaDarkAccent = Color(0xFFC8F542);
const Color _kCodaHeart = Color(0xFFFF5FA8);
// ShaderMask fade stops (mask alpha only, not a surface color) and the
// artwork-corner toggle that sits on the cover image itself.
const Color _kMaskWhite = Colors.white;
const Color _kOnCoverScrim = Color(0x57000000);
const Color _kOnCoverFg = Color(0xCCFFFFFF);

/// Studio EQ presets applied live through libmpv `af` filter graphs in `AppController`.
const List<({String id, String label, String desc})> kMusicEqPresets = [
  (id: 'flat', label: '原声', desc: '关闭均衡器，直出纯净原声'),
  (id: 'bass', label: '重低音', desc: '增强 60–170Hz 低频下潜与弹性'),
  (id: 'pop', label: '流行', desc: '适度修饰高低频，流行人声更饱满'),
  (id: 'rock', label: '摇滚', desc: '强化鼓点冲击力与吉他高音明度'),
  (id: 'jazz', label: '爵士', desc: '温润中低频与舒缓高频空气感'),
  (id: 'surround', label: '3D环绕', desc: '拓宽立体声场，营造沉浸空间感'),
  (id: 'vocal', label: '人声', desc: '突出中频人声细节，轻降环境底噪'),
];

String musicEqLabel(String id) {
  for (final p in kMusicEqPresets) {
    if (p.id == id) return p.label;
  }
  return '原声';
}

/// Coda Floating Frosted-Glass Mini Player Bar (used by DesktopShell chrome strictly for Music).
class CodaDesktopMiniPlayerPill extends StatelessWidget {
  final IdjColors colors;
  final AppController ctrl;
  final MusicTrack track;
  final double? progress;
  final VoidCallback onExpand;
  final VoidCallback onCollapse;

  const CodaDesktopMiniPlayerPill({
    super.key,
    required this.colors,
    required this.ctrl,
    required this.track,
    this.progress,
    required this.onExpand,
    required this.onCollapse,
  });

  @override
  Widget build(BuildContext context) {
    final c = colors;
    final fav = ctrl.isMusicFavorited(track);
    final coverCachePx = (40 * MediaQuery.devicePixelRatioOf(context)).round();
    final bgColor = c.dark
        ? const Color(0xFF141418).withValues(alpha: 0.92)
        : const Color(0xFFFDFCF9).withValues(alpha: 0.96);
    final borderColor = c.dark
        ? Colors.white.withValues(alpha: 0.16)
        : Colors.black.withValues(alpha: 0.09);

    return RepaintBoundary(
      child: ClipRRect(
        borderRadius: BorderRadius.circular(26),
        child: Container(
          width: 452,
          height: 60,
          padding: const EdgeInsets.fromLTRB(10, 0, 10, 0),
          decoration: BoxDecoration(
            color: bgColor,
            borderRadius: BorderRadius.circular(26),
            border: Border.all(color: borderColor, width: 0.8),
            boxShadow: [
              BoxShadow(
                color: Colors.black.withValues(alpha: c.dark ? 0.36 : 0.10),
                blurRadius: 18,
                offset: const Offset(0, 6),
              ),
            ],
          ),
          child: Row(
            children: [
              MouseRegion(
                cursor: SystemMouseCursors.grab,
                child: Padding(
                  padding: const EdgeInsets.only(right: 4),
                  child: Icon(Icons.drag_indicator_rounded, size: 14, color: c.tertiary),
                ),
              ),
              Expanded(
                child: MouseRegion(
                  cursor: SystemMouseCursors.click,
                  child: GestureDetector(
                    behavior: HitTestBehavior.opaque,
                    onTap: onExpand,
                    child: Row(
                      children: [
                        ClipRRect(
                          borderRadius: BorderRadius.circular(8),
                          child: track.cover.isNotEmpty
                              ? Image.network(
                                  track.cover,
                                  width: 40,
                                  height: 40,
                                  cacheWidth: coverCachePx,
                                  cacheHeight: coverCachePx,
                                  fit: BoxFit.cover,
                                  gaplessPlayback: true,
                                  errorBuilder: (_, _, _) => _MiniCoverFallback(title: track.title, size: 40),
                                )
                              : _MiniCoverFallback(title: track.title, size: 40),
                        ),
                        const SizedBox(width: 10),
                        Expanded(
                          child: Column(
                            mainAxisAlignment: MainAxisAlignment.center,
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Text(
                                track.title,
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                                style: TextStyle(color: c.text, fontSize: 13, fontWeight: FontWeight.w700),
                              ),
                              const SizedBox(height: 2),
                              Text(
                                track.artist,
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                                style: TextStyle(color: c.secondary, fontSize: 11),
                              ),
                              const SizedBox(height: 5),
                              ClipRRect(
                                borderRadius: BorderRadius.circular(999),
                                child: SizedBox(
                                  height: 2.5,
                                  child: ListenableBuilder(
                                    listenable: Listenable.merge([
                                      ctrl.musicPositionNotifier,
                                      ctrl.musicDurationNotifier,
                                    ]),
                                    builder: (_, _) {
                                      final durMs = ctrl.musicDurationNotifier.value.inMilliseconds;
                                      final posMs = ctrl.musicPositionNotifier.value.inMilliseconds;
                                      final frac = progress ??
                                          (durMs > 0 ? (posMs / durMs).clamp(0.0, 1.0) : 0.0);
                                      return Stack(
                                        fit: StackFit.expand,
                                        children: [
                                          Container(color: c.text.withValues(alpha: 0.12)),
                                          FractionallySizedBox(
                                            alignment: Alignment.centerLeft,
                                            widthFactor: frac.clamp(0.0, 1.0),
                                            child: Container(color: c.accent),
                                          ),
                                        ],
                                      );
                                    },
                                  ),
                                ),
                              ),
                            ],
                          ),
                        ),
                      ],
                    ),
                  ),
                ),
              ),
              const SizedBox(width: 6),
              IconButton(
                visualDensity: VisualDensity.compact,
                padding: EdgeInsets.zero,
                constraints: const BoxConstraints(minWidth: 30, minHeight: 30),
                iconSize: 17,
                tooltip: fav ? '取消喜欢' : '喜欢',
                onPressed: () => ctrl.toggleMusicFavorite(track),
                icon: Icon(
                  fav ? Icons.favorite_rounded : Icons.favorite_border_rounded,
                  color: fav ? _kCodaHeart : c.secondary,
                ),
              ),
              IconButton(
                visualDensity: VisualDensity.compact,
                padding: EdgeInsets.zero,
                constraints: const BoxConstraints(minWidth: 30, minHeight: 30),
                iconSize: 20,
                tooltip: '上一首',
                onPressed: ctrl.playPrevMusic,
                icon: Icon(Icons.skip_previous_rounded, color: c.text),
              ),
              IconButton(
                visualDensity: VisualDensity.compact,
                padding: EdgeInsets.zero,
                constraints: const BoxConstraints(minWidth: 32, minHeight: 32),
                iconSize: 24,
                tooltip: ctrl.musicPlaying ? '暂停' : '播放',
                onPressed: () => ctrl.musicPlayer.playOrPause(),
                icon: Icon(
                  ctrl.musicPlaying ? Icons.pause_rounded : Icons.play_arrow_rounded,
                  color: c.text,
                ),
              ),
              IconButton(
                visualDensity: VisualDensity.compact,
                padding: EdgeInsets.zero,
                constraints: const BoxConstraints(minWidth: 30, minHeight: 30),
                iconSize: 20,
                tooltip: '下一首',
                onPressed: ctrl.playNextMusic,
                icon: Icon(Icons.skip_next_rounded, color: c.text),
              ),
              IconButton(
                visualDensity: VisualDensity.compact,
                padding: EdgeInsets.zero,
                constraints: const BoxConstraints(minWidth: 28, minHeight: 28),
                iconSize: 16,
                tooltip: '收起为悬浮小球',
                onPressed: onCollapse,
                icon: Icon(Icons.unfold_less_rounded, color: c.secondary),
              ),
            ],
          ),
        ),
      ),
    );
  }
}

/// Full-bleed Coda Fluid Now Playing Overlay (`mac/player.png` + `mac/lyrics.png`).
class MusicNowPlayingOverlay extends StatelessWidget {
  final AppController ctrl;
  const MusicNowPlayingOverlay({super.key, required this.ctrl});

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    final cover = ctrl.currentTrack?.cover ?? '';

    return Material(
      // Follows 昼光/深色 like every other page — no always-dark block.
      color: c.bg,
      child: Stack(
        fit: StackFit.expand,
        children: [
          _AmbientCoverBackdrop(coverUrl: cover),
          Padding(
            padding: EdgeInsets.fromLTRB(
              Platform.isMacOS ? 32 : 28,
              Platform.isMacOS ? 12 : 12,
              28,
              22,
            ),
            child: Column(
              children: [
                // Coda Minimal Top Bar: Centered Grabber + Subtle Transparent Pills
                SizedBox(
                  height: 36,
                  child: Stack(
                    alignment: Alignment.center,
                    children: [
                      // Draggable window surface behind top bar
                      Positioned.fill(
                        child: WindowDragSurface(child: const SizedBox.expand()),
                      ),
                      // Centered Coda Grabber Handle (click to dismiss)
                      MouseRegion(
                        cursor: SystemMouseCursors.click,
                        child: Tooltip(
                          message: '收起播放页 (Esc)',
                          child: GestureDetector(
                            onTap: () => ctrl.setMusicNowPlayingOpen(false),
                            child: Container(
                              padding: const EdgeInsets.symmetric(horizontal: 28, vertical: 10),
                              color: Colors.transparent,
                              child: Container(
                                width: 46,
                                height: 5,
                                decoration: BoxDecoration(
                                  color: c.text.withValues(alpha: 0.42),
                                  borderRadius: BorderRadius.circular(999),
                                ),
                              ),
                            ),
                          ),
                        ),
                      ),
                      // Left / Right subtle actions (clear of macOS traffic lights)
                      Padding(
                        padding: EdgeInsets.only(left: Platform.isMacOS ? 66 : 0),
                        child: Row(
                          children: [
                            _DarkGlassPill(
                              icon: Icons.keyboard_arrow_down_rounded,
                              label: '收起',
                              onTap: () => ctrl.setMusicNowPlayingOpen(false),
                            ),
                            const Spacer(),
                            if (ctrl.activeTab != NavTab.music)
                              _DarkGlassPill(
                                icon: Icons.library_music_rounded,
                                label: '去音乐馆',
                                onTap: () {
                                  ctrl.setMusicNowPlayingOpen(false);
                                  ctrl.setTab(NavTab.music);
                                },
                              ),
                            if (!Platform.isMacOS) ...[
                              const SizedBox(width: 10),
                              WindowCaptionButtons(ctrl: ctrl),
                            ],
                          ],
                        ),
                      ),
                    ],
                  ),
                ),
                const SizedBox(height: 10),
                Expanded(
                  child: MusicNowPlayingBody(ctrl: ctrl, isOverlay: true),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }
}

/// Unified Coda Fluid Split Now Playing Stage (Borderless Left Control Column + Right Lyrics/Queue/Playlists).
class MusicNowPlayingBody extends StatefulWidget {
  final AppController ctrl;
  final bool isOverlay;
  final void Function(MusicPlaylist playlist)? onOpenPlaylist;
  final void Function(String title, String subtitle, String cover, List<MusicTrack> tracks)? onOpenCollection;

  const MusicNowPlayingBody({
    super.key,
    required this.ctrl,
    this.isOverlay = false,
    this.onOpenPlaylist,
    this.onOpenCollection,
  });

  @override
  State<MusicNowPlayingBody> createState() => _MusicNowPlayingBodyState();
}

class _MusicNowPlayingBodyState extends State<MusicNowPlayingBody>
    with SingleTickerProviderStateMixin {
  late final AnimationController _vinylCtrl;
  final ScrollController _lyricScrollCtrl = ScrollController();

  int _rightTab = 0; // 0: 歌词, 1: 播放队列, 2: 歌单与典藏
  int _rightTabDir = 1;
  bool _artworkSquareMode = true; // Coda default: large high-res square cover (optional vinyl toggle)
  bool _eqPanelOpen = false;
  // Queue rows: single tap selects, play button / double tap plays.
  String? _selectedQueueUid;
  double? _scrubbingValue;

  String _cachedRawLrc = '';
  String _cachedRawTrans = '';
  String _cachedTrackUid = '';
  List<(double, String)> _parsedLines = const [];
  Map<int, String> _transMap = const {};
  List<GlobalKey> _lineKeys = const [];
  int _lastScrolledIdx = -1;
  int _activeLyricIdx = -1;
  DateTime _manualScrollUntil = DateTime.fromMillisecondsSinceEpoch(0);

  void _onMusicPositionTick() {
    if (!mounted || _parsedLines.isEmpty) return;
    final nextIdx = _computeActiveLineIndex(widget.ctrl.musicPositionNotifier.value);
    if (nextIdx != _activeLyricIdx) {
      setState(() => _activeLyricIdx = nextIdx);
      if (nextIdx >= 0 && nextIdx != _lastScrolledIdx) {
        _scrollToActiveLine(nextIdx);
      }
    }
  }

  @override
  void initState() {
    super.initState();
    _vinylCtrl = AnimationController(vsync: this, duration: const Duration(seconds: 20));
    if (widget.ctrl.musicPlaying) _vinylCtrl.repeat();
    widget.ctrl.musicPositionNotifier.addListener(_onMusicPositionTick);
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted) return;
      if (!widget.ctrl.musicHubLoaded && !widget.ctrl.loadingMusicHub) {
        widget.ctrl.ensureMusicHubLoaded();
      }
    });
  }

  @override
  void didUpdateWidget(covariant MusicNowPlayingBody oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.ctrl != widget.ctrl) {
      oldWidget.ctrl.musicPositionNotifier.removeListener(_onMusicPositionTick);
      widget.ctrl.musicPositionNotifier.addListener(_onMusicPositionTick);
    }
  }

  @override
  void dispose() {
    widget.ctrl.musicPositionNotifier.removeListener(_onMusicPositionTick);
    _vinylCtrl.dispose();
    _lyricScrollCtrl.dispose();
    super.dispose();
  }

  void _selectRightTab(int next) {
    if (next == _rightTab) return;
    setState(() {
      _rightTabDir = next > _rightTab ? 1 : -1;
      _rightTab = next;
    });
    if (next == 0) {
      _manualScrollUntil = DateTime.fromMillisecondsSinceEpoch(0);
      final idx = _computeActiveLineIndex(widget.ctrl.musicPosition);
      _scrollToActiveLine(idx, force: true);
    } else if (next == 2 && !widget.ctrl.musicHubLoaded) {
      widget.ctrl.ensureMusicHubLoaded();
    }
  }

  void _syncVinylSpin(bool playing) {
    if (playing && !_vinylCtrl.isAnimating) {
      _vinylCtrl.repeat();
    } else if (!playing && _vinylCtrl.isAnimating) {
      _vinylCtrl.stop();
    }
  }

  void _ensureLyricsParsed(AppController ctrl) {
    final uid = ctrl.currentTrack?.uid ?? '';
    final raw = ctrl.currentLyricsLrc;
    final trans = ctrl.currentLyricsTrans;
    if (uid == _cachedTrackUid && raw == _cachedRawLrc && trans == _cachedRawTrans) {
      return;
    }
    _cachedTrackUid = uid;
    _cachedRawLrc = raw;
    _cachedRawTrans = trans;
    _parsedLines = _parseLrc(raw);
    _transMap = _parseLrcMap(trans);
    _lineKeys = List<GlobalKey>.generate(_parsedLines.length, (_) => GlobalKey());
    _lastScrolledIdx = -1;
    _manualScrollUntil = DateTime.fromMillisecondsSinceEpoch(0);
    if (_lyricScrollCtrl.hasClients) {
      _lyricScrollCtrl.jumpTo(0);
    }
  }

  void _pauseAutoScroll() {
    final wasPaused = DateTime.now().isBefore(_manualScrollUntil);
    _manualScrollUntil = DateTime.now().add(const Duration(seconds: 4));
    if (!wasPaused && mounted) setState(() {});
  }

  void _scrollToActiveLine(int activeIdx, {bool force = false}) {
    if (_rightTab != 0 || _parsedLines.isEmpty) return;
    if (activeIdx < 0 || activeIdx >= _lineKeys.length) return;
    if (!force && activeIdx == _lastScrolledIdx) return;
    if (!force && DateTime.now().isBefore(_manualScrollUntil)) return;

    _lastScrolledIdx = activeIdx;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || _rightTab != 0) return;
      if (activeIdx < 0 || activeIdx >= _lineKeys.length) return;
      final ctx = _lineKeys[activeIdx].currentContext;
      if (ctx != null) {
        Scrollable.ensureVisible(
          ctx,
          alignment: 0.36,
          duration: const Duration(milliseconds: 420),
          curve: Curves.easeOutCubic,
        );
      }
    });
  }

  int _computeActiveLineIndex(Duration pos) {
    if (_parsedLines.isEmpty) return -1;
    final posSec = pos.inMilliseconds / 1000.0 + 0.15;
    int idx = 0;
    for (int i = 0; i < _parsedLines.length; i++) {
      if (posSec >= _parsedLines[i].$1) {
        idx = i;
      } else {
        break;
      }
    }
    return idx;
  }

  Future<void> _playPlaylistNow(MusicPlaylist pl) async {
    final ctrl = widget.ctrl;
    if (pl.tracks.isNotEmpty) {
      await ctrl.playMusicTrack(pl.tracks.first, queue: pl.tracks);
      return;
    }
    ctrl.showToast('正在加载歌单「${pl.name}」…');
    final tracks = await ctrl.fetchPlaylistTracks(pl);
    if (!mounted) return;
    if (tracks.isNotEmpty) {
      await ctrl.playMusicTrack(tracks.first, queue: tracks);
    } else {
      ctrl.showToast('该歌单暂无可播放曲目');
    }
  }

  void _openDesktopLyricsSettings(BuildContext context, AppController ctrl) {
    final c = context.idj;
    showDialog<void>(
      context: context,
      useRootNavigator: true,
      barrierDismissible: true,
      builder: (_) => _DesktopLyricsSettingsDialog(ctrl: ctrl, colors: c),
    );
  }

  void _openSwitchSourceDialog(BuildContext context, AppController ctrl, MusicTrack track) {
    final c = context.idj;
    showDialog<void>(
      context: context,
      useRootNavigator: true,
      barrierDismissible: true,
      builder: (_) => _DesktopMusicAlternativesDialog(
        ctrl: ctrl,
        track: track,
        colors: c,
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    final ctrl = widget.ctrl;
    _syncVinylSpin(ctrl.musicPlaying);
    _ensureLyricsParsed(ctrl);

    final track = ctrl.currentTrack;
    final activeIdx = _computeActiveLineIndex(ctrl.musicPositionNotifier.value);
    _activeLyricIdx = activeIdx;
    if (activeIdx >= 0 && activeIdx != _lastScrolledIdx) {
      _scrollToActiveLine(activeIdx);
    }

    final splitBody = LayoutBuilder(
      builder: (context, constraints) {
        final w = constraints.maxWidth;
        final h = constraints.maxHeight;
        final leftW = (w * 0.44).clamp(320.0, 440.0);
        final coverSide = math.min(leftW - 24, math.max(180.0, h - 295.0)).clamp(180.0, 380.0);

        return Row(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            // Left Coda Control Column (borderless over fluid backdrop)
            SizedBox(
              width: leftW,
              child: _buildCodaLeftControlColumn(c, ctrl, track, coverSide),
            ),
            const SizedBox(width: 36),
            // Right Coda Seamless Panel (Lyrics / Queue / Playlists)
            Expanded(
              child: _buildCodaRightStage(c, ctrl, activeIdx),
            ),
          ],
        );
      },
    );

    if (widget.isOverlay) return splitBody;

    return ClipRRect(
      borderRadius: BorderRadius.circular(24),
      child: Stack(
        fit: StackFit.expand,
        children: [
          _AmbientCoverBackdrop(coverUrl: track?.cover ?? ''),
          Padding(
            padding: const EdgeInsets.fromLTRB(28, 22, 28, 22),
            child: splitBody,
          ),
        ],
      ),
    );
  }

  // ==================== Left Column: Coda macOS Player Layout ====================

  Widget _buildCodaLeftControlColumn(IdjColors c, AppController ctrl, MusicTrack? track, double coverSide) {
    final coverUrl = track?.cover ?? '';
    final eqActive = ctrl.settings.musicEqPreset != 'flat';
    final playMode = ctrl.settings.musicPlayMode;
    final (modeIcon, modeTip) = switch (playMode) {
      'single' => (Icons.repeat_one_rounded, '单曲循环（点击切换）'),
      'shuffle' => (Icons.shuffle_rounded, '随机播放（点击切换）'),
      _ => (Icons.repeat_rounded, '列表循环（点击切换）'),
    };
    final volIcon = ctrl.musicMuted || ctrl.musicVolume <= 0.01
        ? Icons.volume_off_rounded
        : (ctrl.musicVolume < 0.5 ? Icons.volume_down_rounded : Icons.volume_up_rounded);
    final qualityText = ctrl.currentAudioQuality.isNotEmpty
        ? ctrl.currentAudioQuality
        : (track?.platform ?? '无损');
    final isLossless = qualityText.toLowerCase().contains('flac') ||
        qualityText.contains('无损') ||
        qualityText.toLowerCase().contains('hi-res') ||
        qualityText.contains('母带');

    return Column(
      mainAxisAlignment: MainAxisAlignment.spaceBetween,
      children: [
        Expanded(
          child: Center(
            child: SingleChildScrollView(
              child: SizedBox(
                width: coverSide,
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    // Artwork (Square Cover default like Coda, with subtle top-right toggle to Vinyl)
                    Center(
                      child: Stack(
                        children: [
                          AnimatedScale(
                            duration: const Duration(milliseconds: 320),
                            curve: Curves.easeOutBack,
                            scale: ctrl.musicPlaying ? 1.0 : 0.95,
                            child: AnimatedSwitcher(
                              duration: const Duration(milliseconds: 260),
                              child: _artworkSquareMode
                                  ? _SquareAlbumArt(
                                      key: ValueKey('sq_$coverUrl'),
                                      coverUrl: coverUrl,
                                      title: track?.title ?? '',
                                      size: coverSide,
                                    )
                                  : SizedBox(
                                      key: const ValueKey('vinyl'),
                                      width: coverSide,
                                      height: coverSide,
                                      child: Stack(
                                        alignment: Alignment.center,
                                        children: [
                                          RotationTransition(
                                            turns: _vinylCtrl,
                                            child: _StudioVinylDisc(coverUrl: coverUrl, size: coverSide * 0.88),
                                          ),
                                          Positioned(
                                            top: 6,
                                            right: 12,
                                            child: CustomPaint(
                                              size: const Size(58, 138),
                                              painter: _StudioTonearmPainter(playing: ctrl.musicPlaying, color: c.text),
                                            ),
                                          ),
                                        ],
                                      ),
                                    ),
                            ),
                          ),
                          Positioned(
                            top: 10,
                            right: 10,
                            child: Tooltip(
                              message: _artworkSquareMode ? '切换黑胶唱机' : '切换高清封面',
                              child: MouseRegion(
                                cursor: SystemMouseCursors.click,
                                child: GestureDetector(
                                  onTap: () => setState(() => _artworkSquareMode = !_artworkSquareMode),
                                  child: Container(
                                    width: 30,
                                    height: 30,
                                    decoration: BoxDecoration(
                                      color: _kOnCoverScrim,
                                      shape: BoxShape.circle,
                                    ),
                                    child: Icon(
                                      _artworkSquareMode ? Icons.album_rounded : Icons.photo_rounded,
                                      color: _kOnCoverFg,
                                      size: 16,
                                    ),
                                  ),
                                ),
                              ),
                            ),
                          ),
                        ],
                      ),
                    ),
                    const SizedBox(height: 22),

                    // Title + Artist/Album + Heart / Switch Source
                    Row(
                      crossAxisAlignment: CrossAxisAlignment.center,
                      children: [
                        Expanded(
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Text(
                                track?.title ?? '前往「推荐」或「歌单」挑一首歌',
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                                style: TextStyle(color: c.text, fontSize: 19, fontWeight: FontWeight.w700),
                              ),
                              const SizedBox(height: 3),
                              if (track != null)
                                Wrap(
                                  spacing: 5,
                                  crossAxisAlignment: WrapCrossAlignment.center,
                                  children: [
                                    MouseRegion(
                                      cursor: SystemMouseCursors.click,
                                      child: GestureDetector(
                                        onTap: () => ctrl.jumpToMusicSearch(track.artist),
                                        child: Text(
                                          track.artist,
                                          maxLines: 1,
                                          overflow: TextOverflow.ellipsis,
                                          style: TextStyle(color: c.text.withValues(alpha: 0.65), fontSize: 14.5, fontWeight: FontWeight.w500),
                                        ),
                                      ),
                                    ),
                                    if (track.album.trim().isNotEmpty) ...[
                                      Text('·', style: TextStyle(color: c.text.withValues(alpha: 0.36))),
                                      MouseRegion(
                                        cursor: SystemMouseCursors.click,
                                        child: GestureDetector(
                                          onTap: () => ctrl.openMusicAlbum(track),
                                          child: Text(
                                            track.album,
                                            maxLines: 1,
                                            overflow: TextOverflow.ellipsis,
                                            style: TextStyle(color: c.text.withValues(alpha: 0.54), fontSize: 13.5),
                                          ),
                                        ),
                                      ),
                                    ],
                                  ],
                                )
                              else
                                Text(
                                  '支持逐句滚动歌词、音源优选与 7 档专业音效',
                                  style: TextStyle(color: c.text.withValues(alpha: 0.55), fontSize: 12.5),
                                ),
                            ],
                          ),
                        ),
                        if (track != null) ...[
                          IconButton(
                            visualDensity: VisualDensity.compact,
                            tooltip: ctrl.musicDownloading ? '下载中…' : '下载完整版到 Downloads',
                            onPressed: ctrl.musicDownloading ? null : ctrl.downloadCurrentMusic,
                            icon: Icon(
                              ctrl.musicDownloading
                                  ? Icons.downloading_rounded
                                  : Icons.download_rounded,
                              color: c.text.withValues(alpha: 0.76),
                              size: 20,
                            ),
                          ),
                          GestureDetector(
                            onSecondaryTap: () =>
                                _openDesktopLyricsSettings(context, ctrl),
                            onLongPress: () =>
                                _openDesktopLyricsSettings(context, ctrl),
                            child: IconButton(
                            visualDensity: VisualDensity.compact,
                            tooltip: ctrl.desktopLyricsOn
                                ? '关闭桌面歌词（右键设置透明度/颜色）'
                                : '桌面歌词（右键设置透明度/颜色）',
                            onPressed: ctrl.toggleDesktopLyrics,
                            icon: Icon(
                              Icons.lyrics_rounded,
                              color: ctrl.desktopLyricsOn
                                  ? c.accent
                                  : c.text.withValues(alpha: 0.76),
                              size: 20,
                            ),
                            ),
                          ),
                          IconButton(
                            visualDensity: VisualDensity.compact,
                            tooltip: '换源 · 音源优选',
                            onPressed: () => _openSwitchSourceDialog(context, ctrl, track),
                            icon: Icon(Icons.swap_horiz_rounded, color: c.text.withValues(alpha: 0.76), size: 20),
                          ),
                          IconButton(
                            visualDensity: VisualDensity.compact,
                            tooltip: ctrl.isMusicFavorited(track) ? '移出我喜欢' : '喜欢',
                            onPressed: () => ctrl.toggleMusicFavorite(track),
                            icon: Icon(
                              ctrl.isMusicFavorited(track) ? Icons.favorite_rounded : Icons.favorite_border_rounded,
                              color: ctrl.isMusicFavorited(track) ? _kCodaHeart : c.text.withValues(alpha: 0.80),
                              size: 21,
                            ),
                          ),
                        ],
                      ],
                    ),
                    const SizedBox(height: 14),

                    // Thin White Scrubber + Centered Coda Lossless/Quality Pill
                    ListenableBuilder(
                      listenable: Listenable.merge([
                        ctrl.musicPositionNotifier,
                        ctrl.musicDurationNotifier,
                      ]),
                      builder: (_, _) {
                        final liveDur = ctrl.musicDurationNotifier.value;
                        final livePos = ctrl.musicPositionNotifier.value;
                        final durMs = liveDur.inMilliseconds;
                        final posMs = livePos.inMilliseconds;
                        final progress = _scrubbingValue ??
                            (durMs > 0 ? (posMs / durMs).clamp(0.0, 1.0) : 0.0);
                        return Column(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            SliderTheme(
                              data: SliderThemeData(
                                trackHeight: 5,
                                activeTrackColor: c.text,
                                inactiveTrackColor: c.text.withValues(alpha: 0.25),
                                thumbColor: c.text,
                                overlayShape: const RoundSliderOverlayShape(overlayRadius: 11),
                                thumbShape: const RoundSliderThumbShape(enabledThumbRadius: 5),
                              ),
                              child: Slider(
                                value: progress,
                                onChanged: durMs > 0 ? (v) => setState(() => _scrubbingValue = v) : null,
                                onChangeEnd: durMs > 0
                                    ? (v) {
                                        setState(() => _scrubbingValue = null);
                                        ctrl.musicPlayer.seek(Duration(milliseconds: (v * durMs).round()));
                                      }
                                    : null,
                              ),
                            ),
                            Padding(
                              padding: const EdgeInsets.symmetric(horizontal: 4),
                              child: Stack(
                                alignment: Alignment.center,
                                children: [
                                  Row(
                                    mainAxisAlignment: MainAxisAlignment.spaceBetween,
                                    children: [
                                      Text(
                                        _fmtDur(_scrubbingValue != null
                                            ? Duration(milliseconds: (_scrubbingValue! * durMs).round())
                                            : livePos),
                                        style: IdjFonts.monoStyle(color: c.text.withValues(alpha: 0.55), fontSize: 11),
                                      ),
                                      Text(
                                        '-${_fmtDur(liveDur - livePos)}',
                                        style: IdjFonts.monoStyle(color: c.text.withValues(alpha: 0.55), fontSize: 11),
                                      ),
                                    ],
                                  ),
                                  if (track != null)
                                    MouseRegion(
                                      cursor: SystemMouseCursors.click,
                                      child: GestureDetector(
                                        onTap: () => _openSwitchSourceDialog(context, ctrl, track),
                                        child: Container(
                                          padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 2.5),
                                          decoration: BoxDecoration(
                                            color: c.text.withValues(alpha: 0.08),
                                            borderRadius: BorderRadius.circular(999),
                                            border: Border.all(color: c.text.withValues(alpha: 0.28), width: 0.75),
                                          ),
                                          child: Row(
                                            mainAxisSize: MainAxisSize.min,
                                            children: [
                                              if (isLossless) ...[
                                                Icon(Icons.waves_rounded, color: c.text.withValues(alpha: 0.80), size: 12),
                                                const SizedBox(width: 4),
                                              ],
                                              Text(
                                                qualityText,
                                                style: TextStyle(
                                                  color: c.text.withValues(alpha: 0.78),
                                                  fontSize: 10.5,
                                                  fontWeight: FontWeight.w600,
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
                      },
                    ),
                    const SizedBox(height: 16),

                    // Unboxed Coda 5-Button Transport Controls (pure white crisp icons)
                    Row(
                      mainAxisAlignment: MainAxisAlignment.spaceBetween,
                      children: [
                        _CodaTransportIconBtn(
                          icon: modeIcon,
                          size: 20,
                          active: playMode != 'loop',
                          tooltip: modeTip,
                          onTap: ctrl.cycleMusicPlayMode,
                        ),
                        _CodaTransportIconBtn(
                          icon: Icons.fast_rewind_rounded,
                          size: 30,
                          tooltip: '上一首',
                          onTap: ctrl.playPrevMusic,
                        ),
                        _CodaTransportIconBtn(
                          icon: ctrl.musicPlaying ? Icons.pause_rounded : Icons.play_arrow_rounded,
                          size: 42,
                          tooltip: ctrl.musicPlaying ? '暂停' : '播放',
                          onTap: () => ctrl.musicPlayer.playOrPause(),
                        ),
                        _CodaTransportIconBtn(
                          icon: Icons.fast_forward_rounded,
                          size: 30,
                          tooltip: '下一首',
                          onTap: ctrl.playNextMusic,
                        ),
                        _CodaTransportIconBtn(
                          icon: Icons.graphic_eq_rounded,
                          size: 20,
                          active: _eqPanelOpen || eqActive,
                          tooltip: '音效均衡器 (${musicEqLabel(ctrl.settings.musicEqPreset)})',
                          onTap: () => setState(() => _eqPanelOpen = !_eqPanelOpen),
                        ),
                      ],
                    ),
                    const SizedBox(height: 14),

                    // Volume Slider Row
                    Row(
                      children: [
                        MouseRegion(
                          cursor: SystemMouseCursors.click,
                          child: GestureDetector(
                            onTap: ctrl.toggleMusicMute,
                            child: Icon(volIcon, color: c.text.withValues(alpha: 0.60), size: 16),
                          ),
                        ),
                        Expanded(
                          child: SliderTheme(
                            data: SliderThemeData(
                              trackHeight: 4,
                              activeTrackColor: c.text.withValues(alpha: 0.84),
                              inactiveTrackColor: c.text.withValues(alpha: 0.22),
                              thumbColor: c.text,
                              overlayShape: const RoundSliderOverlayShape(overlayRadius: 9),
                              thumbShape: const RoundSliderThumbShape(enabledThumbRadius: 4.5),
                            ),
                            child: Slider(
                              value: ctrl.musicMuted ? 0.0 : ctrl.musicVolume,
                              onChanged: (v) => ctrl.setMusicVolume(v),
                              onChangeEnd: (v) => ctrl.setMusicVolume(v, persist: true),
                            ),
                          ),
                        ),
                        Icon(Icons.volume_up_rounded, color: c.text.withValues(alpha: 0.60), size: 16),
                      ],
                    ),

                    // Expandable EQ Preset Bar
                    AnimatedSize(
                      duration: const Duration(milliseconds: 200),
                      curve: Curves.easeOutCubic,
                      child: _eqPanelOpen
                          ? Padding(
                              padding: const EdgeInsets.only(top: 10),
                              child: Container(
                                padding: const EdgeInsets.all(10),
                                decoration: BoxDecoration(
                                  color: c.text.withValues(alpha: 0.10),
                                  borderRadius: BorderRadius.circular(14),
                                  border: Border.all(color: c.text.withValues(alpha: 0.14)),
                                ),
                                child: Wrap(
                                  spacing: 6,
                                  runSpacing: 6,
                                  children: kMusicEqPresets.map((preset) {
                                    final on = ctrl.settings.musicEqPreset == preset.id;
                                    return MouseRegion(
                                      cursor: SystemMouseCursors.click,
                                      child: GestureDetector(
                                        onTap: () => ctrl.setMusicEqPreset(preset.id),
                                        child: Container(
                                          padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 5),
                                          decoration: BoxDecoration(
                                            color: on ? c.text : c.text.withValues(alpha: 0.10),
                                            borderRadius: BorderRadius.circular(999),
                                          ),
                                          child: Text(
                                            preset.label,
                                            style: TextStyle(
                                              color: on ? c.bg : c.text.withValues(alpha: 0.85),
                                              fontSize: 11.5,
                                              fontWeight: on ? FontWeight.w700 : FontWeight.w500,
                                            ),
                                          ),
                                        ),
                                      ),
                                    );
                                  }).toList(),
                                ),
                              ),
                            )
                          : const SizedBox.shrink(),
                    ),
                  ],
                ),
              ),
            ),
          ),
        ),

        // Bottom Coda Utility Footer: Audio Source/Output Label + 3 Square-Pill Panel Switches
        SizedBox(
          width: coverSide,
          height: 42,
          child: Row(
            children: [
              Icon(Icons.laptop_mac_rounded, color: c.text.withValues(alpha: 0.78), size: 16),
              const SizedBox(width: 7),
              Expanded(
                child: Text(
                  ctrl.currentAudioSource.isNotEmpty ? '系统输出 · ${ctrl.currentAudioSource}' : '系统默认输出',
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(color: c.text.withValues(alpha: 0.78), fontSize: 12, fontWeight: FontWeight.w500),
                ),
              ),
              _CodaFooterPanelBtn(
                icon: Icons.library_music_rounded,
                tooltip: '歌单与典藏',
                active: _rightTab == 2,
                onTap: () => _selectRightTab(2),
              ),
              const SizedBox(width: 6),
              _CodaFooterPanelBtn(
                icon: Icons.format_list_bulleted_rounded,
                tooltip: '播放队列 (${ctrl.musicQueue.length})',
                active: _rightTab == 1,
                onTap: () => _selectRightTab(1),
              ),
              const SizedBox(width: 6),
              _CodaFooterPanelBtn(
                icon: Icons.format_quote_rounded,
                tooltip: '同步歌词',
                active: _rightTab == 0,
                onTap: () => _selectRightTab(0),
              ),
            ],
          ),
        ),
      ],
    );
  }

  // ==================== Right Column: Seamless In-Place Panel (Lyrics / Queue / Playlists) ====================

  Widget _buildCodaRightStage(IdjColors c, AppController ctrl, int activeIdx) {
    final manualPaused = DateTime.now().isBefore(_manualScrollUntil);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        if (_rightTab != 0 || (manualPaused && _parsedLines.isNotEmpty))
          Padding(
            padding: const EdgeInsets.only(bottom: 10, left: 8, right: 8),
            child: Row(
              children: [
                if (_rightTab == 1)
                  Text('待播清单 · ${ctrl.musicQueue.length} 首',
                      style: TextStyle(color: c.text, fontSize: 20, fontWeight: FontWeight.w800))
                else if (_rightTab == 2)
                  Text('歌单与典藏', style: TextStyle(color: c.text, fontSize: 20, fontWeight: FontWeight.w800)),
                const Spacer(),
                if (_rightTab == 0 && manualPaused && _parsedLines.isNotEmpty)
                  _DarkGlassPill(
                    icon: Icons.my_location_rounded,
                    label: '回到当前句',
                    onTap: () {
                      setState(() => _manualScrollUntil = DateTime.fromMillisecondsSinceEpoch(0));
                      _scrollToActiveLine(activeIdx, force: true);
                    },
                  ),
                if (_rightTab == 1 && ctrl.musicQueue.isNotEmpty)
                  _DarkGlassPill(
                    icon: Icons.delete_sweep_rounded,
                    label: '清空队列',
                    onTap: ctrl.clearMusicQueue,
                  ),
              ],
            ),
          ),
        Expanded(
          child: IdjDirectionalSwitcher(
            direction: _rightTabDir,
            duration: IdjMotion.capsule,
            child: switch (_rightTab) {
              0 => _buildLyricsPane(c, ctrl, activeIdx),
              1 => _buildQueuePane(c, ctrl),
              _ => _buildPlaylistsPane(c, ctrl),
            },
          ),
        ),
      ],
    );
  }

  // ==================== Right Tab 0: Coda / Apple Music Depth-Fade Glow Lyrics ====================

  Widget _buildLyricsPane(IdjColors c, AppController ctrl, int activeIdx) {
    if (_parsedLines.isEmpty) {
      return Center(
        key: const ValueKey('lyrics_empty'),
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 420),
          child: Column(
            mainAxisAlignment: MainAxisAlignment.center,
            children: [
              Icon(Icons.format_quote_rounded, color: c.text.withValues(alpha: 0.35), size: 42),
              const SizedBox(height: 12),
              Text(
                ctrl.currentTrack == null ? '等待播放歌曲' : '暂无同步歌词',
                style: TextStyle(color: c.text, fontSize: 20, fontWeight: FontWeight.w700),
              ),
              const SizedBox(height: 6),
              Text(
                ctrl.currentTrack == null
                    ? '播放歌曲后将自动匹配滚动双语歌词，点击任意歌词即可精确跳转进度。'
                    : '${ctrl.currentTrack!.title} — ${ctrl.currentTrack!.artist}',
                textAlign: TextAlign.center,
                style: TextStyle(color: c.text.withValues(alpha: 0.55), fontSize: 13.5, height: 1.55),
              ),
            ],
          ),
        ),
      );
    }

    return Listener(
      key: ValueKey('lyrics_${ctrl.currentTrack?.uid ?? ""}'),
      onPointerSignal: (sig) {
        if (sig is PointerScrollEvent) _pauseAutoScroll();
      },
      child: NotificationListener<ScrollStartNotification>(
        onNotification: (n) {
          if (n.dragDetails != null) _pauseAutoScroll();
          return false;
        },
        child: ShaderMask(
          shaderCallback: (bounds) => const LinearGradient(
            begin: Alignment.topCenter,
            end: Alignment.bottomCenter,
            colors: [
              Colors.transparent,
              _kMaskWhite,
              _kMaskWhite,
              Colors.transparent,
            ],
            stops: [0.0, 0.10, 0.86, 1.0],
          ).createShader(bounds),
          blendMode: BlendMode.dstIn,
          child: SingleChildScrollView(
            controller: _lyricScrollCtrl,
            padding: const EdgeInsets.fromLTRB(12, 120, 20, 200),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: List.generate(_parsedLines.length, (i) {
                final item = _parsedLines[i];
                final signedDist = i - activeIdx;
                final absDist = signedDist.abs();
                final on = absDist == 0;
                final trans = _transMap[item.$1.round()];
                final alpha = on
                    ? 1.0
                    : (signedDist < 0 ? 0.30 : math.max(0.30, 0.58 - absDist * 0.055));
                final blurSigma = on ? 0.0 : math.min(2.6, absDist * 0.52);

                final lineContent = Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    AnimatedDefaultTextStyle(
                      duration: const Duration(milliseconds: 260),
                      curve: Curves.easeOutCubic,
                      style: TextStyle(
                        fontFamily: IdjFonts.primarySans(ctrl.settings.fontPreset),
                        fontFamilyFallback: IdjFonts.sansFallback(ctrl.settings.fontPreset),
                        color: c.text.withValues(alpha: alpha),
                        fontSize: on ? 28 : 23,
                        fontWeight: FontWeight.w700,
                        height: 1.38,
                        shadows: on
                            ? [Shadow(color: c.text.withValues(alpha: 0.25), blurRadius: 14)]
                            : null,
                      ),
                      child: Text(item.$2),
                    ),
                    if (trans != null && trans.isNotEmpty)
                      Padding(
                        padding: const EdgeInsets.only(top: 5),
                        child: Text(
                          trans,
                          style: TextStyle(
                            fontFamily: IdjFonts.primarySans(ctrl.settings.fontPreset),
                            fontFamilyFallback: IdjFonts.sansFallback(ctrl.settings.fontPreset),
                            color: c.text.withValues(alpha: on ? 0.76 : alpha * 0.78),
                            fontSize: on ? 16.5 : 14.5,
                            fontWeight: FontWeight.w600,
                            height: 1.36,
                          ),
                        ),
                      ),
                  ],
                );

                return MouseRegion(
                  cursor: SystemMouseCursors.click,
                  child: GestureDetector(
                    behavior: HitTestBehavior.opaque,
                    onTap: () {
                      final targetMs = (item.$1 * 1000).round().clamp(
                            0,
                            ctrl.musicDuration.inMilliseconds > 0 ? ctrl.musicDuration.inMilliseconds : 1 << 30,
                          );
                      ctrl.musicPlayer.seek(Duration(milliseconds: targetMs));
                      setState(() => _manualScrollUntil = DateTime.fromMillisecondsSinceEpoch(0));
                      _scrollToActiveLine(i, force: true);
                    },
                    child: Container(
                      key: _lineKeys[i],
                      width: double.infinity,
                      padding: const EdgeInsets.symmetric(vertical: 12, horizontal: 8),
                      child: blurSigma > 0.1 && absDist <= 5
                          ? ImageFiltered(
                              imageFilter: ImageFilter.blur(sigmaX: blurSigma, sigmaY: blurSigma),
                              child: lineContent,
                            )
                          : lineContent,
                    ),
                  ),
                );
              }),
            ),
          ),
        ),
      ),
    );
  }

  // ==================== Right Tab 1: Transparent Reorderable Play Queue ====================

  Widget _buildQueuePane(IdjColors c, AppController ctrl) {
    final queue = ctrl.musicQueue;
    if (queue.isEmpty) {
      return Center(
        key: const ValueKey('queue_empty'),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(Icons.queue_music_rounded, color: c.text.withValues(alpha: 0.35), size: 38),
            const SizedBox(height: 10),
            Text('当前播放队列为空', style: TextStyle(color: c.text.withValues(alpha: 0.75), fontSize: 15, fontWeight: FontWeight.w600)),
          ],
        ),
      );
    }

    return ShaderMask(
      key: const ValueKey('queue_list'),
      shaderCallback: (bounds) => const LinearGradient(
        begin: Alignment.topCenter,
        end: Alignment.bottomCenter,
        colors: [Colors.transparent, _kMaskWhite, _kMaskWhite, Colors.transparent],
        stops: [0.0, 0.03, 0.92, 1.0],
      ).createShader(bounds),
      blendMode: BlendMode.dstIn,
      child: ReorderableListView.builder(
        buildDefaultDragHandles: false,
        padding: const EdgeInsets.only(top: 6, bottom: 28),
        itemCount: queue.length,
        onReorderItem: (oldIndex, newIndex) => ctrl.reorderMusicQueue(oldIndex, newIndex),
        proxyDecorator: (child, index, animation) => Material(
          color: Colors.transparent,
          elevation: 6,
          borderRadius: BorderRadius.circular(12),
          child: child,
        ),
        itemBuilder: (_, i) {
          final t = queue[i];
          final on = ctrl.currentTrack?.uid == t.uid;
          final selected = _selectedQueueUid == t.uid;
          final fav = ctrl.isMusicFavorited(t);
          return Container(
            key: ValueKey('q_${t.uid}_$i'),
            margin: const EdgeInsets.only(bottom: 4),
            padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 7),
            decoration: BoxDecoration(
              color: on
                  ? c.text.withValues(alpha: 0.14)
                  : selected
                      ? c.text.withValues(alpha: 0.08)
                      : Colors.transparent,
              borderRadius: BorderRadius.circular(12),
            ),
            child: Row(
              children: [
                ReorderableDragStartListener(
                  index: i,
                  child: MouseRegion(
                    cursor: SystemMouseCursors.grab,
                    child: Padding(
                      padding: const EdgeInsets.only(right: 8),
                      child: Icon(Icons.drag_indicator_rounded, color: c.text.withValues(alpha: 0.35), size: 16),
                    ),
                  ),
                ),
                ClipRRect(
                  borderRadius: BorderRadius.circular(7),
                  child: t.cover.isNotEmpty
                      ? Image.network(
                          t.cover,
                          width: 42,
                          height: 42,
                          fit: BoxFit.cover,
                          gaplessPlayback: true,
                          errorBuilder: (_, _, _) => _MiniCoverFallback(title: t.title, size: 42),
                        )
                      : _MiniCoverFallback(title: t.title, size: 42),
                ),
                const SizedBox(width: 12),
                Expanded(
                  child: MouseRegion(
                    cursor: SystemMouseCursors.click,
                    child: GestureDetector(
                      behavior: HitTestBehavior.opaque,
                      onTap: () => setState(() => _selectedQueueUid = t.uid),
                      onDoubleTap: () => ctrl.playMusicTrack(t),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            t.title,
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: TextStyle(
                              color: c.text.withValues(alpha: on ? 1.0 : 0.88),
                              fontSize: 14,
                              fontWeight: on ? FontWeight.w700 : FontWeight.w500,
                            ),
                          ),
                          const SizedBox(height: 2),
                          Text(
                            '${t.artist}${t.album.isNotEmpty ? " - ${t.album}" : ""}',
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: TextStyle(color: c.text.withValues(alpha: 0.54), fontSize: 12),
                          ),
                        ],
                      ),
                    ),
                  ),
                ),
                IconButton(
                  visualDensity: VisualDensity.compact,
                  tooltip: on && ctrl.musicPlaying ? '暂停' : '播放',
                  onPressed: () {
                    setState(() => _selectedQueueUid = t.uid);
                    if (on) {
                      ctrl.musicPlayer.playOrPause();
                    } else {
                      ctrl.playMusicTrack(t);
                    }
                  },
                  icon: Icon(
                    on && ctrl.musicPlaying
                        ? Icons.pause_circle_filled_rounded
                        : Icons.play_circle_fill_rounded,
                    color: on ? c.accent : c.text.withValues(alpha: 0.72),
                    size: 20,
                  ),
                ),
                IconButton(
                  visualDensity: VisualDensity.compact,
                  tooltip: fav ? '移出我喜欢' : '喜欢',
                  onPressed: () => ctrl.toggleMusicFavorite(t),
                  icon: Icon(
                    fav ? Icons.favorite_rounded : Icons.favorite_border_rounded,
                    color: fav ? _kCodaHeart : c.text.withValues(alpha: 0.48),
                    size: 17,
                  ),
                ),
                IconButton(
                  visualDensity: VisualDensity.compact,
                  tooltip: '移除',
                  onPressed: () => ctrl.removeFromMusicQueue(i),
                  icon: Icon(Icons.close_rounded, color: c.text.withValues(alpha: 0.45), size: 17),
                ),
              ],
            ),
          );
        },
      ),
    );
  }

  // ==================== Right Tab 2: Quick Playlists & Favorites over Fluid Backdrop ====================

  Widget _buildPlaylistsPane(IdjColors c, AppController ctrl) {
    final allPlaylists = [...ctrl.musicLocalPlaylists, ...ctrl.musicCloudPlaylists, ...ctrl.musicPlaylists];
    return ListView(
      key: const ValueKey('playlists_pane'),
      padding: const EdgeInsets.fromLTRB(6, 4, 6, 24),
      children: [
        Wrap(
          spacing: 10,
          runSpacing: 10,
          children: [
            _QuickCollectionCard(
              icon: Icons.favorite_rounded,
              iconColor: _kCodaHeart,
              title: '我喜欢的音乐',
              subtitle: '${ctrl.musicFavorites.length} 首收藏',
              onTap: () {
                if (ctrl.musicFavorites.isEmpty) {
                  ctrl.showToast('尚未收藏歌曲，点 ♥ 即可加入');
                } else {
                  ctrl.playMusicTrack(ctrl.musicFavorites.first, queue: ctrl.musicFavorites);
                }
              },
            ),
            _QuickCollectionCard(
              icon: Icons.auto_awesome_rounded,
              iconColor: c.accent,
              title: '每日推荐',
              subtitle: ctrl.musicDailyTracks.isNotEmpty ? '${ctrl.musicDailyTracks.length} 首精选' : '加载中',
              onTap: () {
                if (ctrl.musicDailyTracks.isNotEmpty) {
                  ctrl.playMusicTrack(ctrl.musicDailyTracks.first, queue: ctrl.musicDailyTracks);
                } else {
                  ctrl.ensureMusicHubLoaded(force: true);
                }
              },
            ),
            _QuickCollectionCard(
              icon: Icons.radio_rounded,
              iconColor: const Color(0xFF34C759),
              title: ctrl.musicFmLabel,
              subtitle: ctrl.musicFmTracks.isNotEmpty ? '${ctrl.musicFmTracks.length} 首漫游' : '私人频段',
              onTap: () {
                if (ctrl.musicFmTracks.isNotEmpty) {
                  ctrl.playMusicTrack(ctrl.musicFmTracks.first, queue: ctrl.musicFmTracks);
                } else {
                  ctrl.ensureMusicHubLoaded(force: true);
                }
              },
            ),
          ],
        ),
        const SizedBox(height: 20),
        if (allPlaylists.isNotEmpty)
          GridView.builder(
            shrinkWrap: true,
            physics: const NeverScrollableScrollPhysics(),
            itemCount: allPlaylists.length.clamp(0, 18),
            gridDelegate: const SliverGridDelegateWithFixedCrossAxisCount(
              crossAxisCount: 2,
              crossAxisSpacing: 10,
              mainAxisSpacing: 10,
              mainAxisExtent: 64,
            ),
            itemBuilder: (_, i) {
              final pl = allPlaylists[i];
              return MouseRegion(
                cursor: SystemMouseCursors.click,
                child: GestureDetector(
                  onTap: () => _playPlaylistNow(pl),
                  child: Container(
                    padding: const EdgeInsets.all(8),
                    decoration: BoxDecoration(
                      color: c.text.withValues(alpha: 0.09),
                      borderRadius: BorderRadius.circular(13),
                    ),
                    child: Row(
                      children: [
                        ClipRRect(
                          borderRadius: BorderRadius.circular(8),
                          child: pl.cover.isNotEmpty
                              ? Image.network(
                                  pl.cover,
                                  width: 46,
                                  height: 46,
                                  fit: BoxFit.cover,
                                  gaplessPlayback: true,
                                  errorBuilder: (_, _, _) => _MiniCoverFallback(title: pl.name, size: 46),
                                )
                              : _MiniCoverFallback(title: pl.name, size: 46),
                        ),
                        const SizedBox(width: 10),
                        Expanded(
                          child: Column(
                            mainAxisAlignment: MainAxisAlignment.center,
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Text(
                                pl.name,
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                                style: TextStyle(color: c.text, fontSize: 13, fontWeight: FontWeight.w600),
                              ),
                              const SizedBox(height: 2),
                              Text(
                                pl.pluginName,
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                                style: TextStyle(color: c.text.withValues(alpha: 0.56), fontSize: 11),
                              ),
                            ],
                          ),
                        ),
                        Icon(Icons.play_arrow_rounded, color: c.text.withValues(alpha: 0.8), size: 20),
                      ],
                    ),
                  ),
                ),
              );
            },
          ),
      ],
    );
  }

  // ==================== LRC Multi-Timestamp Parser ====================

  String _fmtDur(Duration d) {
    final safe = d.isNegative ? Duration.zero : d;
    final m = safe.inMinutes.remainder(60).toString().padLeft(1, '0');
    final s = safe.inSeconds.remainder(60).toString().padLeft(2, '0');
    return '$m:$s';
  }

  List<(double, String)> _parseLrc(String raw) {
    if (raw.trim().isEmpty) return const [];
    final out = <(double, String)>[];
    final tagRe = RegExp(r'\[(\d{1,3}):(\d{1,2})(?:[\.:](\d{1,3}))?\]');
    for (final rawLine in raw.split('\n')) {
      final line = rawLine.trim();
      if (line.isEmpty) continue;
      final matches = tagRe.allMatches(line).toList();
      if (matches.isEmpty) continue;
      final text = line.replaceAll(tagRe, '').trim();
      if (text.isEmpty) continue;
      for (final m in matches) {
        final min = int.tryParse(m.group(1) ?? '') ?? 0;
        final sec = int.tryParse(m.group(2) ?? '') ?? 0;
        final fracStr = m.group(3) ?? '';
        double frac = 0.0;
        if (fracStr.length == 1) {
          frac = (int.tryParse(fracStr) ?? 0) / 10.0;
        } else if (fracStr.length == 2) {
          frac = (int.tryParse(fracStr) ?? 0) / 100.0;
        } else if (fracStr.length >= 3) {
          frac = (int.tryParse(fracStr.substring(0, 3)) ?? 0) / 1000.0;
        }
        out.add((min * 60.0 + sec + frac, text));
      }
    }
    out.sort((a, b) => a.$1.compareTo(b.$1));
    return out;
  }

  Map<int, String> _parseLrcMap(String raw) {
    final out = <int, String>{};
    for (final item in _parseLrc(raw)) {
      out[item.$1.round()] = item.$2;
    }
    return out;
  }
}

// ==================== Visual Sub-Widgets ====================

class _AmbientCoverBackdrop extends StatelessWidget {
  final String coverUrl;
  const _AmbientCoverBackdrop({required this.coverUrl});

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    return IgnorePointer(
      child: Stack(
        fit: StackFit.expand,
        children: [
          ColoredBox(color: c.bg),
          if (coverUrl.isNotEmpty)
            Transform.scale(
              scale: 1.35,
              child: RepaintBoundary(
                child: ImageFiltered(
                  imageFilter: ImageFilter.blur(sigmaX: 18, sigmaY: 18),
                  child: Opacity(
                    opacity: c.dark ? 0.62 : 0.34,
                    child: Image.network(
                      coverUrl,
                      cacheWidth: 160,
                      fit: BoxFit.cover,
                      filterQuality: FilterQuality.low,
                      gaplessPlayback: true,
                      errorBuilder: (_, _, _) => const SizedBox.shrink(),
                    ),
                  ),
                ),
              ),
            ),
          // Soft Coda fluid mesh glow tints
          DecoratedBox(
            decoration: BoxDecoration(
              gradient: RadialGradient(
                center: const Alignment(-0.55, -0.45),
                radius: 1.1,
                colors: [
                  const Color(0xFF4B2D5C).withValues(alpha: (coverUrl.isEmpty ? 0.55 : 0.25) * (c.dark ? 1.0 : 0.45)),
                  Colors.transparent,
                ],
              ),
            ),
          ),
          DecoratedBox(
            decoration: BoxDecoration(
              gradient: RadialGradient(
                center: const Alignment(0.65, 0.55),
                radius: 1.1,
                colors: [
                  const Color(0xFF1D3248).withValues(alpha: (coverUrl.isEmpty ? 0.55 : 0.28) * (c.dark ? 1.0 : 0.45)),
                  Colors.transparent,
                ],
              ),
            ),
          ),
          // Readability veil in the page's own tone: dark scrim in 深色,
          // paper scrim in 昼光, so text stays readable in both modes.
          DecoratedBox(
            decoration: BoxDecoration(
              gradient: LinearGradient(
                begin: Alignment.topCenter,
                end: Alignment.bottomCenter,
                stops: const [0.0, 0.55, 1.0],
                colors: c.dark
                    ? const [
                        Color(0x52000000),
                        Color(0x66000000),
                        Color(0x88000000),
                      ]
                    : [
                        c.bg.withValues(alpha: 0.55),
                        c.bg.withValues(alpha: 0.72),
                        c.bg.withValues(alpha: 0.90),
                      ],
              ),
            ),
          ),
        ],
      ),
    );
  }
}

class _DarkGlassPill extends StatelessWidget {
  final IconData icon;
  final String label;
  final VoidCallback onTap;

  const _DarkGlassPill({required this.icon, required this.label, required this.onTap});

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    return MouseRegion(
      cursor: SystemMouseCursors.click,
      child: GestureDetector(
        onTap: onTap,
        child: Container(
          height: 32,
          padding: const EdgeInsets.symmetric(horizontal: 12),
          decoration: BoxDecoration(
            color: c.text.withValues(alpha: 0.12),
            borderRadius: BorderRadius.circular(999),
          ),
          child: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              Icon(icon, color: c.text.withValues(alpha: 0.88), size: 17),
              const SizedBox(width: 4),
              Text(label, style: TextStyle(color: c.text.withValues(alpha: 0.88), fontSize: 12.5, fontWeight: FontWeight.w600)),
            ],
          ),
        ),
      ),
    );
  }
}

class _CodaTransportIconBtn extends StatelessWidget {
  final IconData icon;
  final double size;
  final bool active;
  final String tooltip;
  final VoidCallback onTap;

  const _CodaTransportIconBtn({
    required this.icon,
    required this.size,
    this.active = false,
    required this.tooltip,
    required this.onTap,
  });

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    return Tooltip(
      message: tooltip,
      child: MouseRegion(
        cursor: SystemMouseCursors.click,
        child: GestureDetector(
          onTap: onTap,
          child: Container(
            width: math.max(40, size + 14),
            height: math.max(36, size + 10),
            alignment: Alignment.center,
            decoration: BoxDecoration(
              color: active ? c.text.withValues(alpha: 0.16) : Colors.transparent,
              borderRadius: BorderRadius.circular(10),
            ),
            child: Icon(icon, color: c.text.withValues(alpha: active || size >= 28 ? 1.0 : 0.68), size: size),
          ),
        ),
      ),
    );
  }
}

class _CodaFooterPanelBtn extends StatelessWidget {
  final IconData icon;
  final String tooltip;
  final bool active;
  final VoidCallback onTap;

  const _CodaFooterPanelBtn({
    required this.icon,
    required this.tooltip,
    required this.active,
    required this.onTap,
  });

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    return Tooltip(
      message: tooltip,
      child: MouseRegion(
        cursor: SystemMouseCursors.click,
        child: GestureDetector(
          onTap: onTap,
          child: Container(
            width: 36,
            height: 34,
            alignment: Alignment.center,
            decoration: BoxDecoration(
              color: active ? c.text.withValues(alpha: 0.18) : Colors.transparent,
              borderRadius: BorderRadius.circular(9),
            ),
            child: Icon(icon, color: c.text.withValues(alpha: active ? 1.0 : 0.62), size: 19),
          ),
        ),
      ),
    );
  }
}

class _SquareAlbumArt extends StatelessWidget {
  final String coverUrl;
  final String title;
  final double size;

  const _SquareAlbumArt({super.key, required this.coverUrl, required this.title, this.size = 280});

  @override
  Widget build(BuildContext context) {
    return Container(
      width: size,
      height: size,
      decoration: BoxDecoration(
        borderRadius: BorderRadius.circular(18),
        boxShadow: const [
          BoxShadow(color: Color(0x73000000), blurRadius: 36, offset: Offset(0, 18)),
        ],
      ),
      child: ClipRRect(
        borderRadius: BorderRadius.circular(18),
        child: coverUrl.isNotEmpty
            ? Image.network(
                coverUrl,
                fit: BoxFit.cover,
                gaplessPlayback: true,
                errorBuilder: (_, _, _) => _LargeCoverFallback(title: title),
              )
            : _LargeCoverFallback(title: title),
      ),
    );
  }
}

class _LargeCoverFallback extends StatelessWidget {
  final String title;
  const _LargeCoverFallback({required this.title});

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    final initial = title.trim().isNotEmpty ? title.trim().substring(0, 1) : '♪';
    return Container(
      decoration: BoxDecoration(
        gradient: LinearGradient(
          begin: Alignment.topLeft,
          end: Alignment.bottomRight,
          colors: c.dark
              ? const [Color(0xFF2B2B36), Color(0xFF15151C)]
              : [c.elevated, c.surface],
        ),
      ),
      alignment: Alignment.center,
      child: Text(initial, style: TextStyle(color: c.text.withValues(alpha: 0.55), fontSize: 64, fontWeight: FontWeight.w800)),
    );
  }
}

class _MiniCoverFallback extends StatelessWidget {
  final String title;
  final double size;
  const _MiniCoverFallback({required this.title, this.size = 38});

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    return Container(
      width: size,
      height: size,
      color: c.elevated,
      alignment: Alignment.center,
      child: Icon(Icons.music_note_rounded, color: c.accent, size: 18),
    );
  }
}

class _QuickCollectionCard extends StatelessWidget {
  final IconData icon;
  final Color iconColor;
  final String title;
  final String subtitle;
  final VoidCallback onTap;

  const _QuickCollectionCard({
    required this.icon,
    required this.iconColor,
    required this.title,
    required this.subtitle,
    required this.onTap,
  });

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    return MouseRegion(
      cursor: SystemMouseCursors.click,
      child: GestureDetector(
        onTap: onTap,
        child: Container(
          width: 180,
          padding: const EdgeInsets.all(12),
          decoration: BoxDecoration(
            color: c.text.withValues(alpha: 0.10),
            borderRadius: BorderRadius.circular(15),
          ),
          child: Row(
            children: [
              Container(
                width: 36,
                height: 36,
                decoration: BoxDecoration(
                  color: iconColor.withValues(alpha: 0.22),
                  borderRadius: BorderRadius.circular(10),
                ),
                child: Icon(icon, color: iconColor, size: 18),
              ),
              const SizedBox(width: 10),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(title, maxLines: 1, overflow: TextOverflow.ellipsis,
                        style: TextStyle(color: c.text, fontSize: 13, fontWeight: FontWeight.w700)),
                    const SizedBox(height: 2),
                    Text(subtitle, maxLines: 1, overflow: TextOverflow.ellipsis,
                        style: TextStyle(color: c.text.withValues(alpha: 0.56), fontSize: 11)),
                  ],
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}

class _StudioVinylDisc extends StatelessWidget {
  final String coverUrl;
  final double size;
  const _StudioVinylDisc({required this.coverUrl, this.size = 224});

  @override
  Widget build(BuildContext context) {
    final inner = size * 0.48;
    return Container(
      width: size,
      height: size,
      decoration: BoxDecoration(
        shape: BoxShape.circle,
        gradient: const RadialGradient(
          colors: [Color(0xFF1F1F24), Color(0xFF0E0E12), Color(0xFF202026), Color(0xFF09090C)],
          stops: [0.0, 0.45, 0.72, 1.0],
        ),
        boxShadow: const [BoxShadow(color: Color(0x88000000), blurRadius: 28, offset: Offset(0, 12))],
      ),
      alignment: Alignment.center,
      child: Stack(
        alignment: Alignment.center,
        children: [
          ClipOval(
            child: coverUrl.isNotEmpty
                ? Image.network(coverUrl, width: inner, height: inner, fit: BoxFit.cover, gaplessPlayback: true,
                    errorBuilder: (_, _, _) => Container(width: inner, height: inner, color: const Color(0xFF24242C)))
                : Container(width: inner, height: inner, color: const Color(0xFF24242C)),
          ),
          Container(
            width: 18,
            height: 18,
            decoration: const BoxDecoration(color: Color(0xFF0C0C10), shape: BoxShape.circle),
          ),
        ],
      ),
    );
  }
}

class _StudioTonearmPainter extends CustomPainter {
  final bool playing;
  final Color color;
  _StudioTonearmPainter({required this.playing, required this.color});

  @override
  void paint(Canvas canvas, Size size) {
    canvas.save();
    canvas.translate(size.width * 0.65, 14);
    canvas.rotate(playing ? 0.30 : 0.04);
    final p = Paint()
      ..color = color.withValues(alpha: 0.78)
      ..strokeWidth = 3.2
      ..strokeCap = StrokeCap.round
      ..style = PaintingStyle.stroke;
    canvas.drawLine(Offset.zero, Offset(-12, size.height * 0.68), p);
    canvas.drawCircle(Offset.zero, 6, Paint()..color = color.withValues(alpha: 0.90));
    canvas.restore();
  }

  @override
  bool shouldRepaint(covariant _StudioTonearmPainter old) => old.playing != playing || old.color != color;
}

/// Desktop-lyrics style settings: background opacity slider and lyric
/// text color (presets + HSV picker + hex value). Changes apply live
/// to the native floating window and persist in settings.
class _DesktopLyricsSettingsDialog extends StatefulWidget {
  final AppController ctrl;
  final IdjColors colors;
  const _DesktopLyricsSettingsDialog({required this.ctrl, required this.colors});

  @override
  State<_DesktopLyricsSettingsDialog> createState() =>
      _DesktopLyricsSettingsDialogState();
}

class _DesktopLyricsSettingsDialogState
    extends State<_DesktopLyricsSettingsDialog> {
  late double _opacity;
  late int _color; // ARGB, 0 = follow light/dark default
  late HSVColor _hsv;
  late final TextEditingController _hexCtrl;
  bool _previewStarted = false;

  static const List<({String label, int argb})> _presets = [
    (label: '跟随模式', argb: 0),
    (label: '白色', argb: 0xFFF4F4F6),
    (label: '黑色', argb: 0xFF141416),
    (label: '荧光绿', argb: 0xFFC8F542),
    (label: '粉色', argb: 0xFFFF5FA8),
    (label: '天蓝', argb: 0xFF4FC3F7),
    (label: '金黄', argb: 0xFFFFC94D),
    (label: '紫色', argb: 0xFFB388FF),
    (label: '红色', argb: 0xFFFF5252),
  ];

  @override
  void initState() {
    super.initState();
    final s = widget.ctrl.settings;
    _opacity = s.desktopLyricsBgOpacity.clamp(0.0, 1.0).toDouble();
    _color = s.desktopLyricsColor;
    _hsv = HSVColor.fromColor(
        _color == 0 ? widget.colors.text : Color(_color));
    _hexCtrl = TextEditingController(text: _hexOf(_color));
  }

  @override
  void dispose() {
    _hexCtrl.dispose();
    super.dispose();
  }

  String _hexOf(int argb) => argb == 0
      ? ''
      : '#${(argb & 0xFFFFFF).toRadixString(16).padLeft(6, '0').toUpperCase()}';

  int get _effectiveArgb =>
      _color == 0 ? widget.colors.text.toARGB32() : _color;

  /// First adjustment turns the floating window on so the effect is
  /// visible immediately (Windows only; elsewhere just persist).
  Future<void> _ensurePreview() async {
    if (_previewStarted) return;
    _previewStarted = true;
    if (Platform.isWindows && !widget.ctrl.desktopLyricsOn) {
      await widget.ctrl.toggleDesktopLyrics();
    }
  }

  Future<void> _applyLive() async {
    await _ensurePreview();
    widget.ctrl
        .applyDesktopLyricsStyleLive(bgOpacity: _opacity, color: _color);
  }

  Future<void> _persist() async {
    await _ensurePreview();
    await widget.ctrl
        .updateDesktopLyricsStyle(bgOpacity: _opacity, color: _color);
  }

  void _setColor(int argb, {bool persist = true}) {
    setState(() {
      _color = argb;
      if (argb != 0) _hsv = HSVColor.fromColor(Color(argb));
      _hexCtrl.text = _hexOf(argb);
    });
    if (persist) {
      _persist();
    } else {
      _applyLive();
    }
  }

  @override
  Widget build(BuildContext context) {
    final c = widget.colors;
    final previewBg =
        (c.dark ? const Color(0xFF121216) : const Color(0xFFFAF8F3))
            .withValues(alpha: _opacity);
    return AlertDialog(
      backgroundColor: c.elevated,
      title: Text('桌面歌词设置',
          style: TextStyle(color: c.text, fontSize: 16, fontWeight: FontWeight.w700)),
      content: SizedBox(
        width: 380,
        child: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              // Live preview strip
              Container(
                width: double.infinity,
                padding: const EdgeInsets.symmetric(vertical: 14, horizontal: 16),
                decoration: BoxDecoration(
                  color: previewBg,
                  borderRadius: BorderRadius.circular(10),
                  border: Border.all(color: c.hairline),
                ),
                child: Column(
                  children: [
                    Text('桌面歌词预览',
                        style: TextStyle(
                            color: Color(_effectiveArgb),
                            fontSize: 20,
                            fontWeight: FontWeight.w700)),
                    const SizedBox(height: 4),
                    Text('下一行歌词',
                        style: TextStyle(
                            color: Color(_effectiveArgb).withValues(alpha: 0.6),
                            fontSize: 13)),
                  ],
                ),
              ),
              const SizedBox(height: 16),
              Row(
                children: [
                  Text('背景透明度',
                      style: TextStyle(color: c.text, fontSize: 13, fontWeight: FontWeight.w600)),
                  const Spacer(),
                  Text('${(_opacity * 100).round()}%',
                      style: TextStyle(color: c.secondary, fontSize: 12.5)),
                ],
              ),
              Slider(
                value: _opacity,
                min: 0,
                max: 1,
                activeColor: c.accent,
                onChanged: (v) {
                  setState(() => _opacity = v);
                  _applyLive();
                },
                onChangeEnd: (_) => _persist(),
              ),
              Row(
                mainAxisAlignment: MainAxisAlignment.spaceBetween,
                children: [
                  Text('全透明', style: TextStyle(color: c.tertiary, fontSize: 11)),
                  Text('不透明', style: TextStyle(color: c.tertiary, fontSize: 11)),
                ],
              ),
              const SizedBox(height: 16),
              Text('歌词颜色',
                  style: TextStyle(color: c.text, fontSize: 13, fontWeight: FontWeight.w600)),
              const SizedBox(height: 10),
              Wrap(
                spacing: 8,
                runSpacing: 8,
                children: [
                  for (final p in _presets)
                    MouseRegion(
                      cursor: SystemMouseCursors.click,
                      child: GestureDetector(
                        onTap: () => _setColor(p.argb),
                        child: Container(
                          padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
                          decoration: BoxDecoration(
                            color: _color == p.argb
                                ? c.accent.withValues(alpha: 0.18)
                                : c.controlBg,
                            borderRadius: BorderRadius.circular(999),
                            border: Border.all(
                                color: _color == p.argb ? c.accent : c.hairline),
                          ),
                          child: Row(
                            mainAxisSize: MainAxisSize.min,
                            children: [
                              if (p.argb != 0) ...[
                                Container(
                                  width: 12,
                                  height: 12,
                                  decoration: BoxDecoration(
                                    color: Color(p.argb),
                                    shape: BoxShape.circle,
                                    border: Border.all(color: c.hairline),
                                  ),
                                ),
                                const SizedBox(width: 6),
                              ],
                              Text(p.label,
                                  style: TextStyle(color: c.text, fontSize: 12)),
                            ],
                          ),
                        ),
                      ),
                    ),
                ],
              ),
              const SizedBox(height: 14),
              Text('自定义取色',
                  style: TextStyle(color: c.secondary, fontSize: 12, fontWeight: FontWeight.w600)),
              _hsvSlider('色相', _hsv.hue, 0, 360, (v) {
                _hsv = _hsv.withHue(v);
                _setColor(_hsv.toColor().toARGB32(), persist: false);
              }, () => _persist()),
              _hsvSlider('饱和度', _hsv.saturation, 0, 1, (v) {
                _hsv = _hsv.withSaturation(v);
                _setColor(_hsv.toColor().toARGB32(), persist: false);
              }, () => _persist()),
              _hsvSlider('明度', _hsv.value, 0, 1, (v) {
                _hsv = _hsv.withValue(v);
                _setColor(_hsv.toColor().toARGB32(), persist: false);
              }, () => _persist()),
              const SizedBox(height: 8),
              Row(
                children: [
                  Container(
                    width: 28,
                    height: 28,
                    decoration: BoxDecoration(
                      color: Color(_effectiveArgb),
                      borderRadius: BorderRadius.circular(8),
                      border: Border.all(color: c.hairline),
                    ),
                  ),
                  const SizedBox(width: 10),
                  Expanded(
                    child: TextField(
                      controller: _hexCtrl,
                      style: TextStyle(color: c.text, fontSize: 13),
                      decoration: InputDecoration(
                        hintText: '#RRGGBB',
                        hintStyle: TextStyle(color: c.tertiary, fontSize: 13),
                        isDense: true,
                        border: const OutlineInputBorder(),
                      ),
                      onSubmitted: (raw) {
                        final hex = raw.trim().replaceFirst('#', '');
                        final v = int.tryParse(hex, radix: 16);
                        if (v != null && hex.length == 6) {
                          _setColor(0xFF000000 | v);
                        } else {
                          widget.ctrl.showToast('色值格式应为 #RRGGBB');
                          _hexCtrl.text = _hexOf(_color);
                        }
                      },
                    ),
                  ),
                ],
              ),
              if (!Platform.isWindows) ...[
                const SizedBox(height: 12),
                Text('桌面歌词目前仅支持 Windows 版，设置已保存。',
                    style: TextStyle(color: c.secondary, fontSize: 12)),
              ],
            ],
          ),
        ),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.of(context).pop(),
          child: Text('完成', style: TextStyle(color: c.accent)),
        ),
      ],
    );
  }

  Widget _hsvSlider(String label, double value, double min, double max,
      ValueChanged<double> onChanged, VoidCallback onEnd) {
    final c = widget.colors;
    return Row(
      children: [
        SizedBox(
          width: 44,
          child: Text(label, style: TextStyle(color: c.secondary, fontSize: 12)),
        ),
        Expanded(
          child: Slider(
            value: value.clamp(min, max).toDouble(),
            min: min,
            max: max,
            activeColor: Color(_effectiveArgb),
            onChanged: onChanged,
            onChangeEnd: (_) => onEnd(),
          ),
        ),
      ],
    );
  }
}

class _DesktopMusicAlternativesDialog extends StatefulWidget {
  final AppController ctrl;
  final MusicTrack track;
  final IdjColors colors;

  const _DesktopMusicAlternativesDialog({
    required this.ctrl,
    required this.track,
    required this.colors,
  });

  @override
  State<_DesktopMusicAlternativesDialog> createState() => _DesktopMusicAlternativesDialogState();
}

class _DesktopMusicAlternativesDialogState extends State<_DesktopMusicAlternativesDialog> {
  bool _loading = true;
  bool _timedOut = false;
  List<Map<String, dynamic>> _alts = const [];
  // Bumped on every (re)load and on dispose: a late result from a cancelled
  // probe must never resurrect state in a closed dialog.
  int _generation = 0;
  String _probingSourceId = '';
  String _lastSourceId = '';
  String _probedSourceName = '';
  String _lastQuality = '';
  int _previewFiltered = 0;
  // Tapping a source lists the qualities that source itself supports;
  // tapping a quality probes that source at that quality. There is no
  // global 默认请求音质 row anymore.
  String _selectedSourceId = '';
  String _selectedSourceName = '';
  List<({String id, String label})> _sourceQualities = const [];
  bool _loadingQualities = false;
  String _selectedQualityId = '';

  @override
  void initState() {
    super.initState();
    _load();
  }

  @override
  void dispose() {
    _generation++;
    super.dispose();
  }

  Future<void> _load({
    String sourceId = '',
    String sourceName = '',
    String quality = '',
  }) async {
    final gen = ++_generation;
    setState(() {
      _loading = true;
      _timedOut = false;
      _probingSourceId = sourceId;
      _lastSourceId = sourceId;
      _probedSourceName = sourceName;
      _lastQuality = quality;
      _previewFiltered = 0;
    });
    final result = await widget.ctrl.fetchMusicAlternatives(
      widget.track,
      sourceId: sourceId,
      quality: quality,
    );
    if (!mounted || gen != _generation) return;
    setState(() {
      _alts = result.alts;
      _previewFiltered = result.previewFiltered;
      _loading = false;
      _probingSourceId = '';
    });
  }

  Future<void> _selectSource(String sourceId, String sourceName) async {
    final gen = ++_generation;
    setState(() {
      _selectedSourceId = sourceId;
      _selectedSourceName = sourceName;
      _sourceQualities = const [];
      _selectedQualityId = '';
      _loadingQualities = true;
      _alts = const [];
      _previewFiltered = 0;
      _loading = false;
      _timedOut = false;
      _probedSourceName = sourceName;
      _lastSourceId = sourceId;
    });
    final qualities = await widget.ctrl.fetchMusicSourceQualities(
      sourceId,
      lxPlatform: widget.track.lxPlatform ?? '',
    );
    if (!mounted || gen != _generation) return;
    setState(() {
      _sourceQualities = qualities;
      _loadingQualities = false;
    });
    // A single-quality source (e.g. NAS 原流) needs no extra tap.
    if (qualities.length == 1) {
      _selectQuality(qualities.first.id);
    }
  }

  void _selectQuality(String qualityId) {
    setState(() => _selectedQualityId = qualityId);
    widget.ctrl.rememberMusicQualityChoice(qualityId);
    _load(
      sourceId: _selectedSourceId,
      sourceName: _selectedSourceName,
      quality: qualityId,
    );
  }

  void _cancelLoad() {
    _generation++;
    setState(() {
      _loading = false;
      _timedOut = true;
      _probingSourceId = '';
    });
  }

  void _close() {
    _generation++;
    Navigator.of(context, rootNavigator: true).pop();
  }

  @override
  Widget build(BuildContext context) {
    final c = widget.colors;
    // ALL imported music sources (idj1 subscription + LX + MusicFree + NAS,
    // enabled or not) are selectable; tapping one probes that source and
    // lists its playable audio below.
    final sources = widget.ctrl.unifiedMusicSources;
    final screen = MediaQuery.sizeOf(context);
    return Dialog(
      backgroundColor: Colors.transparent,
      insetPadding: const EdgeInsets.symmetric(horizontal: 24, vertical: 24),
      child: YMDockSurface(
        radius: 22,
        padding: const EdgeInsets.all(22),
        child: ConstrainedBox(
          constraints: BoxConstraints(
            maxWidth: 560,
            maxHeight: screen.height * 0.86,
          ),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  Icon(Icons.swap_horiz_rounded, color: c.accent, size: 20),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text('音源优选与换源', style: TextStyle(color: c.text, fontSize: 16, fontWeight: FontWeight.w800)),
                        Text(
                          '${widget.track.title} — ${widget.track.artist}',
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: TextStyle(color: c.secondary, fontSize: 11.5),
                        ),
                      ],
                    ),
                  ),
                  // Generous, always-live close target (plus barrier tap and
                  // the bottom 关闭 button): closing never waits on a probe.
                  Tooltip(
                    message: '关闭',
                    child: Material(
                      color: Colors.transparent,
                      child: InkWell(
                        borderRadius: BorderRadius.circular(999),
                        onTap: _close,
                        child: SizedBox(
                          width: 40,
                          height: 40,
                          child: Icon(Icons.close_rounded, color: c.secondary, size: 20),
                        ),
                      ),
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 14),
              Flexible(
                child: SingleChildScrollView(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text('可选音源（点击音源选择音质）',
                          style: TextStyle(color: c.secondary, fontSize: 11.5, fontWeight: FontWeight.w700)),
                      const SizedBox(height: 8),
                      if (sources.isEmpty)
                        Text('尚未导入音乐源，可在「音源」里导入 MusicFree / 洛雪 / 青听 / 订阅音源',
                            style: TextStyle(color: c.secondary, fontSize: 12.5))
                      else
                        Wrap(
                          spacing: 8,
                          runSpacing: 8,
                          children: [
                            YMControlSurface(
                              radius: 999,
                              height: 30,
                              focused: _selectedSourceId.isEmpty,
                              padding: const EdgeInsets.symmetric(horizontal: 11),
                              onTap: () {
                                setState(() {
                                  _selectedSourceId = '';
                                  _selectedSourceName = '';
                                  _sourceQualities = const [];
                                  _selectedQualityId = '';
                                });
                                _load();
                              },
                              child: Text(
                                '全部已启用音源',
                                style: TextStyle(
                                  color: _selectedSourceId.isEmpty ? c.accent : c.text,
                                  fontSize: 12,
                                  fontWeight: FontWeight.w600,
                                ),
                              ),
                            ),
                            ...sources.map((src) {
                              final probing = _probingSourceId == src.id;
                              final selected = _selectedSourceId == src.id && !probing;
                              return YMControlSurface(
                                radius: 999,
                                height: 30,
                                focused: selected || probing,
                                padding: const EdgeInsets.symmetric(horizontal: 11),
                                onTap: () => _selectSource(src.id, src.name),
                                child: Row(
                                  mainAxisSize: MainAxisSize.min,
                                  children: [
                                    if (probing) ...[
                                      SizedBox(
                                        width: 12,
                                        height: 12,
                                        child: CircularProgressIndicator(strokeWidth: 2, color: c.accent),
                                      ),
                                      const SizedBox(width: 6),
                                    ],
                                    Text(
                                      src.enabled ? src.name : '${src.name}（停用）',
                                      style: TextStyle(
                                        color: selected || probing
                                            ? c.accent
                                            : (src.enabled ? c.text : c.tertiary),
                                        fontSize: 12,
                                        fontWeight: selected ? FontWeight.w700 : FontWeight.w500,
                                      ),
                                    ),
                                    const SizedBox(width: 6),
                                    Text(
                                      src.protocolLabel,
                                      style: TextStyle(color: c.tertiary, fontSize: 10.5),
                                    ),
                                  ],
                                ),
                              );
                            }),
                          ],
                        ),
                      if (_selectedSourceId.isNotEmpty) ...[
                        const SizedBox(height: 16),
                        Text('「$_selectedSourceName」的音质（点击选择）',
                            style: TextStyle(color: c.secondary, fontSize: 11.5, fontWeight: FontWeight.w700)),
                        const SizedBox(height: 8),
                        if (_loadingQualities)
                          Row(
                            children: [
                              SizedBox(width: 14, height: 14, child: CircularProgressIndicator(strokeWidth: 2, color: c.accent)),
                              const SizedBox(width: 8),
                              Text('正在读取该音源支持的音质…', style: TextStyle(color: c.secondary, fontSize: 12.5)),
                            ],
                          )
                        else
                          Wrap(
                            spacing: 8,
                            runSpacing: 8,
                            children: _sourceQualities.map((q) {
                              final on = _selectedQualityId == q.id;
                              return YMControlSurface(
                                radius: 999,
                                height: 30,
                                focused: on,
                                padding: const EdgeInsets.symmetric(horizontal: 11),
                                onTap: () => _selectQuality(q.id),
                                child: Text(
                                  q.label,
                                  style: TextStyle(
                                    color: on ? c.accent : c.text,
                                    fontSize: 12,
                                    fontWeight: on ? FontWeight.w700 : FontWeight.w500,
                                  ),
                                ),
                              );
                            }).toList(),
                          ),
                      ],
                      const SizedBox(height: 16),
                      Text(
                        _probedSourceName.isEmpty ? '本曲可用直连线路' : '「$_probedSourceName」的可播音频',
                        style: TextStyle(color: c.secondary, fontSize: 11.5, fontWeight: FontWeight.w700),
                      ),
                      const SizedBox(height: 8),
                      if (_loading)
                        Padding(
                          padding: const EdgeInsets.symmetric(vertical: 20),
                          child: Row(
                            mainAxisAlignment: MainAxisAlignment.center,
                            children: [
                              SizedBox(width: 18, height: 18, child: CircularProgressIndicator(strokeWidth: 2, color: c.accent)),
                              const SizedBox(width: 10),
                              Flexible(
                                child: Text(
                                  _probedSourceName.isEmpty
                                      ? '正在并行检索全部已启用音源…'
                                      : '正在检索「$_probedSourceName」…',
                                  style: TextStyle(color: c.secondary, fontSize: 13),
                                ),
                              ),
                              const SizedBox(width: 10),
                              TextButton(onPressed: _cancelLoad, child: const Text('取消')),
                            ],
                          ),
                        )
                      else if (_alts.isEmpty)
                        Padding(
                          padding: const EdgeInsets.symmetric(vertical: 18),
                          child: Center(
                            child: Column(
                              children: [
                                Text(
                                  _timedOut
                                      ? '检索已取消或超时，可点上方音源重试'
                                      : (_selectedSourceId.isNotEmpty &&
                                              _selectedQualityId.isEmpty &&
                                              !_loadingQualities
                                          ? '请选择上方音质，检索该音源的完整音频'
                                          : (_previewFiltered > 0
                                              ? '该音源仅返回 30 秒试听片段，已过滤；可换其他音源或登录账号听完整版'
                                              : (_probedSourceName.isEmpty
                                                  ? '暂未匹配到其他完整线路，可点上方某个音源单独检索'
                                                  : '该音源暂未匹配到本曲的完整音频'))),
                                  style: TextStyle(color: c.secondary, fontSize: 12.5),
                                ),
                                const SizedBox(height: 8),
                                if (_selectedSourceId.isEmpty ||
                                    _selectedQualityId.isNotEmpty)
                                  TextButton(
                                    onPressed: () => _load(
                                      sourceId: _lastSourceId,
                                      sourceName: _probedSourceName,
                                      quality: _lastQuality,
                                    ),
                                    child: const Text('重新检索'),
                                  ),
                              ],
                            ),
                          ),
                        )
                      else
                        Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            if (_previewFiltered > 0) ...[
                              Text('已过滤 $_previewFiltered 条 30 秒试听线路，以下为完整音频',
                                  style: TextStyle(color: c.secondary, fontSize: 11.5)),
                              const SizedBox(height: 8),
                            ],
                            for (var idx = 0; idx < _alts.length; idx++) ...[
                              if (idx > 0) const SizedBox(height: 8),
                              Builder(builder: (_) {
                                final alt = _alts[idx];
                                final label = (alt['sourceLabel'] ?? '').toString();
                                final quality = (alt['quality'] ?? '').toString();
                                final ent = (alt['entitlement'] ?? 'unknown').toString();
                                return YMControlSurface(
                                  radius: 12,
                                  padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
                                  onTap: () async {
                                    _close();
                                    await widget.ctrl.switchMusicToAlternative(alt);
                                  },
                                  child: Row(
                                    children: [
                                      Expanded(
                                        child: Column(
                                          crossAxisAlignment: CrossAxisAlignment.start,
                                          children: [
                                            Text('$label · $quality',
                                                maxLines: 1,
                                                overflow: TextOverflow.ellipsis,
                                                style: TextStyle(color: c.text, fontSize: 13, fontWeight: FontWeight.w700)),
                                            Text('${alt['title'] ?? widget.track.title} — ${alt['artist'] ?? widget.track.artist}',
                                                maxLines: 1,
                                                overflow: TextOverflow.ellipsis,
                                                style: TextStyle(color: c.secondary, fontSize: 11.5)),
                                          ],
                                        ),
                                      ),
                                      const SizedBox(width: 8),
                                      Text(ent == 'full' ? '完整' : '完整版未标注',
                                          style: TextStyle(color: c.accent, fontSize: 11.5, fontWeight: FontWeight.w700)),
                                    ],
                                  ),
                                );
                              }),
                            ],
                          ],
                        ),
                    ],
                  ),
                ),
              ),
              const SizedBox(height: 14),
              Align(
                alignment: Alignment.centerRight,
                child: TextButton(
                  onPressed: _close,
                  child: Text('关闭', style: TextStyle(color: c.accent, fontWeight: FontWeight.w700)),
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}
