part of '../plugins_screen.dart';

extension _PluginsScreenSourcesExt on _PluginsScreenState {
  Widget _buildBatchDockBar(IdjColors c, AppController ctrl) {
    final filteredIds = _filteredPlugins(ctrl).map((e) => e.id).toSet();
    final allFilteredSelected = filteredIds.isNotEmpty && filteredIds.every(_selectedIds.contains);
    final count = _selectedIds.length;

    return YMDockSurface(
      radius: 999,
      padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Text(
            '已选 $count 个',
            style: TextStyle(
              color: c.text,
              fontSize: 13,
              fontWeight: FontWeight.w800,
              fontFamily: IdjFonts.mono,
              fontFamilyFallback: IdjFonts.monoFallback,
            ),
          ),
          const SizedBox(width: 10),
          YMAsyncButton(
            label: allFilteredSelected ? '取消全选' : '全选当前 (${filteredIds.length})',
            height: 30,
            padding: const EdgeInsets.symmetric(horizontal: 10),
            onPressed: () async {
              _rebuild(() {
                if (allFilteredSelected) {
                  _selectedIds.removeAll(filteredIds);
                } else {
                  _selectedIds.addAll(filteredIds);
                }
              });
            },
          ),
          const SizedBox(width: 8),
          YMAsyncButton(
            label: '批量启用',
            focused: count > 0,
            height: 30,
            padding: const EdgeInsets.symmetric(horizontal: 11),
            onPressed: count == 0
                ? null
                : () async {
                    final ids = Set<String>.from(_selectedIds);
                    await ctrl.togglePluginsBatch(ids, true);
                    if (mounted) _rebuild(() => _selectedIds.clear());
                  },
          ),
          const SizedBox(width: 6),
          YMAsyncButton(
            label: '批量停用',
            height: 30,
            padding: const EdgeInsets.symmetric(horizontal: 11),
            onPressed: count == 0
                ? null
                : () async {
                    final ids = Set<String>.from(_selectedIds);
                    await ctrl.togglePluginsBatch(ids, false);
                    if (mounted) _rebuild(() => _selectedIds.clear());
                  },
          ),
          const SizedBox(width: 6),
          MouseRegion(
            cursor: count > 0 ? SystemMouseCursors.click : SystemMouseCursors.basic,
            child: GestureDetector(
              onTap: count == 0
                  ? null
                  : () async {
                      final ids = Set<String>.from(_selectedIds);
                      final ok = await _confirmDangerDialog(
                        c: c,
                        title: '批量卸载 ${ids.length} 个插件？',
                        message: '此操作会移除所选插件包及其本地缓存/登录态，可随时重新安装。',
                      );
                      if (!ok) return;
                      await ctrl.removePluginsBatch(ids);
                      if (mounted) {
                        _rebuild(() {
                          _selectedIds.clear();
                          _batchMode = false;
                        });
                      }
                    },
              child: Container(
                height: 30,
                padding: const EdgeInsets.symmetric(horizontal: 12),
                alignment: Alignment.center,
                decoration: BoxDecoration(
                  color: count > 0 ? c.danger.withValues(alpha: 0.16) : c.elevated,
                  borderRadius: BorderRadius.circular(999),
                  border: Border.all(color: count > 0 ? c.danger.withValues(alpha: 0.5) : c.hairline),
                ),
                child: Text(
                  '批量卸载',
                  style: TextStyle(color: count > 0 ? c.danger : c.tertiary, fontSize: 12, fontWeight: FontWeight.w700),
                ),
              ),
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildSubscriptionsMode(IdjColors c, AppController ctrl) {
    final q = _subSearch.trim().toLowerCase();
    final filtered = ctrl.subscriptions.where((s) {
      if (q.isEmpty) return true;
      // Search by name only; subscription URLs are never shown or matched.
      return s.displayName.toLowerCase().contains(q);
    }).toList();
    final failedCount = ctrl.subscriptions.where((s) => s.hasError).length;

    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        // Auto-Refresh Subscription Toggle Card
        Container(
          padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
          decoration: BoxDecoration(
            color: c.surface,
            borderRadius: BorderRadius.circular(14),
            border: Border.all(color: c.hairline),
          ),
          child: Row(
            children: [
              Container(
                width: 32,
                height: 32,
                decoration: BoxDecoration(color: c.accentSoft, borderRadius: BorderRadius.circular(9)),
                child: Icon(Icons.autorenew_rounded, color: c.accent, size: 17),
              ),
              const SizedBox(width: 12),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Row(
                      children: [
                        Text(
                          '自动更新订阅源',
                          style: TextStyle(color: c.text, fontSize: 13.5, fontWeight: FontWeight.w700),
                        ),
                        if (ctrl.settings.lastAutoRefreshSubsMs > 0) ...[
                          const SizedBox(width: 8),
                          Text(
                            '上次自动刷新：${_formatRelativeTime(ctrl.settings.lastAutoRefreshSubsMs)}',
                            style: TextStyle(color: c.tertiary, fontSize: 11),
                          ),
                        ],
                      ],
                    ),
                    const SizedBox(height: 2),
                    Text(
                      '启动或运行期间每 6 小时静默刷新一次，同步订阅目录并自动更新已装插件',
                      style: TextStyle(color: c.secondary, fontSize: 11.8),
                    ),
                  ],
                ),
              ),
              const SizedBox(width: 12),
              YMToggleSwitch(
                value: ctrl.settings.autoRefreshSubscriptions,
                onChanged: (v) => ctrl.updateSettings(ctrl.settings.copyWith(autoRefreshSubscriptions: v)),
              ),
            ],
          ),
        ),
        const SizedBox(height: 12),
        Row(
          children: [
            SizedBox(
              width: 280,
              height: 36,
              child: YMTextField(
                controller: _subSearchCtrl,
                placeholder: '搜索订阅名称…',
                leadingIcon: Icons.search_rounded,
                onChanged: (v) => _rebuild(() => _subSearch = v),
              ),
            ),
            if (_subSearch.isNotEmpty) ...[
              const SizedBox(width: 6),
              YMAsyncIconButton(
                icon: Icons.close_rounded,
                tooltip: '清空搜索',
                onPressed: () async {
                  _subSearchCtrl.clear();
                  _rebuild(() => _subSearch = '');
                },
              ),
            ],
            const Spacer(),
            if (failedCount > 0) ...[
              YMAsyncButton(
                label: '清理失效订阅 ($failedCount)',
                icon: Icons.delete_sweep_outlined,
                danger: true,
                height: 32,
                padding: const EdgeInsets.symmetric(horizontal: 11),
                onPressed: () async {
                  final ok = await _confirmDangerDialog(
                    c: c,
                    title: '清理 $failedCount 个失效订阅？',
                    message: '仅移除拉取失败的订阅记录，已安装的插件会保留。',
                    confirmLabel: '确认清理',
                  );
                  if (ok) await ctrl.removeFailedSubscriptions();
                },
              ),
              const SizedBox(width: 8),
            ],
            Text('共 ${filtered.length} 个订阅 · 添加后默认不安装，点开订阅勾选安装', style: TextStyle(color: c.tertiary, fontSize: 12)),
            const SizedBox(width: 10),
            YMAsyncButton(
              label: '添加订阅',
              icon: Icons.add_rounded,
              filled: true,
              height: 32,
              padding: const EdgeInsets.symmetric(horizontal: 12),
              onPressed: () => _openAddPluginModal(initialTab: 0),
            ),
          ],
        ),
        const SizedBox(height: 12),
        Expanded(
          child: ctrl.subscriptions.isEmpty
              ? _buildEmptyCard(
                  c,
                  icon: Icons.rss_feed_rounded,
                  title: '还没有添加任何插件订阅源',
                  subtitle: '添加一个 HTTPS 订阅链接（subscription.json）后，在订阅中勾选需要安装的插件。',
                  actionLabel: '添加订阅地址',
                  onAction: () => _openAddPluginModal(initialTab: 0),
                )
              : filtered.isEmpty
              ? _buildEmptyCard(
                  c,
                  icon: Icons.search_off_rounded,
                  title: '没有匹配的订阅源',
                  subtitle: '请更换搜索关键词。',
                  actionLabel: '清空搜索',
                  onAction: () async {
                    _subSearchCtrl.clear();
                    _rebuild(() => _subSearch = '');
                  },
                )
              : ListView.separated(
                  padding: const EdgeInsets.only(bottom: 72),
                  itemCount: filtered.length,
                  separatorBuilder: (_, _) => const SizedBox(height: 8),
                  itemBuilder: (context, index) {
                    final sub = filtered[index];
                    return Container(
                      decoration: BoxDecoration(
                        color: c.surface,
                        borderRadius: BorderRadius.circular(14),
                        border: Border.all(color: sub.hasError ? c.danger.withValues(alpha: 0.45) : c.hairline),
                      ),
                      child: Material(
                        color: Colors.transparent,
                        child: InkWell(
                          borderRadius: BorderRadius.circular(14),
                          onTap: () => showDialog<void>(
                            context: context,
                            builder: (_) => _SubscriptionCatalogDialog(colors: c, ctrl: ctrl, subscriptionUrl: sub.url),
                          ),
                          child: Padding(
                            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
                            child: Row(
                              children: [
                                Container(
                                  width: 34,
                                  height: 34,
                                  decoration: BoxDecoration(
                                    color: sub.hasError ? c.danger.withValues(alpha: 0.14) : c.accentSoft,
                                    borderRadius: BorderRadius.circular(10),
                                  ),
                                  child: Icon(
                                    sub.hasError ? Icons.error_outline_rounded : Icons.rss_feed_rounded,
                                    color: sub.hasError ? c.danger : c.accent,
                                    size: 18,
                                  ),
                                ),
                                const SizedBox(width: 12),
                                Expanded(
                                  child: Column(
                                    crossAxisAlignment: CrossAxisAlignment.start,
                                    children: [
                                      Row(
                                        children: [
                                          Flexible(
                                            child: Text(
                                              sub.displayName,
                                              maxLines: 1,
                                              overflow: TextOverflow.ellipsis,
                                              style: TextStyle(color: c.text, fontSize: 14, fontWeight: FontWeight.w800),
                                            ),
                                          ),
                                          const SizedBox(width: 8),
                                          _buildMiniTag(
                                            c,
                                            '共 ${sub.totalCount} 个插件',
                                            color: c.secondary,
                                          ),
                                          if (sub.cmsTotalCount > 0) ...[
                                            const SizedBox(width: 6),
                                            _buildMiniTag(
                                              c,
                                              '共 ${sub.cmsTotalCount} 个采集站',
                                              color: c.secondary,
                                            ),
                                          ],
                                          const SizedBox(width: 6),
                                          _buildMiniTag(
                                            c,
                                            '已装 ${sub.installedCountIn(ctrl.plugins.map((e) => e.id).toSet(), ctrl.settings.showAdult)}',
                                            color: c.ok,
                                          ),
                                          if (sub.hasError) ...[
                                            const SizedBox(width: 6),
                                            _buildMiniTag(c, '拉取失败', color: c.danger),
                                          ],
                                          const SizedBox(width: 8),
                                          Text(
                                            '更新于 ${_formatRelativeTime(sub.updatedAtMs)}',
                                            style: TextStyle(color: c.tertiary, fontSize: 11),
                                          ),
                                        ],
                                      ),
                                      const SizedBox(height: 3),
                                      Text(
                                        sub.hasError
                                            ? '错误：${sub.lastError}'
                                            : (sub.hiddenHint(ctrl.settings.showAdult).isNotEmpty
                                                  ? '${sub.hiddenHint(ctrl.settings.showAdult)} · 点「查看」勾选安装'
                                                  : '添加后默认不安装，点「查看」勾选安装'),
                                        maxLines: 1,
                                        overflow: TextOverflow.ellipsis,
                                        style: TextStyle(
                                          color: sub.hasError ? c.danger : c.secondary,
                                          fontSize: 11.5,
                                        ),
                                      ),
                                    ],
                                  ),
                                ),
                                const SizedBox(width: 10),
                                YMAsyncButton(
                                  label: '查看',
                                  icon: Icons.checklist_rounded,
                                  height: 30,
                                  padding: const EdgeInsets.symmetric(horizontal: 10),
                                  onPressed: () => _openSubscriptionDetail(c, ctrl, sub),
                                ),
                                const SizedBox(width: 6),
                                YMAsyncButton(
                                  label: '目录',
                                  icon: Icons.view_list_rounded,
                                  height: 30,
                                  padding: const EdgeInsets.symmetric(horizontal: 10),
                                  onPressed: () async {
                                    await showDialog<void>(
                                      context: context,
                                      builder: (_) =>
                                          _SubscriptionCatalogDialog(colors: c, ctrl: ctrl, subscriptionUrl: sub.url),
                                    );
                                  },
                                ),
                                const SizedBox(width: 6),
                                YMAsyncButton(
                                  label: '同步',
                                  icon: Icons.refresh_rounded,
                                  height: 30,
                                  padding: const EdgeInsets.symmetric(horizontal: 10),
                                  onPressed: () => ctrl.refreshSubscription(sub.url),
                                ),
                                const SizedBox(width: 6),
                                YMAsyncIconButton(
                                  icon: Icons.delete_outline_rounded,
                                  tooltip: '移除订阅记录',
                                  onPressed: () async {
                                    final ok = await _confirmDangerDialog(
                                      c: c,
                                      title: '移除订阅「${sub.displayName}」？',
                                      message:
                                          '共 ${sub.totalCount} 个插件'
                                          '${sub.cmsTotalCount > 0 ? '、${sub.cmsTotalCount} 个采集站' : ''}'
                                          '${sub.hiddenHint(ctrl.settings.showAdult).isNotEmpty ? '（${sub.hiddenHint(ctrl.settings.showAdult)}）' : ''}。'
                                          '仅删除该订阅记录，已安装的插件会保留在频道工作台中。',
                                      confirmLabel: '确认移除',
                                    );
                                    if (ok) await ctrl.removeSubscription(sub.url);
                                  },
                                ),
                              ],
                            ),
                          ),
                        ),
                      ),
                    );
                  },
                ),
        ),
      ],
    );
  }

  bool _isNewerPluginVersion(String? candidate, String current) {
    if (candidate == null || candidate.trim().isEmpty) return false;
    List<int> parse(String v) => v
        .trim()
        .replaceFirst(RegExp(r'^[vV]'), '')
        .split(RegExp(r'[^0-9]+'))
        .where((e) => e.isNotEmpty)
        .map((e) => int.tryParse(e) ?? 0)
        .toList();
    final a = parse(candidate);
    final b = parse(current);
    for (var i = 0; i < a.length || i < b.length; i++) {
      final av = i < a.length ? a[i] : 0;
      final bv = i < b.length ? b[i] : 0;
      if (av != bv) return av > bv;
    }
    return false;
  }

  String _normalizeCmsApiForCompare(String api) {
    var v = api.trim();
    if (v.startsWith('http://')) v = 'https://${v.substring(7)}';
    while (v.endsWith('/')) {
      v = v.substring(0, v.length - 1);
    }
    return v.toLowerCase();
  }

  /// Subscription detail: catalog entries with checkboxes. Nothing installs
  /// until the user checks entries and confirms. URLs are never displayed.
  Future<void> _openSubscriptionDetail(IdjColors c, AppController ctrl, PluginSubscription sub) async {
    final selectedPlugins = <String>{};
    final selectedCms = <String>{};
    var query = '';
    final searchCtrl = TextEditingController();
    await showDialog<void>(
      context: context,
      builder: (dialogContext) {
        return StatefulBuilder(
          builder: (context, setLocal) {
            final showAdult = ctrl.settings.showAdult;
            final installedById = {for (final p in ctrl.plugins) p.id: p};
            final q = query.trim().toLowerCase();
            final entries = sub
                .visiblePlugins(showAdult)
                .where(
                  (e) =>
                      q.isEmpty ||
                      e.displayName.toLowerCase().contains(q) ||
                      e.id.toLowerCase().contains(q),
                )
                .toList();
            final cmsEntries = sub.visibleCms(showAdult);
            final existingCms = ctrl.maccmsSites.map((s) => _normalizeCmsApiForCompare(s.api)).toSet();
            final selectedCount = selectedPlugins.length + selectedCms.length;

            Widget checkBox(bool checked, bool disabled, VoidCallback onTap) {
              return MouseRegion(
                cursor: disabled ? SystemMouseCursors.basic : SystemMouseCursors.click,
                child: GestureDetector(
                  onTap: disabled ? null : onTap,
                  child: Container(
                    width: 20,
                    height: 20,
                    decoration: BoxDecoration(
                      color: checked ? c.accent : Colors.transparent,
                      borderRadius: BorderRadius.circular(6),
                      border: Border.all(color: checked ? c.accent : c.hairline),
                    ),
                    child: checked
                        ? Icon(Icons.check_rounded, size: 14, color: c.onAccent)
                        : null,
                  ),
                ),
              );
            }

            return Dialog(
              backgroundColor: Colors.transparent,
              child: YMDockSurface(
                radius: 24,
                padding: const EdgeInsets.all(24),
                child: SizedBox(
                  width: 640,
                  child: ConstrainedBox(
                    constraints: const BoxConstraints(maxHeight: 660),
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
                              child: Icon(Icons.rss_feed_rounded, color: c.accent, size: 20),
                            ),
                            const SizedBox(width: 12),
                            Expanded(
                              child: Column(
                                crossAxisAlignment: CrossAxisAlignment.start,
                                children: [
                                  Text(
                                    sub.displayName,
                                    maxLines: 1,
                                    overflow: TextOverflow.ellipsis,
                                    style: TextStyle(
                                      color: c.text,
                                      fontSize: 16.5,
                                      fontWeight: FontWeight.w800,
                                    ),
                                  ),
                                  Text(
                                    '共 ${sub.totalCount} 个插件'
                                    '${sub.cmsTotalCount > 0 ? ' · 共 ${sub.cmsTotalCount} 个采集站' : ''}'
                                    ' · 已装 ${sub.installedCountIn(installedById.keys.toSet(), showAdult)} · 勾选后安装',
                                    style: TextStyle(color: c.secondary, fontSize: 11.5),
                                  ),
                                  if (sub.hiddenHint(showAdult).isNotEmpty)
                                    Text(
                                      sub.hiddenHint(showAdult),
                                      style: TextStyle(color: c.tertiary, fontSize: 11.5),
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
                        SizedBox(
                          height: 36,
                          child: YMTextField(
                            controller: searchCtrl,
                            placeholder: '搜索插件名称…',
                            leadingIcon: Icons.search_rounded,
                            onChanged: (v) => setLocal(() => query = v),
                          ),
                        ),
                        const SizedBox(height: 12),
                        if (sub.plugins.isEmpty && sub.cms.isEmpty)
                          Padding(
                            padding: const EdgeInsets.symmetric(vertical: 28),
                            child: Column(
                              children: [
                                Text(
                                  '订阅目录尚未同步',
                                  style: TextStyle(
                                    color: c.text,
                                    fontSize: 14,
                                    fontWeight: FontWeight.w700,
                                  ),
                                ),
                                const SizedBox(height: 6),
                                Text(
                                  '同步后即可在这里勾选安装插件，同步本身不会自动安装。',
                                  style: TextStyle(color: c.secondary, fontSize: 12.5),
                                ),
                                const SizedBox(height: 14),
                                YMAsyncButton(
                                  label: '同步订阅',
                                  icon: Icons.refresh_rounded,
                                  filled: true,
                                  height: 34,
                                  onPressed: () async {
                                    await ctrl.refreshSubscription(sub.url);
                                    if (dialogContext.mounted) {
                                      Navigator.of(dialogContext).pop();
                                    }
                                  },
                                ),
                              ],
                            ),
                          )
                        else
                          Flexible(
                            fit: FlexFit.loose,
                            child: ListView(
                              shrinkWrap: true,
                              children: [
                                if (entries.isEmpty)
                                  Padding(
                                    padding: const EdgeInsets.symmetric(vertical: 20),
                                    child: Text(
                                      q.isEmpty && sub.hiddenCount(showAdult) > 0
                                          ? '插件按隐藏规则未显示'
                                          : '没有匹配的插件',
                                      style: TextStyle(color: c.tertiary, fontSize: 12.5),
                                    ),
                                  ),
                                for (final e in entries)
                                  Padding(
                                    padding: const EdgeInsets.only(bottom: 8),
                                    child: Row(
                                      crossAxisAlignment: CrossAxisAlignment.start,
                                      children: [
                                        Padding(
                                          padding: const EdgeInsets.only(top: 2),
                                          child: checkBox(selectedPlugins.contains(e.id), false, () {
                                            setLocal(() {
                                              if (!selectedPlugins.remove(e.id)) {
                                                selectedPlugins.add(e.id);
                                              }
                                            });
                                          }),
                                        ),
                                        const SizedBox(width: 10),
                                        Expanded(
                                          child: Column(
                                            crossAxisAlignment: CrossAxisAlignment.start,
                                            children: [
                                              Row(
                                                children: [
                                                  Flexible(
                                                    child: Text(
                                                      e.displayName,
                                                      maxLines: 1,
                                                      overflow: TextOverflow.ellipsis,
                                                      style: TextStyle(
                                                        color: c.text,
                                                        fontSize: 13.5,
                                                        fontWeight: FontWeight.w700,
                                                      ),
                                                    ),
                                                  ),
                                                  if ((e.version ?? '').isNotEmpty) ...[
                                                    const SizedBox(width: 6),
                                                    _buildMiniTag(c, 'v${e.version}', color: c.secondary),
                                                  ],
                                                  if (installedById.containsKey(e.id)) ...[
                                                    const SizedBox(width: 6),
                                                    _buildMiniTag(
                                                      c,
                                                      _isNewerPluginVersion(
                                                            e.version,
                                                            installedById[e.id]!.version,
                                                          )
                                                          ? '可更新'
                                                          : '已装',
                                                      color: _isNewerPluginVersion(
                                                            e.version,
                                                            installedById[e.id]!.version,
                                                          )
                                                          ? c.accentWarm
                                                          : c.ok,
                                                    ),
                                                  ],
                                                  if (e.adult) ...[
                                                    const SizedBox(width: 6),
                                                    _buildMiniTag(c, '18+', color: c.danger),
                                                  ],
                                                ],
                                              ),
                                              if ((e.description ?? '').trim().isNotEmpty)
                                                Padding(
                                                  padding: const EdgeInsets.only(top: 2),
                                                  child: Text(
                                                    e.description!.trim(),
                                                    maxLines: 1,
                                                    overflow: TextOverflow.ellipsis,
                                                    style: TextStyle(color: c.tertiary, fontSize: 11.5),
                                                  ),
                                                ),
                                            ],
                                          ),
                                        ),
                                      ],
                                    ),
                                  ),
                                if (sub.cmsTotalCount > 0) ...[
                                  const SizedBox(height: 6),
                                  Text(
                                    '采集站（共 ${sub.cmsTotalCount} 个）',
                                    style: TextStyle(
                                      color: c.secondary,
                                      fontSize: 12,
                                      fontWeight: FontWeight.w800,
                                    ),
                                  ),
                                  const SizedBox(height: 8),
                                  for (final e in cmsEntries)
                                    Padding(
                                      padding: const EdgeInsets.only(bottom: 8),
                                      child: Row(
                                        children: [
                                          checkBox(
                                            existingCms.contains(_normalizeCmsApiForCompare(e.api)) ||
                                                selectedCms.contains(e.api),
                                            existingCms.contains(_normalizeCmsApiForCompare(e.api)),
                                            () {
                                              setLocal(() {
                                                if (!selectedCms.remove(e.api)) {
                                                  selectedCms.add(e.api);
                                                }
                                              });
                                            },
                                          ),
                                          const SizedBox(width: 10),
                                          Expanded(
                                            child: Text(
                                              e.name.trim().isEmpty ? '采集站' : e.name.trim(),
                                              maxLines: 1,
                                              overflow: TextOverflow.ellipsis,
                                              style: TextStyle(
                                                color: c.text,
                                                fontSize: 13.5,
                                                fontWeight: FontWeight.w700,
                                              ),
                                            ),
                                          ),
                                          if (existingCms.contains(_normalizeCmsApiForCompare(e.api)))
                                            _buildMiniTag(c, '已添加', color: c.ok),
                                          if (e.adult) ...[
                                            const SizedBox(width: 6),
                                            _buildMiniTag(c, '18+', color: c.danger),
                                          ],
                                        ],
                                      ),
                                    ),
                                ],
                              ],
                            ),
                          ),
                        const SizedBox(height: 14),
                        Row(
                          children: [
                            YMAsyncButton(
                              label: '全选未装',
                              height: 34,
                              padding: const EdgeInsets.symmetric(horizontal: 12),
                              onPressed: () async {
                                setLocal(() {
                                  for (final e in sub.visiblePlugins(showAdult)) {
                                    if (!installedById.containsKey(e.id)) {
                                      selectedPlugins.add(e.id);
                                    }
                                  }
                                });
                              },
                            ),
                            const SizedBox(width: 8),
                            YMAsyncButton(
                              label: '清空选择',
                              height: 34,
                              padding: const EdgeInsets.symmetric(horizontal: 12),
                              onPressed: selectedCount == 0
                                  ? null
                                  : () async {
                                      setLocal(() {
                                        selectedPlugins.clear();
                                        selectedCms.clear();
                                      });
                                    },
                            ),
                            const Spacer(),
                            YMAsyncButton(
                              label: selectedCount == 0 ? '安装所选' : '安装所选 ($selectedCount)',
                              icon: Icons.download_rounded,
                              filled: true,
                              height: 34,
                              padding: const EdgeInsets.symmetric(horizontal: 14),
                              onPressed: selectedCount == 0
                                  ? null
                                  : () async {
                                      await ctrl.installSubscriptionSelection(
                                        sub,
                                        pluginIds: selectedPlugins.toList(),
                                        cmsApis: selectedCms.toList(),
                                      );
                                      if (dialogContext.mounted) {
                                        Navigator.of(dialogContext).pop();
                                      }
                                    },
                            ),
                          ],
                        ),
                      ],
                    ),
                  ),
                ),
              ),
            );
          },
        );
      },
    );
    searchCtrl.dispose();
    if (mounted) _rebuild(() {});
  }

  Widget _buildMacCmsMode(IdjColors c, AppController ctrl) {
    final q = _cmsSearch.trim().toLowerCase();
    // 采集站 management covers manual/subscription CMS/T4 only; TVBox
    // sites (incl. JAR) are managed from the TVBox page, never here.
    final cmsSites = ctrl.maccmsSites.where((s) => !s.isTvbox && s.supported && s.kind != 'jar').toList();
    final filtered = cmsSites.where((s) {
      if (_cmsFilter == 'enabled' && !s.enabled) return false;
      if (_cmsFilter == 'disabled' && s.enabled) return false;
      if (_cmsFilter == 'adult' && !s.adult) return false;
      if (q.isNotEmpty) {
        if (!'${s.name} ${s.api}'.toLowerCase().contains(q)) return false;
      }
      return true;
    }).toList();

    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            SizedBox(
              width: 280,
              height: 36,
              child: YMTextField(
                controller: _cmsSearchCtrl,
                placeholder: '搜索采集站名称或接口地址…',
                leadingIcon: Icons.search_rounded,
                onChanged: (v) => _rebuild(() => _cmsSearch = v),
              ),
            ),
            const SizedBox(width: 10),
            _buildFilterChip(
              c,
              label: '全部 ${cmsSites.length}',
              active: _cmsFilter == 'all',
              onTap: () => _rebuild(() => _cmsFilter = 'all'),
            ),
            const SizedBox(width: 6),
            _buildFilterChip(
              c,
              label: '已启用',
              active: _cmsFilter == 'enabled',
              accent: c.ok,
              onTap: () => _rebuild(() => _cmsFilter = 'enabled'),
            ),
            const SizedBox(width: 6),
            _buildFilterChip(
              c,
              label: '已停用',
              active: _cmsFilter == 'disabled',
              onTap: () => _rebuild(() => _cmsFilter = 'disabled'),
            ),
            if (cmsSites.any((s) => s.adult)) ...[
              const SizedBox(width: 6),
              _buildFilterChip(
                c,
                label: '18+',
                active: _cmsFilter == 'adult',
                accent: c.danger,
                onTap: () => _rebuild(() => _cmsFilter = 'adult'),
              ),
            ],
            const Spacer(),
            YMAsyncButton(
              label: ctrl.testingSourceSpeed ? '测速中…' : '一键测速',
              icon: Icons.bolt_rounded,
              height: 32,
              padding: const EdgeInsets.symmetric(horizontal: 11),
              onPressed: ctrl.testingSourceSpeed ? null : ctrl.runSourcesSpeedTest,
            ),
            if (ctrl.deadTestedSourceCount > 0) ...[
              const SizedBox(width: 6),
              YMAsyncButton(
                label: '停用失效 (${ctrl.deadTestedSourceCount})',
                icon: Icons.cleaning_services_rounded,
                height: 32,
                padding: const EdgeInsets.symmetric(horizontal: 11),
                onPressed: ctrl.disableDeadTestedSources,
              ),
            ],
            const SizedBox(width: 8),
            YMAsyncButton(
              label: '添加采集站',
              icon: Icons.add_rounded,
              filled: true,
              height: 32,
              padding: const EdgeInsets.symmetric(horizontal: 12),
              onPressed: () => _openAddPluginModal(initialTab: 2),
            ),
          ],
        ),
        const SizedBox(height: 12),
        Expanded(
          child: cmsSites.isEmpty
              ? _buildEmptyCard(
                  c,
                  icon: Icons.dns_rounded,
                  title: '暂未添加苹果 CMS 采集站',
                  subtitle: '点击右上角「添加采集站」填入公开 HTTPS 采集接口（?ac=list / ?ac=detail）即可聚合检索。',
                  actionLabel: '添加采集站',
                  onAction: () => _openAddPluginModal(initialTab: 2),
                )
              : filtered.isEmpty
              ? _buildEmptyCard(
                  c,
                  icon: Icons.filter_list_off_rounded,
                  title: '没有匹配的采集站',
                  subtitle: '请更换搜索关键词或重置筛选。',
                  actionLabel: '重置筛选',
                  onAction: () async {
                    _cmsSearchCtrl.clear();
                    _rebuild(() {
                      _cmsSearch = '';
                      _cmsFilter = 'all';
                    });
                  },
                )
              : ListView.separated(
                  padding: const EdgeInsets.only(bottom: 72),
                  itemCount: filtered.length,
                  separatorBuilder: (_, _) => const SizedBox(height: 8),
                  itemBuilder: (context, index) {
                    final site = filtered[index];
                    return Container(
                      padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 11),
                      decoration: BoxDecoration(
                        color: c.surface,
                        borderRadius: BorderRadius.circular(14),
                        border: Border.all(color: c.hairline),
                      ),
                      child: Row(
                        children: [
                          Container(
                            width: 8,
                            height: 8,
                            decoration: BoxDecoration(color: site.enabled ? c.ok : c.tertiary, shape: BoxShape.circle),
                          ),
                          const SizedBox(width: 12),
                          Expanded(
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                Row(
                                  children: [
                                    Text(
                                      site.name,
                                      style: TextStyle(color: c.text, fontSize: 13.5, fontWeight: FontWeight.w700),
                                    ),
                                    const SizedBox(width: 8),
                                    _buildMiniTag(c, site.kindBadge, color: c.secondary),
                                    if (site.adult) ...[
                                      const SizedBox(width: 6),
                                      _buildMiniTag(c, '18+', color: c.danger),
                                    ],
                                    if (ctrl.sourceLatencyMs.containsKey(site.key)) ...[
                                      const SizedBox(width: 6),
                                      _buildMiniTag(
                                        c,
                                        ctrl.sourceLatencyMs[site.key]! > 0
                                            ? '${ctrl.sourceLatencyMs[site.key]}ms'
                                            : '失效',
                                        color: ctrl.sourceLatencyMs[site.key]! > 0 ? c.ok : c.danger,
                                      ),
                                    ],
                                  ],
                                ),
                                const SizedBox(height: 2),
                                Text(
                                  site.api,
                                  maxLines: 1,
                                  overflow: TextOverflow.ellipsis,
                                  style: IdjFonts.monoStyle(color: c.secondary, fontSize: 11.5),
                                ),
                              ],
                            ),
                          ),
                          const SizedBox(width: 10),
                          YMToggleSwitch(value: site.enabled, onChanged: (v) => ctrl.toggleMacCmsSite(site.key, v)),
                          const SizedBox(width: 6),
                          YMAsyncIconButton(
                            icon: Icons.delete_outline_rounded,
                            tooltip: '移除采集站',
                            onPressed: () => ctrl.removeMacCmsSite(site.key),
                          ),
                        ],
                      ),
                    );
                  },
                ),
        ),
      ],
    );
  }

  Widget _buildEmptyCard(
    IdjColors c, {
    required IconData icon,
    required String title,
    required String subtitle,
    required String actionLabel,
    required Future<void> Function() onAction,
  }) {
    return Center(
      child: Container(
        constraints: const BoxConstraints(maxWidth: 440),
        padding: const EdgeInsets.symmetric(horizontal: 28, vertical: 28),
        decoration: BoxDecoration(
          color: c.surface,
          borderRadius: BorderRadius.circular(18),
          border: Border.all(color: c.hairline),
        ),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Container(
              width: 44,
              height: 44,
              decoration: BoxDecoration(color: c.accentSoft, borderRadius: BorderRadius.circular(12)),
              child: Icon(icon, color: c.accent, size: 22),
            ),
            const SizedBox(height: 12),
            Text(
              title,
              style: TextStyle(color: c.text, fontSize: 15, fontWeight: FontWeight.w800),
            ),
            const SizedBox(height: 6),
            Text(
              subtitle,
              textAlign: TextAlign.center,
              style: TextStyle(color: c.secondary, fontSize: 12.5, height: 1.5),
            ),
            const SizedBox(height: 16),
            YMAsyncButton(label: actionLabel, filled: true, height: 34, onPressed: onAction),
          ],
        ),
      ),
    );
  }
}

class _SubscriptionCatalogDialog extends StatefulWidget {
  final IdjColors colors;
  final AppController ctrl;
  final String subscriptionUrl;

  const _SubscriptionCatalogDialog({
    required this.colors,
    required this.ctrl,
    required this.subscriptionUrl,
  });

  @override
  State<_SubscriptionCatalogDialog> createState() => _SubscriptionCatalogDialogState();
}

class _SubscriptionCatalogDialogState extends State<_SubscriptionCatalogDialog> {
  final _searchCtrl = TextEditingController();
  String _query = '';
  String _filter = 'all'; // all | available | updatable | installed
  final Set<String> _busyUrls = {};

  @override
  void dispose() {
    _searchCtrl.dispose();
    super.dispose();
  }

  String _entryStatus(PluginSubscriptionEntry entry, Map<String, InstalledPlugin> installedById) {
    final inst = installedById[entry.id];
    if (inst == null) return 'available';
    if (entry.version.isNotEmpty && comparePluginVersions(entry.version, inst.version) > 0) {
      return 'updatable';
    }
    return 'installed';
  }

  @override
  Widget build(BuildContext context) {
    final c = widget.colors;
    final ctrl = widget.ctrl;

    return IdjThemeScope(
      colors: c,
      child: ListenableBuilder(
        listenable: ctrl,
        builder: (_, _) {
          final sub = ctrl.subscriptions.where((s) => s.url == widget.subscriptionUrl).firstOrNull;
          final showAdult = ctrl.settings.showAdult;
          // Visible catalog entries only: adult entries stay hidden, and
          // legacy entries without an adult flag are cross-checked against
          // the catalog's hidden ids. Distinct by id, higher version wins,
          // so chip counts reconcile with the header total + hidden hint.
          final hiddenIds = sub == null
              ? const <String>{}
              : sub.plugins
                    .map((e) => e.id)
                    .toSet()
                    .difference(sub.visiblePlugins(showAdult).map((e) => e.id).toSet());
          final entriesById = <String, PluginSubscriptionEntry>{};
          for (final e in sub?.entries ?? const <PluginSubscriptionEntry>[]) {
            if (!showAdult && (e.adult || hiddenIds.contains(e.id))) continue;
            final prev = entriesById[e.id];
            if (prev == null || comparePluginVersions(e.version, prev.version) > 0) {
              entriesById[e.id] = e;
            }
          }
          final entries = entriesById.values.toList();
          final installedById = {for (final p in ctrl.plugins) p.id: p};

          int availableCnt = 0;
          int updatableCnt = 0;
          int installedCnt = 0;
          for (final e in entries) {
            final st = _entryStatus(e, installedById);
            if (st == 'available') {
              availableCnt++;
            } else if (st == 'updatable') {
              updatableCnt++;
            } else {
              installedCnt++;
            }
          }

          final q = _query.trim().toLowerCase();
          final filtered = entries.where((e) {
            final st = _entryStatus(e, installedById);
            if (_filter != 'all' && st != _filter) return false;
            if (q.isNotEmpty) {
              final hay = '${e.name} ${e.id} ${e.description} ${e.author} ${e.typeLabel}'.toLowerCase();
              if (!hay.contains(q)) return false;
            }
            return true;
          }).toList();

          Widget chip(String key, String label) {
            final on = _filter == key;
            return MouseRegion(
              cursor: SystemMouseCursors.click,
              child: GestureDetector(
                onTap: () => setState(() => _filter = key),
                child: Container(
                  padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 5),
                  decoration: BoxDecoration(
                    color: on ? c.accentSoft : c.bg.withValues(alpha: 0.6),
                    borderRadius: BorderRadius.circular(999),
                    border: Border.all(color: on ? c.accentLine : c.hairline),
                  ),
                  child: Text(
                    label,
                    style: TextStyle(
                      color: on ? c.accent : c.secondary,
                      fontSize: 12,
                      fontWeight: on ? FontWeight.w700 : FontWeight.w500,
                    ),
                  ),
                ),
              ),
            );
          }

          return Dialog(
            backgroundColor: c.surface,
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(20),
              side: BorderSide(color: c.hairline),
            ),
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 720, maxHeight: 640),
              child: Padding(
                padding: const EdgeInsets.fromLTRB(22, 18, 22, 18),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Row(
                      children: [
                        Expanded(
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Text(
                                sub?.displayName ?? '订阅插件目录',
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                                style: TextStyle(color: c.text, fontSize: 17, fontWeight: FontWeight.w800),
                              ),
                              const SizedBox(height: 2),
                              Text(
                                sub == null
                                    ? '共 0 个插件 · 已装 0'
                                    : '共 ${sub.totalCount} 个插件 · 已装 ${sub.installedCountIn(ctrl.plugins.map((e) => e.id).toSet(), showAdult)}',
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                                style: TextStyle(color: c.tertiary, fontSize: 11.5),
                              ),
                              if (sub != null && sub.hiddenHint(showAdult).isNotEmpty)
                                Text(
                                  sub.hiddenHint(showAdult),
                                  maxLines: 1,
                                  overflow: TextOverflow.ellipsis,
                                  style: TextStyle(color: c.tertiary, fontSize: 11.5),
                                ),
                            ],
                          ),
                        ),
                        const SizedBox(width: 10),
                        YMAsyncButton(
                          label: '刷新目录',
                          icon: Icons.refresh_rounded,
                          height: 32,
                          padding: const EdgeInsets.symmetric(horizontal: 10),
                          onPressed: () => ctrl.refreshSubscription(widget.subscriptionUrl),
                        ),
                        const SizedBox(width: 8),
                        YMAsyncButton(
                          label: '全部安装/更新',
                          icon: Icons.download_rounded,
                          filled: true,
                          height: 32,
                          padding: const EdgeInsets.symmetric(horizontal: 12),
                          onPressed: () => ctrl.installSubscriptionAll(widget.subscriptionUrl),
                        ),
                        const SizedBox(width: 6),
                        IconButton(
                          onPressed: () => Navigator.of(context).pop(),
                          icon: Icon(Icons.close_rounded, color: c.secondary, size: 19),
                        ),
                      ],
                    ),
                    const SizedBox(height: 12),
                    Row(
                      children: [
                        SizedBox(
                          width: 240,
                          height: 34,
                          child: YMTextField(
                            controller: _searchCtrl,
                            placeholder: '搜索目录内插件…',
                            leadingIcon: Icons.search_rounded,
                            onChanged: (v) => setState(() => _query = v),
                          ),
                        ),
                        const SizedBox(width: 10),
                        Expanded(
                          child: SingleChildScrollView(
                            scrollDirection: Axis.horizontal,
                            child: Row(
                              children: [
                                chip('all', '全部 (${entries.length})'),
                                const SizedBox(width: 6),
                                chip('available', '未安装 ($availableCnt)'),
                                const SizedBox(width: 6),
                                chip('updatable', '可更新 ($updatableCnt)'),
                                const SizedBox(width: 6),
                                chip('installed', '已安装 ($installedCnt)'),
                              ],
                            ),
                          ),
                        ),
                      ],
                    ),
                    const SizedBox(height: 12),
                    Expanded(
                      child: entries.isEmpty
                          ? Center(
                              child: Column(
                                mainAxisSize: MainAxisSize.min,
                                children: [
                                  Text(
                                    sub?.hasError == true
                                        ? '上次拉取失败：${sub!.lastError}'
                                        : (sub != null && sub.hiddenHint(showAdult).isNotEmpty
                                              ? sub.hiddenHint(showAdult)
                                              : '订阅目录尚未缓存，请点击右上角「刷新目录」'),
                                    textAlign: TextAlign.center,
                                    style: TextStyle(
                                      color: sub?.hasError == true ? c.danger : c.secondary,
                                      fontSize: 13,
                                    ),
                                  ),
                                  const SizedBox(height: 12),
                                  YMAsyncButton(
                                    label: '立即刷新目录',
                                    filled: true,
                                    height: 32,
                                    onPressed: () => ctrl.refreshSubscription(widget.subscriptionUrl),
                                  ),
                                ],
                              ),
                            )
                          : filtered.isEmpty
                          ? Center(
                              child: Text('当前筛选条件下没有匹配的插件', style: TextStyle(color: c.secondary, fontSize: 13)),
                            )
                          : ListView.separated(
                              itemCount: filtered.length,
                              separatorBuilder: (_, _) => const SizedBox(height: 8),
                              itemBuilder: (_, i) {
                                final entry = filtered[i];
                                final st = _entryStatus(entry, installedById);
                                final inst = installedById[entry.id];
                                final busy = _busyUrls.contains(entry.url);
                                return Container(
                                  padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
                                  decoration: BoxDecoration(
                                    color: c.bg.withValues(alpha: 0.55),
                                    borderRadius: BorderRadius.circular(12),
                                    border: Border.all(color: c.hairline),
                                  ),
                                  child: Row(
                                    children: [
                                      Expanded(
                                        child: Column(
                                          crossAxisAlignment: CrossAxisAlignment.start,
                                          children: [
                                            Row(
                                              children: [
                                                Flexible(
                                                  child: Text(
                                                    entry.name,
                                                    maxLines: 1,
                                                    overflow: TextOverflow.ellipsis,
                                                    style: TextStyle(
                                                      color: c.text,
                                                      fontSize: 13.5,
                                                      fontWeight: FontWeight.w700,
                                                    ),
                                                  ),
                                                ),
                                                const SizedBox(width: 6),
                                                Container(
                                                  padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 1.5),
                                                  decoration: BoxDecoration(
                                                    color: c.elevated,
                                                    borderRadius: BorderRadius.circular(5),
                                                  ),
                                                  child: Text(
                                                    entry.typeLabel,
                                                    style: TextStyle(
                                                      color: c.secondary,
                                                      fontSize: 10.5,
                                                      fontWeight: FontWeight.w700,
                                                    ),
                                                  ),
                                                ),
                                                if (entry.version.isNotEmpty) ...[
                                                  const SizedBox(width: 6),
                                                  Text(
                                                    st == 'updatable' && inst != null
                                                        ? 'v${inst.version} → v${entry.version}'
                                                        : 'v${entry.version}',
                                                    style: IdjFonts.monoStyle(
                                                      color: st == 'updatable' ? c.accent : c.tertiary,
                                                      fontSize: 11,
                                                      fontWeight: st == 'updatable' ? FontWeight.w700 : FontWeight.w500,
                                                    ),
                                                  ),
                                                ],
                                                if (entry.author.isNotEmpty) ...[
                                                  const SizedBox(width: 8),
                                                  Text(
                                                    entry.author,
                                                    style: TextStyle(color: c.tertiary, fontSize: 11),
                                                  ),
                                                ],
                                              ],
                                            ),
                                            const SizedBox(height: 3),
                                            Text(
                                              entry.description.isNotEmpty ? entry.description : entry.id,
                                              maxLines: 1,
                                              overflow: TextOverflow.ellipsis,
                                              style: TextStyle(color: c.secondary, fontSize: 11.8),
                                            ),
                                          ],
                                        ),
                                      ),
                                      const SizedBox(width: 10),
                                      if (st == 'installed')
                                        Row(
                                          mainAxisSize: MainAxisSize.min,
                                          children: [
                                            Container(
                                              padding: const EdgeInsets.symmetric(horizontal: 9, vertical: 4),
                                              decoration: BoxDecoration(
                                                color: c.ok.withValues(alpha: 0.14),
                                                borderRadius: BorderRadius.circular(999),
                                              ),
                                              child: Text(
                                                '已安装',
                                                style: TextStyle(
                                                  color: c.ok,
                                                  fontSize: 11.5,
                                                  fontWeight: FontWeight.w700,
                                                ),
                                              ),
                                            ),
                                            const SizedBox(width: 4),
                                            YMAsyncIconButton(
                                              icon: Icons.refresh_rounded,
                                              tooltip: '重新安装',
                                              onPressed: () async {
                                                setState(() => _busyUrls.add(entry.url));
                                                try {
                                                  await ctrl.installSubscriptionEntry(entry);
                                                } finally {
                                                  if (mounted) setState(() => _busyUrls.remove(entry.url));
                                                }
                                              },
                                            ),
                                          ],
                                        )
                                      else
                                        YMAsyncButton(
                                          label: busy ? '处理中…' : (st == 'updatable' ? '更新' : '安装'),
                                          icon: st == 'updatable' ? Icons.upgrade_rounded : Icons.download_rounded,
                                          filled: st == 'updatable',
                                          focused: st == 'available',
                                          loading: busy,
                                          height: 30,
                                          padding: const EdgeInsets.symmetric(horizontal: 11),
                                          onPressed: busy
                                              ? null
                                              : () async {
                                                  setState(() => _busyUrls.add(entry.url));
                                                  try {
                                                    await ctrl.installSubscriptionEntry(entry);
                                                  } finally {
                                                    if (mounted) setState(() => _busyUrls.remove(entry.url));
                                                  }
                                                },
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
          );
        },
      ),
    );
  }
}
