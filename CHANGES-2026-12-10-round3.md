# iDuanJu Android 本轮改动 — 2026-12-10（round 3）

设备：Redmi K70（arm64）。只改 Android，未碰 STV iOS，未 commit，未真机/emulator 验证。
上一轮见 CHANGES-2026-12-09-round2.md，本包包含此前全部未提交改动。

## 漫画搜索「当前站 / 全部站」两个真按钮

改 `MangaScreens.kt`、`MangaHomeState.kt`，新增 `MangaAllSearchTest.kt`。

### UI
- 直接复用 TVBox 点播/直播的 `SegmentedTabs`（滑动 thumb、胶囊轨），标签写全「当前站」「全部站」。
- 位置：锁定头部里与来源条同行（搜索胶囊下方一行右侧）。理由：搜索胶囊保持整行好输入，头部不增高（来源条本来 48dp、SegmentedTabs 40dp），来源多了在自己那份宽度里横滑；宽度 144dp 并随系统字号长到 1.3 倍，防大字体裁字。只有一个站时全部站仍可点（搜那 1 个站）。
- 占位随范围变：当前站「搜索 站名」，全部站「搜索全部 N 个站」（N = 当前可见漫画站数，实时）；无障碍文案同步。上一版不可点的「当前站」标识已去掉。

### 搜索口径（参考 TVBox SearchPane）
- 当前站：原有 feed/分页逻辑不变。
- 全部站：只搜当前可见 providers 快照（成人过滤已在 MangaStore.providers 完成，不绕过 18+ 隐藏）；每站只搜第 1 页、不分页（同 TVBox 全部站，页脚写明「切到当前站可继续翻页」）；最多 4 站并发（插件站跑 QuickJS，不无限并发）；单站 20 秒超时（runInterruptible 真打断阻塞调用），超时/异常只记一次失败、其它站结果保留。
- 结果按站到达顺序流式追加，站内按精确/前缀/包含稳定排序；已显示条目永不重排，滚动时不会乱跳。去重按 `MangaItem.id`（source:mangaId），同名不同站都保留；站返回的异源/空 id 条目丢弃，网格 key 唯一。
- 网格顶部实数进度：「已搜 x/N 个站 · y 个失败 · 共 z 条」（失败为 0 不报）。全失败/无结果有重试（强制重搜）。
- 全部站每条封面下有站名胶囊，图片头按条目自己的 source 取；详情页本来就按 `item.source` 取 provider，点哪站的书进哪站，不串源。
- 状态：已有搜索词切范围按新范围重搜，没词只切范围/占位；当前站 feed 缓存、全部站同词同站组已搜完或正在搜不重发请求。取消/清除/返回键真取消进行中的全部站搜索并清结果；切来源清搜索；代次守卫，旧请求不能覆盖新结果。搜索中分类/继续阅读仍隐藏；继续阅读、3 列网格、回顶、当前站分页未动。

## 测试
- `:app:testDebugUnitTest --tests MangaAllSearchTest --tests NovelRankPreviewTest --tests ThemeCustomizationTest`：成功 3m19s（6 + 8 + 9 = 23 全过）。新测试覆盖匹配排序、异源/空 id/重复丢弃、同名不同站保留、站内稳定排序、占位、进度口径。首跑一个编译错误（public 属性暴露 internal 类型）已最小修复。
- 未重跑 app 全量/core（本轮只动漫画两文件+新测试；上一轮 core 既有 1 失败为缺 local-plugins/）。

## 构建
VM 又替换、Gradle 缓存与临时镜像丢失：代理配置按 android-env.sh 经验从当前 env 动态写回（这次放持久的 ~/.gradle，600，密码不落源码/日志），重建临时 /tmp/mirror.init.gradle（google() → 阿里云 Google 镜像 + content filter，含 com.android 组），未改源码仓库 settings/依赖。分两阶段单 worker：
1. `:app:compileReleaseKotlin -Pidj.python=true` — 成功 1m37s。
2. `:app:assembleRelease -Pidj.python=true` — BUILD SUCCESSFUL in 13m1s。

## APK 核对
| 项 | 值 |
|---|---|
| 路径 | android/app/build/outputs/apk/release/app-release.apk |
| 大小 | 63,413,174 字节（上一包 63,404,462） |
| SHA256 | 25bcdcad513195a0f944b8f7155692e0be22d0a35046a8d6b714a0f2dc352e0c |
| dex | 7 |
| ABI | arm64-v8a + armeabi-v7a |
| Chaquopy | assets/chaquopy 34 项；两 ABI 均有 libpython3.8.so + libchaquopy_java.so |
| 版本 | app.iduanju，versionCode 119，1.0.19-android，minSdk 21，target/compileSdk 35 |
| 证书 SHA-256 | df85219964fe3627ad94aa8224034450b00b6feb8b2fb1a63462077266ed46e2（与上一包一致，可覆盖安装） |

`git diff --stat`（历轮合计）：21 files changed, 894 insertions(+), 139 deletions(-)，另未跟踪说明文件、NovelRankPreview.kt、ThemeCustomization.kt 与三个测试目录。

## 未真机验证
滑动切换手感/大字体/来源很多时来源条宽度、全部站真实插件并发与 20 秒超时体感、流式追加时滚动稳定性、站名胶囊观感、切范围/取消/返回键、单站与多站失败提示，均需 K70 实测。插件 native 崩溃（SIGSEGV 等）异常兜底挡不住。
