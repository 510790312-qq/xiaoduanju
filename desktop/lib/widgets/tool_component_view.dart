import 'package:material_ui/material_ui.dart';

import '../theme/doodle_kit.dart';
import '../theme/idj_theme.dart';

class DesktopToolComponent extends StatelessWidget {
  final Map<String, dynamic> component;
  const DesktopToolComponent({super.key, required this.component});

  @override
  Widget build(BuildContext context) {
    final c = context.idj;
    final props = (component['props'] as Map? ?? const {})
        .cast<String, dynamic>();
    final type = component['type']?.toString() ?? 'text';
    final title = props['title']?.toString() ?? '';
    final text = props['text']?.toString() ?? '';
    final children = (component['children'] as List? ?? const [])
        .whereType<Map>()
        .map(
          (it) => DesktopToolComponent(component: it.cast<String, dynamic>()),
        )
        .toList();
    final content = switch (type) {
      'column' || 'list' => Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: children,
      ),
      'row' ||
      'grid' ||
      'tabs' ||
      'pager' => Wrap(spacing: 10, runSpacing: 10, children: children),
      'card' => YMControlSurface(
        radius: 14,
        padding: const EdgeInsets.all(14),
        child: SizedBox(
          width: double.infinity,
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              if (title.isNotEmpty)
                Padding(
                  padding: const EdgeInsets.only(bottom: 8),
                  child: Text(
                    title,
                    style: TextStyle(
                      color: c.secondary,
                      fontWeight: FontWeight.w600,
                    ),
                  ),
                ),
              if (children.isEmpty)
                SelectableText(
                  text,
                  style: TextStyle(color: c.text, height: 1.6),
                )
              else
                ...children,
            ],
          ),
        ),
      ),
      'heading' => Text(
        text.isNotEmpty ? text : title,
        style: TextStyle(
          color: c.text,
          fontSize: 22,
          fontWeight: FontWeight.w800,
        ),
      ),
      'badge' => Container(
        padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 5),
        decoration: BoxDecoration(
          color: c.accentSoft,
          borderRadius: BorderRadius.circular(999),
        ),
        child: Text(
          text.isNotEmpty ? text : title,
          style: TextStyle(color: c.accent, fontWeight: FontWeight.w600),
        ),
      ),
      'empty' => YMControlSurface(
        radius: 14,
        padding: const EdgeInsets.all(16),
        child: SizedBox(
          width: double.infinity,
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                title,
                style: TextStyle(color: c.text, fontWeight: FontWeight.w700),
              ),
              if (text.isNotEmpty)
                Padding(
                  padding: const EdgeInsets.only(top: 5),
                  child: Text(text, style: TextStyle(color: c.secondary)),
                ),
            ],
          ),
        ),
      ),
      'progress' => LinearProgressIndicator(
        value: (props['value'] as num?)?.toDouble().clamp(0.0, 1.0),
        color: c.accent,
        backgroundColor: c.surface,
      ),
      'image' => _image(props),
      'table' => _table(c, props['rows']),
      'chart' => _chart(c, props['data']),
      'link' => YMControlSurface(
        radius: 12,
        padding: const EdgeInsets.all(12),
        child: SizedBox(
          width: double.infinity,
          child: SelectableText(
            [
              if (title.isNotEmpty) title,
              props['url']?.toString() ?? '',
            ].join('\n'),
            style: TextStyle(color: c.accent, height: 1.5),
          ),
        ),
      ),
      _ => YMControlSurface(
        radius: 14,
        padding: const EdgeInsets.all(14),
        child: SizedBox(
          width: double.infinity,
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              if (title.isNotEmpty)
                Padding(
                  padding: const EdgeInsets.only(bottom: 6),
                  child: Text(title, style: TextStyle(color: c.secondary)),
                ),
              SelectableText(
                text.isNotEmpty ? text : '不支持的组件：$type',
                style: TextStyle(
                  color: c.text,
                  fontFamily: switch (type) {
                    'json' || 'code' || 'diff' => 'IdjMono',
                    _ => null,
                  },
                  height: 1.6,
                ),
              ),
            ],
          ),
        ),
      ),
    };
    return Padding(padding: const EdgeInsets.only(top: 12), child: content);
  }

  Widget _image(Map<String, dynamic> props) {
    final raw = props['src']?.toString() ?? props['url']?.toString() ?? '';
    final uri = Uri.tryParse(raw);
    if (uri == null || !uri.isScheme('http') && !uri.isScheme('https')) {
      return const SizedBox.shrink();
    }
    return ClipRRect(
      borderRadius: BorderRadius.circular(14),
      child: Image.network(
        uri.toString(),
        errorBuilder: (_, _, _) => const SizedBox.shrink(),
      ),
    );
  }

  Widget _table(IdjColors c, dynamic raw) {
    final rows = (raw as List? ?? const [])
        .whereType<List>()
        .where((row) => row.isNotEmpty)
        .take(500)
        .toList();
    final columns = rows
        .fold<int>(0, (count, row) => count > row.length ? count : row.length)
        .clamp(0, 20);
    if (columns == 0) return const SizedBox.shrink();
    return YMControlSurface(
      radius: 14,
      padding: const EdgeInsets.all(12),
      child: Table(
        border: TableBorder.all(color: c.hairline),
        children: rows
            .map(
              (row) => TableRow(
                children: List.generate(
                  columns,
                  (index) => Padding(
                    padding: const EdgeInsets.all(8),
                    child: Text(
                      index < row.length ? row[index]?.toString() ?? '' : '',
                      style: TextStyle(color: c.text, fontSize: 12),
                    ),
                  ),
                ),
              ),
            )
            .toList(),
      ),
    );
  }

  Widget _chart(IdjColors c, dynamic raw) {
    final values = (raw as List? ?? const [])
        .whereType<num>()
        .take(100)
        .map((it) => it.toDouble())
        .toList();
    final max = values.fold<double>(0, (a, b) => a > b ? a : b);
    return SizedBox(
      height: 160,
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.end,
        children: values
            .map(
              (value) => Expanded(
                child: Padding(
                  padding: const EdgeInsets.symmetric(horizontal: 2),
                  child: FractionallySizedBox(
                    heightFactor: max <= 0 ? 0 : (value / max).clamp(0.0, 1.0),
                    alignment: Alignment.bottomCenter,
                    child: DecoratedBox(
                      decoration: BoxDecoration(
                        color: c.accent,
                        borderRadius: BorderRadius.circular(3),
                      ),
                    ),
                  ),
                ),
              ),
            )
            .toList(),
      ),
    );
  }
}
