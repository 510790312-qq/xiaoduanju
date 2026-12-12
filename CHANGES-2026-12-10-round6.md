# iDuanJu Android 本轮改动 — 2026-12-10（round 6）

设备：Redmi K70（arm64）。只改 Android，未碰 STV iOS，未 commit，未真机/emulator 验证。
上一轮见 CHANGES-2026-12-10-round5.md，本包包含此前全部未提交改动。

## 1. 漫画搜索框内滑动按钮与搜索框等高贴边

用户原话：「漫画模块，按钮胶囊高度要跟搜索框一致，不需要预留间隔。」

- 改前：搜索胶囊 min 42dp、上下内距 4dp、右内距 5dp，框内当前站/全部站紧凑档 32dp 高，四周都留着一圈。
- 改后：搜索框与按钮共用同一个高度变量——42dp 按系统字号缩放（钳 1..1.6，与 SegmentedTabs 内部 scaledHeight 同公式），正常字号两者同为 42dp，大字体一起长高、永远等高。搜索框上下/右侧 padding 全部去掉（只留左 14dp），按钮轨上下贴合、靠右贴边；同为 CircleShape 同高，按钮右半圆与搜索框右半圆重合。
- SegmentedTabs 新增可选 `trackBorder`（默认开，TVBox/外观等既有调用不变）；漫画关掉轨自己的虚线边，搜索框外边就是边界，避免同位置双虚线打架。滑块仍在轨内 3.5dp 内距滑动（滑块本身的内距，不是胶囊与搜索框之间的间隔）。按钮 128dp 宽随字号长到 1.35 倍、12.5sp 不变；输入区、清除 X、占位省略、搜索功能未动。

## 2. 找剧筛选找片：滑块给主分类，子分类恢复原样式

用户原话：「底部找剧模块，里面的筛选找片，下面主分类弄成滑块模式，不是下面子分类，子分类还是原来的样式，不需要改成滑动效果。」

上一轮改错了行：把子分类各行换成了 SlidingChipRow。本轮子分类（type != "genre"）已恢复 round5 之前的 ChipRow 原样式原参数；SlidingChipRow 没有删——转给主分类在选项多时用（见下），不是死代码。

### 主分类滑动之前为什么看不到

核实属实：主分类（genre 行）代码里本来就是 SegmentedTabs 滑块，但 `selectOption` 在 genre 分支当场 `panel = null`，整个 FilterPanel 立刻卸载换成 230dp 骨架，thumb 动画根本来不及播；新面板回来是全新组合，滑块直接出现在新位置。所以用户看到的永远是瞬移+骨架闪烁，不像滑块。

### 现在怎么保证能看到

- 切主分类/重置/重试不再置空面板：旧面板留着只保住主分类行一直挂载，选中态先变，thumb 当着用户的面滑过去；子分类区和已选汇总按 `panelStale` 一律不露——加载中三行骨架，失败给错误+重试。旧子分类不可见也不可点，不会发错请求，也不被旧已选误导。
- `loadPanel()` 改为返回这次请求是否成功落位，调用方不再用 `panel != null` 判断（保留的旧面板失败时也非空）。代次 token + genre + 插件归属三重守卫：快速连点多个主分类只有最后一次落位，旧请求不覆盖、不关 loading、不拉结果；中途换插件同样作废。
- 换插件状态修正：面板记录归属插件 `panelPluginId`。原来下拉切换先写 selectedFilterPluginId，LaunchedEffect 靠 selected != pid 判断会漏清旧面板/已选；现在按归属清面板、已选、结果并作废在飞请求，loadPanel 入口再兜底一次。加载 effect 在面板保留中（stale/loading）不自动拿旧面板拉结果。
- 主分类组件：选项放得下时整行等宽 SegmentedTabs（TVBox 点播/直播同款，层级最高）；选项多/名字长/大字体放不下时自动改 round5 的 SlidingChipRow（同轨道同 thumb，可横滑、自然宽度不裁字）。判定按最长标签估宽（13.5sp、汉字 1em/ASCII 0.6em + 16dp）与实际可用宽度比，平板宽屏仍用等宽。
- 插件没有 genre 行时就没有主分类：子分类全部原样式，不拿第一行冒充滑块；重置时面板区换骨架再回来。
- 已选汇总/移除/重置/StickyStrip/结果加载逻辑未回归（stale 期间汇总隐藏，成功后按新面板显示）。

## 测试

- 新增 `CategoryFilterGenreTest` 5 个：少而短用等宽、选项多转横滑、长标签不裁字（平板仍等宽）、大字体临界转横滑、空/未测量。
- `:app:testDebugUnitTest` 相关五类成功 2m56s（CategoryFilterGenreTest 5 + SlidingChipRowTest 7 + MangaAllSearchTest 6 + NovelRankPreviewTest 8 + ThemeCustomizationTest 9 = 35 全过）。未重跑 app 全量/core。

## 构建

/tmp 临时镜像再次丢失：按前几轮经验重建 /tmp/mirror.init.gradle（阿里云 Google 镜像 content-filter + Central/Portal 在 settings 追加的 google() 之前），从当前 env 刷新 ~/.gradle 代理（600，密码不落源码/日志），显式 `GRADLE_USER_HOME=$HOME/.gradle`。未改源码依赖。两阶段单 worker：
1. `:app:compileReleaseKotlin -Pidj.python=true` — 成功 2m18s。
2. `:app:assembleRelease -Pidj.python=true` — BUILD SUCCESSFUL in 7m36s。

## APK 核对

| 项 | 值 |
|---|---|
| 路径 | android/app/build/outputs/apk/release/app-release.apk |
| 大小 | 63,426,933 字节（上一包 63,423,164） |
| SHA256 | d7eb25238e1484a15bf6bdbd0f869cdd459bc47686375466a067248bc00af9e9 |
| dex | 7 |
| ABI | arm64-v8a + armeabi-v7a |
| Chaquopy | assets/chaquopy 34 项；两 ABI 均有 libpython3.8.so + libchaquopy_java.so |
| 版本 | app.iduanju，versionCode 119，1.0.19-android，minSdk 21，target/compileSdk 35 |
| 证书 SHA-256 | df85219964fe3627ad94aa8224034450b00b6feb8b2fb1a63462077266ed46e2（与上一包一致，可覆盖安装） |

`git diff --stat`（历轮合计）：22 files changed, 1212 insertions(+), 184 deletions(-)，另未跟踪说明文件、新测试等。

## 未真机验证

漫画按钮轨贴边后玻璃套玻璃的实际观感（左半圆分界、滑块贴右时与搜索框边的关系）、大字体等高；找剧真实插件下主分类滑动是否肉眼可见且不被网络快慢影响（面板秒回时动画与子分类骨架的衔接）、快速连点、换插件、失败重试、genre 选项多时横滑滑块、深浅色高透明度，均需 K70 实测。
