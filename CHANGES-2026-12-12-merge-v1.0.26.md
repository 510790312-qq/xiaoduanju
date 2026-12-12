# 合并上游 v1.0.26（2026-12-12）

基线由 v1.0.22（2d87f79）升到 v1.0.26 正式发布源码 7c78027457014e75b784c3d24fef4049a5b08c8f
（versionCode 126 / 1.0.26-android）。合并前备份在
`~/workspace/iDuanJu-backup-pre-merge-2026-12-12-v26/`（含二进制定制图标）。
定制 patch 三方应用零文本冲突，未 commit，未手改 STV/iOS。

## 上游 v1.0.23–v1.0.26 的 Android 变化

- v1.0.23：在线歌单搜索全端接入（插件规范新增可选 `searchPlaylists`，Android 音乐页
  显示「相关歌单」并可进歌单详情）；弹幕大字号（最高 250% / 40sp）、7 档滚动速度、
  防掉帧优化（ImageBitmap 精灵缓存等）；TV 新增弹幕设置侧边面板与
  「我的 → 电视弹幕偏好」；片源管理弹幕字号/速度设置升级（百分比+预设档位）。
- v1.0.24：Android TV 移除常驻悬浮「返回手机版」胶囊，统一保留
  「我的 → 切换为触屏手机/平板界面」入口，手机端切换弹窗文案同步。
- v1.0.25 / v1.0.26：iOS/iPhone Duo 布局修复，Android 无功能变化（仅版本号）。

上游审查：Android 构建文件仅版本号变化，无 wrapper/依赖/hooks/脚本变化，
新增代码无可疑下载/执行/外传。

## 冲突与语义核对

零文本冲突。重叠文件 ProfileScreen（切换文案）、SourcesScreen（弹幕设置）、
TvMineScreen（电视弹幕偏好）改动段与定制不重叠，自动合并。
逐项确认定制保留：小说排行榜、漫画底部导航+当前站/全部站、找剧主分类滑块+
筛选悬浮条弹层、主题弹窗/自定义色/透明度、翻书图标、插件计数、成人默认隐藏+
连点底部「我的」5 次开关（片源管理无入口）、小短剧名称/logo、无开源许可入口。
上游新功能确认在位：searchPlaylists、电视弹幕偏好、TV 无常驻返回胶囊。

## 构建与测试

- app 全量 138 个单元测试通过；`assembleRelease -Pidj.python=true` 成功。
- 构建环境：GRADLE_USER_HOME=~/.gradle，临时把 settings 仓库换阿里云镜像
  （本机 Java 访问 dl.google.com 证书被拦截），构建后已还原，源码依赖未改。
- APK 63,608,975 字节，SHA256
  `6a03755fa41b98e07b640ef7731cebf324fa0f9e82a2fbb31b7646506466127c`，
  7 dex，arm64-v8a + armeabi-v7a，Chaquopy 34 项，两 ABI 均有
  libpython3.8.so + libchaquopy_java.so，label「小短剧」，
  证书 SHA-256 `df85219964fe3627ad94aa8224034450b00b6feb8b2fb1a63462077266ed46e2`，
  可覆盖安装。

无真机验证：需看音乐歌单搜索、弹幕字号/速度与流畅度、成人连点开关手感、
桌面图标/名称、漫画与排行榜等定制抽查。应用内官方更新仍是官方签名，不要点。
