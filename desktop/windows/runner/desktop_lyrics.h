#ifndef RUNNER_DESKTOP_LYRICS_H_
#define RUNNER_DESKTOP_LYRICS_H_

#include <flutter/method_channel.h>
#include <flutter/standard_method_codec.h>
#include <windows.h>

#include <cstdint>
#include <memory>
#include <string>

// Native always-on-top desktop lyrics window (separate from the Flutter
// view, so it stays visible while the main window is minimized).
// Drag to move; double-click to close (reported back to Dart).
class DesktopLyricsWindow {
 public:
  DesktopLyricsWindow() = default;
  ~DesktopLyricsWindow();

  DesktopLyricsWindow(const DesktopLyricsWindow&) = delete;
  DesktopLyricsWindow& operator=(const DesktopLyricsWindow&) = delete;

  // Registers the "app.iduanju/desktop_lyrics" method channel on the
  // given binary messenger. Double-clicking the window closed invokes
  // the "closed" method back into Dart.
  void RegisterChannel(flutter::BinaryMessenger* messenger);

 private:
  void Show(bool dark, double bg_opacity, int64_t color_argb);
  void Hide();
  void SetText(const std::string& line, const std::string& next, bool dark);
  void SetStyle(bool dark, double bg_opacity, int64_t color_argb);
  void Render();
  static LRESULT CALLBACK WndProc(HWND hwnd, UINT msg, WPARAM wparam,
                                  LPARAM lparam);

  HWND hwnd_ = nullptr;
  bool dark_ = true;
  // Background opacity 0.0 (fully transparent) .. 1.0; text stays opaque
  // via per-pixel alpha (UpdateLayeredWindow).
  double bg_opacity_ = 0.92;
  // ARGB text color; 0 follows the light/dark default.
  int64_t color_argb_ = 0;
  std::wstring line_;
  std::wstring next_;
  std::unique_ptr<flutter::MethodChannel<flutter::EncodableValue>> channel_;
};

#endif  // RUNNER_DESKTOP_LYRICS_H_
