# iDuanJu 合并上游 v1.0.21（2026-12-11）

## 基线与方法
- 旧基线 381b956（119 / 1.0.19-android）→ 上游 v1.0.21 已发布源码 a1fbf1ca6c10e8f85e43c213720a11a538f25a33（121 / 1.0.21-android）。main 后续 5328d35 未取。
- 合并前备份：~/workspace/iDuanJu-backup-pre-merge-2026-12-11/（tracked.patch、未跟踪清单、完整副本）。
- 定制改动未 commit：切基线后用 `git apply -3` 三方重新应用 tracked.patch，未跟踪文件（NovelRankPreview、ThemeCustomization、测试、CHANGES 清单）原地保留。最终仍是未提交工作区，22 个已跟踪文件、1212 insertions / 184 deletions，与合并前一致。

## 冲突情况
- 文本冲突：无。预判重叠的 HomeChannelViews.kt、PluginsScreen.kt，加上 ProfileScreen.kt，三处上游与定制改动不在同一代码段，三方合并干净落地，无需手工改行。
- 语义核对：
  - HomeChannelViews：上游源分组拖动/置顶/隐私锁（HomeScreen 设备凭据验证、ON_STOP 重新锁定）保留；定制「底部漫画」命名、首页去掉漫画入口关闭项保留。HomeSource.manga 分支仍在但首页页表不含漫画（定制 HomeFeedModel），不可达、无冲突。
  - PluginsScreen：上游「允许不安全的订阅/插件地址」菜单开关保留，PluginStore 默认 false 未改；定制插件数量去重/分类报告保留。
  - ProfileScreen：上游「版本列表与回退」+ ReleaseListDialog 保留；定制主题颜色/透明度入口保留。注意：版本回退/应用内更新下载的是官方签名包，与定制版签名不同，不能覆盖安装。
- 上游其余 Android 变化（黄果封面兜底、插件短剧连刷下一季、SettingsStore、AppUpdater/UpdateDialog、core PluginVideo/AppRelease）与定制无文件重叠，原样进入。
- 定制全部保留：小说排行榜行+对齐+防闪退、漫画底部导航/锁定搜索栏/当前站-全部站贴边同高滑块/来源条 40dp、找剧主分类滑块子分类原样式、主题颜色+透明度、插件数量修复。

## 测试与构建
- 临时镜像 init 再次重建（/tmp/mirror.init.gradle，阿里云 Google 镜像 content-filter，含 com.google.testing.platform），刷新 ~/.gradle 代理（600），未改源码依赖。
- `:app:testReleaseUnitTest -Pidj.python=true` 全量 125 个单元测试（24 类）通过，3m53s；`:core:test --tests *AppReleaseTest*` 5 个通过。core 全量未跑（已知 local-plugins 缺失的既有失败）。
- `assembleRelease -Pidj.python=true` BUILD SUCCESSFUL in 6m58s，单 worker。

## APK
- android/app/build/outputs/apk/release/app-release.apk
- 63,444,535 字节；SHA256 1926222efd91e71aa6fd3d3d8efe081d44e2f5b2e8a52d21b9a529c7dfcfe368
- 7 dex；arm64-v8a + armeabi-v7a；Chaquopy assets 34 项，两 ABI 均有 libpython3.8.so + libchaquopy_java.so
- app.iduanju，versionCode 121 / 1.0.21-android，minSdk 21，target/compileSdk 35
- 证书 SHA-256 df85219964fe3627ad94aa8224034450b00b6feb8b2fb1a63462077266ed46e2（与 round6 一致，可覆盖安装）

## 未真机验证
- 上游源分组拖动/置顶/隐私锁设备验证、封面兜底、连刷下一季、不安全地址开关、版本列表；定制各功能在新基线上的回归（待验证清单照旧）。无 emulator/真机验证。
