import 'dart:io';
import 'package:material_ui/material_ui.dart';

/// Unified cross-platform typography (bundled Noto Sans SC + JetBrains Mono, with crisp OS fallbacks).
/// Eliminates Windows legacy SimSun/Roboto fallback and missing macOS-only `Menlo`.
class IdjFonts {
  static const String bundledSans = 'IdjSans';
  static const String bundledMono = 'IdjMono';

  static String primarySans(String preset) {
    if (preset == 'system') {
      return Platform.isMacOS ? 'PingFang SC' : 'Microsoft YaHei UI';
    }
    return bundledSans;
  }

  static List<String> sansFallback(String preset) {
    if (preset == 'system') {
      return Platform.isMacOS
          ? const ['PingFang SC', 'Hiragino Sans GB', 'SF Pro Text', bundledSans]
          : const ['Microsoft YaHei UI', 'Segoe UI Variable', 'Segoe UI', bundledSans];
    }
    return Platform.isMacOS
        ? const ['PingFang SC', 'SF Pro Text', 'Hiragino Sans GB']
        : const ['Microsoft YaHei UI', 'Segoe UI', 'Microsoft YaHei'];
  }

  static const String mono = bundledMono;
  static const List<String> monoFallback = [
    'SF Mono',
    'Menlo',
    'Cascadia Mono',
    'Consolas',
    bundledSans,
    'PingFang SC',
    'Microsoft YaHei UI',
  ];

  static TextStyle monoStyle({
    Color? color,
    double? fontSize,
    FontWeight? fontWeight,
    double? height,
    double? letterSpacing,
  }) =>
      TextStyle(
        color: color,
        fontSize: fontSize,
        fontWeight: fontWeight,
        height: height,
        letterSpacing: letterSpacing,
        fontFamily: mono,
        fontFamilyFallback: monoFallback,
      );
}

/// Pixel-matched to STV/Views/Theme.swift & android/.../Theme.kt.
/// Deep Obsidian (#0A0A0C) / Warm Paper (#F6F5F1) + Acid Lime (#C8F542 / #4F6B00) + Heart Pink (#FF5FA8).
@immutable
class IdjColors {
  final bool dark;
  final Color bg;
  final Color surface;
  final Color elevated;
  final Color text;
  final Color secondary;
  final Color tertiary;
  final Color accent;
  final Color onAccent;
  final Color accentSoft;
  final Color accentLine;
  final Color accentWarm;
  final Color favorite;
  final Color ok;
  final Color danger;
  final Color hairline;
  final Color dockBg;
  final Color controlBg;
  final Color controlBgOnMedia;
  final Color sketchRim;
  final Color sketchRimOnMedia;
  final Color ambientStart;
  final Color ambientMid;
  final Color paper;
  final Color paperInk;

  const IdjColors({
    required this.dark,
    required this.bg,
    required this.surface,
    required this.elevated,
    required this.text,
    required this.secondary,
    required this.tertiary,
    required this.accent,
    required this.onAccent,
    required this.accentSoft,
    required this.accentLine,
    required this.accentWarm,
    required this.favorite,
    required this.ok,
    required this.danger,
    required this.hairline,
    required this.dockBg,
    required this.controlBg,
    required this.controlBgOnMedia,
    required this.sketchRim,
    required this.sketchRimOnMedia,
    required this.ambientStart,
    required this.ambientMid,
    required this.paper,
    required this.paperInk,
  });

  static const IdjColors darkPalette = IdjColors(
    dark: true,
    bg: Color(0xFF0A0A0C),
    surface: Color(0xFF141418),
    elevated: Color(0xFF26272D),
    text: Color(0xFFF4F4F6),
    secondary: Color(0xFF9A9CA6),
    tertiary: Color(0xA39A9CA6),
    accent: Color(0xFFC8F542),
    onAccent: Color(0xFF0A0A0C),
    accentSoft: Color(0x26C8F542),
    accentLine: Color(0x75C8F542),
    accentWarm: Color(0xFFF2B55C),
    favorite: Color(0xFFFF5FA8),
    ok: Color(0xFF5FD08A),
    danger: Color(0xFFFF6B6B),
    hairline: Color(0x1AFFFFFF),
    dockBg: Color(0xC70E0E12),
    controlBg: Color(0xCC121216),
    controlBgOnMedia: Color(0x8F0B0B0F),
    sketchRim: Color(0x24FFFFFF),
    sketchRimOnMedia: Color(0x38FFFFFF),
    ambientStart: Color(0x21C8F542),
    ambientMid: Color(0x0B6E9130),
    paper: Color(0xFFF7F1E6),
    paperInk: Color(0xFF1A1A1A),
  );

  static const IdjColors lightPalette = IdjColors(
    dark: false,
    bg: Color(0xFFF6F5F1),
    surface: Color(0xFFFFFFFF),
    elevated: Color(0xFFEBEAE6),
    text: Color(0xFF141416),
    secondary: Color(0xFF64666E),
    tertiary: Color(0xAD64666E),
    accent: Color(0xFF4F6B00),
    onAccent: Color(0xFFFFFFFF),
    accentSoft: Color(0x1C4F6B00),
    accentLine: Color(0x664F6B00),
    accentWarm: Color(0xFFD58514),
    favorite: Color(0xFFE63984),
    ok: Color(0xFF1E9E57),
    danger: Color(0xFFE5484D),
    hairline: Color(0x22141416),
    dockBg: Color(0xECFAF9F5),
    controlBg: Color(0xEBFDFCF9),
    controlBgOnMedia: Color(0x960B0B0F),
    sketchRim: Color(0x36141416),
    sketchRimOnMedia: Color(0x38FFFFFF),
    ambientStart: Color(0x164F6B00),
    ambientMid: Color(0x0AD5B96E),
    paper: Color(0xFFF7F1E6),
    paperInk: Color(0xFF1A1A1A),
  );
}

/// Desktop shell layout rhythm: content hugs the window edge, only the
/// floating rail and a small gutter are reserved.
///
/// The constants below are the *reference / maximum* values at a normal
/// desktop window size. They remain as fallbacks for pages that only need a
/// safe static inset (their content must stay clear of the nav chrome at
/// every window size, so they reserve the maximum). The nav chrome itself
/// (top titlebar + left rail) and the home page size themselves from
/// [IdjLayoutMetrics] instead, which derives every dimension from the
/// actual window size with clamp ranges — no fixed nav width/height.
class IdjLayout {
  IdjLayout._();
  static const double railLeft = 8;
  static const double contentLeft = 76;
  static const double contentRight = 16;
  static const double contentRightWide = 20;

  /// Maximum titlebar height; the adaptive height never exceeds this, so
  /// pages reserving [contentTop] can never be overlapped by the titlebar.
  static const double titlebarHeight = 64;
  static const double contentTop = titlebarHeight + 8;
  static const double folderFontSize = 15;
  static const FontWeight folderFontWeight = FontWeight.w800;

  /// Adaptive nav metrics for a window of [size].
  static IdjLayoutMetrics metricsForSize(Size size) => IdjLayoutMetrics.forSize(size);

  /// Adaptive nav metrics for the window [context] lives in.
  static IdjLayoutMetrics of(BuildContext context) =>
      IdjLayoutMetrics.forSize(MediaQuery.sizeOf(context));
}

/// Window-size-derived dimensions for the desktop navigation chrome
/// (top titlebar, left rail) and the frozen home folder strip.
///
/// Every value is a clamped proportion of the window size, so the chrome
/// breathes on large windows, shrinks on small ones, and degrades
/// (narrower search, icon-only controls, ellipsized labels — driven by
/// [compact] / [veryCompact]) instead of overflowing. At a typical
/// 1280x800+ window the values match the previous fixed layout
/// (titlebar 64, rail 48/128, content insets 76/16).
@immutable
class IdjLayoutMetrics {
  /// Window size these metrics were derived from.
  final Size size;

  /// Top titlebar height: 9% of window height, clamped to 54..64.
  final double titlebarHeight;

  /// Height of titlebar controls (search pill, theme button, ...).
  final double controlHeight;

  /// Height of the source/folder capsule tabs inside the titlebar.
  final double tabHeight;

  /// Height of the horizontally scrolling source/folder strip viewport.
  final double sourceBarHeight;

  /// Width of the titlebar search pill.
  final double searchWidth;

  /// App logo edge length in the titlebar.
  final double logoSize;

  /// Left edge of the titlebar logo (window coordinates). The frozen
  /// folder strip aligns its left edge to this same vertical line.
  /// macOS reserves room for the OS traffic lights.
  final double logoLeft;

  /// App name font size in the titlebar.
  final double titleFontSize;

  /// Source (non-folder) tab label font size in the titlebar.
  final double sourceFontSize;

  /// Folder label font size (titlebar tabs + frozen folder strip):
  /// stays a step larger than the content below it, shrinking only on
  /// narrow windows.
  final double folderFontSize;

  /// Horizontal gap between titlebar control groups.
  final double navGap;

  /// Left rail offset from the window edge.
  final double railLeft;

  /// Rail width when collapsed (icon only). The expanded width is not
  /// window-derived: see [railExpandedWidthFor], which sizes it to the
  /// longest label so it hugs its content at any window size.
  final double railWidthCollapsed;

  /// Horizontal padding inside an expanded rail item / icon-label gap.
  /// Shared by the width derivation and the rail item layout.
  static const double railItemHorizontalPadding = 8;
  static const double railIconLabelGap = 7;

  /// Preferred rail item height before fitting to the item count
  /// (see [railItemHeightFor]).
  final double railItemHeight;

  /// Rail icon edge length / expanded label font size.
  final double railIconSize;
  final double railLabelFontSize;

  /// Content insets that clear the collapsed rail + a small gutter.
  /// Never larger than the static [IdjLayout] fallbacks, so pages still
  /// using those constants stay clear of the rail at every size.
  final double contentLeft;
  final double contentRight;

  /// Frozen folder strip (directly under the titlebar on Home):
  /// inner chip row height + vertical padding around it. The top
  /// padding is kept minimal so the strip hugs the titlebar.
  final double folderStripInnerHeight;
  final double folderStripTopPadding;
  final double folderStripBottomPadding;
  double get folderStripHeight =>
      folderStripInnerHeight + folderStripTopPadding + folderStripBottomPadding;

  /// First content row offset below the titlebar.
  double get contentTop => titlebarHeight + 8;

  /// Narrow window: hide secondary titlebar text (shortcut hint,
  /// "back to main window", ...) and ellipsize labels.
  bool get compact => size.width < 980;

  /// Very narrow window: search collapses to an icon button, the app
  /// name and manage label hide; the source/folder strip keeps
  /// horizontal scrolling.
  bool get veryCompact => size.width < 760;

  const IdjLayoutMetrics._({
    required this.size,
    required this.titlebarHeight,
    required this.controlHeight,
    required this.tabHeight,
    required this.sourceBarHeight,
    required this.searchWidth,
    required this.logoSize,
    required this.logoLeft,
    required this.titleFontSize,
    required this.sourceFontSize,
    required this.folderFontSize,
    required this.navGap,
    required this.railLeft,
    required this.railWidthCollapsed,
    required this.railItemHeight,
    required this.railIconSize,
    required this.railLabelFontSize,
    required this.contentLeft,
    required this.contentRight,
    required this.folderStripInnerHeight,
    required this.folderStripTopPadding,
    required this.folderStripBottomPadding,
  });

  factory IdjLayoutMetrics.forSize(Size size) {
    final w = size.width;
    final h = size.height;
    final titlebar = (h * 0.09).clamp(54.0, IdjLayout.titlebarHeight);
    final railLeft = (w * 0.006).clamp(6.0, IdjLayout.railLeft);
    final railCollapsed = (w * 0.038).clamp(42.0, 48.0);
    final railItem = (h * 0.0525).clamp(36.0, 42.0);
    return IdjLayoutMetrics._(
      size: size,
      titlebarHeight: titlebar,
      controlHeight: (titlebar * 0.53).clamp(30.0, 34.0),
      tabHeight: (titlebar * 0.52).clamp(30.0, 33.0),
      sourceBarHeight: (titlebar * 0.66).clamp(38.0, 42.0),
      searchWidth: (w * 0.16).clamp(132.0, 196.0),
      logoSize: (titlebar * 0.34).clamp(20.0, 22.0),
      logoLeft: Platform.isMacOS ? 84 : (w * 0.012).clamp(12.0, 16.0),
      titleFontSize: (w * 0.011).clamp(13.0, 14.0),
      sourceFontSize: (w * 0.0105).clamp(12.5, 13.5),
      folderFontSize: (w * 0.012).clamp(13.5, IdjLayout.folderFontSize),
      navGap: (w * 0.007).clamp(6.0, 10.0),
      railLeft: railLeft,
      railWidthCollapsed: railCollapsed,
      railItemHeight: railItem,
      railIconSize: (railItem * 0.48).clamp(17.0, 20.0),
      railLabelFontSize: (w * 0.0105).clamp(12.5, 13.5),
      // railLeft + collapsed rail + dock horizontal padding (6+6) + gutter.
      contentLeft: railLeft + railCollapsed + 12 + 8,
      contentRight: (w * 0.013).clamp(12.0, IdjLayout.contentRight),
      folderStripInnerHeight: (h * 0.045).clamp(32.0, 36.0),
      folderStripTopPadding: (h * 0.003).clamp(2.0, 3.0),
      folderStripBottomPadding: (h * 0.006).clamp(4.0, 5.0),
    );
  }

  /// Expanded rail width derived from the longest label's measured
  /// text width (icon + gap + label + item padding), so the rail is
  /// exactly as wide as its content needs — it does not grow with the
  /// window. [labelStyle] must match the rendered label style.
  double railExpandedWidthFor(
    Iterable<String> labels,
    TextStyle labelStyle, {
    TextScaler textScaler = TextScaler.noScaling,
  }) {
    var widest = 0.0;
    for (final label in labels) {
      final painter = TextPainter(
        text: TextSpan(text: label, style: labelStyle),
        textDirection: TextDirection.ltr,
        textScaler: textScaler,
        maxLines: 1,
      )..layout();
      if (painter.width > widest) widest = painter.width;
      painter.dispose();
    }
    // Safety margin: the measured style must carry the app font (the
    // caller merges DefaultTextStyle), and bold Latin labels such as
    // "TVBox" render wider than a default-font measurement — without
    // headroom they were ellipsized to "TVB…".
    return railItemHorizontalPadding * 2 +
        railIconSize +
        railIconLabelGap +
        widest.ceilToDouble() +
        12;
  }

  /// Rail item height fitted to [itemCount] so the whole rail (items +
  /// divider + expand toggle + dock padding) always fits between the
  /// titlebar and the window bottom, shrinking items on short windows
  /// instead of overflowing or covering the titlebar.
  double railItemHeightFor(int itemCount) {
    if (itemCount <= 0) return railItemHeight;
    final available = size.height - titlebarHeight - 16; // below titlebar + bottom gutter
    const chrome = 16 + 13 + 32; // dock vertical padding + divider block + toggle
    final stride = (available - chrome) / itemCount;
    return (stride - railItemMarginFor(itemCount) * 2).clamp(24.0, railItemHeight);
  }

  /// Vertical margin around each rail item, fitted with [railItemHeightFor].
  double railItemMarginFor(int itemCount) {
    if (itemCount <= 0) return 3;
    final available = size.height - titlebarHeight - 16;
    const chrome = 16 + 13 + 32;
    final stride = (available - chrome) / itemCount;
    return (stride * 0.06).clamp(1.5, 3.0);
  }
}

class IdjThemeScope extends InheritedWidget {
  final IdjColors colors;

  const IdjThemeScope({
    super.key,
    required this.colors,
    required super.child,
  });

  static IdjColors of(BuildContext context) {
    final scope = context.dependOnInheritedWidgetOfExactType<IdjThemeScope>();
    return scope?.colors ?? IdjColors.darkPalette;
  }

  @override
  bool updateShouldNotify(IdjThemeScope oldWidget) => colors.dark != oldWidget.colors.dark;
}

extension IdjThemeContext on BuildContext {
  IdjColors get idj => IdjThemeScope.of(this);
}

/// Unified Desktop Continuity Motion Tokens (2/3 of mobile timings, interruptible, reduced-motion aware).
class IdjMotion {
  IdjMotion._();

  /// Fast-start, gentle-settle continuity curve: cubic-bezier(0.32, 0.72, 0.0, 1.0).
  static const Curve continuityCurve = Cubic(0.32, 0.72, 0.0, 1.0);

  /// Same-screen internal displacement curve (reorder, filter, list shift).
  static const Curve internalCurve = Curves.easeInOutCubic;

  /// Panel / card-origin expand duration on desktop (240-360ms).
  static const Duration expand = Duration(milliseconds: 320);

  /// Mini music dock <-> full player overlay morph duration (280-340ms).
  static const Duration miniDockExpand = Duration(milliseconds: 300);

  /// Menus, drawers, and corner-anchored modals (200-280ms).
  static const Duration drawer = Duration(milliseconds: 240);

  /// Shared sliding capsule indicator duration for pointer triggers (240-280ms).
  static const Duration capsule = Duration(milliseconds: 260);

  /// Faster duration for keyboard-triggered transitions (~180ms).
  static const Duration keyboard = Duration(milliseconds: 180);

  /// List filter / reorder displacement duration.
  static const Duration reorder = Duration(milliseconds: 220);

  /// Per-item stagger interval for menu/panel entries (20-50ms).
  static const Duration itemStagger = Duration(milliseconds: 25);

  /// Pure opacity fade duration when OS Reduce Motion is enabled.
  static const Duration reducedFade = Duration(milliseconds: 150);

  /// Outgoing content fades out in the first 30% of travel; incoming fades in after 48%.
  static const double exitFadeEnd = 0.30;
  static const double enterFadeStart = 0.48;

  /// Respects OS-level Reduce Motion / Disable Animations accessibility preference.
  static bool isReducedMotion(BuildContext context) {
    return MediaQuery.disableAnimationsOf(context);
  }

  /// Resolves the effective duration given reduced-motion state and input modality.
  static Duration resolveDuration(
    BuildContext context,
    Duration normal, {
    bool keyboardTriggered = false,
  }) {
    if (isReducedMotion(context)) return reducedFade;
    if (keyboardTriggered) return keyboard;
    return normal;
  }
}
