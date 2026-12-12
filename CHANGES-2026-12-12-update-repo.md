# 版本检测入口换到 510790312-qq/xiaoduanju（2026-12-12）

基线 7c78027（v1.0.26 定制版「小短剧」），只改 Android，未 commit，未碰 STV。

## 改了什么

- `android/core/src/main/kotlin/app/iduanju/core/update/AppRelease.kt`：
  `REPO` 由 `my-name-is-alan/iDuanJu` 改为 `510790312-qq/xiaoduanju`。
  检查更新、自动检测、版本列表/回退、更新下载、镜像加速全部经
  `AppRelease.API`（`https://api.github.com/repos/510790312-qq/xiaoduanju/releases?per_page=30`）
  和 Release 的 `browser_download_url`，所以一处改动全部跟随新仓库；
  AppUpdater、UpdateDialog、TV 端「我的」更新入口无写死原仓库地址。
- 测试 `AppReleaseMirrorTest`：示例 APK URL 换新仓库，并新增断言锁住 API 地址。

## 没改什么（非版本入口）

- 黄果协议配置 `HGProtocolConfig.kt` 仍从原作者仓库拉
  `configs/hongguo-protocol.json`（含 jsdelivr 镜像），那是协议配置不是版本检测。
- 插件订阅等原作者地址未动。

## 以后在自己仓库发 Release 的要求

检测逻辑（`AppRelease.allAndroid/newestAndroid`）规则：

- 非草稿 Release，tag 以版本号开头即可：`v1.0.27`、`v1.0.27-release`、
  `v1.0.27-android`、`1.0.27` 都能解析（取 tag 开头的数字段比较大小）。
- Release 里要带至少一个 `.apk` asset，取第一个 `.apk`；asset 名不限，
  建议 `xiaoduanju-1.0.27.apk` 这类带版本号的名字。
- 新版判定：tag 版本号大于当前 App 的 versionName（当前 `1.0.26-android`，
  解析为 1.0.26）。所以发新版时 tag 和 App 内 versionName/versionCode 要一起升。
- 更新说明取 Release 正文；正文里 `### 校验` 之后的内容在弹窗里会被截掉，
  SHA256 可写在该段（GitHub asset digest 也会被自动读取校验）。
- APK 必须用同一定制版签名（证书 SHA-256
  `df85219964fe3627ad94aa8224034450b00b6feb8b2fb1a63462077266ed46e2`）
  才能覆盖安装；换机器/换签名编的包下载下来也装不上。
- 新仓库目前还没有 Release，检查更新会查不到新版（属正常）；
  版本列表/回退在发第一个 Release 前为空。

## 验证

- core 更新相关测试 8 个通过；app 全量 138 个单元测试通过。
- `assembleRelease -Pidj.python=true` 成功（临时镜像 init 构建，源码依赖未改）。
- APK：63,609,057 字节，SHA256
  `002dc17f826f42177f177aa46f4396dec08389c1485c1e5bcd4dffa97791792d`，
  7 dex，arm64-v8a + armeabi-v7a，两 ABI 均有 libpython3.8.so +
  libchaquopy_java.so，`app.iduanju` versionCode 126 / 1.0.26-android，
  label「小短剧」，证书与定制版一致，可覆盖安装。
- 无真机验证。
