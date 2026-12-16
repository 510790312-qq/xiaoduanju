import 'models.dart';

class SeasonInfo {
  final String base;
  final int number;
  final bool explicit;

  const SeasonInfo({
    required this.base,
    required this.number,
    required this.explicit,
  });

  @override
  bool operator ==(Object other) =>
      other is SeasonInfo &&
      other.base == base &&
      other.number == number &&
      other.explicit == explicit;

  @override
  int get hashCode => Object.hash(base, number, explicit);
}

/// Shared multi-season title parser & sorter (mirrors Rust `season_parser.rs` & iOS `SeasonParser`).
abstract final class SeasonParser {
  static const Map<String, int> _digits = {
    '零': 0,
    '一': 1,
    '二': 2,
    '两': 2,
    '三': 3,
    '四': 4,
    '五': 5,
    '六': 6,
    '七': 7,
    '八': 8,
    '九': 9,
  };

  static final List<RegExp> _patterns = [
    RegExp(r'[（(【\s:：·—-]*第\s*([0-9零一二两三四五六七八九十]+)\s*(?:季|部|期|辑)[）)】\s]*$'),
    RegExp(r'[（(【\s:：·—-]*第\s*([0-9零一二两三四五六七八九十]+)\s*季(?!度).*$'),
    RegExp(
      r'[（(【\s:：·—-]*第\s*([0-9零一二两三四五六七八九十]+)\s*(?:部|期|辑)(?:[（(【）)】\s:：·—-]|完结|结局|大结局|终|上|中|下|篇|版|番外|特别|前|后|续|之|$).*$',
    ),
    RegExp(
      r'[（(【\s:：·—-]*([0-9]+)\s*(?:季(?!度)|部|期|辑)(?:[（(【）)】\s:：·—-]|完结|结局|大结局|终|上|中|下|篇|版|番外|特别|前|后|续|之|$).*$',
    ),
    RegExp(
      r'[（(【\s:：·—-]+([零一二两三四五六七八九十]+)\s*(?:季(?!度)|部|期|辑)(?:[（(【）)】\s:：·—-]|完结|结局|大结局|终|上|中|下|篇|版|番外|特别|前|后|续|之|$).*$',
    ),
    RegExp(
      r'[（(【\s:：·—-]*(?<![A-Za-z])(?:Season|S)\s*([0-9]+)(?:[（(【）)】\s:：·—-]|完结|结局|大结局|终|上|中|下|篇|版|番外|特别|Finale|Final|Part|$).*$',
      caseSensitive: false,
    ),
    RegExp(r'[（(【]\s*([0-9]+)\s*[）)】](?:\s*(?:完结篇|完结|大结局|番外篇?|特别篇|精编版|全集))?\s*$'),
  ];

  static final RegExp _trimEdgeRe = RegExp(r'^[\s:：·_—-]+|[\s:：·_—-]+$');
  static final RegExp _normalizeStripRe = RegExp(r'''[\s：:，,！!？?“”"'·]''');

  static int? parseChineseOrArabicNumber(String raw) {
    final s = raw.trim();
    if (s.isEmpty) return null;
    final parsed = int.tryParse(s);
    if (parsed != null) return parsed;
    final chars = s.split('');
    if (chars.length == 1) {
      return chars[0] == '十' ? 10 : _digits[chars[0]];
    }
    if (chars.length == 2 && chars[0] == '十') {
      final ones = _digits[chars[1]];
      return ones != null ? 10 + ones : null;
    }
    if (chars.length == 2 && chars[1] == '十') {
      final tens = _digits[chars[0]];
      return tens != null ? tens * 10 : null;
    }
    if (chars.length == 3 && chars[1] == '十') {
      final tens = _digits[chars[0]];
      final ones = _digits[chars[2]];
      return (tens != null && ones != null) ? tens * 10 + ones : null;
    }
    return null;
  }

  static String? spinoffTag(String title) {
    final t = title.trim();
    if (t.contains('番外')) return '番外';
    if (t.contains('特别篇')) return '特别篇';
    if (t.contains('前传')) return '前传';
    if (t.contains('彩蛋')) return '彩蛋';
    if (t.contains('合集') || t.contains('精编')) return '合集';
    return null;
  }

  static SeasonInfo parse(String raw) {
    final title = raw.trim();
    for (final re in _patterns) {
      final m = re.firstMatch(title);
      if (m == null) continue;
      final token = m.group(1);
      if (token == null) continue;
      final n = parseChineseOrArabicNumber(token);
      if (n == null || n <= 0 || n > 100) continue;
      final base = title.substring(0, m.start).replaceAll(_trimEdgeRe, '');
      if (base.isNotEmpty) {
        return SeasonInfo(base: base, number: n, explicit: true);
      }
    }
    return SeasonInfo(
      base: title.replaceAll(_trimEdgeRe, ''),
      number: 1,
      explicit: false,
    );
  }

  /// Explicit season number (`1..100`) or `null` when unnumbered.
  static int? parseNumber(String title) {
    final info = parse(title);
    return info.explicit ? info.number : null;
  }

  /// Strips trailing season markers so series-wide search queries match all seasons.
  static String baseTitle(String title) {
    final b = parse(title).base;
    return b.isEmpty ? title.trim() : b;
  }

  static String normalizeBase(String title) =>
      baseTitle(title).toLowerCase().replaceAll(_normalizeStripRe, '');

  /// Context-aware season label (`第N季` / spinoff tag) avoiding duplicate implicit `第1季`.
  static String? label(MediaItem season, List<MediaItem> list) {
    final parsed = [for (final s in list) (s, parse(s.title))];
    if (!parsed.any((e) => e.$2.explicit)) return null;
    final info = parse(season.title);
    if (info.explicit) return '第${info.number}季';
    final spin = spinoffTag(season.title);
    if (spin != null) return spin;
    if (parsed.any((e) => e.$2.explicit && e.$2.number == 1)) return null;
    final implicitOnes = parsed
        .where((e) => !e.$2.explicit && spinoffTag(e.$1.title) == null)
        .toList()
      ..sort((a, b) {
        if (a.$1.title.length != b.$1.title.length) {
          return a.$1.title.length.compareTo(b.$1.title.length);
        }
        return (b.$1.episodeCount ?? 0).compareTo(a.$1.episodeCount ?? 0);
      });
    return implicitOnes.isNotEmpty && implicitOnes.first.$1.id == season.id ? '第1季' : null;
  }

  /// Compact badge label for player top bar / season chip (falls back to 1-based position).
  static String badgeFor(MediaItem season, List<MediaItem> list) {
    final l = label(season, list);
    if (l != null) return l;
    final spin = spinoffTag(season.title);
    if (spin != null) return spin;
    final idx = list.indexWhere((s) => s.id == season.id);
    return '第${idx >= 0 ? idx + 1 : 1}季';
  }

  /// Stable ascending sort by parsed season number (spinoffs last) when any explicit marker exists.
  static List<MediaItem> sorted(List<MediaItem> items) {
    if (items.length <= 1) return List<MediaItem>.from(items);
    final indexed = [
      for (int i = 0; i < items.length; i++) (idx: i, item: items[i], info: parse(items[i].title)),
    ];
    if (!indexed.any((e) => e.info.explicit)) {
      return List<MediaItem>.from(items);
    }
    indexed.sort((a, b) {
      final aSpin = !a.info.explicit && spinoffTag(a.item.title) != null;
      final bSpin = !b.info.explicit && spinoffTag(b.item.title) != null;
      if (aSpin != bSpin) return aSpin ? 1 : -1;
      if (a.info.number != b.info.number) return a.info.number.compareTo(b.info.number);
      return a.idx.compareTo(b.idx);
    });
    return indexed.map((e) => e.item).toList();
  }
}
