import 'package:material_ui/material_ui.dart';
import 'package:media_kit/media_kit.dart';
import 'package:window_manager/window_manager.dart';
import 'core/app_controller.dart';
import 'core/http_proxy_override.dart';
import 'core/tray_service.dart';
import 'screens/desktop_shell.dart';
import 'theme/idj_theme.dart';
import 'widgets/desktop_chrome.dart';

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  IdjDesktopHttpOverrides.install();
  // Generous in-memory image cache so covers and comic pages never reload/flicker across tab switches
  PaintingBinding.instance.imageCache.maximumSize = 2000;
  PaintingBinding.instance.imageCache.maximumSizeBytes = 256 << 20;
  MediaKit.ensureInitialized();
  await windowManager.ensureInitialized();

  const windowOptions = WindowOptions(
    size: Size(1360, 860),
    minimumSize: Size(960, 640),
    center: true,
    backgroundColor: Colors.transparent,
    titleBarStyle: TitleBarStyle.hidden,
    title: 'X短剧',
  );
  windowManager.waitUntilReadyToShow(windowOptions, () async {
    await windowManager.show();
    await windowManager.focus();
  });

  final controller = AppController();
  final trayService = TrayService(controller);
  await trayService.init();
  controller.bootstrap();
  runApp(IDuanJuDesktopApp(controller: controller));
}

class IDuanJuDesktopApp extends StatelessWidget {
  final AppController controller;
  const IDuanJuDesktopApp({super.key, required this.controller});

  ThemeData _buildTheme(Brightness brightness, String fontPreset) {
    final fontFamily = IdjFonts.primarySans(fontPreset);
    final fallbacks = IdjFonts.sansFallback(fontPreset);
    final base = ThemeData(
      brightness: brightness,
      scaffoldBackgroundColor:
          brightness == Brightness.dark ? const Color(0xFF0A0A0C) : const Color(0xFFF6F5F1),
      useMaterial3: true,
      fontFamily: fontFamily,
      fontFamilyFallback: fallbacks,
    );
    return base.copyWith(
      textTheme: base.textTheme.apply(
        fontFamily: fontFamily,
        fontFamilyFallback: fallbacks,
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    return AnimatedBuilder(
      animation: controller,
      builder: (_, _) {
        final dark = controller.settings.darkMode;
        // Native window backdrop follows the mode so no dark frame strip
        // shows around the Flutter surface in light mode (and vice versa).
        // The now-playing page is always dark; the native window backdrop
        // follows it so no light frame strip shows around the page.
        windowManager.setBackgroundColor(
          dark || controller.musicNowPlayingOpen
              ? const Color(0xFF0C0C10)
              : const Color(0xFFF6F5F1),
        );
        final preset = controller.settings.fontPreset;
        // Scope above MaterialApp so Navigator-overlay surfaces
        // (dialogs, menus) also resolve context.idj to the active
        // palette instead of the dark fallback — previously the
        // subscription detail dialog stayed dark in 暖纸昼光 mode.
        return IdjThemeScope(
          colors: dark ? IdjColors.darkPalette : IdjColors.lightPalette,
          child: MaterialApp(
            title: 'X短剧',
            debugShowCheckedModeBanner: false,
            scrollBehavior: const DesktopScrollBehavior(),
            themeMode: dark ? ThemeMode.dark : ThemeMode.light,
            theme: _buildTheme(Brightness.light, preset),
            darkTheme: _buildTheme(Brightness.dark, preset),
            home: DesktopShell(ctrl: controller),
          ),
        );
      },
    );
  }
}
