# iDuanJu Android 本轮改动 — 2026-12-10（round 4）

设备：Redmi K70（arm64）。只改 Android，未碰 STV iOS，未 commit，未真机/emulator 验证。
上一轮见 CHANGES-2026-12-10-round3.md，本包包含此前全部未提交改动。

## 漫画「当前站 / 全部站」按钮移入搜索栏靠右

用户原话：「当前站和全部站的按钮放到搜索栏里面靠右对齐。」
改 `MangaScreens.kt`、`ui/components/DesignKit.kt`（仅 SegmentedTabs 加可选参数）。

- 位置：滑动切换从锁定头部来源条同行右侧，移进 `MangaSearchCapsule` 胶囊内部最右侧，右内距 5dp；空输入、输入中、搜索结果中始终可见可点。来源条恢复整行宽度（页边距在可滚动内容内）。
- 尺寸：`SegmentedTabs` 新增可选 `height`（默认 40dp）/ `fontSize`（默认 13.5sp），既有 TVBox 点播直播、外观、分类等调用不传参完全不变。漫画用紧凑档 32dp 高（随系统字号长高，胶囊 min 42dp 也随之长高不裁字）、12.5sp、128dp 宽随字号长到 1.35 倍，标签「当前站」「全部站」写全，滑动 thumb 动画保留。触控高 32dp。
- 输入区：搜索图标 + 输入框吃剩余宽度（weight），占位（搜索 站名 / 搜索全部 N 个站）过长省略号，不和按钮重叠。360dp 窄屏正常字号、带清除 X 时输入区约 120dp；平板更宽无压力。
- 清除/取消：胶囊里去掉「取消」文字按钮，只留清除 X（32dp）在切换左侧。搜索结果中点 X = 取消搜索恢复浏览（同返回键，BackHandler 未动）；搜索中手动删空文字时 X 仍在；只是输入中点 X 清文字、保留焦点。
- 焦点：已有搜索词时点切换先收键盘再按新范围重搜（同提交）；键盘提交、testTag（manga.search / manga.search.scope）、无障碍文案保持。
- 功能逻辑零改动：当前站分页、全部站最多 4 并发/单站 20 秒超时/进度/站名胶囊/切范围重搜/代次守卫等都在 MangaHomeState，本轮未碰。

## 测试
- `:app:testDebugUnitTest --tests MangaAllSearchTest --tests NovelRankPreviewTest --tests ThemeCustomizationTest`：成功 3m34s（6 + 8 + 9 = 23 全过）。本轮是纯布局调整，无新增纯逻辑。
- 未重跑 app 全量/core（本轮只动漫画胶囊 + SegmentedTabs 可选参数）。

## 构建
VM 替换后 /tmp 临时镜像丢失、代理密码轮换：重建 /tmp/mirror.init.gradle（阿里云 Google 镜像 content-filter + Central/Portal 排在 settings 追加的 google() 之前），从当前 env 刷新 ~/.gradle 代理配置（600，密码不落源码/日志），并显式 `GRADLE_USER_HOME=$HOME/.gradle` 用持久缓存。未改源码仓库 settings/依赖。分两阶段单 worker：
1. `:app:compileReleaseKotlin -Pidj.python=true` — 成功 2m2s。
2. `:app:assembleRelease -Pidj.python=true` — BUILD SUCCESSFUL in 7m35s。

## APK 核对
| 项 | 值 |
|---|---|
| 路径 | android/app/build/outputs/apk/release/app-release.apk |
| 大小 | 63,413,923 字节（上一包 63,413,174） |
| SHA256 | e1c588acd06150299ac872636fd50530066ad9ace3d0296ffeb75f8442472622 |
| dex | 7 |
| ABI | arm64-v8a + armeabi-v7a |
| Chaquopy | assets/chaquopy 34 项；两 ABI 均有 libpython3.8.so + libchaquopy_java.so |
| 版本 | app.iduanju，versionCode 119，1.0.19-android，minSdk 21，target/compileSdk 35 |
| 证书 SHA-256 | df85219964fe3627ad94aa8224034450b00b6feb8b2fb1a63462077266ed46e2（与上一包一致，可覆盖安装） |

`git diff --stat`（历轮合计）：21 files changed, 897 insertions(+), 142 deletions(-)，另未跟踪说明文件等。

## 未真机验证
胶囊内切换的视觉比例/玻璃套玻璃观感、32dp 触控手感、大字体下胶囊长高与输入区宽度、点切换与键盘焦点、清除 X 取消搜索、来源很多时整行来源条，均需 K70 实测。
