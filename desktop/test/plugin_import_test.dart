import 'package:flutter_test/flutter_test.dart';
import 'package:iduanju_desktop/core/app_controller.dart';

void main() {
  test(
    'Local import distinguishes failed, skipped and CMS entries',
    () {
      final result = AppControllerPluginsExt.pluginImportSummary({
        'installed': [<String, dynamic>{}],
        'failed': 2,
        'skipped': 3,
        'cmsAdded': 4,
        'oneTime': true,
      });
      for (final part in ['已安装 1', '失败 2', '跳过 3', '已添加 4 个采集站', '不自动刷新']) {
        expect(result, contains(part));
      }
    },
  );

  test('Empty results never claim successful installation', () {
    expect(
      AppControllerPluginsExt.pluginImportSummary({'installed': []}),
      '未安装任何插件',
    );
  });
}
