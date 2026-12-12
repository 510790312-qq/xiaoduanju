# 2026-12-13 X短剧：新 logo / 改名 / 改包名 / 图标区分 / 成人封面小眼睛

基线 2cdf8f8（v1.0.26 定制单提交）。只改 Android，未 commit/未推送，未手改 STV，
未上传签名文件。用户写「X 短剧」，按无空格「X短剧」落地。

## 1. Logo 换成用户新图

- 附图 `~/workspace/user/files/1000029093_0_nbmu.jpg`（570×571，橙红圆角方底 +
  白/青蓝双层播放三角）。居中裁正方形；图外白角处理：旧版图标填橙红底色、
  adaptive 前景置透明，避免白框。
- 旧版图标（API < 26）：各密度 `ic_launcher.png`（48/72/96/144/192）满幅新图。
- Adaptive icon（API 26+）：各密度 `ic_launcher_foreground.png` 中 logo 占
  76dp/108dp 居中（底色与背景同为橙红 `#FF3F01`，无缝衔接，故可比上次 64dp
  更大；播放三角在圆形遮罩内完整）；`ic_launcher_background` 改 `#FF3F01`。
- TV banner 换新 logo +「X短剧」，副标题保留。
- 预览图：`icon-preview-2026-12-13.png`（圆形/squircle/圆角遮罩 + TV banner）。
  源图只有 570px 且 JPEG 压缩，放大看圆角边有轻微压缩痕，桌面尺寸下不明显；
  若有高清原图可再换。

## 2. 软件名改「X短剧」

- `strings.xml` `app_name` 与 Manifest 两处 label（引用 app_name）均为「X短剧」，
  aapt 确认 `application-label:'X短剧'`。
- 应用内可见品牌名「小短剧」全部改「X短剧」：欢迎弹窗、「我的」页脚、备份导出
  文件名（`X短剧备份-…`）、插件「内置」标签、备份/同步错误提示、TV 首页标题、
  TV 页脚、TV 扫码网页、更新安装权限提示。
- 仓库名与版本检测入口不变（仍指向 510790312-qq/xiaoduanju）。

## 3. 包名改 x.duanj.dj（用户已确认）

- `applicationId` 改为 `x.duanj.dj`；`namespace` 保留 `app.iduanju`（代码包路径
  不变，减少改动与合并冲突；运行时包名以 applicationId 为准）。
- 硬编码核查：
  - FileProvider authorities 用 `${applicationId}.updates`，代码里
    `FileProvider.getUriForFile(ctx, "${ctx.packageName}.updates", …)`，自动一致。
  - 媒体会话/通知 action 用 `${packageName}.playback.*` 动态拼，自动跟随。
  - PiP 广播 action 原硬编码 `app.iduanju.action.*`，改为 `x.duanj.dj.action.*`
    （且发送时 setPackage 本包名，与旧版同机共存不串扰）。
  - Manifest 无深链 scheme、无快捷方式；Telegram 深链是解析 t.me 链接，不依赖包名。
  - `getPackageName()` 相关逻辑（版本读取、安装未知应用权限页）均为动态取包名。
  - TVBox Python/JAR：运行时以真实 application Context 初始化，包名变化不引入
    新的 Context 问题（原有直播 py 兼容问题与此无关，未动）。
- 兼容保留（故意不改）：备份文件 magic `idjbackup-v1` 与扩展名 `.idjbackup`、
  WebDAV 默认目录 `iDuanJu`、User-Agent/客户端标识、保存图片目录——旧备份文件
  可被新包直接恢复，云端旧备份仍找得到。
- **影响**：新包与旧版是两个独立 App，可同机共存，**不能覆盖安装、数据不自动
  迁移**。迁移步骤：旧版「我的」导出备份（或 WebDAV 同步）→ 装新版 → 新版
  「我的」恢复备份 → 确认插件/书源/记录齐全后再卸旧版。桌面快捷方式、通知权限、
  安装未知应用权限需在新版重新授予。以后发版包必须用新包名 + 原签名，旧包名
  用户无法通过应用内更新升到新包名（需手动装一次新包）。

## 4. 「我的」小说/漫画入口图标区分

- 原来两行共用同一个 `ProfileIcons.manga`（MenuBook）。现拆开：
  小说 = MenuBook（书本/文字），漫画 = GridView（分格），与底部翻书图标
  「小说文字行、漫画分格」的区分一致，风格同为 Outlined。

## 5. 首页频道小眼睛（成人源封面打雾）

- 位置：首页频道管理「频道工作台」筛选行，「首页显示」chip 后面加小眼睛按钮。
  默认闭眼（VisibilityOff）；点一下睁眼（Visibility，主题色高亮），再点闭上。
  无障碍 contentDescription 随状态切换。
- 判定：`AdultCoverFog.fogged(adultSource, eyeOpen)`——仅成人源且闭眼时打雾，
  普通源永不打雾。成人源包括：成人 CMS 站、成人插件、黃果页（整页成人源）。
  成人默认隐藏、连点「我的」5 次开关机制不变；眼睛只控制已显示成人源的封面清晰度。
- 打雾实现：封面 `Modifier.blur(16dp)`（API 31+ 生效，K70 可用）+ 白色 32%
  雾层遮罩（全版本生效，低版本靠雾层降级）。只作用于首页成人源网格封面卡片；
  详情页、搜索、收藏等其他页面未打雾（如需扩展再议）。
- 状态持久化：`stv.home.adultEyeOpen`，默认闭眼，用户睁眼后记住选择，
  备份恢复后随 prefs 回读。

## 构建与验证

- 新增 `AdultCoverFogTest` 3 个（成人闭眼打雾/睁眼清晰/普通源不打雾）；
  app 全量单元测试 141 个通过（0 失败/0 跳过）。
- `assembleRelease -Pidj.python=true` 成功。构建用 /tmp 临时阿里云镜像 init
  （settingsEvaluated 注入，dl.google.com 本机证书被拦截），源码依赖未改，
  临时文件已清理。
- APK：63,529,295 字节，SHA256
  `2696988485245512979de0b93598be35078d2e5d32fff6016eaf57b1884dd830`；
  包名 `x.duanj.dj`，label「X短剧」，versionCode 126 / 1.0.26-android，
  minSdk 21，target/compile 35；7 dex；arm64-v8a + armeabi-v7a；
  Chaquopy 两 ABI 均有 libpython3.8.so + libchaquopy_java.so；
  证书 SHA-256 `df85219964fe3627ad94aa8224034450b00b6feb8b2fb1a63462077266ed46e2`
  （原签名）。与旧版共存安装，不覆盖。
- 无真机验证：桌面图标观感、双 App 共存、备份跨包恢复、小说/漫画图标区分度、
  小眼睛位置与打雾效果/滚动流畅度、睁眼状态重启保留，需在 K70 上看。
