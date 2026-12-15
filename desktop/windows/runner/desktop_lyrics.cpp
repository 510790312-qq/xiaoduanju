#include "desktop_lyrics.h"

#include <flutter/encodable_value.h>

#include <algorithm>
#include <cmath>
#include <cstring>

namespace {

constexpr wchar_t kClassName[] = L"XDuanJuDesktopLyrics";
constexpr int kWidth = 760;
constexpr int kHeight = 96;

std::wstring Utf8ToWide(const std::string& s) {
  if (s.empty()) return L"";
  int len = ::MultiByteToWideChar(CP_UTF8, 0, s.data(),
                                  static_cast<int>(s.size()), nullptr, 0);
  if (len <= 0) return L"";
  std::wstring out(static_cast<size_t>(len), L'\0');
  ::MultiByteToWideChar(CP_UTF8, 0, s.data(), static_cast<int>(s.size()),
                        out.data(), len);
  return out;
}

std::string StringArg(const flutter::EncodableMap& map, const char* key) {
  auto it = map.find(flutter::EncodableValue(key));
  if (it == map.end()) return "";
  if (const auto* v = std::get_if<std::string>(&it->second)) return *v;
  return "";
}

bool BoolArg(const flutter::EncodableMap& map, const char* key, bool fallback) {
  auto it = map.find(flutter::EncodableValue(key));
  if (it == map.end()) return fallback;
  if (const auto* v = std::get_if<bool>(&it->second)) return *v;
  return fallback;
}

double DoubleArg(const flutter::EncodableMap& map, const char* key,
                 double fallback) {
  auto it = map.find(flutter::EncodableValue(key));
  if (it == map.end()) return fallback;
  if (const auto* v = std::get_if<double>(&it->second)) return *v;
  if (const auto* v = std::get_if<int64_t>(&it->second)) {
    return static_cast<double>(*v);
  }
  if (const auto* v = std::get_if<int32_t>(&it->second)) {
    return static_cast<double>(*v);
  }
  return fallback;
}

int64_t IntArg(const flutter::EncodableMap& map, const char* key,
               int64_t fallback) {
  auto it = map.find(flutter::EncodableValue(key));
  if (it == map.end()) return fallback;
  if (const auto* v = std::get_if<int64_t>(&it->second)) return *v;
  if (const auto* v = std::get_if<int32_t>(&it->second)) return *v;
  if (const auto* v = std::get_if<double>(&it->second)) {
    return static_cast<int64_t>(*v);
  }
  return fallback;
}

COLORREF MixColor(COLORREF a, COLORREF b, double t) {
  auto mix = [t](int x, int y) {
    return static_cast<int>(std::lround(x + (y - x) * t));
  };
  return RGB(mix(GetRValue(a), GetRValue(b)),
             mix(GetGValue(a), GetGValue(b)),
             mix(GetBValue(a), GetBValue(b)));
}

}  // namespace

DesktopLyricsWindow::~DesktopLyricsWindow() {
  if (hwnd_ != nullptr) {
    ::DestroyWindow(hwnd_);
    hwnd_ = nullptr;
  }
}

void DesktopLyricsWindow::RegisterChannel(
    flutter::BinaryMessenger* messenger) {
  channel_ = std::make_unique<flutter::MethodChannel<flutter::EncodableValue>>(
      messenger, "app.iduanju/desktop_lyrics",
      &flutter::StandardMethodCodec::GetInstance());
  channel_->SetMethodCallHandler(
      [this](const flutter::MethodCall<flutter::EncodableValue>& call,
             std::unique_ptr<flutter::MethodResult<flutter::EncodableValue>>
                 result) {
        flutter::EncodableMap args;
        if (const auto* map =
                std::get_if<flutter::EncodableMap>(call.arguments())) {
          args = *map;
        }
        if (call.method_name() == "show") {
          Show(BoolArg(args, "dark", true),
               DoubleArg(args, "bgOpacity", bg_opacity_),
               IntArg(args, "color", color_argb_));
          result->Success();
        } else if (call.method_name() == "hide") {
          Hide();
          result->Success();
        } else if (call.method_name() == "setText") {
          SetText(StringArg(args, "line"), StringArg(args, "next"),
                  BoolArg(args, "dark", dark_));
          result->Success();
        } else if (call.method_name() == "setStyle") {
          SetStyle(BoolArg(args, "dark", dark_),
                   DoubleArg(args, "bgOpacity", bg_opacity_),
                   IntArg(args, "color", color_argb_));
          result->Success();
        } else {
          result->NotImplemented();
        }
      });
}

void DesktopLyricsWindow::Show(bool dark, double bg_opacity,
                               int64_t color_argb) {
  dark_ = dark;
  bg_opacity_ = std::clamp(bg_opacity, 0.0, 1.0);
  color_argb_ = color_argb;
  if (hwnd_ == nullptr) {
    WNDCLASSW wc = {};
    wc.lpfnWndProc = &DesktopLyricsWindow::WndProc;
    wc.hInstance = ::GetModuleHandleW(nullptr);
    wc.lpszClassName = kClassName;
    wc.hCursor = ::LoadCursorW(nullptr, IDC_SIZEALL);
    wc.style = CS_DBLCLKS;
    ::RegisterClassW(&wc);

    // Bottom-center of the primary work area, above the taskbar.
    RECT work = {};
    ::SystemParametersInfoW(SPI_GETWORKAREA, 0, &work, 0);
    int x = work.left + ((work.right - work.left) - kWidth) / 2;
    int y = work.bottom - kHeight - 28;

    hwnd_ = ::CreateWindowExW(
        WS_EX_TOPMOST | WS_EX_TOOLWINDOW | WS_EX_LAYERED | WS_EX_NOACTIVATE,
        kClassName, L"桌面歌词", WS_POPUP, x, y, kWidth, kHeight, nullptr,
        nullptr, ::GetModuleHandleW(nullptr), this);
    if (hwnd_ == nullptr) return;
  }
  Render();
  ::ShowWindow(hwnd_, SW_SHOWNOACTIVATE);
  ::SetWindowPos(hwnd_, HWND_TOPMOST, 0, 0, 0, 0,
                 SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE);
}

void DesktopLyricsWindow::Hide() {
  if (hwnd_ != nullptr) {
    ::ShowWindow(hwnd_, SW_HIDE);
  }
}

void DesktopLyricsWindow::SetText(const std::string& line,
                                  const std::string& next, bool dark) {
  line_ = Utf8ToWide(line);
  next_ = Utf8ToWide(next);
  dark_ = dark;
  if (hwnd_ != nullptr && ::IsWindowVisible(hwnd_)) {
    Render();
  }
}

void DesktopLyricsWindow::SetStyle(bool dark, double bg_opacity,
                                   int64_t color_argb) {
  dark_ = dark;
  bg_opacity_ = std::clamp(bg_opacity, 0.0, 1.0);
  color_argb_ = color_argb;
  if (hwnd_ != nullptr && ::IsWindowVisible(hwnd_)) {
    Render();
  }
}

// Per-pixel alpha rendering: the background carries bg_opacity_ alpha
// (0 = fully transparent) while lyric text stays opaque, so the user
// can fade the backdrop without fading the words.
void DesktopLyricsWindow::Render() {
  if (hwnd_ == nullptr) return;
  RECT rc = {};
  ::GetClientRect(hwnd_, &rc);
  const int width = rc.right - rc.left;
  const int height = rc.bottom - rc.top;
  if (width <= 0 || height <= 0) return;

  const COLORREF bg = dark_ ? RGB(18, 18, 22) : RGB(250, 248, 243);
  COLORREF fg = dark_ ? RGB(244, 244, 246) : RGB(20, 20, 22);
  if (color_argb_ != 0) {
    fg = RGB(static_cast<BYTE>((color_argb_ >> 16) & 0xFF),
             static_cast<BYTE>((color_argb_ >> 8) & 0xFF),
             static_cast<BYTE>(color_argb_ & 0xFF));
  }
  // Next line: same hue, pulled toward the background.
  const COLORREF dim = MixColor(fg, bg, 0.45);
  // Soft shadow keeps text readable over a transparent background.
  const COLORREF shadow = dark_ ? RGB(0, 0, 0) : RGB(255, 255, 255);

  HDC screen = ::GetDC(nullptr);
  HDC mem = ::CreateCompatibleDC(screen);
  BITMAPINFO bmi = {};
  bmi.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
  bmi.bmiHeader.biWidth = width;
  bmi.bmiHeader.biHeight = -height;  // top-down
  bmi.bmiHeader.biPlanes = 1;
  bmi.bmiHeader.biBitCount = 32;
  bmi.bmiHeader.biCompression = BI_RGB;
  void* bits = nullptr;
  HBITMAP bmp = ::CreateDIBSection(screen, &bmi, DIB_RGB_COLORS, &bits,
                                   nullptr, 0);
  if (bmp == nullptr || bits == nullptr) {
    ::DeleteDC(mem);
    ::ReleaseDC(nullptr, screen);
    return;
  }
  HGDIOBJ old_bmp = ::SelectObject(mem, bmp);

  HBRUSH brush = ::CreateSolidBrush(bg);
  ::FillRect(mem, &rc, brush);
  ::DeleteObject(brush);
  ::SetBkMode(mem, TRANSPARENT);

  auto draw_line = [&](const std::wstring& text, int top, int line_height,
                       int font_px, COLORREF color, int weight) {
    if (text.empty()) return;
    HFONT font = ::CreateFontW(-font_px, 0, 0, 0, weight, FALSE, FALSE, FALSE,
                               DEFAULT_CHARSET, OUT_DEFAULT_PRECIS,
                               CLIP_DEFAULT_PRECIS, CLEARTYPE_QUALITY,
                               DEFAULT_PITCH | FF_DONTCARE,
                               L"Microsoft YaHei UI");
    HGDIOBJ old_font = ::SelectObject(mem, font);
    RECT line_rc = {24, top, rc.right - 24, top + line_height};
    if (bg_opacity_ < 0.85) {
      ::SetTextColor(mem, shadow);
      RECT shadow_rc = line_rc;
      ::OffsetRect(&shadow_rc, 1, 1);
      ::DrawTextW(mem, text.c_str(), -1, &shadow_rc,
                  DT_CENTER | DT_VCENTER | DT_SINGLELINE | DT_END_ELLIPSIS);
    }
    ::SetTextColor(mem, color);
    ::DrawTextW(mem, text.c_str(), -1, &line_rc,
                DT_CENTER | DT_VCENTER | DT_SINGLELINE | DT_END_ELLIPSIS);
    ::SelectObject(mem, old_font);
    ::DeleteObject(font);
  };

  draw_line(line_, 8, 48, 30, fg, FW_BOLD);
  draw_line(next_, 56, 32, 19, dim, FW_NORMAL);
  ::GdiFlush();

  // Convert to premultiplied BGRA: background pixels get bg alpha,
  // text pixels ramp to opaque with their coverage (distance from bg).
  const int bg_alpha = static_cast<int>(std::lround(bg_opacity_ * 255.0));
  const int bg_r = GetRValue(bg);
  const int bg_g = GetGValue(bg);
  const int bg_b = GetBValue(bg);
  auto* px = static_cast<BYTE*>(bits);
  for (int i = 0; i < width * height; ++i) {
    BYTE* p = px + i * 4;  // BGRA
    const int dist = std::max({std::abs(p[2] - bg_r), std::abs(p[1] - bg_g),
                               std::abs(p[0] - bg_b)});
    const double coverage = std::min(1.0, dist / 160.0);
    const int alpha = static_cast<int>(std::lround(
        bg_alpha + (255 - bg_alpha) * coverage));
    p[0] = static_cast<BYTE>(p[0] * alpha / 255);
    p[1] = static_cast<BYTE>(p[1] * alpha / 255);
    p[2] = static_cast<BYTE>(p[2] * alpha / 255);
    p[3] = static_cast<BYTE>(alpha);
  }

  POINT src = {0, 0};
  SIZE size = {width, height};
  BLENDFUNCTION blend = {};
  blend.BlendOp = AC_SRC_OVER;
  blend.SourceConstantAlpha = 255;
  blend.AlphaFormat = AC_SRC_ALPHA;
  ::UpdateLayeredWindow(hwnd_, screen, nullptr, &size, mem, &src, 0, &blend,
                        ULW_ALPHA);

  ::SelectObject(mem, old_bmp);
  ::DeleteObject(bmp);
  ::DeleteDC(mem);
  ::ReleaseDC(nullptr, screen);
}

LRESULT CALLBACK DesktopLyricsWindow::WndProc(HWND hwnd, UINT msg,
                                              WPARAM wparam, LPARAM lparam) {
  DesktopLyricsWindow* self = reinterpret_cast<DesktopLyricsWindow*>(
      ::GetWindowLongPtrW(hwnd, GWLP_USERDATA));
  switch (msg) {
    case WM_NCCREATE: {
      auto* cs = reinterpret_cast<CREATESTRUCTW*>(lparam);
      ::SetWindowLongPtrW(hwnd, GWLP_USERDATA,
                          reinterpret_cast<LONG_PTR>(cs->lpCreateParams));
      return TRUE;
    }
    case WM_PAINT: {
      // Content comes from UpdateLayeredWindow; just validate.
      PAINTSTRUCT ps = {};
      ::BeginPaint(hwnd, &ps);
      ::EndPaint(hwnd, &ps);
      return 0;
    }
    case WM_LBUTTONDOWN:
      // Drag anywhere to move the floating window. With a fully
      // transparent background only the text area receives clicks;
      // that is the expected trade-off of 0% opacity.
      ::ReleaseCapture();
      ::SendMessageW(hwnd, WM_NCLBUTTONDOWN, HTCAPTION, 0);
      return 0;
    case WM_LBUTTONDBLCLK:
      if (self != nullptr) {
        ::ShowWindow(hwnd, SW_HIDE);
        if (self->channel_) {
          self->channel_->InvokeMethod("closed", nullptr);
        }
      }
      return 0;
    case WM_ERASEBKGND:
      return 1;
    default:
      return ::DefWindowProcW(hwnd, msg, wparam, lparam);
  }
}
