import 'package:flutter_test/flutter_test.dart';
import 'package:iduanju_desktop/theme/idj_theme.dart';
import 'package:iduanju_desktop/widgets/desktop_resource_page.dart';
import 'package:material_ui/material_ui.dart';

void main() {
  for (final title in ['RSS 阅读', '工具']) {
    testWidgets('$title clears the desktop titlebar and navigation rail', (tester) async {
      await tester.pumpWidget(MaterialApp(
        home: IdjThemeScope(
          colors: IdjColors.lightPalette,
          child: Scaffold(
            body: DesktopResourcePage(
              child: Padding(
                padding: const EdgeInsets.fromLTRB(20, 16, 20, 10),
                child: Text(title),
              ),
            ),
          ),
        ),
      ));

      final rect = tester.getRect(find.text(title));
      expect(rect.left, greaterThanOrEqualTo(92), reason: '$title must clear the floating navigation rail');
      expect(rect.top, greaterThanOrEqualTo(62), reason: '$title must clear the 50px system titlebar');
    });
  }
}
