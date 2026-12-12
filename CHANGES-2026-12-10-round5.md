# iDuanJu Android 本轮改动 — 2026-12-10（round 5）

设备：Redmi K70（arm64）。只改 Android，未碰 STV iOS，未 commit，未真机/emulator 验证。
上一轮见 CHANGES-2026-12-10-round4.md，本包包含此前全部未提交改动。

## 1. 漫画网站选择收小

用户原话：「漫画模块的网站选择太大了，可以比底下的分类菜单大一点就可以。」
改 `MangaScreens.kt` 的 `MangaSourceStrip`，分类菜单本身未动。

| | 改前网站选择 | 改后网站选择 | 下面分类菜单（OptionChip） |
|---|---|---|---|
| 最小高度 | 48dp | **40dp** | 36dp |
| 字号 | 14sp | **13.5sp** | 13sp |
| 内距 | 14×8dp | **13×6dp** | 13×5dp |
| 宽度范围 | 48–240dp | **44–220dp** | 自然宽度 |

- 横滑、长站名省略号、选中玻璃态、Tab 无障碍语义和 testTag 不变；触控高 40dp。
- 锁定头部是 Column 自适应高度，网站条收 8dp 后头部同步矮 8dp，搜索栏下 10dp、头部底 10dp 间距不变，不留空洞。

## 2. 找剧「筛选找片」分类菜单滑动切换

用户原话：「底部找剧模块，里面的筛选找片，下面的分类菜单按钮也改成滑动切换效果。」
新增 `ui/components/DesignKit.kt` 的可复用 `SlidingChipRow`，只在 `ui/category/CategoryScreen.kt` 的 FilterPanel 使用；全局 `ChipRow` 未改，其它页面不受影响。

- 改了哪些行：筛选找片里除 genre 外的**每一行筛选**（行名 +「全部」+ 插件给的各选项，如题材/年代/地区等，实际行由插件 panel 决定），从散胶囊 ChipRow 换成可横滑的滑动切换行。榜单页的 ChipRow、已选汇总条、StickyStrip 折叠条未动。
- genre 行保留原整行等宽 `SegmentedTabs`：它本来就是 TVBox 点播/直播同款滑动 thumb，且承担面板第一层级；新行用同玻璃轨道（c.glass + 虚线玻璃边）、同 thumb 材质（液态玻璃 neutral thumb / 毛玻璃实心 c.text）、同 `DS.select()` 弹簧，观感一致。
- 不硬塞等宽：每项自然宽度（13.5sp、左右 14dp 内距、不换行不裁字），测量各选项 bounds 后 thumb 同时动画 offset + width 到选中槽位，文字颜色过渡。所有状态同一字重（SemiBold），避免只加粗选中项导致槽位在滑动中途变宽、thumb 追自己布局。
- 尺寸：选项最小 32dp 高，轨道内距 3.5dp，整行约 43dp，仍在原行高 min 44dp 内，筛选卡片不增高；大字体时选项随文字长高。主题颜色/透明度/深浅色走现有 IdjThemeColors 与 glassPill；「全部」保留 neutral 语义（无 accent 描边），其它选中项有 accent 描边，描边颜色也过渡。右缘保留 fade 提示可横滑。
- 状态守卫：首次测量直接落位，不从 0 滑入；选项列表结构变化（换插件/换 genre 后 rows 变）时滚动、测量和 thumb 全部按新列表重建，不停旧位置。选中项在可视区外时只在选择/布局变化时滚到可见（首次直接定位，切换时与 thumb 一起动画）；已可见则不改滚动偏移，用户手动横滑不被抢。bounds 只在真变化时写入，多行测量收敛；减少动态效果开启时直接落位。
- 功能保持：全部（空 id）、单选、行名、已选汇总/移除/重置、selectOption 加载、genre 切换重拉 panel、StickyStrip 均未改逻辑。选项用 clickable + RadioButton/selected 语义而非 selectable，因为 selectable 会吞掉点已选项，而原 ToneChip 点已选会重新触发 onSelect/加载；testTag 仍为 `chip.<名称>`。

## 测试

- 新增 `SlidingChipRowTest` 7 个纯逻辑测试：已可见不抢手动滚动、左右越界只滚够、半可见变全可见、滚动范围钳制、超宽选项对齐开头、未测量布局。
- `:app:testDebugUnitTest --tests SlidingChipRowTest --tests MangaAllSearchTest --tests NovelRankPreviewTest --tests ThemeCustomizationTest`：成功 2m23s（7 + 6 + 8 + 9 = 30 全过）。
- 未重跑 app 全量/core（本轮只动漫画站点条尺寸、找剧筛选行和新组件）。

## 构建

临时镜像再次随 /tmp 丢失：按前几轮经验重建 /tmp/mirror.init.gradle（阿里云 Google 镜像 content-filter + Central/Portal 在 settings 追加的 google() 之前），从当前 env 刷新 ~/.gradle 代理配置（600，密码不落源码/日志），显式 `GRADLE_USER_HOME=$HOME/.gradle`。未改源码仓库 settings/依赖。分两阶段单 worker：
1. `:app:compileReleaseKotlin -Pidj.python=true` — 成功 2m21s。
2. `:app:assembleRelease -Pidj.python=true` — BUILD SUCCESSFUL in 9m15s（含 lintVitalRelease）。

## APK 核对

| 项 | 值 |
|---|---|
| 路径 | android/app/build/outputs/apk/release/app-release.apk |
| 大小 | 63,423,164 字节（上一包 63,413,923） |
| SHA256 | f91897b8dbd375f75adf47b79f4d961ccb36796323466df6277c304df8940be7 |
| dex | 7 |
| ABI | arm64-v8a + armeabi-v7a |
| Chaquopy | assets/chaquopy 34 项；两 ABI 均有 libpython3.8.so + libchaquopy_java.so |
| 版本 | app.iduanju，versionCode 119，1.0.19-android，minSdk 21，target/compileSdk 35 |
| 证书 SHA-256 | df85219964fe3627ad94aa8224034450b00b6feb8b2fb1a63462077266ed46e2（与上一包一致，可覆盖安装） |

`git diff --stat`（历轮合计）：22 files changed, 1079 insertions(+), 146 deletions(-)，另未跟踪说明文件、新组件测试等。

## 未真机验证

漫画 40dp 站点条与 36dp 分类的实际比例/触控、长站名；找剧真实插件筛选行数与选项长度下 thumb 滑动手感、轨道套卡片的视觉、横滑与点击冲突、选中远处选项/重置/移除已选后的滚动定位、大字体、深浅色与高透明度下 thumb 可读性、多行同时存在的帧率，均需 K70 实测。genre 行仍是原等宽 SegmentedTabs，若某插件 genre 选项特别多或名字特别长，其原有等宽表现未在本轮改变。
