import 'dart:async';

import 'package:material_ui/material_ui.dart';

import '../core/app_controller.dart';
import '../core/resource_models.dart';
import '../theme/doodle_kit.dart';
import '../theme/idj_theme.dart';
import '../widgets/desktop_resource_page.dart';
import '../widgets/tool_component_view.dart';

class ToolsScreen extends StatefulWidget {
  final AppController ctrl;
  const ToolsScreen({super.key, required this.ctrl});
  @override
  State<ToolsScreen> createState() => _ToolsScreenState();
}

class _ToolsScreenState extends State<ToolsScreen> {
  final _search = TextEditingController();
  String _section = 'all';
  @override
  void dispose() { _search.dispose(); super.dispose(); }

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    final ctrl = widget.ctrl;
    return DesktopResourcePage(child: ColoredBox(color: c.bg, child: Column(children: [
      Padding(
        padding: const EdgeInsets.fromLTRB(20, 16, 20, 10),
        child: Row(children: [
          Text('工具', style: TextStyle(color: c.text, fontSize: 24, fontWeight: FontWeight.w800)),
          const Spacer(),
          _action('插件与市场', Icons.shopping_bag_outlined, () => ctrl.setTab(NavTab.plugins)),
          _action('刷新', Icons.refresh_rounded, ctrl.loadTools),
        ]),
      ),
      Expanded(child: Row(children: [
        SizedBox(width: 390, child: _library(c, ctrl)),
        VerticalDivider(width: 1, color: c.hairline),
        Expanded(child: _workspace(c, ctrl)),
      ])),
    ])));
  }

  Widget _library(IdjColors c, AppController ctrl) {
    final visible = ctrl.toolEntries.where((entry) => entry.matches(_search.text) && (_section != 'favorite' || ctrl.toolFavorites.contains(entry.key))).toList();
    final recent = ctrl.toolRecent.map((key) => ctrl.toolEntries.where((entry) => entry.key == key).firstOrNull).whereType<DesktopToolInfo>().where((it) => it.matches(_search.text)).toList();
    return Column(children: [
      Padding(
        padding: const EdgeInsets.all(14),
        child: Row(children: [
          _stat('工具', ctrl.toolEntries.length, () => setState(() => _section = 'all')),
          _stat('收藏', ctrl.toolFavorites.length, () => setState(() => _section = 'favorite')),
          _stat('最近', ctrl.toolRecent.length, () => setState(() => _section = 'recent')),
        ]),
      ),
      Padding(
        padding: const EdgeInsets.symmetric(horizontal: 16),
        child: TextField(controller: _search, onChanged: (_) => setState(() {}), decoration: InputDecoration(
          hintText: '搜索工具、用途或插件', prefixIcon: const Icon(Icons.search_rounded), filled: true, fillColor: c.surface,
          border: OutlineInputBorder(borderRadius: BorderRadius.circular(16), borderSide: BorderSide.none),
        )),
      ),
      Padding(
        padding: const EdgeInsets.all(12),
        child: Row(children: [
          _chip('全部', _section == 'all', () => setState(() => _section = 'all')),
          _chip('收藏', _section == 'favorite', () => setState(() => _section = 'favorite')),
          _chip('最近', _section == 'recent', () => setState(() => _section = 'recent')),
        ]),
      ),
      Expanded(child: ListView(padding: const EdgeInsets.fromLTRB(14, 0, 14, 20), children: [
        for (final entry in _section == 'recent' ? recent : visible) _toolCard(c, ctrl, entry),
        if ((_section == 'recent' ? recent : visible).isEmpty) Padding(padding: const EdgeInsets.all(30), child: Text('没有符合条件的工具', style: TextStyle(color: c.secondary))),
        if (_section == 'recent') ...[
          Row(children: [
            Text('最近结果', style: TextStyle(color: c.secondary, fontWeight: FontWeight.w700)), const Spacer(),
            TextButton(onPressed: ctrl.toolRecent.isEmpty ? null : () => ctrl.clearToolHistory(recent: true), child: const Text('清空最近')),
          ]),
          for (final row in ctrl.toolHistory) Padding(
            padding: const EdgeInsets.only(bottom: 8),
            child: YMControlSurface(radius: 14, padding: const EdgeInsets.all(12), onTap: () {
              final entry = ctrl.toolEntries.where((it) => it.key == row.key).firstOrNull;
              if (entry != null) ctrl.openTool(entry);
            }, child: Text(row.summary, maxLines: 3, overflow: TextOverflow.ellipsis, style: TextStyle(color: c.text, fontSize: 12))),
          ),
          if (ctrl.toolHistory.isNotEmpty) Align(alignment: Alignment.centerRight,
            child: TextButton(onPressed: () => ctrl.clearToolHistory(), child: const Text('清空历史'))),
        ],
      ])),
    ]);
  }

  Widget _workspace(IdjColors c, AppController ctrl) {
    final tool = ctrl.activeTool;
    if (tool == null) return Center(child: Text('选择工具开始使用', style: TextStyle(color: c.secondary)));
    final inputs = (tool.recipe['inputs'] as List? ?? const []).whereType<Map>().toList();
    return ListView(padding: const EdgeInsets.all(30), children: [
      Center(child: ConstrainedBox(constraints: const BoxConstraints(maxWidth: 820), child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
        Row(children: [
          Expanded(child: Text(tool.name, style: TextStyle(color: c.text, fontSize: 26, fontWeight: FontWeight.w800))),
          IconButton(tooltip: '关闭', onPressed: ctrl.closeTool, icon: const Icon(Icons.close_rounded)),
        ]),
        if (tool.description.isNotEmpty) Padding(padding: const EdgeInsets.only(top: 6), child: Text(tool.description, style: TextStyle(color: c.secondary))),
        const SizedBox(height: 20),
        for (final input in inputs) _input(c, ctrl, input.cast<String, dynamic>()),
        const SizedBox(height: 12),
        FilledButton.icon(
          onPressed: ctrl.runningTool ? null : ctrl.executeActiveTool,
          icon: ctrl.runningTool ? const SizedBox(width: 17, height: 17, child: CircularProgressIndicator(strokeWidth: 2)) : const Icon(Icons.play_arrow_rounded),
          label: Text(ctrl.runningTool ? '正在执行…' : '开始'),
          style: FilledButton.styleFrom(minimumSize: const Size.fromHeight(48)),
        ),
        if (ctrl.toolError != null) Padding(
          padding: const EdgeInsets.only(top: 12),
          child: YMControlSurface(radius: 14, padding: const EdgeInsets.all(14), child: Row(children: [
            Expanded(child: Text(ctrl.toolError!, style: TextStyle(color: c.danger))),
            TextButton(onPressed: ctrl.executeActiveTool, child: const Text('重试')),
          ])),
        ),
        for (final component in ctrl.toolResultComponents) DesktopToolComponent(component: component),
      ]))),
    ]);
  }

  Widget _input(IdjColors c, AppController ctrl, Map<String, dynamic> input) {
    final id = input['id']?.toString() ?? '';
    final type = input['type']?.toString() ?? 'textField';
    final label = input['label']?.toString() ?? id;
    final value = ctrl.toolValues[id];
    if (type == 'toggle') return SwitchListTile(title: Text(label), value: value == true, onChanged: (v) => ctrl.setToolValue(id, v));
    if (type == 'select') {
      final options = (input['options'] as List? ?? const []).map((e) => e.toString()).toList();
      return Padding(padding: const EdgeInsets.only(bottom: 12), child: DropdownButtonFormField<String>(
        initialValue: options.contains(value?.toString()) ? value.toString() : null,
        decoration: InputDecoration(labelText: label),
        items: options.map((it) => DropdownMenuItem(value: it, child: Text(it))).toList(), onChanged: (v) => ctrl.setToolValue(id, v),
      ));
    }
    return Padding(padding: const EdgeInsets.only(bottom: 12), child: TextField(
      controller: TextEditingController(text: value?.toString() ?? '')..selection = TextSelection.collapsed(offset: value?.toString().length ?? 0),
      onChanged: (v) => ctrl.setToolValue(id, v), onSubmitted: (_) => ctrl.executeActiveTool(),
      maxLines: type == 'textarea' ? 5 : 1,
      decoration: InputDecoration(labelText: label, hintText: input['placeholder']?.toString(), filled: true, fillColor: c.surface,
          border: OutlineInputBorder(borderRadius: BorderRadius.circular(14))),
    ));
  }

  Widget _toolCard(IdjColors c, AppController ctrl, DesktopToolInfo entry) {
    final favorite = ctrl.toolFavorites.contains(entry.key);
    return Padding(padding: const EdgeInsets.only(bottom: 10), child: YMControlSurface(
      radius: 16, onTap: () => unawaited(ctrl.openTool(entry)), padding: const EdgeInsets.all(13),
      child: Row(children: [
        Container(width: 42, height: 42, decoration: BoxDecoration(color: c.accentSoft, borderRadius: BorderRadius.circular(12)),
            child: Icon(entry.mode == 'web' ? Icons.public_rounded : Icons.bolt_rounded, color: c.accent)),
        const SizedBox(width: 11),
        Expanded(child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
          Text(entry.name, maxLines: 1, overflow: TextOverflow.ellipsis, style: TextStyle(color: c.text, fontWeight: FontWeight.w700)),
          if (entry.description.isNotEmpty) Text(entry.description, maxLines: 2, overflow: TextOverflow.ellipsis, style: TextStyle(color: c.secondary, fontSize: 12)),
          Text('${entry.pluginName} · ${entry.mode}', style: TextStyle(color: c.tertiary, fontSize: 10.5)),
        ])),
        IconButton(tooltip: favorite ? '取消收藏' : '收藏', onPressed: () => ctrl.toggleToolFavorite(entry.key),
            icon: Icon(favorite ? Icons.star_rounded : Icons.star_border_rounded, color: favorite ? c.accentWarm : c.secondary)),
      ]),
    ));
  }

  Widget _stat(String label, int count, VoidCallback onTap) => Expanded(child: Padding(padding: const EdgeInsets.only(right: 7), child: YMControlSurface(
    radius: 14, onTap: onTap, padding: const EdgeInsets.all(11),
    child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [Text(label, style: TextStyle(color: context.idj.secondary, fontSize: 11)),
      Text('$count', style: TextStyle(color: context.idj.text, fontSize: 21, fontWeight: FontWeight.w800))]),
  )));

  Widget _chip(String label, bool selected, VoidCallback onTap) => Padding(padding: const EdgeInsets.only(right: 6), child: YMControlSurface(
    radius: 999, focused: selected, onTap: onTap, padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 7),
    child: Text(label, style: TextStyle(color: selected ? context.idj.accent : context.idj.secondary, fontSize: 12)),
  ));

  Widget _action(String label, IconData icon, VoidCallback onTap) => Padding(padding: const EdgeInsets.only(left: 7), child: YMControlSurface(
    radius: 999, onTap: onTap, padding: const EdgeInsets.symmetric(horizontal: 11, vertical: 8),
    child: Row(mainAxisSize: MainAxisSize.min, children: [Icon(icon, size: 16, color: context.idj.secondary), const SizedBox(width: 5), Text(label, style: TextStyle(color: context.idj.text, fontSize: 12))]),
  ));
}
