part of '../player_screen.dart';

extension _PlayerScreenDrawerExt on _PlayerScreenState {
  // ==================== 4. Desktop Right Drawer (Grouped Episodes / Quality / Danmaku) ====================

  Widget _buildRightDrawer(IdjColors c, AppController ctrl) {
    return YMDockSurface(
      radius: 18,
      padding: const EdgeInsets.all(14),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          SizedBox(
            width: double.infinity,
            child: YMSegmentedTabs(
              labels: ctrl.isPlayingLive ? const ['频道', '音画', '弹幕'] : const ['选集', '音画', '弹幕'],
              selectedIndex: _drawerTab,
              onChanged: (i) => _rebuild(() => _drawerTab = i),
            ),
          ),
          const SizedBox(height: 14),
          Expanded(
            child: switch (_drawerTab) {
              0 => _buildEpisodesTab(c, ctrl),
              1 => _buildQualityTab(c, ctrl),
              _ => _buildDanmakuTab(c, ctrl),
            },
          ),
        ],
      ),
    );
  }

  Widget _buildEpisodesTab(IdjColors c, AppController ctrl) {
    final detail = ctrl.activeDetail;
    if (detail == null || detail.lines.isEmpty) {
      return Center(
        child: Text(
          ctrl.isPlayingLive ? '暂无频道列表' : '暂无剧集列表',
          style: TextStyle(color: c.secondary, fontSize: 13),
        ),
      );
    }
    final line = detail.lines[ctrl.activeLineIndex.clamp(0, detail.lines.length - 1)];
    final eps = line.episodes;
    final groupCount = (eps.length + _epGroupSize - 1) ~/ _epGroupSize;
    final safeGroup = groupCount == 0 ? 0 : _epGroupIndex.clamp(0, groupCount - 1);
    final startIdx = safeGroup * _epGroupSize;
    final endIdx = (startIdx + _epGroupSize).clamp(0, eps.length);

    final sortedSeasons = detail.seasons.length > 1 ? SeasonParser.sorted(detail.seasons) : const <MediaItem>[];

    return ListView(
      padding: const EdgeInsets.only(bottom: 16),
      children: [
        if (sortedSeasons.length > 1) ...[
          Row(
            children: [
              Text('切换季', style: TextStyle(color: c.secondary, fontSize: 12)),
              const SizedBox(width: 6),
              Text(
                '共 ${sortedSeasons.length} 季',
                style: IdjFonts.monoStyle(color: c.tertiary, fontSize: 11),
              ),
            ],
          ),
          const SizedBox(height: 8),
          Wrap(
            spacing: 6,
            runSpacing: 6,
            children: sortedSeasons.map((s) {
              final on = s.id == detail.id;
              final label = SeasonParser.badgeFor(s, sortedSeasons);
              return Tooltip(
                message: s.title,
                child: YMControlSurface(
                  radius: 999,
                  focused: on,
                  padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 5),
                  onTap: on ? null : () => ctrl.switchPlayerSeason(s),
                  child: Text(
                    label,
                    style: TextStyle(
                      color: on ? c.accent : c.text,
                      fontSize: 12,
                      fontWeight: on ? FontWeight.w800 : FontWeight.w500,
                    ),
                  ),
                ),
              );
            }).toList(),
          ),
          const SizedBox(height: 12),
          Divider(color: c.hairline, height: 1),
          const SizedBox(height: 12),
        ],
        if (detail.lines.length > 1) ...[
          Wrap(
            spacing: 6,
            runSpacing: 6,
            children: List.generate(detail.lines.length, (i) {
              final on = i == ctrl.activeLineIndex;
              return YMControlSurface(
                radius: 999,
                focused: on,
                padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 5),
                onTap: () => ctrl.playEpisode(i, ctrl.activeEpisodeIndex),
                child: Text(detail.lines[i].name, style: TextStyle(color: on ? c.accent : c.secondary, fontSize: 12)),
              );
            }),
          ),
          const SizedBox(height: 12),
        ],
        Row(
          children: [
            Text(
              ctrl.isPlayingLive ? '共 ${eps.length} 个频道' : '共 ${eps.length} 集',
              style: TextStyle(color: c.secondary, fontSize: 12.5),
            ),
            const Spacer(),
            Flexible(
              child: Text(
                ctrl.isPlayingLive
                    ? (eps.elementAtOrNull(ctrl.activeEpisodeIndex)?.name ?? '直播中')
                    : '第 ${ctrl.activeEpisodeIndex + 1} 集',
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: TextStyle(
                  color: c.accent,
                  fontSize: 12,
                  fontWeight: FontWeight.w700,
                  fontFamily: ctrl.isPlayingLive ? null : IdjFonts.mono,
                  fontFamilyFallback: ctrl.isPlayingLive ? null : IdjFonts.monoFallback,
                ),
              ),
            ),
          ],
        ),
        if (groupCount > 1) ...[
          const SizedBox(height: 10),
          SizedBox(
            height: 30,
            child: ListView.separated(
              scrollDirection: Axis.horizontal,
              itemCount: groupCount,
              separatorBuilder: (_, _) => const SizedBox(width: 6),
              itemBuilder: (_, g) {
                final lo = g * _epGroupSize + 1;
                final hi = ((g + 1) * _epGroupSize).clamp(1, eps.length);
                final on = g == safeGroup;
                return YMControlSurface(
                  radius: 999,
                  focused: on,
                  padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
                  onTap: () => _rebuild(() => _epGroupIndex = g),
                  child: Text(
                    '$lo-$hi',
                    style: TextStyle(
                      color: on ? c.accent : c.secondary,
                      fontSize: 11.5,
                      fontFamily: IdjFonts.mono,
                      fontFamilyFallback: IdjFonts.monoFallback,
                      fontWeight: on ? FontWeight.w700 : FontWeight.w500,
                    ),
                  ),
                );
              },
            ),
          ),
        ],
        const SizedBox(height: 12),
        GridView.builder(
          shrinkWrap: true,
          physics: const NeverScrollableScrollPhysics(),
          itemCount: endIdx - startIdx,
          gridDelegate: SliverGridDelegateWithFixedCrossAxisCount(
            crossAxisCount: ctrl.isPlayingLive ? 2 : 4,
            crossAxisSpacing: 8,
            mainAxisSpacing: 8,
            childAspectRatio: ctrl.isPlayingLive ? 2.6 : 1.55,
          ),
          itemBuilder: (_, offset) {
            final idx = startIdx + offset;
            final on = idx == ctrl.activeEpisodeIndex;
            final ep = eps[idx];
            final prebuffered = ctrl.prebufferedEpisodeKeys.contains('${detail.sid}:${ctrl.activeLineIndex}:$idx');
            final cell = Container(
              alignment: Alignment.center,
              padding: ctrl.isPlayingLive ? const EdgeInsets.symmetric(horizontal: 8) : null,
              decoration: BoxDecoration(
                color: on ? c.accent : Colors.white.withValues(alpha: 0.06),
                borderRadius: BorderRadius.circular(10),
              ),
              child: Text(
                ctrl.isPlayingLive ? ep.name : '${idx + 1}',
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: ctrl.isPlayingLive
                    ? TextStyle(
                        color: on ? c.onAccent : c.text,
                        fontSize: 12,
                        fontWeight: on ? FontWeight.w800 : FontWeight.w500,
                      )
                    : IdjFonts.monoStyle(
                        color: on ? c.onAccent : c.text,
                        fontSize: 13,
                        fontWeight: on ? FontWeight.w800 : FontWeight.w500,
                      ),
              ),
            );
            return MouseRegion(
              cursor: SystemMouseCursors.click,
              child: GestureDetector(
                onTap: () => ctrl.playEpisode(ctrl.activeLineIndex, idx),
                child: Stack(
                  children: [
                    if (ctrl.isPlayingLive) Tooltip(message: ep.name, child: cell) else cell,
                    if (prebuffered && !on && !ctrl.isPlayingLive)
                      Positioned(
                        top: 4,
                        right: 4,
                        child: Tooltip(
                          message: '已预缓冲，秒开切换',
                          child: Container(
                            width: 5,
                            height: 5,
                            decoration: BoxDecoration(color: c.accent.withValues(alpha: 0.8), shape: BoxShape.circle),
                          ),
                        ),
                      ),
                  ],
                ),
              ),
            );
          },
        ),
        const SizedBox(height: 18),
        Divider(color: c.hairline, height: 1),
        const SizedBox(height: 12),
        Text('当前解码与预缓冲', style: TextStyle(color: c.secondary, fontSize: 12)),
        const SizedBox(height: 6),
        Text(
          '${(ctrl.usingSoftwareFallback || !ctrl.settings.hardwareDecode) ? "libmpv 软件解码" : "libmpv 硬件解码 (auto-copy)"}\n'
          '切集预缓冲：${ctrl.settings.prebufferEpisodes > 0 ? "提前预载后 ${ctrl.settings.prebufferEpisodes} 集" : "已关闭"}\n'
          '本地代理端口 127.0.0.1:${ctrl.core?.proxyPort ?? 0}',
          style: IdjFonts.monoStyle(color: c.text, fontSize: 11.8, height: 1.65),
        ),
      ],
    );
  }

  Widget _buildQualityTab(IdjColors c, AppController ctrl) {
    final streams = ctrl.activePlayResult?.streams ?? const [];
    final extSubtitles = ctrl.activePlayResult?.subtitles ?? const [];
    return ListView(
      padding: const EdgeInsets.only(bottom: 18),
      children: [
        Text('清晰度切换', style: TextStyle(color: c.secondary, fontSize: 12.5)),
        const SizedBox(height: 8),
        if (streams.isEmpty)
          Text('默认单一清晰度', style: TextStyle(color: c.tertiary, fontSize: 12.5))
        else
          ...List.generate(streams.length, (i) {
            final s = streams[i];
            final on = i == ctrl.activeStreamIndex;
            return Padding(
              padding: const EdgeInsets.only(bottom: 7),
              child: YMControlSurface(
                radius: 11,
                focused: on,
                padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 9),
                onTap: () async {
                  await ctrl.selectStream(i);
                  if (mounted) _rebuild(() {});
                },
                child: Row(
                  children: [
                    Text(
                      s.name,
                      style: TextStyle(color: on ? c.accent : c.text, fontSize: 13, fontWeight: FontWeight.w600),
                    ),
                    const Spacer(),
                    Text(
                      s.format.toUpperCase(),
                      style: TextStyle(
                        color: c.secondary,
                        fontSize: 11,
                        fontFamily: IdjFonts.mono,
                        fontFamilyFallback: IdjFonts.monoFallback,
                      ),
                    ),
                  ],
                ),
              ),
            );
          }),
        const SizedBox(height: 14),
        Divider(color: c.hairline, height: 1),
        const SizedBox(height: 12),
        Text('画面比例', style: TextStyle(color: c.secondary, fontSize: 12.5)),
        const SizedBox(height: 8),
        SizedBox(
          width: double.infinity,
          child: YMSegmentedTabs(
            labels: const ['适应（完整）', '铺满（裁切）'],
            selectedIndex: ctrl.videoFillMode ? 1 : 0,
            onChanged: (i) {
              ctrl.toggleVideoFillMode(i == 1);
              _showOsd(i == 1 ? '画面：铺满' : '画面：适应');
            },
          ),
        ),
        const SizedBox(height: 14),
        Divider(color: c.hairline, height: 1),
        const SizedBox(height: 12),
        StreamBuilder<Tracks>(
          stream: ctrl.videoPlayer.stream.tracks,
          initialData: ctrl.videoPlayer.state.tracks,
          builder: (_, tracksSnap) {
            final tracks = tracksSnap.data ?? ctrl.videoPlayer.state.tracks;
            final audioTracks = tracks.audio
                .where((t) => t.id != 'auto' && t.id != 'no')
                .toList();
            final embeddedSubs = tracks.subtitle
                .where((t) => t.id != 'auto' && t.id != 'no')
                .toList();
            final activeAudioId = ctrl.videoPlayer.state.track.audio.id;
            final activeSubId = ctrl.videoPlayer.state.track.subtitle.id;
            final subOff = ctrl.subtitlesDisabled ||
                (ctrl.selectedExternalSubtitleUrl == null && activeSubId == 'no');
            return Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text('音频轨道', style: TextStyle(color: c.secondary, fontSize: 12.5)),
                const SizedBox(height: 8),
                if (audioTracks.isEmpty)
                  Text('当前片源仅包含默认音轨', style: TextStyle(color: c.tertiary, fontSize: 12))
                else
                  Wrap(
                    spacing: 6,
                    runSpacing: 6,
                    children: audioTracks.map((t) {
                      final on = t.id == activeAudioId;
                      final label = [
                        if ((t.title ?? '').trim().isNotEmpty) t.title!.trim(),
                        if ((t.language ?? '').trim().isNotEmpty) t.language!.trim().toUpperCase(),
                      ].join(' · ');
                      return YMControlSurface(
                        radius: 999,
                        focused: on,
                        padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 5),
                        onTap: () => ctrl.selectAudioTrack(t),
                        child: Text(
                          label.isEmpty ? '音轨 ${t.id}' : label,
                          style: TextStyle(
                            color: on ? c.accent : c.text,
                            fontSize: 12,
                            fontWeight: on ? FontWeight.w700 : FontWeight.w500,
                          ),
                        ),
                      );
                    }).toList(),
                  ),
                const SizedBox(height: 14),
                Divider(color: c.hairline, height: 1),
                const SizedBox(height: 12),
                Text('字幕轨道', style: TextStyle(color: c.secondary, fontSize: 12.5)),
                const SizedBox(height: 8),
                Wrap(
                  spacing: 6,
                  runSpacing: 6,
                  children: [
                    YMControlSurface(
                      radius: 999,
                      focused: subOff,
                      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 5),
                      onTap: () => ctrl.disableSubtitles(),
                      child: Text(
                        '关闭字幕',
                        style: TextStyle(
                          color: subOff ? c.accent : c.secondary,
                          fontSize: 12,
                          fontWeight: subOff ? FontWeight.w700 : FontWeight.w500,
                        ),
                      ),
                    ),
                    ...extSubtitles.map((sub) {
                      final on = !ctrl.subtitlesDisabled && ctrl.selectedExternalSubtitleUrl == sub.url;
                      return YMControlSurface(
                        radius: 999,
                        focused: on,
                        padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 5),
                        onTap: () => ctrl.selectExternalSubtitle(sub),
                        child: Text(
                          sub.displayLabel,
                          style: TextStyle(
                            color: on ? c.accent : c.text,
                            fontSize: 12,
                            fontWeight: on ? FontWeight.w700 : FontWeight.w500,
                          ),
                        ),
                      );
                    }),
                    ...embeddedSubs.map((t) {
                      final on = !ctrl.subtitlesDisabled &&
                          ctrl.selectedExternalSubtitleUrl == null &&
                          t.id == activeSubId;
                      final label = [
                        if ((t.title ?? '').trim().isNotEmpty) t.title!.trim(),
                        if ((t.language ?? '').trim().isNotEmpty) t.language!.trim().toUpperCase(),
                      ].join(' · ');
                      return YMControlSurface(
                        radius: 999,
                        focused: on,
                        padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 5),
                        onTap: () => ctrl.selectEmbeddedSubtitleTrack(t),
                        child: Text(
                          label.isEmpty ? '内嵌字幕 ${t.id}' : label,
                          style: TextStyle(
                            color: on ? c.accent : c.text,
                            fontSize: 12,
                            fontWeight: on ? FontWeight.w700 : FontWeight.w500,
                          ),
                        ),
                      );
                    }),
                  ],
                ),
              ],
            );
          },
        ),
        const SizedBox(height: 14),
        Divider(color: c.hairline, height: 1),
        const SizedBox(height: 12),
        Row(
          children: [
            Text('定时关闭', style: TextStyle(color: c.secondary, fontSize: 12.5)),
            const Spacer(),
            ValueListenableBuilder<String?>(
              valueListenable: ctrl.sleepTimerLabelNotifier,
              builder: (_, label, _) => Text(
                label ?? '未开启',
                style: IdjFonts.monoStyle(
                  color: label != null ? c.accent : c.tertiary,
                  fontSize: 11.5,
                  fontWeight: FontWeight.w700,
                ),
              ),
            ),
          ],
        ),
        const SizedBox(height: 8),
        Wrap(
          spacing: 6,
          runSpacing: 6,
          children: const [
            (0, '关闭'),
            (-1, '本集播完'),
            (15, '15分'),
            (30, '30分'),
            (60, '60分'),
          ].map((opt) {
            final on = ctrl.sleepTimerMode == opt.$1;
            return YMControlSurface(
              radius: 999,
              focused: on,
              padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 5),
              onTap: () => ctrl.setSleepTimer(opt.$1),
              child: Text(
                opt.$2,
                style: TextStyle(
                  color: on ? c.accent : c.text,
                  fontSize: 12,
                  fontWeight: on ? FontWeight.w700 : FontWeight.w500,
                ),
              ),
            );
          }).toList(),
        ),
        const SizedBox(height: 14),
        Divider(color: c.hairline, height: 1),
        const SizedBox(height: 12),
        Row(
          children: [
            Expanded(
              child: YMControlSurface(
                radius: 10,
                focused: ctrl.showTechHud,
                padding: const EdgeInsets.symmetric(vertical: 8),
                onTap: () => ctrl.toggleTechHud(),
                child: Center(
                  child: Text(
                    ctrl.showTechHud ? '隐藏技术信息' : '技术信息 HUD',
                    style: TextStyle(
                      color: ctrl.showTechHud ? c.accent : c.text,
                      fontSize: 12,
                      fontWeight: FontWeight.w600,
                    ),
                  ),
                ),
              ),
            ),
            if (ctrl.activeDetail != null) ...[
              const SizedBox(width: 8),
              Expanded(
                child: YMControlSurface(
                  radius: 10,
                  padding: const EdgeInsets.symmetric(vertical: 8),
                  onTap: () {
                    final title = ctrl.activeDetail!.title;
                    Clipboard.setData(ClipboardData(text: title));
                    _showOsd('已复制片名');
                    ctrl.showToast('已复制片名：$title');
                  },
                  child: Center(
                    child: Text(
                      '复制片名',
                      style: TextStyle(color: c.text, fontSize: 12, fontWeight: FontWeight.w600),
                    ),
                  ),
                ),
              ),
            ],
          ],
        ),
      ],
    );
  }

  Widget _buildDanmakuTab(IdjColors c, AppController ctrl) {
    final dmCount = ctrl.activePlayResult?.danmaku.length ?? 0;
    return ListView(
      children: [
        Row(
          mainAxisAlignment: MainAxisAlignment.spaceBetween,
          children: [
            Text('开启弹幕（防碰撞固定轨道）', style: TextStyle(color: c.text, fontSize: 13.5)),
            YMToggleSwitch(
              value: ctrl.settings.danmakuEnabled,
              onChanged: (v) => ctrl.updateSettings(ctrl.settings.copyWith(danmakuEnabled: v)),
            ),
          ],
        ),
        const SizedBox(height: 8),
        Text(dmCount > 0 ? '当前分集已载入 $dmCount 条弹幕' : '当前分集暂无弹幕数据', style: TextStyle(color: c.tertiary, fontSize: 12)),
        const SizedBox(height: 18),
        Row(
          mainAxisAlignment: MainAxisAlignment.spaceBetween,
          children: [
            Text('弹幕字号', style: TextStyle(color: c.secondary, fontSize: 12.5)),
            Text(
              '${ctrl.settings.danmakuFontSize.round()} px',
              style: IdjFonts.monoStyle(color: c.accent, fontSize: 12, fontWeight: FontWeight.w700),
            ),
          ],
        ),
        Slider(
          value: ctrl.settings.danmakuFontSize.clamp(kDanmakuMinFontSize, kDanmakuMaxFontSize),
          min: kDanmakuMinFontSize,
          max: kDanmakuMaxFontSize,
          divisions: 40,
          activeColor: c.accent,
          onChanged: (v) => ctrl.updateSettings(ctrl.settings.copyWith(danmakuFontSize: v.roundToDouble())),
        ),
        Wrap(
          spacing: 6,
          runSpacing: 6,
          children: kDanmakuFontPresets.map((p) {
            final on = (ctrl.settings.danmakuFontSize - p.size).abs() < 1.5;
            return YMControlSurface(
              radius: 999,
              height: 26,
              focused: on,
              padding: const EdgeInsets.symmetric(horizontal: 10),
              onTap: () => ctrl.updateSettings(ctrl.settings.copyWith(danmakuFontSize: p.size)),
              child: Center(
                child: Text(
                  '${p.label} ${p.size.round()}',
                  style: TextStyle(
                    color: on ? c.accent : c.secondary,
                    fontSize: 11.5,
                    fontWeight: on ? FontWeight.w700 : FontWeight.w500,
                  ),
                ),
              ),
            );
          }).toList(),
        ),
        const SizedBox(height: 14),
        Row(
          mainAxisAlignment: MainAxisAlignment.spaceBetween,
          children: [
            Text('弹幕速度', style: TextStyle(color: c.secondary, fontSize: 12.5)),
            Text(
              danmakuSpeedLabel(ctrl.settings.danmakuSpeed),
              style: IdjFonts.monoStyle(color: c.accent, fontSize: 12, fontWeight: FontWeight.w700),
            ),
          ],
        ),
        Slider(
          value: ctrl.settings.danmakuSpeed.clamp(kDanmakuMinSpeed, kDanmakuMaxSpeed),
          min: kDanmakuMinSpeed,
          max: kDanmakuMaxSpeed,
          divisions: 30,
          activeColor: c.accent,
          onChanged: (v) => ctrl.updateSettings(ctrl.settings.copyWith(danmakuSpeed: (v * 20).round() / 20.0)),
        ),
        Wrap(
          spacing: 6,
          runSpacing: 6,
          children: kDanmakuSpeedPresets.map((p) {
            final on = (ctrl.settings.danmakuSpeed - p.speed).abs() < 0.06;
            return YMControlSurface(
              radius: 999,
              height: 26,
              focused: on,
              padding: const EdgeInsets.symmetric(horizontal: 10),
              onTap: () => ctrl.updateSettings(ctrl.settings.copyWith(danmakuSpeed: p.speed)),
              child: Center(
                child: Text(
                  p.label,
                  style: TextStyle(
                    color: on ? c.accent : c.secondary,
                    fontSize: 11.5,
                    fontWeight: on ? FontWeight.w700 : FontWeight.w500,
                  ),
                ),
              ),
            );
          }).toList(),
        ),
        const SizedBox(height: 14),
        Row(
          mainAxisAlignment: MainAxisAlignment.spaceBetween,
          children: [
            Text('不透明度', style: TextStyle(color: c.secondary, fontSize: 12.5)),
            Text(
              '${(ctrl.settings.danmakuOpacity * 100).round()}%',
              style: IdjFonts.monoStyle(color: c.text, fontSize: 12),
            ),
          ],
        ),
        Slider(
          value: ctrl.settings.danmakuOpacity.clamp(0.25, 1.0),
          min: 0.25,
          max: 1.0,
          activeColor: c.accent,
          onChanged: (v) => ctrl.updateSettings(ctrl.settings.copyWith(danmakuOpacity: v)),
        ),
        const SizedBox(height: 10),
        Row(
          mainAxisAlignment: MainAxisAlignment.spaceBetween,
          children: [
            Text('显示区域（顶部占比）', style: TextStyle(color: c.secondary, fontSize: 12.5)),
            Text(
              ctrl.settings.danmakuTopRatio >= 0.98 ? '全屏' : '${(ctrl.settings.danmakuTopRatio * 100).round()}%',
              style: IdjFonts.monoStyle(color: c.text, fontSize: 12),
            ),
          ],
        ),
        Slider(
          value: ctrl.settings.danmakuTopRatio.clamp(0.15, 1.0),
          min: 0.15,
          max: 1.0,
          divisions: 17,
          activeColor: c.accent,
          onChanged: (v) => ctrl.updateSettings(ctrl.settings.copyWith(danmakuTopRatio: v)),
        ),
        const SizedBox(height: 10),
        Row(
          mainAxisAlignment: MainAxisAlignment.spaceBetween,
          children: [
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text('避让底部字幕区', style: TextStyle(color: c.text, fontSize: 13)),
                  Text('全屏弹幕时预留底部 18% 字幕安全区', style: TextStyle(color: c.tertiary, fontSize: 11)),
                ],
              ),
            ),
            YMToggleSwitch(
              value: ctrl.settings.danmakuAvoidSubtitles,
              onChanged: (v) => ctrl.updateSettings(ctrl.settings.copyWith(danmakuAvoidSubtitles: v)),
            ),
          ],
        ),
      ],
    );
  }

  Widget _buildSkipIntroOverlay(IdjColors c, AppController ctrl, {required bool compact}) {
    final mediaKey = _currentMediaKey(ctrl);
    if (_dismissedIntroSkipKey == mediaKey) return const SizedBox.shrink();
    final explicitEnd = ctrl.activePlayResult?.skipIntroEnd;
    final isShort = ctrl.verticalDramaMode ||
        ctrl.plugins.any((p) => p.id == ctrl.activeDetail?.pluginId && p.type == 'shortdrama');
    return ValueListenableBuilder<Duration>(
      valueListenable: ctrl.videoPositionNotifier,
      builder: (_, pos, _) {
        final posSec = pos.inMilliseconds / 1000.0;
        final rawDur = ctrl.videoPlayer.state.duration;
        final durSec = (rawDur > Duration.zero ? rawDur : _lastPositiveDuration).inMilliseconds / 1000.0;
        final double effectiveEnd;
        if (explicitEnd != null && explicitEnd > 1.0) {
          effectiveEnd = explicitEnd;
        } else if (isShort && durSec > 45.0) {
          effectiveEnd = 15.0;
        } else {
          return const SizedBox.shrink();
        }
        if (posSec < 0.3 || posSec >= effectiveEnd - 0.5) {
          return const SizedBox.shrink();
        }
        return Container(
          padding: EdgeInsets.symmetric(horizontal: compact ? 10 : 12, vertical: compact ? 5 : 6),
          decoration: BoxDecoration(
            color: Colors.black.withValues(alpha: 0.72),
            borderRadius: BorderRadius.circular(999),
            border: Border.all(color: c.accent.withValues(alpha: 0.55)),
          ),
          child: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              MouseRegion(
                cursor: SystemMouseCursors.click,
                child: GestureDetector(
                  onTap: () {
                    final target = Duration(milliseconds: (effectiveEnd * 1000).round());
                    _beginSeekHold(ctrl, target);
                    unawaited(ctrl.seekVideo(target));
                    _rebuild(() => _dismissedIntroSkipKey = mediaKey);
                    _showOsd('已跳过片头');
                  },
                  child: Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Icon(Icons.skip_next_rounded, color: c.accent, size: compact ? 15 : 17),
                      const SizedBox(width: 4),
                      Text(
                        '跳过片头',
                        style: TextStyle(
                          color: Colors.white,
                          fontSize: compact ? 11.5 : 12.5,
                          fontWeight: FontWeight.w700,
                        ),
                      ),
                    ],
                  ),
                ),
              ),
              const SizedBox(width: 6),
              MouseRegion(
                cursor: SystemMouseCursors.click,
                child: GestureDetector(
                  onTap: () => _rebuild(() => _dismissedIntroSkipKey = mediaKey),
                  child: Icon(Icons.close_rounded, color: Colors.white54, size: compact ? 13 : 14),
                ),
              ),
            ],
          ),
        );
      },
    );
  }

  Widget _buildShortcutFooter(IdjColors c) {
    Widget cap(String k, String label) => Row(
      mainAxisSize: MainAxisSize.min,
      children: [
        Container(
          padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
          decoration: BoxDecoration(
            color: Colors.white.withValues(alpha: 0.08),
            borderRadius: BorderRadius.circular(5),
            border: Border.all(color: Colors.white.withValues(alpha: 0.16)),
          ),
          child: Text(
            k,
            style: TextStyle(
              color: c.text,
              fontSize: 11,
              fontFamily: IdjFonts.mono,
              fontFamilyFallback: IdjFonts.monoFallback,
            ),
          ),
        ),
        const SizedBox(width: 5),
        Text(label, style: TextStyle(color: c.secondary, fontSize: 12)),
      ],
    );
    return Row(
      children: [
        cap('Space', '播放'),
        const SizedBox(width: 14),
        cap('← / →', '快进 5s'),
        const SizedBox(width: 14),
        cap('↑ / ↓', '上下集'),
        const SizedBox(width: 14),
        cap('长按画面', '2.0×'),
        const SizedBox(width: 14),
        cap('D', '弹幕'),
        const SizedBox(width: 14),
        cap('M / ±', '音量'),
        const SizedBox(width: 14),
        cap('P', '9:16 小窗'),
        const SizedBox(width: 14),
        cap('W', '桌面全屏'),
        const SizedBox(width: 14),
        cap('F / F11', '全屏'),
        const Spacer(),
        Text('双击画面切换全屏 · 9:16 竖屏支持滚轮切集', style: TextStyle(color: c.tertiary, fontSize: 12)),
      ],
    );
  }

  String _fmtRate(double r) => '${r.toStringAsFixed(2).replaceAll(RegExp(r'\.?0+$'), '')}×';

  String _fmtDur(Duration d) {
    final m = d.inMinutes.remainder(60).toString().padLeft(2, '0');
    final s = d.inSeconds.remainder(60).toString().padLeft(2, '0');
    return d.inHours > 0 ? '${d.inHours}:$m:$s' : '$m:$s';
  }
}

// ==================== Mobile-Parity On-Media Glass Controls ====================

class _CircleGlassIcon extends StatelessWidget {
  final IconData icon;
  final double size;
  final double iconSize;
  final bool accent;
  final bool dimmed;
  final String? tooltip;
  final VoidCallback? onTap;

  const _CircleGlassIcon({
    required this.icon,
    this.size = 34,
    this.iconSize = 18,
    this.accent = false,
    this.dimmed = false,
    this.tooltip,
    this.onTap,
  });

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    Widget w = MouseRegion(
      cursor: onTap != null ? SystemMouseCursors.click : SystemMouseCursors.basic,
      child: GestureDetector(
        onTap: onTap,
        child: Opacity(
          opacity: dimmed ? 0.35 : 1.0,
          child: Container(
            width: size,
            height: size,
            decoration: BoxDecoration(
              color: accent ? c.accent.withValues(alpha: 0.20) : Colors.black.withValues(alpha: 0.44),
              shape: BoxShape.circle,
              border: Border.all(
                color: accent ? c.accent.withValues(alpha: 0.6) : Colors.white.withValues(alpha: 0.18),
                width: 0.8,
              ),
            ),
            child: Icon(icon, color: accent ? c.accent : Colors.white, size: iconSize),
          ),
        ),
      ),
    );
    if (tooltip != null) w = Tooltip(message: tooltip!, child: w);
    return w;
  }
}

class _MiniClusterIcon extends StatelessWidget {
  final IconData icon;
  final Color color;
  final String tooltip;
  final VoidCallback onTap;

  const _MiniClusterIcon({required this.icon, required this.color, required this.tooltip, required this.onTap});

  @override
  Widget build(BuildContext context) {
    return Tooltip(
      message: tooltip,
      child: MouseRegion(
        cursor: SystemMouseCursors.click,
        child: GestureDetector(
          onTap: onTap,
          child: SizedBox(width: 30, height: 28, child: Icon(icon, color: color, size: 15)),
        ),
      ),
    );
  }
}

class _DockPill extends StatelessWidget {
  final IconData? icon;
  final String label;
  final bool active;
  final VoidCallback onTap;

  const _DockPill({this.icon, required this.label, required this.active, required this.onTap});

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    return MouseRegion(
      cursor: SystemMouseCursors.click,
      child: GestureDetector(
        onTap: onTap,
        child: Container(
          height: 34,
          padding: const EdgeInsets.symmetric(horizontal: 11),
          decoration: BoxDecoration(
            color: active ? c.accent.withValues(alpha: 0.20) : Colors.black.withValues(alpha: 0.44),
            borderRadius: BorderRadius.circular(999),
            border: Border.all(
              color: active ? c.accent.withValues(alpha: 0.55) : Colors.white.withValues(alpha: 0.18),
              width: 0.8,
            ),
          ),
          child: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              if (icon != null) ...[
                Icon(icon, color: active ? c.accent : Colors.white, size: 14),
                const SizedBox(width: 5),
              ],
              Flexible(
                child: Text(
                  label,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(
                    color: active ? c.accent : Colors.white,
                    fontSize: 12.2,
                    fontWeight: FontWeight.w700,
                    fontFamily: icon == null ? IdjFonts.mono : null,
                    fontFamilyFallback: icon == null ? IdjFonts.monoFallback : null,
                  ),
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}

// ==================== Live mpv Tech Info HUD ====================

class _TechInfoHudOverlay extends StatefulWidget {
  final AppController ctrl;
  const _TechInfoHudOverlay({required this.ctrl});

  @override
  State<_TechInfoHudOverlay> createState() => _TechInfoHudOverlayState();
}

class _TechInfoHudOverlayState extends State<_TechInfoHudOverlay> {
  Map<String, String> _props = const {};
  Timer? _timer;

  @override
  void initState() {
    super.initState();
    _refresh();
    _timer = Timer.periodic(const Duration(seconds: 1), (_) => _refresh());
  }

  @override
  void dispose() {
    _timer?.cancel();
    super.dispose();
  }

  Future<void> _refresh() async {
    final next = await widget.ctrl.readMpvTechInfo();
    if (mounted) setState(() => _props = next);
  }

  String _fmtBitrate(String? raw) {
    final bps = double.tryParse(raw ?? '');
    if (bps == null || bps <= 0) return '—';
    if (bps >= 1000000) return '${(bps / 1000000).toStringAsFixed(2)} Mbps';
    return '${(bps / 1000).round()} kbps';
  }

  String _fmtFps(String? raw) {
    final fps = double.tryParse(raw ?? '');
    if (fps == null || fps <= 0) return '—';
    return '${fps.toStringAsFixed(2)} fps';
  }

  String _fmtCache(String? raw) {
    final sec = double.tryParse(raw ?? '');
    if (sec == null || sec < 0) return '—';
    return '${sec.toStringAsFixed(1)} s';
  }

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    final w = _props['width'] ?? '';
    final h = _props['height'] ?? '';
    final res = (w.isNotEmpty && h.isNotEmpty) ? '$w×$h' : '—';
    final codec = _props['video-codec'] ?? '—';
    final hwdec = _props['hwdec-current'] ?? 'no';
    final audio = _props['audio-codec-name'] ?? '—';
    final rows = <(String, String)>[
      ('视频编码', codec),
      ('分辨率', res),
      ('估算帧率', _fmtFps(_props['estimated-vf-fps'])),
      ('硬件解码', hwdec == 'no' || hwdec.isEmpty ? '软件解码' : hwdec),
      ('视频码率', _fmtBitrate(_props['video-bitrate'])),
      ('缓存时长', _fmtCache(_props['demuxer-cache-duration'])),
      ('音频编码', audio),
    ];

    return Container(
      width: 248,
      padding: const EdgeInsets.fromLTRB(12, 10, 10, 10),
      decoration: BoxDecoration(
        color: Colors.black.withValues(alpha: 0.74),
        borderRadius: BorderRadius.circular(14),
        border: Border.all(color: Colors.white.withValues(alpha: 0.16)),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        mainAxisSize: MainAxisSize.min,
        children: [
          Row(
            children: [
              Icon(Icons.analytics_outlined, color: c.accent, size: 14),
              const SizedBox(width: 6),
              Text(
                '技术信息 · libmpv',
                style: TextStyle(color: c.accent, fontSize: 11.5, fontWeight: FontWeight.w800),
              ),
              const Spacer(),
              MouseRegion(
                cursor: SystemMouseCursors.click,
                child: GestureDetector(
                  onTap: () => widget.ctrl.toggleTechHud(false),
                  child: const Icon(Icons.close_rounded, color: Colors.white60, size: 15),
                ),
              ),
            ],
          ),
          const SizedBox(height: 8),
          for (final r in rows)
            Padding(
              padding: const EdgeInsets.only(bottom: 3),
              child: Row(
                children: [
                  SizedBox(
                    width: 64,
                    child: Text(r.$1, style: const TextStyle(color: Colors.white60, fontSize: 11)),
                  ),
                  Expanded(
                    child: Text(
                      r.$2,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: IdjFonts.monoStyle(color: Colors.white, fontSize: 11.2, fontWeight: FontWeight.w600),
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

// ==================== 3-Tier Finale Auto-Continue Countdown Overlay ====================

class _NextDramaCountdownCard extends StatefulWidget {
  final NextDramaRecommendation recommendation;
  final VoidCallback onPlayNow;
  final VoidCallback onCancel;
  final bool compact;

  const _NextDramaCountdownCard({
    super.key,
    required this.recommendation,
    required this.onPlayNow,
    required this.onCancel,
    this.compact = false,
  });

  @override
  State<_NextDramaCountdownCard> createState() => _NextDramaCountdownCardState();
}

class _NextDramaCountdownCardState extends State<_NextDramaCountdownCard> {
  static const double _totalSec = 5.0;
  double _remaining = _totalSec;
  Timer? _timer;
  bool _fired = false;

  @override
  void initState() {
    super.initState();
    _timer = Timer.periodic(const Duration(milliseconds: 100), (_) {
      if (!mounted || _fired) return;
      final next = (_remaining - 0.1).clamp(0.0, _totalSec);
      if (next <= 0.01) {
        _fired = true;
        _timer?.cancel();
        widget.onPlayNow();
      } else {
        setState(() => _remaining = next);
      }
    });
  }

  @override
  void dispose() {
    _timer?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    final item = widget.recommendation.item;
    final secs = _remaining.ceil().clamp(1, 5);
    final progress = (1.0 - _remaining / _totalSec).clamp(0.0, 1.0);
    final dpr = MediaQuery.devicePixelRatioOf(context);

    return Container(
      width: widget.compact ? 290 : 340,
      padding: EdgeInsets.all(widget.compact ? 12 : 14),
      decoration: BoxDecoration(
        color: const Color(0xEC111216),
        borderRadius: BorderRadius.circular(18),
        border: Border.all(color: c.accent.withValues(alpha: 0.45)),
        boxShadow: [
          BoxShadow(color: Colors.black.withValues(alpha: 0.5), blurRadius: 20, offset: const Offset(0, 8)),
        ],
      ),
      child: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Container(
                padding: const EdgeInsets.symmetric(horizontal: 7, vertical: 2),
                decoration: BoxDecoration(
                  color: c.accentSoft,
                  borderRadius: BorderRadius.circular(999),
                ),
                child: Text(
                  widget.recommendation.badge,
                  style: TextStyle(color: c.accent, fontSize: 10.5, fontWeight: FontWeight.w800),
                ),
              ),
              const SizedBox(width: 8),
              Expanded(
                child: Text(
                  '${widget.recommendation.headline} · ${secs}s',
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: const TextStyle(color: Colors.white70, fontSize: 12, fontWeight: FontWeight.w600),
                ),
              ),
            ],
          ),
          const SizedBox(height: 10),
          Row(
            children: [
              ClipRRect(
                borderRadius: BorderRadius.circular(9),
                child: item.cover.isNotEmpty
                    ? Image.network(
                        item.cover,
                        width: 54,
                        height: 72,
                        cacheWidth: (54 * dpr).round(),
                        fit: BoxFit.cover,
                        errorBuilder: (_, _, _) => Container(width: 54, height: 72, color: Colors.white10),
                      )
                    : Container(
                        width: 54,
                        height: 72,
                        color: Colors.white10,
                        alignment: Alignment.center,
                        child: const Icon(Icons.movie_outlined, color: Colors.white38, size: 22),
                      ),
              ),
              const SizedBox(width: 12),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      item.title,
                      maxLines: 2,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(color: Colors.white, fontSize: 14, fontWeight: FontWeight.w800),
                    ),
                    if (item.displayMeta.isNotEmpty) ...[
                      const SizedBox(height: 4),
                      Text(
                        item.displayMeta,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: const TextStyle(color: Colors.white60, fontSize: 11.5),
                      ),
                    ],
                  ],
                ),
              ),
            ],
          ),
          const SizedBox(height: 12),
          ClipRRect(
            borderRadius: BorderRadius.circular(999),
            child: LinearProgressIndicator(
              value: progress,
              minHeight: 3,
              backgroundColor: Colors.white12,
              valueColor: AlwaysStoppedAnimation<Color>(c.accent),
            ),
          ),
          const SizedBox(height: 10),
          Row(
            children: [
              Expanded(
                child: MouseRegion(
                  cursor: SystemMouseCursors.click,
                  child: GestureDetector(
                    onTap: () {
                      _fired = true;
                      _timer?.cancel();
                      widget.onPlayNow();
                    },
                    child: Container(
                      height: 34,
                      decoration: BoxDecoration(
                        color: c.accent,
                        borderRadius: BorderRadius.circular(999),
                      ),
                      alignment: Alignment.center,
                      child: Row(
                        mainAxisAlignment: MainAxisAlignment.center,
                        children: [
                          Icon(Icons.play_arrow_rounded, color: c.onAccent, size: 17),
                          const SizedBox(width: 4),
                          Text(
                            '立即播放 (${secs}s)',
                            style: TextStyle(color: c.onAccent, fontSize: 12.5, fontWeight: FontWeight.w800),
                          ),
                        ],
                      ),
                    ),
                  ),
                ),
              ),
              const SizedBox(width: 8),
              MouseRegion(
                cursor: SystemMouseCursors.click,
                child: GestureDetector(
                  onTap: () {
                    _fired = true;
                    _timer?.cancel();
                    widget.onCancel();
                  },
                  child: Container(
                    height: 34,
                    padding: const EdgeInsets.symmetric(horizontal: 14),
                    decoration: BoxDecoration(
                      color: Colors.white.withValues(alpha: 0.10),
                      borderRadius: BorderRadius.circular(999),
                    ),
                    alignment: Alignment.center,
                    child: const Text(
                      '取消',
                      style: TextStyle(color: Colors.white70, fontSize: 12.5, fontWeight: FontWeight.w600),
                    ),
                  ),
                ),
              ),
            ],
          ),
        ],
      ),
    );
  }
}
