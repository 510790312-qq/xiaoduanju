import 'package:flutter_test/flutter_test.dart';
import 'package:iduanju_desktop/core/models.dart';
import 'package:iduanju_desktop/core/season_parser.dart';
import 'package:iduanju_desktop/widgets/danmaku_overlay.dart';
import 'package:material_ui/material_ui.dart' show ThemeMode;

void main() {
  group('SeasonParser', () {
    test('parses Chinese numerals, Arabic digits, Season N, S##, and 第N部', () {
      expect(SeasonParser.parseNumber('庆余年 第二季'), 2);
      expect(SeasonParser.parseNumber('庆余年 第十二季'), 12);
      expect(SeasonParser.parseNumber('庆余年 第二十季'), 20);
      expect(SeasonParser.parseNumber('诡秘之主 第3部'), 3);
      expect(SeasonParser.parseNumber('Stranger Things Season 4'), 4);
      expect(SeasonParser.parseNumber('The Bear S03'), 3);
      expect(SeasonParser.parseNumber('无字标题'), isNull);
    });

    test('strips season suffixes for series-wide base title search and avoids false positives', () {
      expect(SeasonParser.baseTitle('庆余年 第二季'), '庆余年');
      expect(SeasonParser.baseTitle('长安十二时辰 Season 2'), '长安十二时辰');
      expect(SeasonParser.baseTitle('权力的游戏 S08 完结篇'), '权力的游戏');
      // False-positive guards
      expect(SeasonParser.parseNumber('四季如春'), isNull);
      expect(SeasonParser.parseNumber('第一季度财报'), isNull);
      expect(SeasonParser.parseNumber('星际争霸VS2'), isNull);
    });

    test('sorts seasons ascending stably, puts spinoffs last, and computes non-duplicate labels', () {
      const s3 = MediaItem(id: '3', pluginId: 'p', title: '霸道总裁 第三季', cover: '');
      const s1 = MediaItem(id: '1', pluginId: 'p', title: '霸道总裁', cover: '', episodeCount: 60);
      const s2 = MediaItem(id: '2', pluginId: 'p', title: '霸道总裁 第二季', cover: '');
      const spinoff = MediaItem(id: 'sp', pluginId: 'p', title: '霸道总裁 番外篇', cover: '');

      final sorted = SeasonParser.sorted([s3, spinoff, s2, s1]);
      expect(sorted.map((e) => e.id).toList(), ['1', '2', '3', 'sp']);

      expect(SeasonParser.label(s1, sorted), '第1季');
      expect(SeasonParser.label(s2, sorted), '第2季');
      expect(SeasonParser.label(s3, sorted), '第3季');
      expect(SeasonParser.label(spinoff, sorted), '番外');
    });

    test('preserves original order when no season has explicit markers', () {
      const a = MediaItem(id: 'a', pluginId: 'p', title: '甲传', cover: '');
      const b = MediaItem(id: 'b', pluginId: 'p', title: '乙记', cover: '');
      final sorted = SeasonParser.sorted([b, a]);
      expect(sorted.map((e) => e.id).toList(), ['b', 'a']);
      expect(SeasonParser.label(a, sorted), isNull);
    });
  });

  group('PlayResult subtitles & skipIntroEnd', () {
    test('parses SubtitleItem list, displayLabel fallbacks, skipIntroEnd, and copyWith', () {
      final pr = PlayResult.fromJson({
        'streams': [
          {'url': 'https://cdn.example.com/ep1.m3u8', 'quality': '1080P'},
        ],
        'skipIntroEnd': 18.5,
        'subtitles': [
          {'url': 'https://cdn.example.com/zh.vtt', 'lang': 'zh-CN', 'format': 'vtt'},
          {'url': 'https://cdn.example.com/en.srt', 'lang': 'en', 'format': 'srt'},
          {'url': 'https://cdn.example.com/raw.ass', 'lang': '', 'format': ''},
          {'url': '   '}, // blank URL ignored
        ],
      });

      expect(pr.skipIntroEnd, 18.5);
      expect(pr.subtitles.length, 3);
      expect(pr.subtitles[0].displayLabel, '简体中文 (VTT)');
      expect(pr.subtitles[1].displayLabel, 'English (SRT)');
      expect(pr.subtitles[2].displayLabel, '外挂字幕');

      final copied = pr.copyWith(expiresAt: 1700000000);
      expect(copied.skipIntroEnd, 18.5);
      expect(copied.subtitles.length, 3);
      expect(copied.expiresAt, 1700000000);
    });
  });

  group('DanmakuOverlay subtitle-safe area', () {
    test('computeStageAreaHeight reserves bottom 18% when avoidSubtitles is enabled', () {
      const stageH = 600.0;
      const topInset = 12.0;

      final fullAllowed = DanmakuOverlay.computeStageAreaHeight(
        stageH,
        topAreaRatio: 1.0,
        avoidSubtitles: false,
        topInset: topInset,
      );
      final safeCapped = DanmakuOverlay.computeStageAreaHeight(
        stageH,
        topAreaRatio: 1.0,
        avoidSubtitles: true,
        topInset: topInset,
      );
      // With avoidSubtitles=true, bottom edge (topInset + safeCapped) <= 82% of stage height.
      expect(topInset + safeCapped, lessThanOrEqualTo(stageH * 0.82 + 0.01));
      expect(safeCapped, lessThan(fullAllowed));

      // Narrow top ratio (25%) is unaffected by bottom 18% safe zone.
      final quarterNoAvoid = DanmakuOverlay.computeStageAreaHeight(
        stageH,
        topAreaRatio: 0.25,
        avoidSubtitles: false,
        topInset: topInset,
      );
      final quarterAvoid = DanmakuOverlay.computeStageAreaHeight(
        stageH,
        topAreaRatio: 0.25,
        avoidSubtitles: true,
        topInset: topInset,
      );
      expect(quarterAvoid, quarterNoAvoid);
    });

    test('scheduled danmaku lanes fit strictly inside subtitle-safe height', () {
      final safeH = DanmakuOverlay.computeStageAreaHeight(
        500.0,
        topAreaRatio: 1.0,
        avoidSubtitles: true,
        topInset: 12.0,
      );
      final timeline = DanmakuStageTimeline();
      final scheduled = timeline.scheduleBatch(
        items: [
          for (var i = 0; i < 30; i++) DanmakuItem(time: 1.0, text: '测试弹幕 $i'),
        ],
        width: 900,
        height: safeH,
        fontSize: 20,
        speedMult: 1.0,
        compact: false,
        preserveExisting: false,
        measureTextWidth: (t, _) => t.length * 16.0,
      );
      expect(scheduled, isNotEmpty);
      for (final e in scheduled) {
        expect(e.topY, lessThan(safeH));
      }
    });
  });

  group('Stage 2 AppSettings, Subscription & Update models', () {
    test('themeMode resolves system/light/dark and preserves backward compatibility with darkMode', () {
      const def = AppSettings();
      expect(def.themeMode, 'dark');
      expect(def.resolvedThemeMode, ThemeMode.dark);

      final sys = AppSettings.fromJson({'themeMode': 'system'});
      expect(sys.resolvedThemeMode, ThemeMode.system);

      final legacyLight = AppSettings.fromJson({'darkMode': false});
      expect(legacyLight.themeMode, 'light');
      expect(legacyLight.resolvedThemeMode, ThemeMode.light);

      final updated = def.copyWith(
        themeMode: 'system',
        danmakuAvoidSubtitles: false,
        hlsAdFilter: false,
        autoContinueNextDrama: false,
        autoRefreshSubscriptions: false,
        novelFontSize: 19.0,
        novelLineHeight: 2.05,
        novelTheme: 'paper',
      );
      final patch = updated.changedFieldsSince(def);
      expect(patch, {
        'themeMode': 'system',
        'danmakuAvoidSubtitles': false,
        'hlsAdFilter': false,
        'autoContinueNextDrama': false,
        'autoRefreshSubscriptions': false,
        'novelFontSize': 19.0,
        'novelLineHeight': 2.05,
        'novelTheme': 'paper',
      });

      final clamped = AppSettings.fromJson({
        'novelFontSize': 40.0,
        'novelLineHeight': 0.5,
        'novelTheme': 'invalid',
      });
      expect(clamped.novelFontSize, 24.0);
      expect(clamped.novelLineHeight, 1.4);
      expect(clamped.novelTheme, 'default');
    });

    test('PluginSubscription entries, lastError, PluginUpdateItem and version comparison', () {
      final sub = PluginSubscription.fromJson({
        'url': 'https://example.com/sub.json',
        'name': '官方精选源',
        'pluginCount': 2,
        'lastError': null,
        'entries': [
          {
            'id': 'com.demo.alpha',
            'name': 'Alpha 源',
            'version': '2.1.0',
            'pluginType': 'shortdrama',
            'url': 'https://example.com/alpha.idjplugin',
          },
        ],
      });
      expect(sub.entries.length, 1);
      expect(sub.entries.first.id, 'com.demo.alpha');
      expect(sub.lastError, isNull);

      final upd = PluginUpdateItem.fromJson({
        'id': 'com.demo.alpha',
        'name': 'Alpha 源',
        'currentVersion': '2.0.0',
        'latestVersion': '2.1.0',
        'downloadUrl': 'https://example.com/alpha.idjplugin',
        'changelog': '修复播放解析',
      });
      expect(upd.latestVersion, '2.1.0');
      expect(comparePluginVersions('2.1.0', '2.0.9'), greaterThan(0));
      expect(comparePluginVersions('1.2', '1.2.0'), 0);
      expect(comparePluginVersions('v1.0.0', '1.1.0'), lessThan(0));
    });
  });
}
