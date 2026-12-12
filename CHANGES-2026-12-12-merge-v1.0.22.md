# iDuanJu 合并上游 v1.0.22（2026-12-12）

基线：a1fbf1c（v1.0.21）→ 2d87f79239e56b04b74d8292483f187935a72d17（tag v1.0.22-release，正式版；origin/main 已超前到 c2ec7d3，未用未发布提交）。定制仍未提交（22 个已跟踪 Android 文件，1239+/206-，加未跟踪新文件/测试/报告），未手改 STV，未碰 TVBox 直播 py，未做官方更新入口改造。合并前备份：~/workspace/iDuanJu-backup-pre-merge-2026-12-12/（源码树排除 build 缓存、tracked.patch、未跟踪清单、git status、基线）。

## 上游审查
a1fbf1c..2d87f79 共 4 个提交、102 文件（android 37、STV 24、desktop 39 等）。Android 构建文件仅 versionCode 121→122 / versionName 1.0.22-android；无 wrapper/依赖/hooks/filters/脚本变化（其余 yaml/lock 是 desktop/project.yml，未运行）。Android 新增网络代码是 Telegram t.me 深链与 TDLib 直连，无新增下载执行/外传逻辑。

## 上游 v1.0.22 Android 相关变化
- Telegram：t.me 应用内深链路由（频道预览页 tg/preview、帖子/邀请/机器人链接解析）、TDLib/MTProto 大视频直连、内置看图（TGImageViewer）。
- 视频后台播放（#123）：片源管理新增「后台播放（熄屏听剧）」开关，默认关；开启后切后台/锁屏保持音频。
- 导航修复：从「我的」进「小说」后再点底部「我的」能返回；底部入口关闭时二级页可正常返回（开关变化时才检查、atRoot 按实际 tabRoutes、已在栈里的 tab 直接 pop 回、navigate 命中 tab 走 onSelectTab）。
- TV 端重构：悬浮展开导航、全宽 Hero、3-Tab 工作台、18+ 成人片源开关（默认隐藏、确认年龄）、边缘挤压/竖排文字/闪黑/列表卡顿修复，Chip 行可横向滚动。
- iOS/desktop 的听书后台、双击回顶、音乐音量等与 Android 包无关。

## 冲突
三方合并（git apply -3）仅 RootScreen.kt 两处文本冲突，手工解：采用上游导航逻辑并把漫画纳入（开关变化检查含 showMangaTab；小说/音乐 isRootTab 按开关，漫画页保留且 isRootTab=true 保证状态栏间距）。SourcesScreen 干净合并（后台播放开关+定制底部入口文案都在）。TvChip 语义冲突：定制删了写死的 AccentStrongLine，上游新 TvTopTab 又用了它——改为 c.accent.copy(alpha=0x8C/255f)，跟随主题色。

定制逐项确认保留：小说排行榜、漫画底部导航+当前站/全部站贴边胶囊、找剧主分类滑块+筛选悬浮条弹层、主题弹窗/自定义色/透明度、翻书图标、插件计数、成人隐藏规则。注意上游导航逻辑下，底部漫画入口关闭时从「我的→漫画」可进二级页（系统返回），不再被弹回首页。

## 测试与包
- app 全量 134 个单元测试通过；core TG 相关测试通过（1 个 live 跳过）；core 全量未跑（已知 local-plugins 缺失既有失败）。
- assembleRelease -Pidj.python=true 成功 7m54s（GRADLE_USER_HOME=~/.gradle、/tmp 临时镜像 init、代理 600，未改源码依赖）。
- APK 63,554,943 字节，SHA256 b40f5f6742c6e8613a40f8e884543f696b45d8c5e5381b77443d35569ba19a2d；7 dex；arm64-v8a+armeabi-v7a；Chaquopy assets 34 项，两 ABI 均有 libpython3.8.so+libchaquopy_java.so；app.iduanju versionCode 122 / 1.0.22-android，minSdk 21，target/compile 35；证书 df85219964fe3627ad94aa8224034450b00b6feb8b2fb1a63462077266ed46e2，可覆盖安装。

无真机/emulator 验证。需真机看：「我的→小说→底部我的」返回、漫画底部切换状态是否保留、后台播放开关、Telegram 深链/看图（如用）、定制功能有无被上游导航改动影响。应用内官方更新/回退仍是官方签名，不要点。
