# 问题记录：三端未消费 `type: "live"` 类型插件，导致无法打开与播放

> 记录日期：2026-12-15  
> 状态：✅ 已于 `v1.0.35` 全三端（iOS / Android 含 TV / PC）修复  
> 触发样本：`com.idj.hope.tvlive` `v1.0.356`（`manifest.type == "live"`）

## 现象

安装并启用 `type: "live"` 插件后：
- 可以在三端的「插件 → 频道工作台 → 直播」分组看到条目、切换启用开关、修改插件设置；
- 但首页顶栏、找剧/发现、全局搜索、TV 端片源列表中均不出现该插件，用户没有任何入口打开频道列表或发起播放。

## 代码级根因（三端核实）

目前所有业务入口只认 `video` 与 `shortdrama`（连内置 M3U 静态导入器 `M3UImport.swift:252` / `M3UImport.kt:181` 都被迫把生成的直播源 `type` 写成 `"video"` 才能绕过过滤）：

1. **iOS (`STV/`)**
   - `STV/Plugins/PluginManifest.swift:6-16`：`PluginType` 定义了 `.live`（`requiredCapabilities: ["play"]`），`PluginViews.swift:6-37` 仅在工作台分组展示。
   - `STV/Plugins/PluginStore.swift:87-96`：`videoSources()` 与 `videoPlugins(capability:)` 均写死 `[.video, .shortdrama].contains($0.manifest.type)`，将 `.live` 全部排除在 `DramaSource` / `HomeSource` / 发现 / 搜索之外。

2. **Android（手机 / 平板 / TV，`android/`）**
   - `PluginsScreen.kt:84-97`、`PluginsWorkbenchComponents.kt:937` 仅在插件工作台把 `"live"` 归入「直播」分组并显示标签。
   - 全部消费侧均写死 `it.type == "video" || it.type == "shortdrama"`：
     - `android/app/src/main/java/app/iduanju/plugin/PluginStore.kt:121`
     - `android/app/src/main/java/app/iduanju/ui/home/HomeFeedModel.kt:89`
     - `android/app/src/main/java/app/iduanju/ui/search/SearchScreen.kt:185`
     - `android/app/src/main/java/app/iduanju/ui/detail/DetailScreen.kt:2283`（换源列表，直播源可按需排除）
     - `android/app/src/main/java/app/iduanju/ui/home/HomeChannelViews.kt:146`（首页频道分组归类）
     - `android/app/src/main/java/app/iduanju/ui/tv/mine/TvMineScreen.kt:125`、`TvSourceRepo.kt`、`TvSourcesScreen.kt:51-53`（TV 端片源统计、列表与分组顺序）

3. **桌面端（PC，`desktop/`）**
   - `desktop/lib/core/models.dart:162,193`、`plugins_screen.dart:21`、`plugins_screen_workbench.dart:12,22` 仅在工作台识别 `'live'` 分组与标签。
   - 消费侧全部遗漏 `'live'`：
     - `desktop/lib/core/controller/app_controller_sources.dart:35`（`allVideoSources` 只收 `'video' | 'shortdrama' | 'comic'`）
     - `desktop/lib/core/controller/app_controller_sources.dart:592`（`videoOnlyPlugins` 只收 `'video' | 'shortdrama'`）
     - `desktop/lib/core/controller/app_controller_sources.dart:378-379`（片源分类统计未含 `'live'`）
     - `desktop/lib/core/controller/app_controller_sources.dart:691`（`isPlayingLive` 目前仅判断 `activeLiveChannelTitle != null`，尚未关联 `type == 'live'` 插件的实时流播放态：隐藏倍速、禁用进度记忆与自动下一集）

## 后续修复要点（设计备忘）

1. **入口与分组接入**：
   - 将 `live` 插件纳入首页来源、发现/分类、搜索与 Android TV 片源（是否排除出点播「换源」列表需单独判断，避免长视频换源搜到直播台）。
   - 首页频道分类与 TV 端 `KIND_ORDER` 补齐「直播」桶位。
2. **直播态播放行为对齐**：
   - 播放 `type == "live"` 插件源时自动标记为直播流（`isLive = true`）：锁定 1.0× 倍速、关闭自动连播下一集/跳过片头/断点续播记录、适配直播态进度条与频道切换抽屉（iOS `PlayerLive` / Android `PlayerLive` / PC 播放抽屉）。
3. **能力契约核对（`capabilities`）**：
   - `PluginManifest` 中 `live` 的 `requiredCapabilities` 当前仅为 `["play"]`，但典型电视直播插件（如 `com.idj.hope.tvlive`）可能实现完整的 `home / category / search / detail / play`，也可能省略 `detail`（直接由 `home` / `category` 返回可播频道条目并调用 `play`）。实现前需确认目标插件的 `capabilities` 与返回结构，确保两类都能直达播放。
