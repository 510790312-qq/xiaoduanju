import 'package:flutter_test/flutter_test.dart';
import 'package:iduanju_desktop/theme/idj_theme.dart';
import 'package:iduanju_desktop/widgets/tool_component_view.dart';
import 'package:material_ui/material_ui.dart';

void main() {
  testWidgets('recipe components render nested fields without raw JSON', (
    tester,
  ) async {
    await tester.pumpWidget(
      MaterialApp(
        home: IdjThemeScope(
          colors: IdjColors.lightPalette,
          child: Scaffold(
            body: ListView(
              children: const [
                DesktopToolComponent(
                  component: {
                    'type': 'badge',
                    'props': {'text': '查询成功'},
                  },
                ),
                DesktopToolComponent(
                  component: {
                    'type': 'heading',
                    'props': {'text': '查询结果'},
                  },
                ),
                DesktopToolComponent(
                  component: {
                    'type': 'card',
                    'props': {'title': 'QQ 号码', 'text': '2308817010'},
                  },
                ),
                DesktopToolComponent(
                  component: {
                    'type': 'card',
                    'props': {'title': '详情'},
                    'children': [
                      {
                        'type': 'text',
                        'props': {'text': '结构化摘要'},
                      },
                      {
                        'type': 'progress',
                        'props': {'value': 0.5},
                      },
                      {
                        'type': 'link',
                        'props': {
                          'title': '打开原文',
                          'url': 'https://example.com/a',
                        },
                      },
                      {
                        'type': 'table',
                        'props': {
                          'rows': [
                            ['名称'],
                            ['QQ', '2308817010'],
                          ],
                        },
                      },
                    ],
                  },
                ),
              ],
            ),
          ),
        ),
      ),
    );

    expect(find.text('查询成功'), findsOneWidget);
    expect(find.text('查询结果'), findsOneWidget);
    expect(find.text('QQ 号码'), findsOneWidget);
    expect(find.text('2308817010'), findsWidgets);
    expect(find.text('结构化摘要'), findsOneWidget);
    expect(find.byType(LinearProgressIndicator), findsOneWidget);
    expect(find.textContaining('https://example.com/a'), findsOneWidget);
    expect(find.textContaining('qq_numbers'), findsNothing);
    expect(tester.takeException(), isNull);
  });
}
