part of '../app_controller.dart';

extension AppControllerComicMusicExt on AppController {
  // ==================== Comic ====================

  Future<void> openComic(MediaItem item, {bool forceRefresh = false}) async {
    if (core == null) return;
    if (activeTab != NavTab.comic) _returnTab = activeTab;
    inspectingDetail = null;
    comicImmersive = false;
    activeTab = NavTab.comic;
    // Reuse already-loaded comic instantly when clicking back into the same book
    if (!forceRefresh &&
        activeComic != null &&
        activeComic!.id == item.id &&
        activeComic!.pluginId == item.pluginId &&
        comicImages.isNotEmpty) {
      notifyListeners();
      return;
    }
    final gen = ++_comicGen;
    final incomingSid = '${item.pluginId}:${item.id}';
    if (activeComic?.sid != incomingSid) {
      _prefetchedComicImageUrls.clear();
    }
    activeComic = MediaDetail(
      id: item.id,
      pluginId: item.pluginId,
      title: item.title,
      cover: item.cover,
      desc: '',
      tags: item.tags,
      actors: item.actors,
      lines: const [],
      chapters: const [],
    );
    activeComicChapterIndex = 0;
    comicImages = [];
    comicError = null;
    loadingComic = true;
    notifyListeners();
    try {
      final detailJson = await core!.invoke('plugin.detail', {
        'pluginId': item.pluginId,
        'id': item.id,
      }) as Map<String, dynamic>;
      if (gen != _comicGen) return;
      final loaded = MediaDetail.fromJson(detailJson);
      activeComic = loaded.title.isEmpty
          ? MediaDetail(
              id: loaded.id,
              pluginId: loaded.pluginId,
              title: item.title,
              cover: loaded.cover.isNotEmpty ? loaded.cover : item.cover,
              desc: loaded.desc,
              author: loaded.author,
              tags: loaded.tags.isNotEmpty ? loaded.tags : item.tags,
              actors: loaded.actors,
              lines: loaded.lines,
              chapters: loaded.chapters,
            )
          : loaded;
      activeComicChapterIndex = 0;
      if (activeComic!.chapters.isNotEmpty) {
        await loadComicChapter(0, forceRefresh: forceRefresh, generation: gen);
      } else {
        comicError = '该漫画暂无可读章节';
      }
    } catch (e) {
      if (gen != _comicGen) return;
      comicError = '打开漫画失败：$e';
      showToast(comicError!);
    } finally {
      if (gen == _comicGen) {
        loadingComic = false;
        notifyListeners();
      }
    }
  }

  bool isComicChapterCached(int idx) {
    final comic = activeComic;
    if (comic == null || idx < 0 || idx >= comic.chapters.length) return false;
    return _comicChapterCache.containsKey(
      '${comic.sid}:${comic.chapters[idx].id}',
    );
  }

  void prefetchComicImages(List<String> urls) {
    if (core == null || urls.isEmpty) return;
    final fresh = <String>[];
    for (final raw in urls) {
      final u = raw.trim();
      if (u.isEmpty || _prefetchedComicImageUrls.contains(u)) continue;
      if (_prefetchedComicImageUrls.length > 512) {
        _prefetchedComicImageUrls.clear();
      }
      _prefetchedComicImageUrls.add(u);
      fresh.add(u);
    }
    if (fresh.isEmpty) return;
    unawaited(
      core!
          .invoke('proxy.prefetch_images', {'urls': fresh})
          .catchError((_) => null),
    );
  }

  Future<void> prefetchNextComicChapter({int lookaheadPages = 6}) async {
    final comic = activeComic;
    if (core == null || comic == null) return;
    final nextIdx = activeComicChapterIndex + 1;
    if (nextIdx >= comic.chapters.length) return;
    final nextChapterId = comic.chapters[nextIdx].id;
    final cacheKey = '${comic.sid}:$nextChapterId';
    final cached = _comicChapterCache[cacheKey];
    if (cached != null) {
      if (cached.isNotEmpty) {
        prefetchComicImages(
          cached.take(lookaheadPages).map((e) => e.displayUrl).toList(),
        );
      }
      return;
    }
    if (!_prefetchingComicChapters.add(cacheKey)) return;
    try {
      final res = await core!.invoke('plugin.pages', {
        'pluginId': comic.pluginId,
        'id': comic.id,
        'mangaId': comic.id,
        'chapterId': nextChapterId,
      }) as Map<String, dynamic>;
      final imgs = ((res['images'] as List?) ?? const [])
          .map(
            (e) => ComicImageItem.fromJson(Map<String, dynamic>.from(e as Map)),
          )
          .toList();
      if (imgs.isNotEmpty) {
        if (_comicChapterCache.length > 24) {
          _comicChapterCache.remove(_comicChapterCache.keys.first);
        }
        _comicChapterCache[cacheKey] = imgs;
        prefetchComicImages(
          imgs.take(lookaheadPages).map((e) => e.displayUrl).toList(),
        );
      }
    } catch (_) {
      // Silent background prefetch failure — foreground load will retry normally.
    } finally {
      _prefetchingComicChapters.remove(cacheKey);
    }
  }

  Future<void> loadComicChapter(
    int idx, {
    bool forceRefresh = false,
    int? generation,
  }) async {
    if (core == null || activeComic == null) return;
    if (idx < 0 || idx >= activeComic!.chapters.length) return;
    final gen = generation ?? ++_comicGen;
    activeComicChapterIndex = idx;
    final chapterId = activeComic!.chapters[idx].id;
    final cacheKey = '${activeComic!.sid}:$chapterId';
    if (!forceRefresh && _comicChapterCache.containsKey(cacheKey)) {
      comicImages = _comicChapterCache[cacheKey]!;
      comicError = null;
      loadingComic = false;
      notifyListeners();
      if (comicImages.isNotEmpty) {
        prefetchComicImages(
          comicImages.take(8).map((e) => e.displayUrl).toList(),
        );
        if (comicImages.length <= 6) {
          unawaited(prefetchNextComicChapter());
        }
      }
      return;
    }
    comicImages = [];
    comicError = null;
    loadingComic = true;
    notifyListeners();
    try {
      final res = await core!.invoke('plugin.pages', {
        'pluginId': activeComic!.pluginId,
        'id': activeComic!.id,
        'mangaId': activeComic!.id,
        'chapterId': chapterId,
      }) as Map<String, dynamic>;
      if (gen != _comicGen) return;
      final imgs = ((res['images'] as List?) ?? const [])
          .map(
            (e) => ComicImageItem.fromJson(Map<String, dynamic>.from(e as Map)),
          )
          .toList();
      comicImages = imgs;
      if (imgs.isNotEmpty) {
        if (_comicChapterCache.length > 24) {
          _comicChapterCache.remove(_comicChapterCache.keys.first);
        }
        _comicChapterCache[cacheKey] = imgs;
        prefetchComicImages(imgs.take(8).map((e) => e.displayUrl).toList());
        if (imgs.length <= 6) {
          unawaited(prefetchNextComicChapter());
        }
      } else {
        comicError = '当前章节未返回图片';
      }
    } catch (e) {
      if (gen != _comicGen) return;
      comicError = '加载章节失败：$e';
      showToast(comicError!);
    } finally {
      if (gen == _comicGen) {
        loadingComic = false;
        notifyListeners();
      }
    }
  }

  // ==================== Unified Yimeng Music Hub ====================

  Future<void> ensureMusicHubLoaded({bool force = false}) async {
    if (core == null) return;
    if (loadingMusicHub) return;
    if (musicHubLoaded && !force) return;
    await refreshLocalMusicPlaylists();
    if (unifiedMusicSources.where((s) => s.enabled).isEmpty) return;

    loadingMusicHub = true;
    notifyListeners();
    try {
      final results = await Future.wait([
        core!.invoke('music.charts').catchError((_) => {'charts': []}),
        core!.invoke('music.playlists').catchError((_) => {'playlists': []}),
        core!.invoke('music.daily').catchError((_) => {'tracks': []}),
        core!.invoke('music.fm').catchError((_) => {'tracks': []}),
        core!
            .invoke('music.account_playlists')
            .catchError((_) => {'playlists': []}),
      ]);
      final chartsMap = results[0] as Map<String, dynamic>;
      final plMap = results[1] as Map<String, dynamic>;
      final dailyMap = results[2] as Map<String, dynamic>;
      final fmMap = results[3] as Map<String, dynamic>;
      final cloudMap = results[4] as Map<String, dynamic>;

      musicCharts = ((chartsMap['charts'] as List?) ?? const [])
          .map((e) => MusicChart.fromJson(Map<String, dynamic>.from(e as Map)))
          .toList();
      musicPlaylists = ((plMap['playlists'] as List?) ?? const [])
          .map(
            (e) => MusicPlaylist.fromJson(Map<String, dynamic>.from(e as Map)),
          )
          .toList();
      musicDailyTracks = ((dailyMap['tracks'] as List?) ?? const [])
          .map((e) => MusicTrack.fromJson(Map<String, dynamic>.from(e as Map)))
          .toList();
      musicFmTracks = ((fmMap['tracks'] as List?) ?? const [])
          .map((e) => MusicTrack.fromJson(Map<String, dynamic>.from(e as Map)))
          .toList();
      musicFmLabel = (fmMap['sourceLabel'] ?? '私人 FM').toString();
      musicCloudPlaylists = ((cloudMap['playlists'] as List?) ?? const [])
          .map(
            (e) => MusicPlaylist.fromJson(Map<String, dynamic>.from(e as Map)),
          )
          .toList();
      musicHubLoaded = true;
    } catch (e) {
      showToast('加载音乐广场失败：$e');
    } finally {
      loadingMusicHub = false;
      notifyListeners();
    }
  }

  Future<List<MusicTrack>> fetchPlaylistTracks(MusicPlaylist pl) async {
    if (pl.tracks.isNotEmpty) return pl.tracks;
    if (core == null) return const [];
    try {
      final res = await core!.invoke('music.playlist_detail', {
        'pluginId': pl.pluginId,
        'id': pl.id,
      }) as Map<String, dynamic>;
      return ((res['tracks'] as List?) ?? const [])
          .map((e) => MusicTrack.fromJson(Map<String, dynamic>.from(e as Map)))
          .toList();
    } catch (e) {
      showToast('读取歌单失败：$e');
      return const [];
    }
  }

  void clearMusicSearch() {
    _musicSearchGen++;
    musicSearchQuery = '';
    musicSearchPluginId = '';
    musicSearchPage = 1;
    musicSearchHasMore = false;
    loadingMoreMusicSearch = false;
    hasCompletedMusicSearch = false;
    musicSearchQueriedSources = 0;
    searchingMusic = false;
    musicResults = [];
    musicSearchPlaylists = [];
    notifyListeners();
  }

  Future<void> searchMusic(String query, {String pluginId = ''}) async {
    final q = query.trim();
    if (q.isEmpty) {
      clearMusicSearch();
      return;
    }
    if (core == null) return;
    final gen = ++_musicSearchGen;
    musicSearchQuery = q;
    musicSearchPluginId = pluginId;
    musicSearchPage = 1;
    musicSearchHasMore = false;
    loadingMoreMusicSearch = false;
    hasCompletedMusicSearch = false;
    musicSearchQueriedSources = 0;
    musicResults = [];
    searchingMusic = true;
    notifyListeners();
    unawaited(searchMusicPlaylists(q, pluginId: pluginId, limit: 24));
    try {
      final res = await core!.invoke('music.search', {
        'query': q,
        'page': 1,
        'limit': 50,
        if (pluginId.isNotEmpty) 'pluginId': pluginId,
      }) as Map<String, dynamic>;
      if (gen != _musicSearchGen) return;
      final seen = <String>{};
      final rawList = (res['tracks'] as List?) ?? (res['items'] as List?) ?? const [];
      musicResults = rawList
          .whereType<Map>()
          .map((e) => MusicTrack.fromJson(Map<String, dynamic>.from(e)))
          .where((t) => seen.add(t.uid))
          .toList();
      musicSearchHasMore = (res['hasMore'] as bool?) ?? false;
      musicSearchQueriedSources = (res['queriedSources'] as num?)?.toInt() ?? 0;
      hasCompletedMusicSearch = true;
    } catch (e) {
      if (gen != _musicSearchGen) return;
      hasCompletedMusicSearch = true;
      showToast('搜歌失败：$e');
    } finally {
      if (gen == _musicSearchGen) {
        searchingMusic = false;
        notifyListeners();
      }
    }
  }

  Future<void> loadMoreMusicSearch() async {
    final q = musicSearchQuery.trim();
    if (core == null ||
        q.isEmpty ||
        searchingMusic ||
        loadingMoreMusicSearch ||
        !musicSearchHasMore) {
      return;
    }
    final gen = _musicSearchGen;
    final nextPage = musicSearchPage + 1;
    loadingMoreMusicSearch = true;
    notifyListeners();
    try {
      final res = await core!.invoke('music.search', {
        'query': q,
        'page': nextPage,
        'limit': 50,
        if (musicSearchPluginId.isNotEmpty) 'pluginId': musicSearchPluginId,
      }) as Map<String, dynamic>;
      if (gen != _musicSearchGen) return;
      final seen = musicResults.map((t) => t.uid).toSet();
      final rawList = (res['tracks'] as List?) ?? (res['items'] as List?) ?? const [];
      final incoming = rawList
          .whereType<Map>()
          .map((e) => MusicTrack.fromJson(Map<String, dynamic>.from(e)))
          .where((t) => seen.add(t.uid))
          .toList();
      if (incoming.isNotEmpty) {
        musicResults = [...musicResults, ...incoming];
        musicSearchPage = nextPage;
        musicSearchHasMore = (res['hasMore'] as bool?) ?? false;
      } else {
        musicSearchHasMore = false;
      }
    } catch (e) {
      if (gen == _musicSearchGen) {
        showToast('加载更多歌曲失败：$e');
      }
    } finally {
      if (gen == _musicSearchGen) {
        loadingMoreMusicSearch = false;
        notifyListeners();
      }
    }
  }

  Future<void> searchMusicPlaylists(
    String query, {
    String pluginId = '',
    int limit = 18,
  }) async {
    final q = query.trim();
    final gen = ++_musicPlaylistSearchGen;
    if (q.isEmpty) {
      musicPlaylistSearchQuery = '';
      musicSearchPlaylists = [];
      musicPlaylistSearchOnlineSources = 0;
      searchingMusicPlaylists = false;
      notifyListeners();
      return;
    }
    if (core == null) return;
    musicPlaylistSearchQuery = q;
    searchingMusicPlaylists = true;
    notifyListeners();
    try {
      final res = await core!.invoke('music.search_playlists', {
        'query': q,
        if (pluginId.isNotEmpty) 'pluginId': pluginId,
        'limit': limit,
      }) as Map<String, dynamic>;
      if (gen != _musicPlaylistSearchGen) return;
      musicSearchPlaylists = ((res['playlists'] as List?) ?? const [])
          .map((e) => MusicPlaylist.fromJson(Map<String, dynamic>.from(e as Map)))
          .toList();
      musicPlaylistSearchOnlineSources =
          (res['onlineSources'] as num?)?.toInt() ?? 0;
    } catch (_) {
      if (gen != _musicPlaylistSearchGen) return;
      musicSearchPlaylists = [];
    } finally {
      if (gen == _musicPlaylistSearchGen) {
        searchingMusicPlaylists = false;
        notifyListeners();
      }
    }
  }

  Future<void> playMusicTrack(
    MusicTrack track, {
    List<MusicTrack>? queue,
  }) async {
    if (core == null) return;
    final gen = ++_musicPlayGen;
    if (queue != null && queue.isNotEmpty) {
      musicQueue = List<MusicTrack>.from(queue);
      musicQueueIndex = musicQueue.indexWhere((t) => t.uid == track.uid);
      if (musicQueueIndex < 0) {
        musicQueue.insert(0, track);
        musicQueueIndex = 0;
      }
    } else if (musicQueue.isEmpty) {
      musicQueue = [track];
      musicQueueIndex = 0;
    } else {
      final idx = musicQueue.indexWhere((t) => t.uid == track.uid);
      if (idx >= 0) {
        musicQueueIndex = idx;
      } else {
        musicQueue.insert(0, track);
        musicQueueIndex = 0;
      }
    }
    currentTrack = track;
    currentLyricsLrc = '';
    currentLyricsTrans = '';
    currentLyricsSource = '';
    currentAudioQuality = '';
    currentAudioSource = track.platform;
    notifyListeners();

    // Lyrics fetch runs alongside stream resolution instead of after it.
    core!
        .invoke('music.lyrics', {
          'pluginId': track.pluginId,
          'id': track.id,
          'title': track.title,
          'artist': track.artist,
          'extraHash': track.extraHash ?? '',
        })
        .then((v) {
          if (v is Map && gen == _musicPlayGen && currentTrack?.uid == track.uid) {
            currentLyricsLrc = (v['lrc'] ?? '').toString();
            currentLyricsTrans = (v['trans'] ?? '').toString();
            currentLyricsSource = (v['source'] ?? '').toString();
            _desktopLyricsLine = '';
            syncDesktopLyrics();
            notifyListeners();
          }
        })
        .catchError((_) {});

    try {
      final res = await core!.invoke('music.resolve', {
        'pluginId': track.pluginId,
        'track': track.toJson(),
        'quality': settings.musicPreferredQuality,
      }) as Map<String, dynamic>;
      if (gen != _musicPlayGen) return; // a newer tap superseded this one
      var url = (res['proxiedUrl'] ?? res['url'] ?? '').toString();
      if (url.isEmpty) throw const RpcException('E_PLAY', '未能解析歌曲直链');
      currentAudioQuality = (res['quality'] ?? '').toString();
      currentAudioEntitlement = (res['entitlement'] ?? '').toString();
      currentAudioSource = (res['actualSource'] ?? track.platform).toString();
      if (currentAudioEntitlement == 'preview') {
        // Recommendation tracks often resolve to a marked 30s trial.
        // Find a complete line BEFORE opening the player instead of
        // playing the trial and waiting for the duration event (which
        // never fired when the track metadata lacked a duration).
        showToast('当前音源仅返回试听片段，正在自动切换完整版…');
        try {
          final result = await fetchMusicAlternatives(track)
              .timeout(const Duration(seconds: 15));
          if (gen != _musicPlayGen) return;
          for (final alt in result.alts) {
            final altUrl = (alt['proxiedUrl'] ?? alt['url'] ?? '').toString();
            if (altUrl.isNotEmpty &&
                altUrl != url &&
                (alt['entitlement'] ?? '').toString() != 'preview') {
              url = altUrl;
              currentAudioQuality = (alt['quality'] ?? '').toString();
              currentAudioEntitlement =
                  (alt['entitlement'] ?? '').toString();
              currentAudioSource =
                  (alt['sourceLabel'] ?? currentAudioSource).toString();
              showToast('已自动切换完整版（$currentAudioSource）');
              break;
            }
          }
          if (currentAudioEntitlement == 'preview') {
            showToast('全部音源暂时只有试听片段，可点「换源」或登录账号听完整版');
          }
        } catch (_) {
          if (gen != _musicPlayGen) return;
          // Alternatives timed out: play the trial now; the duration
          // watcher below still upgrades it in the background.
        }
      }

      // Backfill missing cover / album from resolve payload or cached hub playlists
      final resolvedCover = (res['cover'] ?? '').toString();
      final resolvedAlbum = (res['album'] ?? '').toString();
      String finalCover = track.cover.isNotEmpty ? track.cover : resolvedCover;
      if (finalCover.isEmpty) {
        finalCover = _findFallbackCoverForTrack(track);
      }
      final finalAlbum = track.album.isNotEmpty ? track.album : resolvedAlbum;
      if (finalCover != track.cover || finalAlbum != track.album) {
        final enriched = track.copyWith(cover: finalCover, album: finalAlbum);
        currentTrack = enriched;
        if (musicQueueIndex >= 0 &&
            musicQueueIndex < musicQueue.length &&
            musicQueue[musicQueueIndex].uid == track.uid) {
          musicQueue[musicQueueIndex] = enriched;
        }
      }

      await videoPlayer.pause();
      await _applyMusicEqPreset(settings.musicEqPreset);
      currentMusicStreamUrl = url;
      await musicPlayer.open(Media(url));
      notifyListeners();
      _prefetchNextMusicTrack();
    } catch (e) {
      if (gen == _musicPlayGen) showToast('播放歌曲失败：$e');
    }
  }

  /// Warm the Rust resolve cache for the next queue track so skipping to
  /// it (or auto-advance) starts sounding immediately.
  void _prefetchNextMusicTrack() {
    if (core == null || musicQueue.length < 2) return;
    final nextIdx = (musicQueueIndex + 1) % musicQueue.length;
    final next = musicQueue[nextIdx];
    if (next.uid == currentTrack?.uid) return;
    core!
        .invoke('music.resolve', {
          'pluginId': next.pluginId,
          'track': next.toJson(),
          'quality': settings.musicPreferredQuality,
        })
        .then((_) {})
        .catchError((_) {});
  }

  Future<({List<Map<String, dynamic>> alts, int previewFiltered})>
  fetchMusicAlternatives(
    MusicTrack track, {
    String sourceId = '',
    String quality = '',
  }) async {
    if (core == null) return (alts: const <Map<String, dynamic>>[], previewFiltered: 0);
    try {
      // Hard deadline: a slow/dead source must never leave the
      // 音源优选 dialog spinning (and its close button feeling dead).
      // Preview (30s trial) lines are filtered out in Rust and only
      // counted, never offered as playable audio.
      final res = await core!
          .invoke('music.alternatives', {
            'pluginId': track.pluginId,
            'track': track.toJson(),
            'quality': quality.isEmpty ? settings.musicPreferredQuality : quality,
            if (sourceId.isNotEmpty) 'sourceId': sourceId,
          })
          .timeout(const Duration(seconds: 28)) as Map<String, dynamic>;
      return (
        alts: ((res['alternatives'] as List?) ?? const [])
            .whereType<Map>()
            .map((e) => Map<String, dynamic>.from(e))
            .toList(),
        previewFiltered: (res['previewFiltered'] as num?)?.toInt() ?? 0,
      );
    } catch (_) {
      return (alts: const <Map<String, dynamic>>[], previewFiltered: 0);
    }
  }

  /// Qualities the tapped source itself supports (LX declared qualitys,
  /// 青听 levels, MusicFree tiers, idj1 canonical ids, NAS original).
  Future<List<({String id, String label})>> fetchMusicSourceQualities(
    String sourceId, {
    String lxPlatform = '',
  }) async {
    const fallback = [
      (id: 'standard', label: '标准 128k'),
      (id: 'high', label: '极高 320k'),
      (id: 'lossless', label: '无损 FLAC'),
      (id: 'hires', label: 'Hi-Res'),
    ];
    if (core == null) return fallback;
    try {
      final res = await core!
          .invoke('music.source_qualities', {
            'sourceId': sourceId,
            if (lxPlatform.isNotEmpty) 'lxPlatform': lxPlatform,
          })
          .timeout(const Duration(seconds: 10)) as Map<String, dynamic>;
      final list = ((res['qualities'] as List?) ?? const [])
          .whereType<Map>()
          .map(
            (e) => (
              id: (e['id'] ?? '').toString(),
              label: (e['label'] ?? e['id'] ?? '').toString(),
            ),
          )
          .where((q) => q.id.isNotEmpty)
          .toList();
      return list.isEmpty ? fallback : list;
    } catch (_) {
      return fallback;
    }
  }

  /// Remember the quality picked for a source as the internal preference
  /// for normal playback (there is no global 默认音质 UI anymore).
  Future<void> rememberMusicQualityChoice(String qualityId) async {
    final canonical = switch (qualityId) {
      '128k' || 'low' || 'standard' => 'standard',
      '320k' || 'high' => 'high',
      'flac' || 'super' || 'lossless' => 'lossless',
      'flac24bit' || 'hires' => 'hires',
      _ => '',
    };
    if (canonical.isEmpty || canonical == settings.musicPreferredQuality) return;
    await updateSettings(settings.copyWith(musicPreferredQuality: canonical));
  }

  /// Detect a 30s trial stream by actual playback duration (Android
  /// parity) and auto-switch to a complete line from other sources.
  Future<void> maybeUpgradePreviewStream(Duration actual) async {
    final track = currentTrack;
    if (track == null || core == null || _previewUpgrading) return;
    final expectedSec = track.durationMs / 1000.0;
    final actualSec = actual.inMilliseconds / 1000.0;
    if (actualSec < 10 || actualSec > 65) return;
    // Recommendation metadata often carries no duration (or the trial
    // length itself), which used to disable this upgrade entirely.
    // A ~30s stream is a trial unless the track is genuinely short:
    // known-short tracks (<=75s metadata matching the stream) skip,
    // unknown-duration tracks only trigger in the classic trial band.
    if (expectedSec > 75) {
      if (actualSec >= expectedSec * 0.55) return;
    } else if (expectedSec > 0) {
      // Metadata holding the trial length itself (~30s) is suspect too;
      // other genuinely short tracks keep playing untouched.
      if (expectedSec < 20 || expectedSec > 40) return;
    } else if (actualSec < 15 || actualSec > 45) {
      return;
    }
    final key = '${track.uid}|$currentMusicStreamUrl';
    if (_previewUpgradeTriedKey == key) return;
    _previewUpgradeTriedKey = key;
    _previewUpgrading = true;
    final secInt = actualSec.round();
    showToast('检测到 ${secInt}s 试听片段，正在自动换源完整版…');
    try {
      final result = await fetchMusicAlternatives(track);
      if (currentTrack?.uid != track.uid) return;
      Map<String, dynamic>? picked;
      for (final alt in result.alts) {
        final url = (alt['proxiedUrl'] ?? alt['url'] ?? '').toString();
        if (url.isNotEmpty && url != currentMusicStreamUrl) {
          picked = alt;
          break;
        }
      }
      if (picked != null) {
        await switchMusicToAlternative(picked);
        showToast('已自动换源完整版（${picked['quality'] ?? ''}）');
      } else {
        showToast('当前音频仅返回 $secInt 秒试听片段，可点「换源」或登录账号听完整版');
      }
    } finally {
      _previewUpgrading = false;
    }
  }

  Future<void> switchMusicToAlternative(Map<String, dynamic> alt) async {
    final url = (alt['proxiedUrl'] ?? alt['url'] ?? '').toString();
    if (url.isEmpty) return;
    final lxId = (alt['lxSourceId'] ?? '').toString();
    if (lxId.isNotEmpty && core != null) {
      try {
        await core!.invoke('music.promote_source', {'id': lxId}).timeout(const Duration(seconds: 10));
        await refreshSnapshot();
      } catch (_) {}
    }
    final resumePos = musicPosition;
    currentAudioQuality = (alt['quality'] ?? '').toString();
    currentAudioEntitlement = (alt['entitlement'] ?? '').toString();
    currentAudioSource = (alt['sourceLabel'] ?? currentAudioSource).toString();
    await videoPlayer.pause();
    await _applyMusicEqPreset(settings.musicEqPreset);
    currentMusicStreamUrl = url;
    await musicPlayer.open(Media(url));
    if (resumePos.inMilliseconds > 1500) {
      await Future.delayed(const Duration(milliseconds: 220));
      await musicPlayer.seek(resumePos);
    }
    notifyListeners();
    showToast('已切换音源：$currentAudioSource');
  }

  Future<void> promoteAndResolveMusicSource(String sourceId, String sourceName) async {
    if (core == null) return;
    try {
      await core!.invoke('music.promote_source', {'id': sourceId}).timeout(const Duration(seconds: 10));
      await refreshSnapshot();
      final track = currentTrack;
      if (track != null) {
        final resumePos = musicPosition;
        final res = await core!
            .invoke('music.resolve', {
              'pluginId': track.pluginId,
              'track': track.toJson(),
              'quality': settings.musicPreferredQuality,
            })
            .timeout(const Duration(seconds: 35)) as Map<String, dynamic>;
        final url = (res['proxiedUrl'] ?? res['url'] ?? '').toString();
        if (url.isNotEmpty) {
          currentAudioQuality = (res['quality'] ?? '').toString();
          currentAudioEntitlement = (res['entitlement'] ?? '').toString();
          currentAudioSource = (res['actualSource'] ?? sourceName).toString();
          await videoPlayer.pause();
          await _applyMusicEqPreset(settings.musicEqPreset);
          currentMusicStreamUrl = url;
          await musicPlayer.open(Media(url));
          if (resumePos.inMilliseconds > 1500) {
            await Future.delayed(const Duration(milliseconds: 220));
            await musicPlayer.seek(resumePos);
          }
          notifyListeners();
          showToast('已置顶并切换至「$sourceName」');
          return;
        }
      }
      showToast('已将「$sourceName」设为优先音源');
    } catch (e) {
      showToast('切换音源失败：$e');
    }
  }

  String _findFallbackCoverForTrack(MusicTrack target) {
    for (final list in [
      musicFavorites,
      musicResults,
      musicDailyTracks,
      musicFmTracks,
      ...musicCharts.map((c) => c.tracks),
      ...musicPlaylists.map((p) => p.tracks),
      ...musicCloudPlaylists.map((p) => p.tracks),
      ...musicLocalPlaylists.map((p) => p.tracks),
    ]) {
      for (final t in list) {
        if ((t.uid == target.uid ||
                (t.title == target.title && t.artist == target.artist)) &&
            t.cover.isNotEmpty) {
          return t.cover;
        }
      }
    }
    return '';
  }

  Future<void> setMusicEqPreset(String preset) async {
    await updateSettings(settings.copyWith(musicEqPreset: preset));
    final label = switch (preset) {
      'bass' => '重低音 Bass',
      'pop' => '流行人声 Pop',
      'rock' => '摇滚现场 Rock',
      'jazz' => '爵士暖调 Jazz',
      'surround' => '3D 环绕空间',
      'vocal' => '清澈人声 Vocal',
      _ => '原声纯净',
    };
    showToast('已切换音效：$label');
  }

  Future<void> cycleMusicPlayMode() async {
    final next = switch (settings.musicPlayMode) {
      'loop' => 'single',
      'single' => 'shuffle',
      _ => 'loop',
    };
    await updateSettings(settings.copyWith(musicPlayMode: next));
    final label = switch (next) {
      'single' => '单曲循环',
      'shuffle' => '随机播放',
      _ => '列表循环',
    };
    showToast('播放模式：$label');
  }

  void removeFromMusicQueue(int index) {
    if (index < 0 || index >= musicQueue.length) return;
    final removingCurrent = index == musicQueueIndex;
    musicQueue.removeAt(index);
    if (musicQueue.isEmpty) {
      musicQueueIndex = -1;
      currentTrack = null;
      musicPosition = Duration.zero;
      musicDuration = Duration.zero;
      musicPositionNotifier.value = Duration.zero;
      musicDurationNotifier.value = Duration.zero;
      musicPlayer.stop();
    } else if (removingCurrent) {
      final nextIdx = index.clamp(0, musicQueue.length - 1);
      playMusicTrack(musicQueue[nextIdx]);
    } else if (index < musicQueueIndex) {
      musicQueueIndex--;
    }
    notifyListeners();
  }

  void reorderMusicQueue(int oldIndex, int newIndex) {
    if (oldIndex < 0 || oldIndex >= musicQueue.length) return;
    if (newIndex < 0 || newIndex >= musicQueue.length) return;
    if (oldIndex == newIndex) return;
    final activeUid = currentTrack?.uid;
    final moved = musicQueue.removeAt(oldIndex);
    musicQueue.insert(newIndex, moved);
    if (activeUid != null) {
      musicQueueIndex = musicQueue.indexWhere((t) => t.uid == activeUid);
    }
    notifyListeners();
  }

  void clearMusicQueue() {
    musicQueue.clear();
    musicQueueIndex = -1;
    currentTrack = null;
    musicPosition = Duration.zero;
    musicDuration = Duration.zero;
    musicPositionNotifier.value = Duration.zero;
    musicDurationNotifier.value = Duration.zero;
    musicNowPlayingOpen = false;
    musicPlayer.stop();
    notifyListeners();
  }

  void playTrackNextInQueue(MusicTrack track) {
    final existingIdx = musicQueue.indexWhere((t) => t.uid == track.uid);
    if (existingIdx == musicQueueIndex) return;
    if (existingIdx >= 0) {
      musicQueue.removeAt(existingIdx);
      if (existingIdx < musicQueueIndex) musicQueueIndex--;
    }
    final insertAt = (musicQueueIndex + 1).clamp(0, musicQueue.length);
    musicQueue.insert(insertAt, track);
    notifyListeners();
    showToast('已将「${track.title}」设为下一首播放');
  }

  Future<void> setMusicVolume(double v, {bool persist = false}) async {
    final clamped = v.clamp(0.0, 1.0).toDouble();
    musicVolume = clamped;
    musicMuted = clamped <= 0.001;
    unawaited(musicPlayer.setVolume(effectiveMusicVolume * 100.0).catchError((_) {}));
    if (persist && (settings.musicVolume - clamped).abs() > 0.005) {
      await updateSettings(settings.copyWith(musicVolume: clamped));
    } else {
      notifyListeners();
    }
  }

  void toggleMusicMute() {
    if (musicMuted || musicVolume <= 0.001) {
      musicMuted = false;
      if (musicVolume <= 0.01) {
        musicVolume = 0.5;
      }
    } else {
      musicMuted = true;
    }
    unawaited(musicPlayer.setVolume(effectiveMusicVolume * 100.0).catchError((_) {}));
    notifyListeners();
  }

  void openMusicAlbum(MusicTrack track) {
    final album = track.album.trim();
    if (album.isEmpty) return;
    pendingAlbumTrack = track;
    musicAlbumTrigger++;
    musicNowPlayingOpen = false;
    activeTab = NavTab.music;
    musicSubTab = 0;
    notifyListeners();
  }

  Future<List<MusicTrack>> fetchAlbumTracks(MusicTrack track) async {
    final album = track.album.trim();
    if (core == null || album.isEmpty) return [track];
    final normAlbum = album.toLowerCase();
    final query = track.artist.trim().isNotEmpty ? '$album ${track.artist.trim()}' : album;
    try {
      final res = await core!.invoke('music.search', {'query': query}) as Map<String, dynamic>;
      var all = ((res['tracks'] as List?) ?? const [])
          .map((e) => MusicTrack.fromJson(Map<String, dynamic>.from(e as Map)))
          .toList();
      if (all.isEmpty && query != album) {
        final fallback = await core!.invoke('music.search', {'query': album}) as Map<String, dynamic>;
        all = ((fallback['tracks'] as List?) ?? const [])
            .map((e) => MusicTrack.fromJson(Map<String, dynamic>.from(e as Map)))
            .toList();
      }
      final exact = all.where((t) => t.album.trim().toLowerCase() == normAlbum).toList();
      final partial = exact.isNotEmpty
          ? exact
          : all.where((t) => t.album.trim().toLowerCase().contains(normAlbum) || normAlbum.contains(t.album.trim().toLowerCase())).toList();
      final picked = partial.isNotEmpty ? partial : all;
      final seen = <String>{};
      final out = <MusicTrack>[];
      void addUnique(MusicTrack item) {
        final k = '${item.title.trim().toLowerCase()}|${item.artist.trim().toLowerCase()}';
        if (seen.add(k)) out.add(item);
      }
      for (final t in picked) {
        addUnique(t);
      }
      if (!out.any((t) => t.uid == track.uid)) {
        addUnique(track);
      }
      return out.isNotEmpty ? out : [track];
    } catch (_) {
      return [track];
    }
  }

  void jumpToMusicSearch(String keyword) {
    final q = keyword.trim();
    if (q.isEmpty) return;
    musicSearchQuery = q;
    musicSearchTrigger++;
    musicNowPlayingOpen = false;
    activeTab = NavTab.music;
    musicSubTab = 0;
    notifyListeners();
    unawaited(searchMusic(q));
  }

  Future<void> playNextMusic() async {
    if (musicQueue.isEmpty) return;
    int nextIdx;
    if (settings.musicPlayMode == 'shuffle' && musicQueue.length > 1) {
      final rng = math.Random();
      do {
        nextIdx = rng.nextInt(musicQueue.length);
      } while (nextIdx == musicQueueIndex);
    } else {
      nextIdx = (musicQueueIndex + 1) % musicQueue.length;
    }
    await playMusicTrack(musicQueue[nextIdx]);
  }

  Future<void> playPrevMusic() async {
    if (musicQueue.isEmpty) return;
    final prevIdx =
        (musicQueueIndex - 1 + musicQueue.length) % musicQueue.length;
    await playMusicTrack(musicQueue[prevIdx]);
  }

  bool isMusicFavorited(MusicTrack t) =>
      musicFavorites.any((x) => x.canonicalKey == t.canonicalKey);

  Future<void> toggleMusicFavorite(MusicTrack t) async {
    if (core == null) return;
    final res = await core!.invoke(
      'music.favorite_toggle',
      t.toJson(),
    ) as Map<String, dynamic>;
    await refreshSnapshot();
    showToast(res['favorited'] == true ? '已收藏到音乐典藏' : '已移出音乐典藏');
  }

  List<MusicPlaylist> _parseLocalPlaylistsPayload(dynamic raw) {
    if (raw is! List) return musicLocalPlaylists;
    return raw
        .whereType<Map>()
        .map((e) => MusicPlaylist.fromJson(Map<String, dynamic>.from(e)))
        .toList();
  }

  Future<void> refreshLocalMusicPlaylists() async {
    if (core == null) return;
    try {
      final res = await core!.invoke('music.local_playlists') as Map<String, dynamic>;
      musicLocalPlaylists = _parseLocalPlaylistsPayload(res['playlists']);
      notifyListeners();
    } catch (_) {}
  }

  Future<MusicPlaylist?> createLocalMusicPlaylist(
    String name, {
    MusicTrack? initialTrack,
  }) async {
    final trimmed = name.trim();
    if (core == null || trimmed.isEmpty) return null;
    try {
      final res = await core!.invoke('music.create_playlist', {
        'name': trimmed,
        if (initialTrack != null) 'track': initialTrack.toJson(),
      }) as Map<String, dynamic>;
      musicLocalPlaylists = _parseLocalPlaylistsPayload(res['playlists']);
      notifyListeners();
      final created = res['playlist'] is Map
          ? MusicPlaylist.fromJson(Map<String, dynamic>.from(res['playlist'] as Map))
          : musicLocalPlaylists.firstOrNull;
      showToast(initialTrack != null ? '已创建「$trimmed」并加入歌曲' : '已创建本机歌单「$trimmed」');
      return created;
    } catch (e) {
      showToast('创建歌单失败：$e');
      return null;
    }
  }

  Future<bool> renameLocalMusicPlaylist(String id, String name) async {
    final trimmed = name.trim();
    if (core == null || id.isEmpty || trimmed.isEmpty) return false;
    try {
      final res = await core!.invoke('music.rename_playlist', {
        'id': id,
        'name': trimmed,
      }) as Map<String, dynamic>;
      musicLocalPlaylists = _parseLocalPlaylistsPayload(res['playlists']);
      notifyListeners();
      showToast('歌单已重命名为「$trimmed」');
      return true;
    } catch (e) {
      showToast('重命名歌单失败：$e');
      return false;
    }
  }

  Future<bool> deleteLocalMusicPlaylist(String id) async {
    if (core == null || id.isEmpty) return false;
    try {
      final res = await core!.invoke('music.delete_playlist', {'id': id}) as Map<String, dynamic>;
      musicLocalPlaylists = _parseLocalPlaylistsPayload(res['playlists']);
      notifyListeners();
      showToast('已删除本机歌单');
      return true;
    } catch (e) {
      showToast('删除歌单失败：$e');
      return false;
    }
  }

  Future<({int added, int skipped, MusicPlaylist? playlist})?> cloneMusicPlaylistToLocal(
    String name,
    List<MusicTrack> tracks,
  ) async {
    if (core == null) return null;
    final trimmed = name.trim().isEmpty ? '克隆歌单' : name.trim();
    try {
      final res = await core!.invoke('music.clone_playlist', {
        'name': trimmed,
        'tracks': tracks.map((t) => t.toJson()).toList(),
      }) as Map<String, dynamic>;
      musicLocalPlaylists = _parseLocalPlaylistsPayload(res['playlists']);
      notifyListeners();
      final added = (res['added'] as num?)?.toInt() ?? 0;
      final skipped = (res['skipped'] as num?)?.toInt() ?? 0;
      final merged = res['merged'] == true;
      final pl = res['playlist'] is Map
          ? MusicPlaylist.fromJson(Map<String, dynamic>.from(res['playlist'] as Map))
          : null;
      if (merged) {
        showToast(added > 0 ? '已合并到本机歌单「$trimmed」（新增 $added 首）' : '本机歌单「$trimmed」已包含全部歌曲');
      } else {
        showToast('已克隆到本机歌单「$trimmed」（共 $added 首）');
      }
      return (added: added, skipped: skipped, playlist: pl);
    } catch (e) {
      showToast('克隆歌单失败：$e');
      return null;
    }
  }

  Future<bool> addTrackToLocalPlaylist(String playlistId, MusicTrack track) async {
    if (core == null || playlistId.isEmpty) return false;
    try {
      final res = await core!.invoke('music.add_track_to_playlist', {
        'playlistId': playlistId,
        'track': track.toJson(),
      }) as Map<String, dynamic>;
      musicLocalPlaylists = _parseLocalPlaylistsPayload(res['playlists']);
      notifyListeners();
      final added = res['added'] == true;
      showToast(added ? '已收藏到本机歌单' : '歌曲已在该本机歌单中');
      return added;
    } catch (e) {
      showToast('加入歌单失败：$e');
      return false;
    }
  }

  Future<bool> removeTrackFromLocalPlaylist(String playlistId, String trackId) async {
    if (core == null || playlistId.isEmpty || trackId.isEmpty) return false;
    try {
      final res = await core!.invoke('music.remove_track_from_playlist', {
        'playlistId': playlistId,
        'trackId': trackId,
      }) as Map<String, dynamic>;
      musicLocalPlaylists = _parseLocalPlaylistsPayload(res['playlists']);
      notifyListeners();
      showToast('已从此歌单移除');
      return true;
    } catch (e) {
      showToast('移除歌曲失败：$e');
      return false;
    }
  }

  Future<void> addNavidromeNas({
    required String name,
    required String serverUrl,
    required String username,
    required String password,
  }) async {
    await addPersonalNas(
      kind: 'navidrome',
      name: name,
      serverUrl: serverUrl,
      username: username,
      password: password,
    );
  }

  Future<bool> addPersonalNas({
    required String kind,
    required String name,
    required String serverUrl,
    required String username,
    required String password,
  }) async {
    if (core == null) return false;
    final kindLabel = switch (kind) {
      'emby' => 'Emby',
      'jellyfin' => 'Jellyfin',
      'fnos' => '飞牛音乐 fnOS',
      _ => 'Navidrome',
    };
    try {
      await core!.invoke('music.add_nas', {
        'name': name.trim().isEmpty ? kindLabel : name.trim(),
        'config': {
          'kind': kind,
          'serverUrl': serverUrl.trim(),
          'username': username.trim(),
          'password': password,
        },
      });
      await refreshSnapshot();
      musicHubLoaded = false;
      showToast('已添加 $kindLabel 个人曲库');
      return true;
    } catch (e) {
      showToast('添加 NAS 失败：$e');
      return false;
    }
  }

  Future<Map<String, dynamic>?> testPersonalNas({
    required String kind,
    required String serverUrl,
    required String username,
    required String password,
  }) async {
    if (core == null) return null;
    try {
      final res = await core!.invoke('music.test_nas', {
        'config': {
          'kind': kind,
          'serverUrl': serverUrl.trim(),
          'username': username.trim(),
          'password': password,
        },
      }) as Map<String, dynamic>;
      return res;
    } catch (e) {
      showToast('连接测试失败：$e');
      return null;
    }
  }

  Future<List<MusicTrack>> fetchNasTracks(String sourceId) async {
    if (core == null) return const [];
    try {
      final res = await core!.invoke('music.nas_tracks', {
        'id': sourceId,
      }) as Map<String, dynamic>;
      return ((res['tracks'] as List?) ?? const [])
          .map((e) => MusicTrack.fromJson(Map<String, dynamic>.from(e as Map)))
          .toList();
    } catch (e) {
      showToast('拉取 NAS 曲库失败：$e');
      return const [];
    }
  }

  static String thirdPartyMusicKindLabel(String kind) => switch (kind) {
    'lx' => '洛雪自定义音源',
    'qingtin' => '青听音频源',
    _ => 'MusicFree 插件',
  };

  Future<bool> importMusicScript(
    String script, {
    String protocol = 'auto',
  }) async {
    if (core == null || script.trim().isEmpty) return false;
    final proto = protocol == 'auto'
        ? ((script.contains('globalThis.lx') || script.contains('lx.on'))
              ? 'lx'
              : 'musicfree')
        : protocol;
    try {
      final res = await core!.invoke('music.import_script', {
        'script': script,
        'protocol': proto,
      });
      await refreshSnapshot();
      musicHubLoaded = false;
      final imported = res is Map ? (res['imported'] as List?)?.length : null;
      showToast(
        imported != null
            ? '已导入${thirdPartyMusicKindLabel(proto)}（$imported 条线路）'
            : '已导入${thirdPartyMusicKindLabel(proto)}',
      );
      return true;
    } catch (e) {
      showToast('导入失败：$e');
      return false;
    }
  }

  /// Third-party music source import by link, with the kind pinned by the
  /// entry the user tapped (MusicFree plugins.json/.js, 洛雪 .js, 青听
  /// music.json config). The URL itself is never echoed in source lists.
  Future<bool> importThirdPartyMusicUrl(String rawUrl, String kind) async {
    final url = rawUrl.trim();
    if (core == null || url.isEmpty) return false;
    try {
      final res = await core!.invoke('music.import_url', {
        'url': url,
        'kind': kind,
      });
      await refreshSnapshot();
      musicHubLoaded = false;
      final imported = res is Map ? (res['imported'] as List?)?.length : null;
      showToast(
        imported != null && imported > 1
            ? '已导入${thirdPartyMusicKindLabel(kind)}（$imported 条线路）'
            : '已导入${thirdPartyMusicKindLabel(kind)}',
      );
      return true;
    } catch (e) {
      showToast('导入失败：$e');
      return false;
    }
  }

  // ==================== Download current track ====================

  bool get _currentStreamLooksPreview {
    if (currentAudioEntitlement == 'preview') return true;
    final track = currentTrack;
    if (track == null) return false;
    final expected = track.durationMs / 1000.0;
    final actual = musicDuration.inMilliseconds / 1000.0;
    return expected > 75 && actual >= 10 && actual <= 65 && actual < expected * 0.55;
  }

  /// Download the current track's complete audio to the user Downloads
  /// folder. Preview (30s trial) lines are never saved as if complete:
  /// a full alternative line is fetched first, and when only a preview
  /// exists the download is refused with an explicit prompt.
  Future<void> downloadCurrentMusic() async {
    final track = currentTrack;
    if (track == null) {
      showToast('暂无正在播放的歌曲');
      return;
    }
    await downloadMusicTrack(track);
  }

  /// Download any track (current or from a list/search row) with the
  /// same complete-line rules as [downloadCurrentMusic].
  Future<void> downloadMusicTrack(MusicTrack track) async {
    if (musicDownloading) {
      showToast('正在下载中，请稍候');
      return;
    }
    musicDownloading = true;
    notifyListeners();
    try {
      var url = currentTrack?.uid == track.uid ? currentMusicStreamUrl : '';
      if (url.isEmpty ||
          (currentTrack?.uid == track.uid && _currentStreamLooksPreview)) {
        showToast('正在寻找完整版线路下载…');
        final result = await fetchMusicAlternatives(track);
        Map<String, dynamic>? picked;
        for (final alt in result.alts) {
          final u = (alt['proxiedUrl'] ?? alt['url'] ?? '').toString();
          final ent = (alt['entitlement'] ?? '').toString();
          if (u.isNotEmpty && ent != 'preview') {
            picked = alt;
            break;
          }
        }
        if (picked == null) {
          showToast('当前音源只有 30 秒试听，无法下载完整版；可点「换源」或登录账号后再试');
          return;
        }
        url = (picked['proxiedUrl'] ?? picked['url'] ?? '').toString();
      }

      final home = Platform.environment['USERPROFILE'] ??
          Platform.environment['HOME'] ??
          '';
      if (home.isEmpty) throw const FileSystemException('找不到用户目录');
      final dir = Directory('$home${Platform.pathSeparator}Downloads');
      await dir.create(recursive: true);
      String clean(String v) => v
          .replaceAll(RegExp(r'[\\/:*?"<>|]'), ' ')
          .replaceAll(RegExp(r'\s+'), ' ')
          .trim();
      final base = clean('${track.title} - ${track.artist}');

      final client = HttpClient();
      try {
        final req = await client.getUrl(Uri.parse(url));
        req.headers.set(HttpHeaders.userAgentHeader, 'Mozilla/5.0');
        final resp = await req.close();
        if (resp.statusCode < 200 || resp.statusCode >= 300) {
          throw HttpException('HTTP ${resp.statusCode}');
        }
        final ext = _audioExtension(url, resp.headers.contentType?.mimeType ?? '');
        var file = File('${dir.path}${Platform.pathSeparator}$base.$ext');
        var n = 1;
        while (await file.exists()) {
          file = File('${dir.path}${Platform.pathSeparator}$base ($n).$ext');
          n++;
        }
        final part = File('${file.path}.part');
        final sink = part.openWrite();
        final total = resp.contentLength;
        var received = 0;
        var lastPct = -1;
        showToast('开始下载「${track.title}」…');
        try {
          await for (final chunk in resp) {
            sink.add(chunk);
            received += chunk.length;
            if (total > 0) {
              final pct = (received * 100 ~/ total).clamp(0, 100);
              if (pct >= lastPct + 10) {
                lastPct = pct;
                showToast('下载「${track.title}」$pct%');
              }
            }
          }
          await sink.flush();
          await sink.close();
        } catch (e) {
          await sink.close();
          if (await part.exists()) await part.delete();
          rethrow;
        }
        if (received < 1024) {
          if (await part.exists()) await part.delete();
          throw const HttpException('下载内容异常（文件过小）');
        }
        await part.rename(file.path);
        final mb = (received / 1048576).toStringAsFixed(1);
        showToast('已下载至 Downloads：${file.uri.pathSegments.last}（$mb MB）');
      } finally {
        client.close(force: true);
      }
    } catch (e) {
      showToast('下载失败：$e');
    } finally {
      musicDownloading = false;
      notifyListeners();
    }
  }

  String _audioExtension(String url, String mime) {
    final path = Uri.tryParse(url)?.path.toLowerCase() ?? '';
    for (final e in ['flac', 'mp3', 'm4a', 'aac', 'ogg', 'opus', 'wav', 'ape']) {
      if (path.endsWith('.$e')) return e;
    }
    return switch (mime) {
      'audio/flac' || 'audio/x-flac' => 'flac',
      'audio/mpeg' => 'mp3',
      'audio/mp4' || 'audio/x-m4a' => 'm4a',
      'audio/aac' => 'aac',
      'audio/ogg' => 'ogg',
      'audio/opus' => 'opus',
      'audio/wav' || 'audio/x-wav' => 'wav',
      _ => 'mp3',
    };
  }

  // ==================== Desktop lyrics (native floating window) ====================

  /// Toggle the native always-on-top desktop lyrics window (Windows).
  /// It keeps showing the current line while the main window is
  /// minimized; drag it to move, double-click it to close.
  Future<void> toggleDesktopLyrics() async {
    if (!Platform.isWindows) {
      showToast('桌面歌词目前仅支持 Windows 版');
      return;
    }
    try {
      if (desktopLyricsOn) {
        await AppController._desktopLyricsChannel.invokeMethod('hide');
        desktopLyricsOn = false;
      } else {
        AppController._desktopLyricsChannel.setMethodCallHandler((call) async {
          if (call.method == 'closed') {
            desktopLyricsOn = false;
            notifyListeners();
          }
          return null;
        });
        await AppController._desktopLyricsChannel.invokeMethod('show', {
          'dark': settings.darkMode,
          'bgOpacity': settings.desktopLyricsBgOpacity,
          'color': settings.desktopLyricsColor,
        });
        desktopLyricsOn = true;
        _desktopLyricsLine = '';
        syncDesktopLyrics(force: true);
      }
      notifyListeners();
    } catch (e) {
      desktopLyricsOn = false;
      notifyListeners();
      showToast('桌面歌词打开失败：$e');
    }
  }

  /// Persist desktop-lyrics style and apply it live to the native
  /// window (background opacity 0..1, text color ARGB, 0 = default).
  Future<void> updateDesktopLyricsStyle({
    double? bgOpacity,
    int? color,
  }) async {
    await updateSettings(settings.copyWith(
      desktopLyricsBgOpacity: bgOpacity?.clamp(0.0, 1.0).toDouble(),
      desktopLyricsColor: color,
    ));
    if (Platform.isWindows && desktopLyricsOn) {
      try {
        await AppController._desktopLyricsChannel.invokeMethod('setStyle', {
          'dark': settings.darkMode,
          'bgOpacity': settings.desktopLyricsBgOpacity,
          'color': settings.desktopLyricsColor,
        });
      } catch (_) {}
    }
  }

  /// Apply style to the native window without persisting (slider drags).
  void applyDesktopLyricsStyleLive({double? bgOpacity, int? color}) {
    if (!Platform.isWindows || !desktopLyricsOn) return;
    AppController._desktopLyricsChannel.invokeMethod('setStyle', {
      'dark': settings.darkMode,
      'bgOpacity': bgOpacity ?? settings.desktopLyricsBgOpacity,
      'color': color ?? settings.desktopLyricsColor,
    }).catchError((_) => null);
  }

  /// Push the current lyric line to the native window when it changes.
  void syncDesktopLyrics({bool force = false}) {
    if (!desktopLyricsOn || !Platform.isWindows) return;
    final track = currentTrack;
    var line = '';
    var next = '';
    if (track != null) {
      final lines = _parseLrcLines(currentLyricsLrc);
      if (lines.isEmpty) {
        line = '${track.title} - ${track.artist}';
        next = currentLyricsLrc.trim().isEmpty ? '暂无同步歌词' : '';
      } else {
        final posSec = musicPosition.inMilliseconds / 1000.0 + 0.15;
        var idx = 0;
        for (var i = 0; i < lines.length; i++) {
          if (posSec >= lines[i].$1) {
            idx = i;
          } else {
            break;
          }
        }
        line = lines[idx].$2;
        next = idx + 1 < lines.length ? lines[idx + 1].$2 : '';
      }
    }
    final key = '$line\n$next';
    if (!force && key == _desktopLyricsLine) return;
    _desktopLyricsLine = key;
    AppController._desktopLyricsChannel
        .invokeMethod('setText', {'line': line, 'next': next, 'dark': settings.darkMode})
        .catchError((_) => null);
  }

  List<(double, String)> _parseLrcLines(String raw) {
    if (raw.trim().isEmpty) return const [];
    final out = <(double, String)>[];
    final tagRe = RegExp(r'\[(\d{1,3}):(\d{1,2})(?:[\.:](\d{1,3}))?\]');
    for (final rawLine in raw.split('\n')) {
      final matches = tagRe.allMatches(rawLine).toList();
      if (matches.isEmpty) continue;
      final text = rawLine.replaceAll(tagRe, '').trim();
      if (text.isEmpty) continue;
      for (final m in matches) {
        final min = int.tryParse(m.group(1) ?? '') ?? 0;
        final sec = int.tryParse(m.group(2) ?? '') ?? 0;
        final fracStr = m.group(3) ?? '';
        var frac = 0.0;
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
}
