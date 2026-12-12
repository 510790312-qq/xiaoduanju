# 2026-12-12 成人内容入口改为连点「我的」5 次

用户要求：底部「我的 → 片源管理」里的「成人内容（默认隐藏）」入口删除，
改成连续点击 5 次底部「我的」模块开关成人内容。

## 改动

1. **删入口**（`ui/profile/SourcesScreen.kt`）：整组「成人内容（默认隐藏）」
   （「显示成人片源」开关行）删除；18+ 确认弹窗、`confirmAdult` 状态、
   `GlassConfirm` import 一并清理，无死代码。
   `ia.cms.adultUnlocked` 状态本身（CMSStore，Compose 响应式状态 + `gate.adult`
   持久化 + 备份携带）和各处过滤逻辑全部保留：默认仍隐藏，已开启用户的状态不重置。
2. **连点手势**（`ui/RootScreen.kt` + 新增 `ui/ProfileTapCounter.kt`）：
   - 计数规则：**含从其他页切到「我的」的那一下在内共 5 下**，3 秒时间窗
     （自第一下起算），超时未点满从当前这一下重新计数；点其他底部模块清零
     （平板侧栏点搜索也清零）；触发后清零，再连点 5 次关回去。
   - 只挂在底部栏 / 平板侧栏的真实点击上（`onTabBarSelect`），程序内部
     `navigate` 跳转不计数；正常单点进「我的」、重复点「我的」仍走原
     `onSelectTab`，不延迟导航、不改变原有行为。
   - 触发直接开关，不再弹 18+ 确认；应用内 Toast 明确反馈
     「已显示成人片源」/「已隐藏成人片源」。
   - `adultUnlocked` 是 Compose state，开关后首页/插件/漫画/频道/搜索等
     读它的页面即时重新过滤。
   - 平板侧栏「我的」同样支持连点 5 次（复用同一 `onTabBarSelect`）。
   - 计数抽成纯函数类 `ProfileTapCounter`，新增单元测试 4 个：
     5 次触发、超时清零重数、切页清零、触发后重新计数关回去。
3. **文案**（指向旧入口的改中性说法，不暴露手势）：
   - `huangguo/HuangguoFeedPage.kt`：「在「我的 → 片源管理」开启成人内容后显示。」
     →「当前未开启成人内容。」
   - `ui/profile/PluginsScreen.kt`：「另有 N 个 18+ 插件已隐藏：在「片源管理」解锁后显示。」
     →「另有 N 个 18+ 插件已隐藏：成人内容默认隐藏，开启后显示。」
   - `ui/profile/PluginsScreen.kt`：内置成人插件 footer「在「片源管理」打开成人内容后显示。」
     →「成人内容默认隐藏，开启后显示。」
   - 其余「解锁成人内容后显示」类文案不指向具体入口，未动。
4. **TV 端未动**：`TvSourcesScreen` / `TvMineScreen` 的成人开关用户没提，保持原样。

## 真机试法

在任意页开始：点底部「我的」共 5 下（第一下切到「我的」，再连点 4 下），
3 秒内点完 → Toast「已显示成人片源」；再连点 5 下 →「已隐藏成人片源」。
中途点别的模块或停超过 3 秒，计数清零重来。

## 构建与验证

- app 全量单元测试 138 个通过（原 134 + 新增计数 4 个，0 失败/0 跳过）。
- `assembleRelease -Pidj.python=true` 成功（7m24s）。构建需
  `GRADLE_USER_HOME=~/.gradle` + /tmp 临时阿里云镜像 init（dl.google.com
  证书被本机拦截）+ 刷新 ~/.gradle 代理配置（600 权限）；源码依赖未改。
- APK：63,585,860 字节，SHA256
  `168166bedd6b5bc5379d0525b0ac6affa9db6ceb567ab9b1a58691d7c3fa5dd0`；
  7 dex；arm64-v8a + armeabi-v7a；Chaquopy assets 34 项，两 ABI 均有
  libpython3.8.so + libchaquopy_java.so；`app.iduanju`，versionCode 122 /
  1.0.22-android，minSdk 21，target/compile 35，label「小短剧」；
  证书 SHA-256 `df85219964fe3627ad94aa8224034450b00b6feb8b2fb1a63462077266ed46e2`，
  可直接覆盖安装。
- 无真机验证：连点手感（底部栏滑动选择也算一下）、Toast 显示、开关后各页
  即时刷新需在 K70 上看。
