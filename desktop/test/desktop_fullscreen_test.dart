import 'package:flutter_test/flutter_test.dart';
import 'package:iduanju_desktop/core/app_controller.dart';

void main() {
  group('Issue #142: DesktopFullScreenState (keeping OS taskbar visible)', () {
    test('enters and exits desktopFullScreen while preserving prior maximize state', () {
      final s = DesktopFullScreenState();
      expect(s.desktopFullScreen, isFalse);
      expect(s.windowFullScreen, isFalse);
      expect(s.isImmersivePlayer, isFalse);

      // Entering from normal windowed mode requests maximize() and enables immersive layout without OS fullscreen.
      expect(s.enterDesktopFullScreen(currentlyMaximized: false), isTrue);
      expect(s.desktopFullScreen, isTrue);
      expect(s.windowFullScreen, isFalse);
      expect(s.windowMaximized, isTrue);
      expect(s.isImmersivePlayer, isTrue);

      // Exiting restores unmaximized state.
      expect(s.exitDesktopFullScreen(), isTrue);
      expect(s.desktopFullScreen, isFalse);
      expect(s.windowMaximized, isFalse);
      expect(s.isImmersivePlayer, isFalse);

      // Entering from an already-maximized window does not call maximize() or unmaximize().
      s.onWindowMaximizedChanged(true);
      expect(s.enterDesktopFullScreen(currentlyMaximized: true), isFalse);
      expect(s.desktopFullScreen, isTrue);
      expect(s.exitDesktopFullScreen(), isFalse);
      expect(s.windowMaximized, isTrue);

      // Manually unmaximizing window exits desktopFullScreen cleanly.
      s.enterDesktopFullScreen(currentlyMaximized: false);
      expect(s.onWindowMaximizedChanged(false), isTrue);
      expect(s.desktopFullScreen, isFalse);
      expect(s.isImmersivePlayer, isFalse);

      // Entering true OS fullscreen clears desktopFullScreen while staying immersive.
      s.enterDesktopFullScreen(currentlyMaximized: false);
      expect(s.onWindowFullScreenChanged(true), isTrue);
      expect(s.desktopFullScreen, isFalse);
      expect(s.windowFullScreen, isTrue);
      expect(s.isImmersivePlayer, isTrue);
    });
  });
}
