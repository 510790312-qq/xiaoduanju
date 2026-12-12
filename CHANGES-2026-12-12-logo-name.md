# 2026-12-12 Logo / 名称 / 开源许可入口

基线 2d87f79（v1.0.22 合并定制版）。只改 Android，未 commit，未手改 STV，未碰 TVBox 直播 py 与官方更新入口。

## 1. Logo 换成用户附图

- 附图 `~/workspace/user/files/1000029081_0_9s99.png` 实为 2021×2048 JPEG，白底，青蓝圆角方框 + 播放三角。居中裁成 2021×2021 正方形使用。
- 旧版图标（API < 26）：`mipmap-{mdpi,hdpi,xhdpi,xxhdpi,xxxhdpi}/ic_launcher.png`（48/72/96/144/192）全部换成新图满幅。
- Adaptive icon（API 26+）：各密度 `ic_launcher_foreground.png`（108/162/216/324/432 画布）中，logo 占 64dp/108dp 居中，留足安全区，圆形、squircle、圆角方形遮罩下边框都完整不被裁；`ic_launcher_background` 由旧粉色 `#F95273` 改为白色 `#FFFFFF`，与图白底衔接。
- TV banner `drawable-xhdpi/tv_banner.png`（320×180）原本是旧 logo +「i短剧」，一并换成新 logo +「小短剧」，副标题保留「短剧 · 随时随地接着看」。
- 应用内没有品牌 logo 图（启动页是纯色 windowBackground，关于/页脚只有文字），无其他图要换。
- 预览图：`icon-preview-2026-12-12.png`（三种遮罩 + 各密度旧版图标 + TV banner）。代价：为保边框完整，adaptive 图标在桌面上会比满幅图标略小一圈、白边略多；真机观感需在 K70 上看，若觉得太小可放大到 72dp（圆角遮罩下仍完整，圆形遮罩会裁边框两侧）。

## 2. App 名称改「小短剧」

- `res/values/strings.xml` `app_name` 改为「小短剧」；Manifest 两处 `android:label`（手机入口 + TV 入口）改引用 `@string/app_name`。`aapt dump badging` 确认 `application-label:'小短剧'`。
- 包名 `app.iduanju` 不变，可覆盖安装。
- 应用内用户可见品牌名一并改：首页欢迎弹窗标题、「我的」页脚版本行、备份导出文件名（`小短剧备份-…`）、插件来源「内置」标签、备份/同步文件错误提示、TV 首页标题、TV「我的」页脚、TV 扫码输入网页标题与徽标、更新安装权限提示。
- 没改（内部标识/兼容既有数据）：包名与代码包路径、User-Agent 与客户端标识（`iDuanJu-Android` 等）、WebDAV 默认远程目录 `iDuanJu`（改了会找不到已有云端备份）、保存图片的 `Pictures/iDuanJu` 目录、备份文件 magic 与扩展名、更新包文件名。

## 3. 「我的」去掉「开源许可」

- 删除 ProfileScreen 管理组里的「开源许可」行及分隔线；删除 RootScreen 的 `licenses` 路由；删除已成死代码的 `LicensesScreen.kt` 与 `ProfileIcons.license` 图标定义。无残留入口。
- TV 端「我的」原本就没有开源许可入口，无需改。
- 许可文本文件（如有随包分发的）未动，只是 UI 入口去掉。

## 构建与验证

- app 全量单元测试 134 个通过（0 失败/0 跳过）。
- `assembleRelease -Pidj.python=true` 成功（6m57s）。本机 dl.google.com 证书被拦截，构建用了 /tmp 临时 init 把 google 仓库换成阿里云镜像，并刷新了 ~/.gradle 代理配置（600 权限）；源码依赖未改。
- APK：63,585,735 字节，SHA256 `d1415631e682116b75aa7eefd1a849a348636d591ce4a374cc493a9fec78c13d`；7 dex；arm64-v8a + armeabi-v7a；Chaquopy assets 34 项，两 ABI 均有 libpython3.8.so + libchaquopy_java.so；`app.iduanju`，versionCode 122 / 1.0.22-android，minSdk 21，target/compile 35；证书 SHA-256 `df85219964fe3627ad94aa8224034450b00b6feb8b2fb1a63462077266ed46e2`，可直接覆盖安装。
- 无真机验证：桌面图标大小/白边观感、名称显示、「我的」列表间距需在 K70 上看。
