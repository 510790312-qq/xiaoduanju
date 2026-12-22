import 'package:flutter_test/flutter_test.dart';
import 'package:iduanju_desktop/core/app_controller.dart';
import 'package:iduanju_desktop/core/models.dart';

InstalledPlugin _makePlugin({
  required String id,
  required String name,
  required String type,
  bool enabled = true,
  List<String> capabilities = const ['home', 'play'],
}) {
  return InstalledPlugin.fromJson({
    'id': id,
    'enabled': enabled,
    'manifest': {
      'id': id,
      'name': name,
      'version': '1.0.0',
      'type': type,
      'adult': false,
      'author': {'name': 'test'},
      'capabilities': capabilities,
      'permissions': {'http': []},
    },
  });
}

void main() {
  group('type: "live" plugin inclusion & playback detection', () {
    final plugins = [
      _makePlugin(id: 'com.idj.vod', name: '影视源', type: 'video', capabilities: ['home', 'detail', 'play']),
      _makePlugin(id: 'com.idj.short', name: '短剧源', type: 'shortdrama', capabilities: ['home', 'detail', 'play']),
      _makePlugin(id: 'com.idj.comic', name: '漫画源', type: 'comic', capabilities: ['home', 'detail', 'pages']),
      _makePlugin(id: 'com.idj.hope.tvlive', name: '电视直播', type: 'live', capabilities: ['home', 'play']),
      _makePlugin(id: 'com.idj.hope.tvlive.off', name: '已停用直播', type: 'live', enabled: false),
      _makePlugin(id: 'com.idj.music', name: '音乐源', type: 'music', capabilities: ['play']),
      _makePlugin(id: 'com.idj.novel', name: '小说源', type: 'novel', capabilities: ['detail', 'chapters', 'content']),
    ];

    test('allVideoSources includes enabled live plugins and respects homeSourceOrder', () {
      final sources = AppController.filterVideoSourceEntries(
        plugins,
        homeSourceOrder: const ['com.idj.hope.tvlive', 'com.idj.short'],
      );
      expect(
        sources.map((s) => s.$1).toList(),
        ['com.idj.hope.tvlive', 'com.idj.short', 'com.idj.vod', 'com.idj.comic'],
      );
      expect(sources.first.$3, 'live');
      expect(sources.any((s) => s.$1 == 'com.idj.hope.tvlive.off'), isFalse);
      expect(sources.any((s) => s.$1 == 'com.idj.music'), isFalse);
      expect(sources.any((s) => s.$1 == 'com.idj.novel'), isFalse);
    });

    test('videoOnlyPlugins includes enabled live plugins alongside video and shortdrama', () {
      final list = AppController.filterVideoOnlyPlugins(plugins);
      expect(list.map((p) => p.id).toList(), ['com.idj.vod', 'com.idj.short', 'com.idj.hope.tvlive']);
      expect(list.any((p) => p.type == 'comic'), isFalse);
      expect(list.any((p) => p.id == 'com.idj.hope.tvlive.off'), isFalse);
    });

    test('VOD switchableSources excludes live and comic plugins', () {
      final all = AppController.filterVideoSourceEntries(plugins);
      final targets = AppController.filterSwitchableSources(all, 'com.idj.vod');
      expect(targets.map((s) => s.$1).toList(), ['com.idj.short']);
      expect(targets.any((s) => s.$3 == 'live'), isFalse);
      expect(targets.any((s) => s.$3 == 'comic'), isFalse);
    });

    test('isPlayingLive returns true for type == "live" activeDetail and direct live channels', () {
      const liveDetail = MediaDetail(
        id: 'cctv1',
        pluginId: 'com.idj.hope.tvlive',
        title: 'CCTV-1 综合',
        cover: '',
        desc: '',
        tags: [],
        actors: [],
        lines: [
          PlayLine(
            name: '直播频道',
            episodes: [EpisodeItem(id: 'cctv1', name: 'CCTV-1 综合')],
          ),
        ],
        chapters: [],
      );
      const vodDetail = MediaDetail(
        id: 'drama1',
        pluginId: 'com.idj.vod',
        title: '示例影视',
        cover: '',
        desc: '',
        tags: [],
        actors: [],
        lines: [],
        chapters: [],
      );

      expect(
        AppController.resolveIsPlayingLive(
          activeLiveChannelTitle: null,
          activeDetail: liveDetail,
          plugins: plugins,
        ),
        isTrue,
      );
      expect(
        AppController.resolveIsPlayingLive(
          activeLiveChannelTitle: 'CCTV-5',
          activeDetail: null,
          plugins: plugins,
        ),
        isTrue,
      );
      expect(
        AppController.resolveIsPlayingLive(
          activeLiveChannelTitle: null,
          activeDetail: vodDetail,
          plugins: plugins,
        ),
        isFalse,
      );
      expect(AppController.effectiveRateFor(2.0, isLive: true), 1.0);
    });
  });

  group('Local MusicPlaylist model serialization', () {
    test('MusicPlaylist.fromJson and toJson round-trip local playlists with tracks and createdAtMs', () {
      final raw = {
        'id': 'local-uuid-1',
        'pluginId': 'local',
        'pluginName': '本机歌单',
        'name': '夜跑歌单',
        'subtitle': '自建歌单 · 2 首',
        'cover': 'https://img.example.com/run.jpg',
        'trackCount': 2,
        'playCountText': '',
        'isSubscribed': false,
        'createdAtMs': 1700000123456,
        'tracks': [
          {
            'id': 't1',
            'pluginId': 'netease',
            'platform': 'netease',
            'title': '晴天',
            'artist': '周杰伦',
            'album': '叶惠美',
            'cover': 'https://img.example.com/a.jpg',
            'durationMs': 269000,
          },
          {
            'id': 't2',
            'pluginId': 'qq',
            'platform': 'qq',
            'title': '稻香',
            'artist': '周杰伦',
            'album': '魔杰座',
            'cover': 'https://img.example.com/b.jpg',
            'durationMs': 223000,
          },
        ],
      };

      final parsed = MusicPlaylist.fromJson(raw);
      expect(parsed.isLocal, isTrue);
      expect(parsed.id, 'local-uuid-1');
      expect(parsed.name, '夜跑歌单');
      expect(parsed.trackCount, 2);
      expect(parsed.createdAtMs, 1700000123456);
      expect(parsed.tracks.length, 2);
      expect(parsed.tracks.first.title, '晴天');

      final serialized = parsed.toJson();
      final reparsed = MusicPlaylist.fromJson(serialized);
      expect(reparsed.id, parsed.id);
      expect(reparsed.isLocal, isTrue);
      expect(reparsed.name, parsed.name);
      expect(reparsed.createdAtMs, parsed.createdAtMs);
      expect(reparsed.tracks.length, 2);
      expect(reparsed.tracks[1].id, 't2');

      // Portable coverURL & implicit trackCount fallback
      final portableShape = MusicPlaylist.fromJson({
        'id': 'mobile-pl-1',
        'pluginId': 'local',
        'pluginName': '本机歌单',
        'name': '手机同步',
        'coverURL': 'https://img.example.com/m.jpg',
        'tracks': [
          {
            'id': 't3',
            'pluginId': 'kugou',
            'platform': 'kugou',
            'title': '夜曲',
            'artist': '周杰伦',
            'album': '十一月的萧邦',
            'cover': '',
            'durationMs': 226000,
          },
        ],
      });
      expect(portableShape.cover, 'https://img.example.com/m.jpg');
      expect(portableShape.trackCount, 1);
    });

    test('cloudflare-only plugin supportsCookieImport without allowsLogin', () {
      final cfOnly = InstalledPlugin.fromJson({
        'id': 'com.idj.bundled.hanime1',
        'enabled': true,
        'manifest': {
          'id': 'com.idj.bundled.hanime1',
          'name': 'Hanime1',
          'version': '1.0.0',
          'type': 'video',
          'adult': true,
          'author': {'name': 'i短剧'},
          'capabilities': ['home', 'detail', 'play'],
          'permissions': {
            'http': ['hanime1.me', '*.hanime1.me'],
            'cloudflare': true,
            'login': false,
          },
        },
      });
      expect(cfOnly.allowsLogin, isFalse);
      expect(cfOnly.allowsCloudflare, isTrue);
      expect(cfOnly.supportsQrLogin, isFalse);
      expect(cfOnly.supportsCookieImport, isTrue);
      expect(cfOnly.resolvedLoginUrl, 'https://hanime1.me/');

      final offline = _makePlugin(id: 'com.idj.offline', name: '离线工具', type: 'tool');
      expect(offline.allowsCloudflare, isFalse);
      expect(offline.supportsCookieImport, isFalse);
    });
  });
}
