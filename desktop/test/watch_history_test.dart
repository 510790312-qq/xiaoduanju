import 'package:flutter_test/flutter_test.dart';
import 'package:iduanju_desktop/core/app_controller.dart';
import 'package:iduanju_desktop/core/models.dart';
import 'package:iduanju_desktop/screens/plugins_screen.dart';
import 'package:iduanju_desktop/theme/idj_theme.dart';
import 'package:material_ui/material_ui.dart';

class _LibraryController extends Fake implements AppController {
  @override
  AppSettings get settings => const AppSettings();

  @override
  List<InstalledPlugin> plugins = [];

  @override
  Map<String, PluginAccountProfile> get accountProfiles => const {};

  @override
  List<FavoriteMedia> favorites = [];

  @override
  List<WatchProgress> history = [];
}

Future<void> _showLibrary(
  WidgetTester tester,
  _LibraryController ctrl,
  int count,
) async {
  ctrl.history = List.generate(
    count,
    (i) => WatchProgress.fromJson({
      'sid': 'test:${i + 1}',
      'title': '记录 ${i + 1}',
      'epTitle': '长剧名和集数' * 10,
    }),
  );
  await tester.pumpWidget(
    MaterialApp(
      home: IdjThemeScope(
        colors: IdjColors.lightPalette,
        child: Scaffold(body: PluginsScreen(ctrl: ctrl)),
      ),
    ),
  );
  await tester.pumpAndSettle();
}

void main() {
  testWidgets('119 records can expand, scroll to the last title and collapse', (
    tester,
  ) async {
    await tester.binding.setSurfaceSize(const Size(1280, 800));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    final ctrl = _LibraryController();
    await _showLibrary(tester, ctrl, 119);
    expect(find.text('119 条'), findsOneWidget);
    expect(find.text('记录 12'), findsOneWidget);
    expect(find.text('记录 13'), findsNothing);
    await tester.tap(find.text('展开全部'));
    await tester.pumpAndSettle();
    expect(find.text('收起'), findsOneWidget);
    expect(find.text('记录 13'), findsOneWidget);
    expect(
      find.text('记录 119'),
      findsNothing,
      reason: 'Build off-screen rows lazily',
    );
    await tester.scrollUntilVisible(find.text('记录 119'), 380);
    await tester.pumpAndSettle();
    expect(find.text('记录 119').hitTestable(), findsOneWidget);
    await tester.scrollUntilVisible(find.text('收起'), -380);
    await tester.pumpAndSettle();
    await tester.tap(find.text('收起'));
    await tester.pumpAndSettle();
    expect(find.text('记录 13'), findsNothing);
    expect(find.text('我的收藏'), findsOneWidget);
    expect(ctrl.history, hasLength(119));
  });

  testWidgets(
    'history controls follow empty, preview and expanded list sizes',
    (tester) async {
      await tester.binding.setSurfaceSize(const Size(960, 640));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      final ctrl = _LibraryController();
      await _showLibrary(tester, ctrl, 12);
      expect(find.text('展开全部'), findsNothing);
      expect(find.text('清空历史'), findsOneWidget);
      await _showLibrary(tester, ctrl, 13);
      await tester.tap(find.text('展开全部'));
      await tester.pumpAndSettle();
      expect(find.text('记录 13'), findsOneWidget);
      await _showLibrary(tester, ctrl, 12);
      expect(find.text('收起'), findsNothing);
      expect(find.text('记录 13'), findsNothing);
      await _showLibrary(tester, ctrl, 0);
      expect(find.textContaining('暂无观看记录'), findsOneWidget);
      expect(find.text('清空历史'), findsNothing);
      expect(find.text('展开全部'), findsNothing);
      await _showLibrary(tester, ctrl, 14);
      expect(find.text('展开全部'), findsOneWidget);
      expect(find.text('记录 13'), findsNothing);
    },
  );

  testWidgets('accounts and favorites stay reachable around a long history', (
    tester,
  ) async {
    await tester.binding.setSurfaceSize(const Size(1280, 800));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    final ctrl = _LibraryController();
    ctrl.plugins.add(
      InstalledPlugin.fromJson({
        'id': 'test',
        'manifest': {
          'name': '测试源',
          'permissions': {'login': true},
        },
      }),
    );
    ctrl.favorites.add(
      const FavoriteMedia(
        sid: 'test:favorite',
        pluginId: 'test',
        title: '收藏样例',
        cover: '',
        updatedAtMs: 1,
      ),
    );
    await _showLibrary(tester, ctrl, 119);
    expect(find.text('测试源 登录'), findsOneWidget);
    await tester.tap(find.text('展开全部'));
    await tester.pumpAndSettle();
    await tester.scrollUntilVisible(find.text('收藏样例'), 400);
    await tester.pumpAndSettle();
    expect(find.text('收藏样例').hitTestable(), findsOneWidget);
    await tester.scrollUntilVisible(find.text('测试源 登录'), -400);
    await tester.pumpAndSettle();
    expect(find.text('收起'), findsOneWidget);
  });
}
