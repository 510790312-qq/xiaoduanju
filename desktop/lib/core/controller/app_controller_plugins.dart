part of '../app_controller.dart';

extension AppControllerPluginsExt on AppController {
  static String pluginImportSummary(Map<String, dynamic> result) {
    // Subscription catalog added (online): nothing auto-installed, the user
    // checks entries inside the source. Totals include hidden-by-rule
    // entries, named without revealing how to unhide. CMS sites are kept.
    final sub = result['subscription'];
    if (sub is Map && sub['pluginCount'] != null) {
      final name = (sub['name'] ?? '').toString().trim();
      final total = (sub['pluginCount'] as num?)?.toInt() ?? 0;
      final cmsTotal = (sub['cmsCount'] as num?)?.toInt() ?? 0;
      final hiddenPlugins = (sub['hiddenPluginCount'] as num?)?.toInt() ?? 0;
      final hiddenCms = (sub['hiddenCmsCount'] as num?)?.toInt() ?? 0;
      return '已添加订阅「${name.isEmpty ? '未命名订阅源' : name}」，共 $total 个插件'
          '${cmsTotal > 0 ? '、$cmsTotal 个采集站' : ''}'
          '${hiddenPlugins > 0 ? '，另有 $hiddenPlugins 个插件按隐藏规则未显示' : ''}'
          '${hiddenCms > 0 ? '，另有 $hiddenCms 个采集站按隐藏规则未显示' : ''}'
          '，请在订阅源中勾选安装';
    }
    final count = (result['installed'] as List?)?.length ?? 0;
    final failed = result['failed'] as int? ?? 0;
    final skipped = result['skipped'] as int? ?? 0;
    final cmsAdded = result['cmsAdded'] as int? ?? 0;
    return [
      if (count > 0 || cmsAdded == 0)
        count == 0 ? '未安装任何插件' : '已安装 $count 个插件',
      if (cmsAdded > 0) '已添加 $cmsAdded 个采集站',
      if (failed > 0) '失败 $failed 个',
      if (skipped > 0) '跳过 $skipped 个重复或无效链接',
      if (result['oneTime'] == true) '仅本次导入，不自动刷新',
    ].join('，');
  }

  // ==================== Generic Plugin QR & Cookie Login ====================

  Future<QrLoginSession> startQrLogin(String pluginId) async {
    final res = await core!.invoke('plugin.auth_qr_start', {
      'pluginId': pluginId,
    }) as Map<String, dynamic>;
    return QrLoginSession.fromJson(res);
  }

  Future<Map<String, dynamic>> pollQrLogin(QrLoginSession session) async {
    final res = await core!.invoke('plugin.auth_qr_poll', {
      'pluginId': session.pluginId,
      'token': session.token,
      'extra': session.extra,
    }) as Map<String, dynamic>;
    if (res['status'] == 'confirmed') {
      await refreshSnapshot();
      unawaited(syncAccount(session.pluginId));
      musicHubLoaded = false;
    }
    return res;
  }

  Future<Map<String, dynamic>> importPluginCookies(
    String pluginId, {
    String url = '',
    required String cookies,
  }) async {
    if (core == null) throw const RpcException('E_INTERNAL', '核心引擎未就绪');
    final res = await core!.invoke('plugin.import_cookies', {
      'pluginId': pluginId,
      'url': url,
      'cookies': cookies,
    }) as Map<String, dynamic>;
    await refreshSnapshot();
    if (res['loggedIn'] == true) {
      musicHubLoaded = false;
      unawaited(syncAccount(pluginId));
    }
    return res;
  }

  Future<void> refreshAccountProfile(String pluginId) async {
    if (core == null) return;
    try {
      await core!.invoke('plugin.account_profile', {'pluginId': pluginId});
      await refreshSnapshot();
    } catch (e) {
      showToast('刷新账号资料失败：$e');
    }
  }

  Future<void> syncAccount(String pluginId) async {
    if (core == null) return;
    try {
      final res = await core!.invoke('plugin.account_sync', {
        'pluginId': pluginId,
      }) as Map<String, dynamic>;
      await refreshSnapshot();
      if (plugins.any((p) => p.id == pluginId && p.type == 'music')) {
        musicHubLoaded = false;
        unawaited(ensureMusicHubLoaded(force: true));
      }
      final note = (res['note'] ?? '').toString();
      showToast(
        note.isNotEmpty
            ? note
            : '云端同步完成：历史 ${res['historySynced'] ?? 0} 条 · 收藏 ${res['favoritesSynced'] ?? 0} 条',
      );
    } catch (e) {
      showToast('账号同步失败：$e');
    }
  }

  Future<void> logoutAccount(String pluginId) async {
    if (core == null) return;
    try {
      await core!.invoke('plugin.account_logout', {'pluginId': pluginId});
      await refreshSnapshot();
      if (plugins.any((p) => p.id == pluginId && p.type == 'music')) {
        musicHubLoaded = false;
        musicCloudPlaylists = [];
      }
      showToast('已退出账号');
    } catch (e) {
      showToast('退出账号失败：$e');
    }
  }

  // ==================== Plugins, Subscriptions, Search & Library ====================

  Future<bool> _runImportTask(
    String initialStatus,
    Future<void> Function() task,
  ) async {
    if (importingSource) {
      showToast('正在导入其他片源，请稍候…');
      return false;
    }
    importingSource = true;
    importingStatusText = initialStatus;
    importingElapsedSec = 0;
    _importTimer?.cancel();
    _importTimer = Timer.periodic(const Duration(seconds: 1), (_) {
      if (_disposed || !importingSource) return;
      importingElapsedSec++;
      notifyListeners();
    });
    notifyListeners();
    try {
      await task();
      return true;
    } finally {
      _importTimer?.cancel();
      importingSource = false;
      importingStatusText = '';
      importingElapsedSec = 0;
      notifyListeners();
    }
  }

  Future<bool> importUrlSmart(String rawUrl) async {
    final url = rawUrl.trim();
    if (url.isEmpty || core == null) return false;
    bool ok = false;
    await _runImportTask('正在连接并解析订阅地址…', () async {
      try {
        if (url.toLowerCase().endsWith('.m3u') ||
            url.toLowerCase().endsWith('.m3u8')) {
          importingStatusText = '正在拉取 M3U 直播列表…';
          notifyListeners();
          final res = await core!.invoke('tvbox.import_m3u', {
            'url': url,
            'name': '订阅直播源',
            'origin': 'url',
          }) as Map<String, dynamic>;
          await _ensureTvboxEnabled();
          showToast(_tvboxImportToast(res));
        } else if (url.toLowerCase().endsWith('.js') ||
            url.contains('plugins.json') ||
            url.toLowerCase().contains('qingmusic') ||
            url.toLowerCase().endsWith('/music.json')) {
          importingStatusText = '正在下载并校验音乐音源脚本…';
          notifyListeners();
          await core!.invoke('music.import_url', {'url': url});
          showToast('已导入音乐插件源');
        } else {
          importingStatusText = '正在拉取插件订阅目录…';
          notifyListeners();
          // Subscriptions default to not installing: only the catalog is
          // stored, the user checks entries inside the source to install.
          final res = await core!.invoke('plugin.install_url', {
            'url': url,
            'autoInstall': false,
          }) as Map<String, dynamic>;
          showToast(pluginImportSummary(res));
        }
        importingStatusText = '正在刷新片库快照…';
        notifyListeners();
        invalidateDiscoverCaches();
        await refreshSnapshot();
        await refreshLogs();
        if (activeSourceId == null && videoSources.isNotEmpty) {
          await selectHomeSource(videoSources.first.$1);
        }
        ok = true;
      } catch (e) {
        showToast('导入失败：$e');
      }
    });
    return ok;
  }

  Future<void> refreshSubscription(String url) async {
    if (core == null || url.trim().isEmpty) return;
    await _runImportTask('正在刷新订阅源…', () async {
      try {
        final res = await core!.invoke('plugin.refresh_subscriptions', {
          'url': url.trim(),
          'autoInstall': false,
        }) as Map<String, dynamic>;
        invalidateDiscoverCaches();
        await refreshSnapshot();
        await refreshLogs();
        final err = res['error']?.toString().trim() ?? '';
        if (err.isNotEmpty) {
          showToast('刷新订阅失败：$err');
        } else {
          final cnt = (res['refreshed'] as num?)?.toInt() ?? 0;
          final sub = subscriptions.where((s) => s.url == url.trim()).firstOrNull;
          final total = sub?.totalCount ?? 0;
          final hint = sub?.hiddenHint(settings.showAdult) ?? '';
          showToast(
            cnt > 0
                ? '订阅已刷新，已自动更新 $cnt 个已装插件（新插件未自动安装）'
                : (total > 0
                      ? '订阅目录已刷新，共 $total 个插件${hint.isNotEmpty ? '，$hint' : ''}（新插件未自动安装）'
                      : '订阅目录已刷新'),
          );
        }
      } catch (e) {
        showToast('刷新订阅失败：$e');
      }
    });
  }

  Future<void> removeSubscription(String url) async {
    if (core == null) return;
    try {
      await core!.invoke('plugin.remove_subscription', {'url': url});
      await refreshSnapshot();
      showToast('已移除订阅记录');
    } catch (e) {
      showToast('移除订阅失败：$e');
    }
  }

  /// Installs only the entries checked inside one subscription.
  Future<void> installSubscriptionSelection(
    PluginSubscription sub, {
    required List<String> pluginIds,
    required List<String> cmsApis,
  }) async {
    if (core == null || (pluginIds.isEmpty && cmsApis.isEmpty)) return;
    await _runImportTask('正在安装所选插件…', () async {
      try {
        final res = await core!.invoke('plugin.install_subscription_plugins', {
          'url': sub.url,
          'pluginIds': pluginIds,
          'cmsApis': cmsApis,
        }) as Map<String, dynamic>;
        invalidateDiscoverCaches();
        await refreshSnapshot();
        await refreshLogs();
        final installed = (res['installed'] as List?)?.length ?? 0;
        final cmsAdded = (res['cmsAdded'] as num?)?.toInt() ?? 0;
        final failed = (res['failed'] as List?)?.length ?? 0;
        final parts = <String>[
          if (installed > 0) '已安装 $installed 个插件',
          if (cmsAdded > 0) '已添加 $cmsAdded 个采集站',
          if (failed > 0) '$failed 个失败',
        ];
        showToast(parts.isEmpty ? '没有可安装的所选内容' : parts.join('，'));
        if (activeSourceId == null && videoSources.isNotEmpty) {
          await selectHomeSource(videoSources.first.$1);
        }
      } catch (e) {
        showToast('安装失败：$e');
      }
    });
  }

  Future<void> removeFailedSubscriptions() async {
    if (core == null) return;
    try {
      final res = await core!.invoke('plugin.remove_failed_subscriptions') as Map<String, dynamic>;
      await refreshSnapshot();
      final cnt = (res['removedCount'] as num?)?.toInt() ?? 0;
      showToast(cnt > 0 ? '已清理 $cnt 个失效订阅' : '没有需要清理的失效订阅');
    } catch (e) {
      showToast('清理失效订阅失败：$e');
    }
  }

  Future<bool> installSubscriptionEntry(PluginSubscriptionEntry entry) async {
    if (core == null || entry.url.trim().isEmpty) return false;
    try {
      await core!.invoke('plugin.install_subscription_entry', {'url': entry.url.trim()});
      invalidateDiscoverCaches();
      pluginUpdates.remove(entry.id);
      await refreshSnapshot();
      await refreshLogs();
      if (activeSourceId == null && videoSources.isNotEmpty) {
        await selectHomeSource(videoSources.first.$1);
      }
      showToast('已安装/更新插件「${entry.name}」');
      return true;
    } catch (e) {
      showToast('安装「${entry.name}」失败：$e');
      return false;
    }
  }

  Future<void> installSubscriptionAll(String subUrl) async {
    if (core == null || subUrl.trim().isEmpty) return;
    await _runImportTask('正在并发安装/更新订阅内全部插件…', () async {
      try {
        final res = await core!.invoke('plugin.install_subscription_all', {
          'url': subUrl.trim(),
        }) as Map<String, dynamic>;
        invalidateDiscoverCaches();
        await refreshSnapshot();
        await refreshLogs();
        final okCnt = (res['refreshed'] as num?)?.toInt() ?? 0;
        final failCnt = (res['failed'] as num?)?.toInt() ?? 0;
        if (activeSourceId == null && videoSources.isNotEmpty) {
          await selectHomeSource(videoSources.first.$1);
        }
        showToast(
          failCnt > 0 ? '已完成：安装/更新 $okCnt 个，$failCnt 个失败' : '已安装/更新 $okCnt 个插件',
        );
      } catch (e) {
        showToast('批量安装失败：$e');
      }
    });
  }

  Future<void> refreshAllSubscriptions() async {
    if (core == null) return;
    await _runImportTask('正在并发刷新全部订阅并检查更新…', () async {
      try {
        // autoInstall:false = refresh catalog + auto-update installed
        // plugins only; new entries still install via checkbox selection.
        final res = await core!.invoke('plugin.refresh_subscriptions', {
          'autoInstall': false,
        }) as Map<String, dynamic>;
        invalidateDiscoverCaches();
        await refreshSnapshot();
        await refreshLogs();
        final okCnt = (res['refreshed'] as num?)?.toInt() ?? 0;
        final failCnt = (res['failed'] as num?)?.toInt() ?? 0;
        showToast(
          failCnt > 0
              ? '订阅刷新完成：更新 $okCnt 个插件，$failCnt 项失败'
              : (okCnt > 0 ? '订阅已刷新，已自动更新 $okCnt 个已装插件' : '全部订阅目录已是最新'),
        );
        if (activeSourceId != null) {
          await selectHomeSource(activeSourceId!);
        }
      } catch (e) {
        showToast('刷新订阅失败：$e');
      }
    });
  }

  /// Silent background auto-refresh for subscriptions every 6 hours (guarded against concurrent runs).
  Future<void> autoRefreshSubscriptionsIfNeeded() async {
    if (core == null ||
        _disposed ||
        !settings.autoRefreshSubscriptions ||
        subscriptions.isEmpty ||
        _autoRefreshingSubs ||
        importingSource) {
      return;
    }
    const sixHoursMs = 6 * 60 * 60 * 1000;
    final nowMs = DateTime.now().millisecondsSinceEpoch;
    if (settings.lastAutoRefreshSubsMs > 0 && nowMs - settings.lastAutoRefreshSubsMs < sixHoursMs) {
      return;
    }
    _autoRefreshingSubs = true;
    try {
      await core!.invoke('plugin.refresh_subscriptions', {'autoInstall': false});
      if (!_disposed) {
        await refreshSnapshot();
      }
    } catch (_) {
      // Silent background refresh
    } finally {
      _autoRefreshingSubs = false;
    }
  }

  Future<void> checkPluginUpdates({bool silent = false}) async {
    if (core == null || checkingPluginUpdates) return;
    checkingPluginUpdates = true;
    notifyListeners();
    try {
      final res = await core!.invoke('plugin.check_updates');
      if (_disposed) return;
      final list = (res is List)
          ? res
              .whereType<Map>()
              .map((e) => PluginUpdateItem.fromJson(Map<String, dynamic>.from(e)))
              .where((u) => u.id.isNotEmpty && u.downloadUrl.isNotEmpty)
              .toList()
          : const <PluginUpdateItem>[];
      pluginUpdates = {for (final u in list) u.id: u};
      if (!silent) {
        showToast(list.isEmpty ? '所有插件均已是最新版本' : '检测到 ${list.length} 个插件有新版本');
      }
    } catch (e) {
      if (!silent && !_disposed) {
        showToast('检查插件更新失败：$e');
      }
    } finally {
      if (!_disposed) {
        checkingPluginUpdates = false;
        notifyListeners();
      }
    }
  }

  Future<bool> updateSinglePlugin(PluginUpdateItem item) async {
    if (core == null || item.downloadUrl.isEmpty) return false;
    try {
      await core!.invoke('plugin.install_subscription_entry', {'url': item.downloadUrl});
      pluginUpdates = Map<String, PluginUpdateItem>.from(pluginUpdates)..remove(item.id);
      invalidateDiscoverCaches();
      await refreshSnapshot();
      await refreshLogs();
      showToast('已更新「${item.name}」至 v${item.latestVersion}');
      return true;
    } catch (e) {
      showToast('更新「${item.name}」失败：$e');
      return false;
    }
  }

  Future<void> updateAllPlugins() async {
    if (core == null || updatingAllPlugins || pluginUpdates.isEmpty) return;
    updatingAllPlugins = true;
    notifyListeners();
    int ok = 0;
    int fail = 0;
    try {
      final targets = pluginUpdates.values.toList();
      final remaining = Map<String, PluginUpdateItem>.from(pluginUpdates);
      for (final item in targets) {
        try {
          await core!.invoke('plugin.install_subscription_entry', {'url': item.downloadUrl});
          remaining.remove(item.id);
          ok++;
        } catch (_) {
          fail++;
        }
      }
      pluginUpdates = remaining;
      invalidateDiscoverCaches();
      await refreshSnapshot();
      await refreshLogs();
      showToast(fail > 0 ? '批量更新完成：成功 $ok 个，失败 $fail 个' : '已一键更新全部 $ok 个插件');
    } finally {
      if (!_disposed) {
        updatingAllPlugins = false;
        notifyListeners();
      }
    }
  }

  Future<void> reloadPluginRuntime() async {
    if (core == null) return;
    try {
      final res = await core!.invoke('plugin.reload_runtime') as Map<String, dynamic>;
      invalidateDiscoverCaches();
      await refreshSnapshot();
      await refreshLogs();
      showToast('已重载插件运行时（${res['pluginCount'] ?? plugins.length} 个插件）');
    } catch (e) {
      showToast('重载插件运行时失败：$e');
    }
  }

  Future<void> clearCoverImageCache() async {
    try {
      PaintingBinding.instance.imageCache.clear();
      PaintingBinding.instance.imageCache.clearLiveImages();
      int removedItems = 0;
      if (core != null) {
        final res = await core!.invoke('proxy.clear_image_cache');
        if (res is Map) {
          removedItems = (res['removedItems'] as num?)?.toInt() ?? 0;
        }
      }
      prebufferedEpisodeKeys.clear();
      showToast(removedItems > 0 ? '已清空封面缓存与代理缓存（释放 $removedItems 项）' : '已清空封面缓存');
    } catch (e) {
      showToast('清空封面缓存失败：$e');
    }
  }

  String _formatBackupSummary(dynamic res) {
    if (res is! Map) return '备份导入完成';
    final parts = <String>[];
    final p = (res['plugins'] as num?)?.toInt() ?? 0;
    final sub = (res['subscriptions'] as num?)?.toInt() ?? 0;
    final h = (res['history'] as num?)?.toInt() ?? 0;
    final f = (res['favorites'] as num?)?.toInt() ?? 0;
    final c = (res['cmsSites'] as num?)?.toInt() ?? 0;
    final m = (res['musicPlugins'] as num?)?.toInt() ?? 0;
    if (p > 0) parts.add('插件 $p 个');
    if (sub > 0) parts.add('订阅 $sub 个');
    if (h > 0) parts.add('历史 $h 条');
    if (f > 0) parts.add('收藏 $f 部');
    if (c > 0) parts.add('采集站 $c 个');
    if (m > 0) parts.add('音乐/NAS $m 个');
    return parts.isEmpty ? '已恢复备份配置与偏好' : '备份恢复成功：${parts.join(" · ")}';
  }

  Future<bool> _looksLikeBackupFile(String filePath) async {
    try {
      final f = File(filePath);
      final raf = await f.open();
      try {
        final head = await raf.read(256);
        if (head.length >= 5 &&
            head[0] == 0x49 &&
            head[1] == 0x44 &&
            head[2] == 0x4A &&
            head[3] == 0x42 &&
            head[4] == 0x01) {
          return true;
        }
        final headText = String.fromCharCodes(
          head.where((b) => b >= 9 && b < 127),
        );
        return headText.contains('idjbackup-v1');
      } finally {
        await raf.close();
      }
    } catch (_) {
      return false;
    }
  }

  Future<bool> handleDroppedFile(String filePath) async {
    if (core == null) return false;
    final lower = filePath.toLowerCase();
    if (lower.endsWith('.mp4') ||
        lower.endsWith('.mkv') ||
        lower.endsWith('.mov') ||
        lower.endsWith('.ts') ||
        lower.endsWith('.flv')) {
      await playLocalFile(filePath);
      return true;
    }
    final isBackup =
        lower.endsWith('.idjbackup') || await _looksLikeBackupFile(filePath);
    final fileName = filePath.split(Platform.pathSeparator).last;
    var ok = false;
    await _runImportTask('正在导入本地文件 $fileName…', () async {
      try {
        if (isBackup) {
          final res = await core!.invoke('backup.import_file', {
            'path': filePath,
          });
          invalidateDiscoverCaches();
          musicHubLoaded = false;
          await refreshSnapshot();
          await refreshLogs();
          if (activeSourceId == null && videoSources.isNotEmpty) {
            await selectHomeSource(videoSources.first.$1);
          }
          showToast(_formatBackupSummary(res));
        } else if (lower.endsWith('.idjplugin') ||
            lower.endsWith('.json') ||
            lower.endsWith('.txt')) {
          final result = await core!.invoke('plugin.install_file', {
            'path': filePath,
          }) as Map<String, dynamic>;
          await _finishPluginImport(result);
        } else if (lower.endsWith('.js')) {
          final script = await File(filePath).readAsString();
          final proto =
              script.contains('globalThis.lx') || script.contains('lx.on')
              ? 'lx'
              : 'musicfree';
          await core!.invoke('music.import_script', {
            'script': script,
            'protocol': proto,
          });
          await refreshSnapshot();
          showToast('已导入音乐脚本 ($proto)');
        } else if (lower.endsWith('.m3u') || lower.endsWith('.m3u8')) {
          final content = await File(filePath).readAsString();
          final res = await core!.invoke('tvbox.import_m3u', {
            'content': content,
            'name': fileName,
            'origin': 'file',
          }) as Map<String, dynamic>;
          await _ensureTvboxEnabled();
          await refreshSnapshot();
          showToast(_tvboxImportToast(res));
        } else if (lower.endsWith('.json') || lower.endsWith('.txt')) {
          final content = await File(filePath).readAsString();
          if (content.contains('"searchApi"') && content.contains('"lines"')) {
            await core!.invoke('music.import_script', {
              'script': content,
              'protocol': 'qingtin',
            });
            await refreshSnapshot();
            musicHubLoaded = false;
            showToast('已导入青听音频源');
          } else if (_looksLikeTvboxOrLive(content)) {
            final res = await core!.invoke('tvbox.import_json', {
              'content': content,
              'name': fileName,
              'origin': 'file',
            }) as Map<String, dynamic>;
            await _ensureTvboxEnabled();
            invalidateDiscoverCaches();
            await refreshSnapshot();
            showToast(_tvboxImportToast(res));
          } else {
            await core!.invoke('plugin.install_text', {
              'text': content,
              'originUrl': filePath,
            });
            invalidateDiscoverCaches();
            await refreshSnapshot();
            if (activeSourceId == null && videoSources.isNotEmpty) {
              await selectHomeSource(videoSources.first.$1);
            }
            showToast('已安装插件 JSON');
          }
        } else {
          showToast('不支持的文件类型：$fileName');
          return;
        }
        ok = true;
      } catch (e) {
        showToast('处理文件失败：$e');
      }
    });
    return ok;
  }

  Future<void> _finishPluginImport(Map<String, dynamic> result) async {
    invalidateDiscoverCaches();
    musicHubLoaded = false;
    await refreshSnapshot();
    await refreshLogs();
    if (activeSourceId == null && videoSources.isNotEmpty) {
      await selectHomeSource(videoSources.first.$1);
    }
    showToast(pluginImportSummary(result));
  }

  bool _looksLikeTvboxOrLive(String text) {
    final t = text.trim();
    if (t.isEmpty || t.contains('"manifest"')) return false;
    return t.contains('#EXTM3U') ||
        t.contains('#EXTINF') ||
        t.contains('#genre#') ||
        t.contains('"sites"') ||
        t.contains('"lives"') ||
        t.contains('"pingtai"') ||
        t.contains('"zhubo"') ||
        t.contains('"storeHouse"') ||
        (t.contains('"urls"') && !t.contains('"plugins"'));
  }

  /// Toast text for a TVBox/live import result: distinguishes newly
  /// added entries from a config that was already imported (dedup
  /// added nothing, but the config is listed on the TVBox page).
  String _tvboxImportToast(Map<String, dynamic> res, {bool selectConfig = true}) {
    // A freshly imported config becomes the selected one on the TVBox
    // page, so its content is what shows next. Refreshing a config
    // keeps the current selection.
    final cfgId = res['config'] is Map ? (res['config']['id'] ?? '').toString() : '';
    if (selectConfig && cfgId.isNotEmpty && settings.tvboxConfigId != cfgId) {
      unawaited(updateSettings(settings.copyWith(tvboxConfigId: cfgId)));
    }
    final sites = (res['addedSites'] as num?)?.toInt() ?? 0;
    final lives = (res['addedLives'] as num?)?.toInt() ?? 0;
    final totalSites = (res['totalSites'] as num?)?.toInt() ?? sites;
    final totalLives = (res['totalLives'] as num?)?.toInt() ?? lives;
    final cfg = res['config'];
    final name = cfg is Map ? (cfg['name'] ?? '').toString().trim() : '';
    final label = name.isEmpty ? '配置' : '「$name」';
    final unsupported = (res['unsupportedSites'] as num?)?.toInt() ?? 0;
    final unsupportedNote = unsupported > 0 ? '，其中 $unsupported 个代码站点桌面端暂不支持（点播列表已标注）' : '';
    final added = <String>[
      if (sites > 0) '$sites 个站点',
      if (lives > 0) '$lives 个直播源',
    ];
    if (added.isNotEmpty) return '已导入$label，新增 ${added.join(" · ")}$unsupportedNote';
    final totals = <String>[
      if (totalSites > 0) '$totalSites 个站点',
      if (totalLives > 0) '$totalLives 个直播源',
    ];
    return '该配置已导入$label${totals.isEmpty ? '' : '（共 ${totals.join(" · ")}）'}$unsupportedNote，已在 TVBox 页列表中显示';
  }

  Future<void> _ensureTvboxEnabled() async {
    if (!settings.enableTvbox) {
      await updateSettings(settings.copyWith(enableTvbox: true));
    }
  }

  Future<bool> importLiveUrl(String rawUrl, {String name = ''}) async {
    final url = rawUrl.trim();
    if (url.isEmpty || core == null) return false;
    bool ok = false;
    await _runImportTask('正在解析直播源 / TVBox 配置…', () async {
      try {
        final res = await core!.invoke('tvbox.import_json', {
          'url': url,
          'origin': 'url',
          if (name.trim().isNotEmpty) 'name': name.trim(),
        }) as Map<String, dynamic>;
        await _ensureTvboxEnabled();
        invalidateDiscoverCaches();
        await refreshSnapshot();
        await refreshLogs();
        showToast(_tvboxImportToast(res));
        ok = true;
      } catch (e) {
        showToast('导入直播源失败：$e');
      }
    });
    return ok;
  }

  Future<bool> loadLiveSource(String id, {bool silent = false}) async {
    if (core == null || id.isEmpty) return false;
    try {
      await core!.invoke('tvbox.load_live', {'id': id});
      await refreshSnapshot();
      return true;
    } catch (e) {
      if (!silent) showToast('加载直播频道失败：$e');
      return false;
    }
  }

  Future<bool> installPluginText(String text) async {
    if (core == null || text.trim().isEmpty) return false;
    bool ok = false;
    await _runImportTask('正在解析并安装粘贴内容…', () async {
      try {
        final trimmed = text.trim();
        if (trimmed.contains('#EXTM3U') || trimmed.contains('#genre#')) {
          final res = await core!.invoke('tvbox.import_m3u', {
            'content': trimmed,
            'name': '粘贴直播列表',
            'origin': 'paste',
          }) as Map<String, dynamic>;
          await _ensureTvboxEnabled();
          showToast(_tvboxImportToast(res));
        } else if (_looksLikeTvboxOrLive(trimmed)) {
          final res = await core!.invoke('tvbox.import_json', {
            'content': trimmed,
            'origin': 'paste',
          }) as Map<String, dynamic>;
          await _ensureTvboxEnabled();
          showToast(_tvboxImportToast(res));
        } else {
          final result = await core!.invoke('plugin.install_text', {
            'text': trimmed,
            'originUrl': 'paste',
          }) as Map<String, dynamic>;
          showToast(pluginImportSummary(result));
        }
        invalidateDiscoverCaches();
        musicHubLoaded = false;
        await refreshSnapshot();
        await refreshLogs();
        if (activeSourceId == null && videoSources.isNotEmpty) {
          await selectHomeSource(videoSources.first.$1);
        }
        ok = true;
      } catch (e) {
        showToast('解析失败：$e');
      }
    });
    return ok;
  }

  Future<bool> importLiveText(String content, {String name = ''}) async {
    if (core == null || content.trim().isEmpty) return false;
    try {
      final trimmed = content.trim();
      final res = await core!.invoke('tvbox.import_json', {
        'content': trimmed,
        'origin': 'paste',
        if (name.trim().isNotEmpty) 'name': name.trim(),
      }) as Map<String, dynamic>;
      await _ensureTvboxEnabled();
      showToast(_tvboxImportToast(res));
      await refreshSnapshot();
      return true;
    } catch (e) {
      showToast('导入直播源失败：$e');
      return false;
    }
  }

  Future<void> removeLiveSource(String id) async {
    if (core == null) return;
    try {
      await core!.invoke('tvbox.remove_live', {'id': id});
      await refreshSnapshot();
      showToast('已移除直播源');
    } catch (e) {
      showToast('移除失败：$e');
    }
  }

  Future<void> removeTvboxConfig(String id) async {
    if (core == null) return;
    try {
      final res = await core!.invoke('tvbox.remove_config', {'id': id}) as Map<String, dynamic>;
      await refreshSnapshot();
      final sites = (res['removedSites'] as num?)?.toInt() ?? 0;
      final lives = (res['removedLives'] as num?)?.toInt() ?? 0;
      final parts = <String>[
        if (sites > 0) '$sites 个站点',
        if (lives > 0) '$lives 个直播源',
      ];
      showToast(
        id == kTvboxLegacyConfigId
            ? '已清除旧数据${parts.isEmpty ? '' : '（${parts.join(" · ")}）'}'
            : '已删除该配置${parts.isEmpty ? '' : '及其 ${parts.join(" · ")}'}',
      );
    } catch (e) {
      showToast('删除失败：$e');
    }
  }

  Future<void> refreshTvboxConfig(String id) async {
    if (core == null) return;
    try {
      final res = await core!.invoke('tvbox.refresh_config', {'id': id})
          as Map<String, dynamic>;
      invalidateDiscoverCaches();
      await refreshSnapshot();
      showToast(_tvboxImportToast(res, selectConfig: false));
    } catch (e) {
      showToast('刷新配置失败：$e');
    }
  }

  Future<bool> addMacCmsSite({
    required String name,
    required String api,
    bool adult = false,
  }) async {
    if (core == null) return false;
    try {
      await core!.invoke('maccms.add', {
        'name': name.trim(),
        'api': api.trim(),
        'adult': adult,
      });
      if (!settings.enableMaccms) {
        await updateSettings(settings.copyWith(enableMaccms: true));
      }
      await refreshSnapshot();
      showToast('已添加采集站');
      return true;
    } catch (e) {
      showToast('添加采集站失败：$e');
      return false;
    }
  }

  Future<void> toggleMacCmsSite(String key, bool enabled) async {
    if (core == null) return;
    await core!.invoke('maccms.toggle', {'key': key, 'enabled': enabled});
    await refreshSnapshot();
  }

  Future<void> removeMacCmsSite(String key) async {
    if (core == null) return;
    await core!.invoke('maccms.remove', {'key': key});
    await refreshSnapshot();
    showToast('已移除采集站');
  }

  Future<void> updatePluginSettings(
    String id,
    Map<String, String> values,
  ) async {
    if (core == null) return;
    try {
      await core!.invoke('plugin.update_settings', {
        'id': id,
        'settings': values,
      });
      invalidateDiscoverCaches();
      await refreshSnapshot();
      showToast('插件参数已保存');
    } catch (e) {
      showToast('保存参数失败：$e');
    }
  }

  bool _pluginAlreadyAllowsHost(String pluginId, String host) {
    final p = plugins.where((x) => x.id == pluginId).firstOrNull;
    if (p == null) return false;
    final allRules = <String>[
      ...p.httpDomains,
      ...p.mediaDomains,
      ...p.extraDomains,
    ];
    final h = host.toLowerCase();
    for (final raw in allRules) {
      final r = raw.trim().toLowerCase();
      if (r.startsWith('*.')) {
        final suffix = r.substring(2);
        if (h == suffix || h.endsWith('.$suffix')) return true;
      } else if (h == r) {
        return true;
      }
    }
    return false;
  }

  String _pluginDisplayName(String pluginId) {
    final p = plugins.where((x) => x.id == pluginId).firstOrNull;
    return p?.name ?? pluginId;
  }

  void _clearDomainAuthDenials(String pluginId) {
    final prefix = '$pluginId#';
    _deniedDomainAuthUntil.removeWhere((k, _) => k.startsWith(prefix));
  }

  Future<bool> requestPluginDomainAuth(String pluginId, String rawHost) =>
      requestPluginDomainsAuth(pluginId, [rawHost]);

  /// One prompt authorizing every newly discovered line domain of a plugin
  /// (subscription plugins often rotate several mirror domains at once).
  /// Granted rules persist per-plugin via `plugin.add_domain` (extra_domains,
  /// removable in plugin management); the caller retries the failed call.
  Future<bool> requestPluginDomainsAuth(
    String pluginId,
    List<String> rawHosts,
  ) async {
    if (core == null) return false;
    final hosts = <String>[];
    for (final raw in rawHosts) {
      final host = raw.trim().toLowerCase();
      if (host.isEmpty || !host.contains('.') || hosts.contains(host)) {
        continue;
      }
      if (!_pluginAlreadyAllowsHost(pluginId, host)) hosts.add(host);
    }
    if (hosts.isEmpty) return true;

    final now = DateTime.now();
    final pendingHosts = hosts.where((h) {
      final until = _deniedDomainAuthUntil['$pluginId#$h'];
      return until == null || !until.isAfter(now);
    }).toList();
    if (pendingHosts.isEmpty) return false;

    final key = '$pluginId#${pendingHosts.join(',')}';
    final existing = _inflightDomainAuth[key];
    if (existing != null) {
      return await existing;
    }

    final completer = Completer<bool>();
    _inflightDomainAuth[key] = completer.future;

    final prev = _domainDialogSerial;
    final releaseGate = Completer<void>();
    _domainDialogSerial = releaseGate.future;

    () async {
      try {
        await prev;
        await refreshSnapshot();
        final stillPending = pendingHosts
            .where((h) => !_pluginAlreadyAllowsHost(pluginId, h))
            .toList();
        if (stillPending.isEmpty) {
          completer.complete(true);
          return;
        }
        final decisionCompleter = Completer<List<String>?>();
        pendingDomainAuth = PendingDomainAuthRequest(
          pluginId: pluginId,
          pluginName: _pluginDisplayName(pluginId),
          host: stillPending.first,
          hosts: stillPending,
          wildcard: stillPending.length == 1
              ? AppController.suggestedWildcardDomain(stillPending.first)
              : null,
          finish: (chosenRules) {
            if (!decisionCompleter.isCompleted) {
              decisionCompleter.complete(chosenRules);
            }
          },
        );
        notifyListeners();

        final chosen = await decisionCompleter.future.timeout(
          const Duration(seconds: 60),
          onTimeout: () => null,
        );
        pendingDomainAuth = null;
        notifyListeners();

        if (chosen != null && chosen.isNotEmpty) {
          for (final rule in chosen) {
            await core!.invoke('plugin.add_domain', {
              'id': pluginId,
              'domain': rule,
            });
          }
          _clearDomainAuthDenials(pluginId);
          invalidateDiscoverCaches();
          await refreshSnapshot();
          showToast(
            chosen.length == 1
                ? '已授权域名：${chosen.first}'
                : '已授权 ${chosen.length} 个新线路域名',
          );
          completer.complete(true);
        } else {
          final until = DateTime.now().add(const Duration(seconds: 60));
          for (final h in stillPending) {
            _deniedDomainAuthUntil['$pluginId#$h'] = until;
          }
          completer.complete(false);
        }
      } catch (_) {
        pendingDomainAuth = null;
        notifyListeners();
        if (!completer.isCompleted) completer.complete(false);
      } finally {
        _inflightDomainAuth.remove(key);
        if (!releaseGate.isCompleted) releaseGate.complete();
      }
    }();

    return completer.future;
  }

  void resolvePendingDomainAuth(List<String>? chosenRules) {
    final req = pendingDomainAuth;
    if (req == null) return;
    req.finish(chosenRules);
  }

  Future<bool> addPluginExtraDomain(String id, String domain) async {
    if (core == null || domain.trim().isEmpty) return false;
    try {
      await core!.invoke('plugin.add_domain', {
        'id': id,
        'domain': domain.trim(),
      });
      _clearDomainAuthDenials(id);
      await refreshSnapshot();
      showToast('已授权域名：${domain.trim()}');
      return true;
    } catch (e) {
      showToast('添加域名失败：$e');
      return false;
    }
  }

  Future<void> removePluginExtraDomain(String id, String domain) async {
    if (core == null) return;
    try {
      await core!.invoke('plugin.remove_domain', {'id': id, 'domain': domain});
      _clearDomainAuthDenials(id);
      await refreshSnapshot();
      showToast('已移除域名：$domain');
    } catch (e) {
      showToast('移除域名失败：$e');
    }
  }

  Future<void> togglePlugin(String id, bool enabled) async {
    if (core == null) return;
    await core!.invoke('plugin.toggle', {'id': id, 'enabled': enabled});
    invalidateDiscoverCaches();
    await refreshSnapshot();
  }

  Future<void> togglePluginsBatch(Iterable<String> ids, bool enabled) async {
    if (core == null) return;
    final list = ids.toSet().toList();
    if (list.isEmpty) return;
    int changed = 0;
    for (final id in list) {
      try {
        await core!.invoke('plugin.toggle', {'id': id, 'enabled': enabled});
        changed++;
      } catch (_) {}
    }
    invalidateDiscoverCaches();
    await refreshSnapshot();
    showToast(enabled ? '已批量启用 $changed 个插件' : '已批量停用 $changed 个插件');
  }

  Future<void> removePlugin(String id) async {
    if (core == null) return;
    await core!.invoke('plugin.remove', {'id': id});
    if (activeSourceId == id) {
      activeSourceId = null;
      homeItems = [];
      homeCategories = [];
    }
    invalidateDiscoverCaches();
    await refreshSnapshot();
    showToast('已移除插件');
  }

  Future<void> removePluginsBatch(Iterable<String> ids) async {
    if (core == null) return;
    final list = ids.toSet().toList();
    if (list.isEmpty) return;
    int removed = 0;
    for (final id in list) {
      try {
        await core!.invoke('plugin.remove', {'id': id});
        if (activeSourceId == id) {
          activeSourceId = null;
          homeItems = [];
          homeCategories = [];
        }
        removed++;
      } catch (_) {}
    }
    invalidateDiscoverCaches();
    await refreshSnapshot();
    showToast('已批量卸载 $removed 个插件');
  }

  Future<void> clearPluginData(String id) async {
    if (core == null) return;
    await core!.invoke('plugin.clear_data', {'id': id});
    invalidateDiscoverCaches();
    await refreshSnapshot();
    showToast('已清空该插件缓存与登录态');
  }

  Future<void> testPlugin(String id) async {
    if (core == null) return;
    try {
      final res = await core!.invoke('plugin.test', {
        'pluginId': id,
      }) as Map<String, dynamic>;
      await refreshSnapshot();
      await refreshLogs();
      showToast('测试通过：${res['itemCount']} 条内容 (${res['latencyMs']}ms)');
    } catch (e) {
      await refreshLogs();
      showToast('测试失败：$e');
    }
  }

  Future<void> fetchSuggestions(String keyword) async {
    final q = keyword.trim();
    if (core == null || q.isEmpty) {
      searchSuggestions = [];
      notifyListeners();
      return;
    }
    try {
      final res = await core!.invoke('plugin.suggestions', {
        'keyword': q,
        'limit': 6,
      }) as Map<String, dynamic>;
      searchSuggestions = ((res['items'] as List?) ?? const [])
          .map((e) => MediaItem.fromJson(Map<String, dynamic>.from(e as Map)))
          .toList();
      notifyListeners();
    } catch (_) {}
  }

  void openSearch(String query, {String? pluginId}) {
    final trimmed = query.trim();
    final validPid =
        (pluginId != null &&
            pluginId.isNotEmpty &&
            videoOnlyPlugins.any((p) => p.id == pluginId && p.hasCap('search')))
        ? pluginId
        : '';
    searchQuery = trimmed;
    searchPluginId = validPid;
    commandPaletteOpen = true;
    notifyListeners();
    if (trimmed.isNotEmpty) {
      searchAllMedia(trimmed, pluginId: validPid);
    } else {
      ensureHotSearchLoaded();
    }
  }

  void setSearchPluginFilter(String pluginId) {
    if (searchPluginId == pluginId) return;
    searchPluginId = pluginId;
    notifyListeners();
    if (searchQuery.trim().isNotEmpty) {
      searchAllMedia(searchQuery, pluginId: pluginId);
    }
  }

  Future<void> ensureHotSearchLoaded() async {
    if (hotSearchItems.isNotEmpty || core == null) return;
    if (homeItems.isNotEmpty) {
      hotSearchItems = homeItems.take(12).toList();
      notifyListeners();
      return;
    }
    final p = rankCapablePlugins.firstOrNull;
    if (p == null) return;
    try {
      final h = await core!.invoke('plugin.home', {
        'pluginId': p.id,
      }) as Map<String, dynamic>;
      final items = ((h['items'] as List?) ?? const [])
          .map((e) => MediaItem.fromJson(Map<String, dynamic>.from(e as Map)))
          .take(12)
          .toList();
      if (items.isNotEmpty) {
        hotSearchItems = items;
        notifyListeners();
      }
    } catch (_) {}
  }

  Future<void> searchAllMedia(
    String keyword, {
    String? pluginId,
    bool loadMore = false,
  }) async {
    var q = keyword.trim();
    if (core == null || q.isEmpty) return;
    var pid = pluginId ?? searchPluginId;

    // Support `@片源名 关键词` inline syntax
    if (q.startsWith('@') && q.contains(' ')) {
      final sp = q.indexOf(' ');
      final token = q.substring(1, sp).trim().toLowerCase();
      final rest = q.substring(sp + 1).trim();
      if (token.isNotEmpty && rest.isNotEmpty) {
        final matchSrc = allVideoSources.where((s) {
          final disp = displaySourceName(s.$1, s.$2).toLowerCase();
          return disp.contains(token) ||
              s.$2.toLowerCase().contains(token) ||
              s.$1.toLowerCase().contains(token);
        }).firstOrNull;
        if (matchSrc != null) {
          pid = matchSrc.$1;
          q = rest;
        }
      }
    }

    if (loadMore && (loadingMoreSearch || !searchHasMore)) return;

    searchQuery = q;
    searchPluginId = pid;
    if (loadMore) {
      loadingMoreSearch = true;
    } else {
      searchingMedia = true;
      searchPage = 1;
      searchNextCursor = null;
      searchHasMore = false;
      searchResults = [];
    }
    notifyListeners();
    try {
      final page = loadMore ? searchPage + 1 : 1;
      if (pid.startsWith('folder:')) {
        final fid = pid.substring('folder:'.length);
        final folder = settings.homeFolders
            .where((f) => f.id == fid)
            .firstOrNull;
        final memberIds = folder?.sourceKeys ?? const <String>[];
        final merged = <MediaItem>[];
        final seen = searchResults.map((e) => e.sid).toSet();
        var anyMore = false;
        await Future.wait(
          memberIds.map((mid) async {
            try {
              final r = await core!.invoke('plugin.search', {
                'keyword': q,
                'pluginId': mid,
                'page': page,
              }) as Map<String, dynamic>;
              final list = ((r['items'] as List?) ?? const [])
                  .map(
                    (e) =>
                        MediaItem.fromJson(Map<String, dynamic>.from(e as Map)),
                  )
                  .toList();
              if (r['hasMore'] == true && list.isNotEmpty) anyMore = true;
              for (final it in list) {
                if (seen.add(it.sid)) merged.add(it);
              }
            } catch (_) {}
          }),
        );
        searchResults = loadMore ? [...searchResults, ...merged] : merged;
        searchHasMore = anyMore && merged.isNotEmpty;
        searchPage = page;
        searchNextCursor = null;
      } else {
        final res = await core!.invoke('plugin.search', {
          'keyword': q,
          'pluginId': pid,
          'page': page,
          if (loadMore &&
              searchNextCursor != null &&
              searchNextCursor!.isNotEmpty)
            'cursor': searchNextCursor,
        }) as Map<String, dynamic>;
        final fetched = ((res['items'] as List?) ?? const [])
            .map((e) => MediaItem.fromJson(Map<String, dynamic>.from(e as Map)))
            .toList();
        if (loadMore) {
          final seen = searchResults.map((e) => e.sid).toSet();
          final fresh = fetched.where((e) => !seen.contains(e.sid)).toList();
          searchResults = [...searchResults, ...fresh];
          searchHasMore = res['hasMore'] == true && fresh.isNotEmpty;
        } else {
          searchResults = fetched;
          searchHasMore = res['hasMore'] == true && fetched.isNotEmpty;
        }
        searchPage = page;
        searchNextCursor = res['nextCursor']?.toString();
      }
    } catch (e) {
      showToast('聚合搜索失败：$e');
    } finally {
      searchingMedia = false;
      loadingMoreSearch = false;
      notifyListeners();
    }
  }

  Future<void> toggleFavorite(MediaDetail detail) async {
    if (core == null) return;
    final fav = FavoriteMedia(
      sid: detail.sid,
      pluginId: detail.pluginId,
      title: detail.title,
      cover: detail.cover,
      updatedAtMs: DateTime.now().millisecondsSinceEpoch,
    );
    final res = await core!.invoke(
      'favorite.toggle',
      fav.toJson(),
    ) as Map<String, dynamic>;
    final added = res['favorited'] == true;
    unawaited(
      core!
          .invoke('plugin.account_set_favorite', {
            'pluginId': detail.pluginId,
            'id': detail.id,
            'seriesId': detail.id,
            'favorited': added,
          })
          .catchError((_) {}),
    );
    await refreshSnapshot();
    if (floatingVideoActive &&
        Platform.isMacOS &&
        activeDetail?.sid == detail.sid) {
      unawaited(
        AppController._floatingChannel
            .invokeMethod('updateFavorite', {'isFavorited': added})
            .catchError((_) {}),
      );
    }
    showToast(added ? '已加入收藏' : '已取消收藏');
  }

  Future<void> toggleFavoriteItem(MediaItem item) async {
    if (core == null) return;
    final fav = FavoriteMedia(
      sid: item.sid,
      pluginId: item.pluginId,
      title: item.title,
      cover: item.cover,
      updatedAtMs: DateTime.now().millisecondsSinceEpoch,
    );
    final res = await core!.invoke(
      'favorite.toggle',
      fav.toJson(),
    ) as Map<String, dynamic>;
    await refreshSnapshot();
    showToast(res['favorited'] == true ? '已加入收藏' : '已取消收藏');
  }

  Future<void> removeHistory(String sid) async {
    if (core == null) return;
    await core!.invoke('history.remove', {'sid': sid});
    await refreshSnapshot();
  }

  Future<void> clearHistory() async {
    if (core == null) return;
    await core!.invoke('history.clear');
    await refreshSnapshot();
    showToast('已清空观看历史');
  }

  bool isFavorited(String sid) => favorites.any((f) => f.sid == sid);

  Future<void> autoSyncWebDavOnLaunchIfNeeded() async {
    if (core == null || _disposed || webdavSyncing) return;
    final wd = settings.webdav;
    if (wd == null || wd['autoSync'] != true) return;
    final url = (wd['url'] ?? '').toString().trim();
    if (url.isEmpty) return;
    webdavSyncing = true;
    notifyListeners();
    try {
      await core!.invoke('sync.webdav_sync', {'config': wd});
      if (_disposed) return;
      invalidateDiscoverCaches();
      await refreshSnapshot();
      webdavStatusOk = true;
      webdavStatusMessage = '启动自动同步已完成';
    } catch (e) {
      if (!_disposed) {
        webdavStatusOk = false;
        webdavStatusMessage = '启动自动同步失败：${e.toString().replaceFirst(RegExp(r'^\[[^\]]+\]\s*'), '')}';
      }
    } finally {
      if (!_disposed) {
        webdavSyncing = false;
        notifyListeners();
      }
    }
  }

  Future<bool> testAndSaveWebDav(Map<String, dynamic> cfg) async {
    if (core == null || webdavSyncing) return false;
    webdavSyncing = true;
    notifyListeners();
    try {
      final res = await core!.invoke('sync.webdav_test', {'config': cfg, 'save': true}) as Map<String, dynamic>;
      if (_disposed) return false;
      await refreshSnapshot();
      await refreshLogs();
      final ms = (res['elapsedMs'] as num?)?.toInt() ?? 0;
      webdavStatusOk = true;
      webdavStatusMessage = '连接测试通过并已保存（${ms}ms）';
      showToast(webdavStatusMessage!);
      return true;
    } catch (e) {
      if (!_disposed) {
        final msg = e.toString().replaceFirst(RegExp(r'^\[[^\]]+\]\s*'), '');
        webdavStatusOk = false;
        webdavStatusMessage = '连接测试失败：$msg';
        showToast(webdavStatusMessage!);
      }
      return false;
    } finally {
      if (!_disposed) {
        webdavSyncing = false;
        notifyListeners();
      }
    }
  }

  Future<void> syncWebDav(Map<String, dynamic>? cfg) async {
    if (core == null || webdavSyncing) return;
    webdavSyncing = true;
    notifyListeners();
    try {
      await core!.invoke('sync.webdav_sync', {'config': cfg});
      if (_disposed) return;
      invalidateDiscoverCaches();
      await refreshSnapshot();
      await refreshLogs();
      webdavStatusOk = true;
      webdavStatusMessage = 'WebDAV 双向同步完成';
      showToast(webdavStatusMessage!);
    } catch (e) {
      if (!_disposed) {
        final msg = e.toString().replaceFirst(RegExp(r'^\[[^\]]+\]\s*'), '');
        webdavStatusOk = false;
        webdavStatusMessage = '同步失败：$msg';
        showToast(webdavStatusMessage!);
      }
    } finally {
      if (!_disposed) {
        webdavSyncing = false;
        notifyListeners();
      }
    }
  }

  Future<void> pushWebDav(Map<String, dynamic>? cfg) async {
    if (core == null || webdavSyncing) return;
    webdavSyncing = true;
    notifyListeners();
    try {
      await core!.invoke('sync.webdav_push', {'config': cfg});
      if (_disposed) return;
      await refreshSnapshot();
      await refreshLogs();
      webdavStatusOk = true;
      webdavStatusMessage = '已将本机配置仅上传至 WebDAV';
      showToast(webdavStatusMessage!);
    } catch (e) {
      if (!_disposed) {
        final msg = e.toString().replaceFirst(RegExp(r'^\[[^\]]+\]\s*'), '');
        webdavStatusOk = false;
        webdavStatusMessage = '上传失败：$msg';
        showToast(webdavStatusMessage!);
      }
    } finally {
      if (!_disposed) {
        webdavSyncing = false;
        notifyListeners();
      }
    }
  }

  Future<void> pullWebDav(Map<String, dynamic>? cfg) async {
    if (core == null || webdavSyncing) return;
    webdavSyncing = true;
    notifyListeners();
    try {
      await core!.invoke('sync.webdav_pull', {'config': cfg});
      if (_disposed) return;
      invalidateDiscoverCaches();
      await refreshSnapshot();
      await refreshLogs();
      webdavStatusOk = true;
      webdavStatusMessage = '已按云端优先完成拉取恢复';
      showToast(webdavStatusMessage!);
    } catch (e) {
      if (!_disposed) {
        final msg = e.toString().replaceFirst(RegExp(r'^\[[^\]]+\]\s*'), '');
        webdavStatusOk = false;
        webdavStatusMessage = '拉取失败：$msg';
        showToast(webdavStatusMessage!);
      }
    } finally {
      if (!_disposed) {
        webdavSyncing = false;
        notifyListeners();
      }
    }
  }

  Future<void> clearWebDavConfig() async {
    if (core == null || webdavSyncing) return;
    webdavSyncing = true;
    notifyListeners();
    try {
      await core!.invoke('sync.webdav_clear');
      if (_disposed) return;
      await refreshSnapshot();
      await refreshLogs();
      webdavStatusOk = null;
      webdavStatusMessage = '已清除 WebDAV 配置与本地基线';
      showToast(webdavStatusMessage!);
    } catch (e) {
      if (!_disposed) {
        showToast('清除配置失败：$e');
      }
    } finally {
      if (!_disposed) {
        webdavSyncing = false;
        notifyListeners();
      }
    }
  }
}
