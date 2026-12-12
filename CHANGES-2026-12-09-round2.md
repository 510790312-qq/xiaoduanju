# iDuanJu Android 本轮改动 — 2026-12-09（round 2）

设备：Redmi K70（arm64）。只改 Android，未碰 STV iOS，未 commit，未真机/emulator 验证。
上一轮（排行榜防崩/漫画底部导航/Python/插件数量）见 FIXES-2026-12-09.md，本包包含上一轮全部未提交改动。

## 1 小说排行榜「全部」右缘对齐（NovelRedesign.kt）
排行榜行整行只留一个权重项吃掉全部剩余宽度：「全部」贴到 16dp 内边距右缘，与下方「我的书架/导入」行严格对齐。无权重项先测量，长分类名只在自己的权重份额里单行省略号截断（end 8dp 留间距），挤不掉「全部」；无分类名时权重 Spacer 顶上。

## 2 漫画搜索栏（MangaScreens.kt）
- 锁定范围：搜索胶囊 + 来源条在滚动网格外的 Column 头部里（同首页搜索行 + ChannelBar，头部约 116dp），上下滑动位置锁定、内容不钻到头部底下；分类胶囊与继续阅读留在网格内随滚动（否则头部过高）。滚动后 dsPinned 淡入（haze=null：头部不覆盖网格、无可模糊内容，走 bg 96% + pin + 发丝线，避免白付 hazeSource 录制开销），AmbientGlow 随 pinned 淡出，同首页。
- 外观照抄首页胶囊：42dp（heightIn min，大字体长高不裁字）、ymControlSurface 浮起表面、内距 14dp、18dp Filled.Search + 14.5sp，testTag `manga.search`。
- 功能只搜当前站（参考 TVBox 当前站搜索，不是首页片源全局搜索、不合并全部漫画源）：占位「搜索 当前站名」、空输入尾部「当前站」标识（不可点，无「全部站」可切）；提交只给当前 provider（VM 按 source 取 feed、loadMore 只调 p.search），提交收键盘、结果替换网格；清除按钮/「取消」清 query+searching；切源时 selectSource 清 query/searching/category 且清焦点，占位随 p.label 变，不残留上个站结果。
- 空插件（无源可搜）无搜索框；嵌入首页 pager 分支 showSearch=false（目前不可达：漫画已移出首页频道），避免双搜索栏。平板侧栏保留胶囊（侧栏搜索是片源搜索）。

## 3 主题颜色 + 透明度（我的 → 外观）
新增 ThemeCustomization.kt + ThemeCustomizationTest.kt；改 Theme.kt/ProfileScreen.kt/Glass.kt/LiquidGlassModifiers.kt/GlassOverlays.kt/DesignKit.kt/HomeFeedViews.kt/TvChip.kt/YimengMusicTheme.kt/AppBackupRestore.kt。
- 8 预设色（荧光绿/青碧/蔚蓝/紫罗兰/玫红/珊瑚橙/琥珀金/石墨），深/浅各一套 accent；accent 对背景 ≥4.9:1、onAccent（近黑/白按对比度选）对 accent ≥5.3:1，单测守着。默认荧光绿原样保留出厂 token 不走派生。
- 派生：accentSoft/accentLine 换色相保留出厂 alpha，环境光晕 ambientWarm/ambientCool 用 accent 同色相深浅档（保留每档 alpha），Material primary 自动跟随。语义色（警告/评分 accentWarm、danger/favorite/ok/金银铜）不动。
- 单一透明度滑杆，复用旧键 `ui.glass.strength`（老用户通透度原地生效，不出现两个滑杆；液态/毛玻璃都在）：0% 最实 / 72% 出厂（各表面恰好出厂 alpha）/ 100% 最透，分段线性、每表面有死上下限（拉满不到全透明）；只动「面」（card/glass/bar/pin/rail 及底部导航/搜索栏/弹窗/胶囊玻璃面），bg/surface/sheet/text/边框不动，页面底与文字永远实、卡片最透仍有轮廓。量化到整百分点，NaN 回默认。
- 响应式 ThemePref（snapshot state，LocalIdjColors 改非 static 以免滑杆拖动重组整树）；持久化 `ui.theme.accent`（未知名字回默认不崩）+ `ui.glass.strength` 于 idj prefs；备份还原写完 prefs 后 ThemePref/GlassStylePref reloadFromPrefs() 立即生效不用重启；非默认时有「恢复默认」。
- 例外（有意）：小说阅读器纸张主题（readerColors/ReaderPalette）不覆盖，阅读配色独立。

## 本轮验证时修的编译错误（最小修复）
1. AppBackupRestore.kt：局部变量 `app` 遮蔽根包 `app.iduanju`，全限定名 ThemePref/GlassStylePref 无法解析 → 改为 import 后短名调用。
2. MangaScreens.kt：`LocalFocusManager` 误导入 `androidx.compose.ui.focus` → `androidx.compose.ui.platform`（同仓库其他文件）。
3. MangaScreens.kt：回顶按钮 AnimatedVisibility 同时处于 ColumnScope 与 BoxScope，被解析成 ColumnScope 扩展报错 → 抽为独立 `MangaBackToTop` composable（动画/位置/testTag 不变）。

## 构建环境恢复（未改源码仓库 settings/依赖）
VM 替换丢了 /root/.gradle 缓存与代理配置、/tmp/mirror.init.gradle.kts（这正是主题任务 foojay-resolver 解析失败的原因：无代理）。恢复：按 android-env.sh 经验从当前 env 动态解析代理写回 /root/.gradle/gradle.properties（600，密码不落源码/日志），加 HTTP 超时/重试；重建临时 /tmp/mirror.init.gradle.kts（Java 经代理访问 dl.google.com 仍失败：google() → 阿里云 Google 镜像并 content-filter 到 androidx/com.android/com.google.android 等 Google-maven 组——不过滤时它对 central-only 构件返回 502 导致 Gradle 禁用该仓库；腾讯 maven-public 读取超时弃用）。签名未换：ANDROID_USER_HOME=$HOME/.android，构建前已核 keystore 证书 df852199…。

## 测试
- `:app:testDebugUnitTest --tests ThemeCustomizationTest --tests NovelRankPreviewTest`：成功（9 + 8 = 17，3m51s；首跑 4m24s 因上述 3 个编译错误失败，修复后通过）。
- `:app:testDebugUnitTest :core:test --continue`（2m17s）：app 全量 21 类 107 tests 全过（含 GlassRenderSafetyTest 6）；core 360 tests，1 failed，26 skipped，失败仍为既有 PluginHostTest.manifestAndBundle「expected packed plugins in local-plugins/」（本地缺 local-plugins，与上一轮一致，非本轮引入）。

## 最终构建
GitHub 式 release + Python。首跑 `--max-workers=2`（项目 -Xmx4g）在 compileReleaseKotlin 与 mergeExtDexRelease 并行时 daemon 被 OOM 杀（7m37s，残留 Kotlin daemon RSS 约 3GB）；清理守护进程后分两阶段、单 worker：
1. `gradle --no-daemon --max-workers=1 -Dorg.gradle.jvmargs="-Xmx1536m -Dfile.encoding=UTF-8" -Pkotlin.daemon.jvmargs="-Xmx3072m" -I /tmp/mirror.init.gradle.kts :app:compileReleaseKotlin -Pidj.python=true` — 成功 5m5s。
2. `gradle --no-daemon --max-workers=1 -Dorg.gradle.jvmargs="-Xmx3072m -Dfile.encoding=UTF-8" -Pkotlin.daemon.jvmargs="-Xmx1024m" -I /tmp/mirror.init.gradle.kts :app:assembleRelease -Pidj.python=true`（source ~/workspace/android-env.sh 后）— BUILD SUCCESSFUL in 11m30s（含 lintVitalRelease）。

## APK 核对
| 项 | 值 |
|---|---|
| 路径 | android/app/build/outputs/apk/release/app-release.apk |
| 大小 | 63,404,462 字节（上一包 63,391,640） |
| SHA256 | 2d78b386ef5f00fe1ee07d2cd0cfa1b73961c6c230560c6270e9eb6d1ed0ad66 |
| dex | 7（classes…classes7） |
| ABI | arm64-v8a + armeabi-v7a |
| Chaquopy | assets/chaquopy 34 项；两 ABI 均有 libpython3.8.so + libchaquopy_java.so |
| 版本 | app.iduanju，versionCode 119，versionName 1.0.19-android，minSdk 21，target/compileSdk 35 |
| 证书 SHA-256 | df85219964fe3627ad94aa8224034450b00b6feb8b2fb1a63462077266ed46e2（CN=Android Debug，与上一包完全一致，可直接覆盖安装，不用卸载） |

## 未真机验证项 / 风险
- 全部 UI 仅编译 + 单测：排行榜右缘对齐与长分类名省略、漫画头部锁定/滚动淡入/辉光、搜索提交/清除/取消/切源不残留、键盘收起、空插件态、大字体胶囊高度、平板侧栏，均需 K70 实测。
- 主题：8 色深/浅实际观感、透明度 0/72/100% 各表面可读性（尤其浅色最透、底部导航/弹窗压在封面图上）、滑杆拖动帧率（LocalIdjColors 非 static 后重组范围）、电视端 TvChip 与音乐页跟随、备份还原后立即生效、老用户旧通透度值原地生效，未实测。
- 小说闪退仍未定位唯一堆栈（见 FIXES）；native SIGSEGV/OOM 挡不住。
- 本机构建依赖临时镜像 init 与代理配置，VM 再替换需按上文恢复；release 未开 minify（正式版 false），debug 签名非 GitHub 正式签名。
