#include "desktop_lyrics.h"

#include <flutter/encodable_value.h>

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
          Show(BoolArg(args, "dark", true));
          result->Success();
        } else if (call.method_name() == "hide") {
          Hide();
          result->Success();
        } else if (call.method_name() == "setText") {
          SetText(StringArg(args, "line"), StringArg(args, "next"),
                  BoolArg(args, "dark", dark_));
          result->Success();
        } else {
          result->NotImplemented();
        }
      });
}

void DesktopLyricsWindow::Show(bool dark) {
  dark_ = dark;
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
    ::SetLayeredWindowAttributes(hwnd_, 0, 242, LWA_ALPHA);
  }
  ::ShowWindow(hwnd_, SW_SHOWNOACTIVATE);
  ::SetWindowPos(hwnd_, HWND_TOPMOST, 0, 0, 0, 0,
                 SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE);
  ::InvalidateRect(hwnd_, nullptr, TRUE);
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
    ::InvalidateRect(hwnd_, nullptr, TRUE);
  }
}

void DesktopLyricsWindow::Paint(HDC hdc) {
  RECT rc = {};
  ::GetClientRect(hwnd_, &rc);

  // Double-buffer to avoid flicker on line changes.
  HDC mem = ::CreateCompatibleDC(hdc);
  HBITMAP bmp = ::CreateCompatibleBitmap(hdc, rc.right, rc.bottom);
  HGDIOBJ old_bmp = ::SelectObject(mem, bmp);

  const COLORREF bg = dark_ ? RGB(18, 18, 22) : RGB(250, 248, 243);
  const COLORREF fg = dark_ ? RGB(244, 244, 246) : RGB(20, 20, 22);
  const COLORREF dim = dark_ ? RGB(154, 156, 166) : RGB(100, 102, 110);

  HBRUSH brush = ::CreateSolidBrush(bg);
  ::FillRect(mem, &rc, brush);
  ::DeleteObject(brush);

  ::SetBkMode(mem, TRANSPARENT);

  auto draw_line = [&](const std::wstring& text, int top, int height,
                       int font_px, COLORREF color, int weight) {
    if (text.empty()) return;
    HFONT font = ::CreateFontW(-font_px, 0, 0, 0, weight, FALSE, FALSE, FALSE,
                               DEFAULT_CHARSET, OUT_DEFAULT_PRECIS,
                               CLIP_DEFAULT_PRECIS, CLEARTYPE_QUALITY,
                               DEFAULT_PITCH | FF_DONTCARE,
                               L"Microsoft YaHei UI");
    HGDIOBJ old_font = ::SelectObject(mem, font);
    ::SetTextColor(mem, color);
    RECT line_rc = {24, top, rc.right - 24, top + height};
    ::DrawTextW(mem, text.c_str(), -1, &line_rc,
                DT_CENTER | DT_VCENTER | DT_SINGLELINE | DT_END_ELLIPSIS);
    ::SelectObject(mem, old_font);
    ::DeleteObject(font);
  };

  draw_line(line_, 8, 48, 30, fg, FW_BOLD);
  draw_line(next_, 56, 32, 19, dim, FW_NORMAL);

  ::BitBlt(hdc, 0, 0, rc.right, rc.bottom, mem, 0, 0, SRCCOPY);
  ::SelectObject(mem, old_bmp);
  ::DeleteObject(bmp);
  ::DeleteDC(mem);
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
      PAINTSTRUCT ps = {};
      HDC hdc = ::BeginPaint(hwnd, &ps);
      if (self != nullptr) self->Paint(hdc);
      ::EndPaint(hwnd, &ps);
      return 0;
    }
    case WM_LBUTTONDOWN:
      // Drag anywhere to move the floating window.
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
