# jarhost —— TVBox JAR spider 桌面宿主

在桌面端（Windows/Linux/macOS）运行 TVBox 的 JAR spider（`csp_*`）：把 dex jar 用 dex2jar 转成
`.class` jar，在 child-first `URLClassLoader` 里加载，配一套 `android.*` 桩和从安卓端移植的
`com.github.catvod.*` 宿主 API。Rust 侧以子进程方式拉起本宿主，stdin/stdout 一行一个 JSON 通信。

## 目录

```
src/
  android/                  android.* 桩（Context/SharedPreferences/Uri/Handler/CookieManager/...）
  com/github/catvod/        catvod 宿主 API（移植自 android/app/src/main/java/com/github/catvod/）
  host/                     Main（协议）、ChildFirstClassLoader、StackMapFixer、SandboxContext
```

## 依赖 jar（不进仓库，CI/打包时下载并校验 sha256）

把下面 15 个 jar 放进 `lib/`（与 `src/` 同级）。前 6 个来自 Maven Central，后 9 个来自
dex2jar v2.4 发布包 `dex-tools-v2.4.zip` 的 `lib/` 目录
（https://github.com/pxb1988/dex2jar/releases/download/v2.4/dex-tools-v2.4.zip，
zip 的 sha256 为 `ee7c45eb3c1d2474a6145d8d447e651a736a22d9664b6d3d3be5a5a817dda23a`）。
发布包里的 `dex-tools-v2.4.jar` 不需要（`Dex2jar` 类在 dex-translator 里，已实测去掉可运行）。

| 文件 | 版本 | 来源 | sha256 |
| --- | --- | --- | --- |
| okhttp-4.12.0.jar | 4.12.0 | repo1.maven.org/maven2/com/squareup/okhttp3/okhttp/4.12.0/ | `b1050081b14bb7a3a7e55a4d3ef01b5dcfabc453b4573a4fc019767191d5f4e0` |
| okio-jvm-3.6.0.jar | 3.6.0 | repo1.maven.org/maven2/com/squareup/okio/okio-jvm/3.6.0/ | `67543f0736fc422ae927ed0e504b98bc5e269fda0d3500579337cb713da28412` |
| kotlin-stdlib-1.8.21.jar | 1.8.21 | repo1.maven.org/maven2/org/jetbrains/kotlin/kotlin-stdlib/1.8.21/ | `042a1cd1ac976cdcfe5eb63f1d8e0b0b892c9248e15a69c8cfba495d546ea52a` |
| gson-2.11.0.jar | 2.11.0 | repo1.maven.org/maven2/com/google/code/gson/gson/2.11.0/ | `57928d6e5a6edeb2abd3770a8f95ba44dce45f3b23b7a9dc2b309c581552a78b` |
| json-20240303.jar | 20240303 | repo1.maven.org/maven2/org/json/json/20240303/ | `3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed` |
| jsoup-1.17.2.jar | 1.17.2 | repo1.maven.org/maven2/org/jsoup/jsoup/1.17.2/ | `f60b33b38e9d7ac93eaaa68a6c70f706bb99036494b2e2add2bfee11d09ac6f5` |
| dex-reader-v2.4.jar | 2.4 | dex-tools-v2.4.zip/lib/ | `8a02e63f394c4a60b8c7947fdc03cf91ca6e2843fb12475e5c87896bd3551481` |
| dex-reader-api-v2.4.jar | 2.4 | dex-tools-v2.4.zip/lib/ | `16ffb4756fa363d9728f22a113a429933f8a9ba2ff345c14f7ff2eea444ee167` |
| dex-ir-v2.4.jar | 2.4 | dex-tools-v2.4.zip/lib/ | `1e715a5bedd11cfaa53702976acf6bdb1f6b749fc03f998125cf5488964b1192` |
| dex-translator-v2.4.jar | 2.4 | dex-tools-v2.4.zip/lib/ | `fb64bbf0eb9b37031ddeb78803d48f0826ce057cb251d28aa50e7b601a0f6f8c` |
| asm-9.5.jar | 9.5 | dex-tools-v2.4.zip/lib/ | `b62e84b5980729751b0458c534cf1366f727542bb8d158621335682a460f0353` |
| asm-tree-9.5.jar | 9.5 | dex-tools-v2.4.zip/lib/ | `3c33a648191079aeaeaeb7c19a49b153952f9e40fe86fbac5205554ddd9acd94` |
| asm-commons-9.5.jar | 9.5 | dex-tools-v2.4.zip/lib/ | `72eee9fbafb9de8d9463f20dd584a48ceeb7e5152ad4c987bfbe17dd4811c9ae` |
| asm-analysis-9.5.jar | 9.5 | dex-tools-v2.4.zip/lib/ | `39f1cf1791335701c3b02cae7b2bc21057ec9a55b2240789cb6d552b2b2c62fa` |
| asm-util-9.5.jar | 9.5 | dex-tools-v2.4.zip/lib/ | `c467f1bb3c08888f47243e2d475209b34a772d627e44fca06752e18bb038bd74` |

用途：okhttp/okio/kotlin-stdlib 给 `catvod.net.OkHttp` 和 spider 直接用；gson/org.json 给
`catvod.utils.Json` 与 spider；jsoup 纯给 spider 用（主流 jar 依赖它解析 HTML）；dex-* 做
dex→class 转换；asm 做转换后的 StackMapTable 重算（见下）。

## 构建

目标 Java 8（dex2jar/okhttp/org.json 都只要 Java 8+），用任意 JDK 8+ 编译；
本地开发机 JDK 在 `~/jdk-21/bin`。

```sh
cd desktop/jarhost
mkdir -p classes
find src -name '*.java' > sources.txt
javac --release 8 -encoding UTF-8 -cp 'lib/*' -d classes @sources.txt
jar cf jarhost.jar -C classes .
```

Windows 上 `find` 换成 `dir /s /b src\*.java > sources.txt`，其余相同（classpath 分隔符运行时用 `;`）。

## 运行

```sh
java -cp 'jarhost.jar:lib/*' host.Main        # Windows: java -cp "jarhost.jar;lib/*" host.Main
```

需要 JRE 8+（打包时建议随应用带一个精简 JRE）。stdout 只输出协议行，日志全走 stderr；
spider 自己的 `System.out.println` 也被重定向到 stderr，不会污染协议。

## 协议

一行一个 JSON（UTF-8）：

```jsonc
// 首行 init
{"op":"init","jar":"<用户jar本地路径>","converted":"<转换后jar缓存路径>","sandbox":"<沙箱目录>",
 "proxyPort":12345,"siteKey":"...","api":"csp_Xxx","ext":"..."}
// -> {"ok":true} 或 {"ok":false,"error":"类名: 信息"}

// 后续调用
{"op":"call","id":1,"method":"home","args":{"filter":true}}
// -> {"id":1,"ok":true,"result":"<spider 返回字符串>"} 或 {"id":1,"ok":false,"error":"..."}

{"op":"shutdown"}   // 退出（无回复）；stdin EOF 同样退出
```

`method` 与 `args`：`home{filter}`、`homeVideo{}`、`category{tid,pg,filter,extend{}}`、
`detail{ids[]}`、`search{key,quick,pg}`、`player{flag,id,vipFlags[]}`、`action{action}`、
`proxy{params{}}`。proxy 的 `result` 是对象：
`{"code":200,"type":"...","b64":"<响应体 base64>","headers":{}}`（spider 没给结果时 code=404 空体）。

错误格式统一 `类名: 信息`；`NoClassDefFoundError`/`ClassNotFoundException` 会写明缺失类名，
`UnsatisfiedLinkError` 会写明原生库加载失败。单个 call 抛任何 `Throwable` 都只回错误行，宿主不退出。

## 行为说明（与安卓端对齐的地方）

- **转换**：jar 含 `classes*.dex`（或本身是裸 dex）且 `converted` 不存在或比 jar 旧时才转换，
  之后复用缓存；已是 `.class` jar 直接加载、不碰 `converted`。多 dex 逐个转换后合并
  （dex2jar 的 `from(File)` 只读 `classes.dex`，故自己拆）。转换后用 ASM 重算 StackMapTable，
  否则 JVM 校验器会以 `VerifyError: Expecting a stackmap frame` 拒绝 dex2jar 的产物。
- **类加载**：child-first 包与安卓 `JarLoader.OWN` 一致——`com.github.catvod.net.`、
  `utils.`、`bean.`、`spider.`、`parser.` 优先用 jar 自带的那份（没带才用宿主的）；
  其余（`android.*`、`crawler`、`Init`/`Proxy`、okhttp/gson/jsoup/org.json）用宿主 classpath。
  原始 jar 也挂在 loader 上，jar 里的 `assets/` 资源能被 `AssetManager.open`/`Asset.read` 读到。
- **初始化顺序**：`com.github.catvod.Init.set(context)`、`Proxy.set(proxyPort)` →
  jar 的 `com.github.catvod.spider.Init.init(Context)`（没有则忽略，抛错只记 stderr 继续，
  与安卓一致）→ 实例化 spider、设 `siteKey`、`spider.init(context, ext)`。
- **proxy**：先试 jar 的静态 `com.github.catvod.spider.Proxy.proxy(Map)`，返回 null 再走
  `spider.proxyLocal(params)`，与安卓 `JarRuntime` 一致。
- **search**：`pg` 不是 `"1"` 时走三参 `searchContent(key,quick,pg)`；是 `"1"` 时先两参、
  返回空再三参，与安卓一致。
- **沙箱**：Context 的所有目录都在 `sandbox` 下（`files/`、`cache/`、`ext_files/`、
  `shared_prefs/`、`ext_storage/` 等，布局与安卓 `SandboxedJarContext` 对应）；
  `Environment.getExternalStorageDirectory()` 也指进沙箱；`Path.local/exists` 对沙箱外路径
  不解析真实文件。SharedPreferences 持久化为沙箱内 `shared_prefs/<name>.properties`。
  注意这只是收拢不是安全边界：jar 代码仍是普通 Java 代码，能用 `java.io.File` 直达全盘，
  与安卓端靠系统沙箱不同，桌面端是否放行 jar 应由应用层开关决定（与安卓默认关闭一致）。
- **包名**：`Context.getPackageName()` 返回 `x.duanj.dj`，与安卓版一致；
  `Build.VERSION.SDK_INT=33`，`MODEL="Xduanju Desktop"`，ABI 按 `os.arch` 报 x86_64/arm64-v8a。
- **Handler/Looper**：主 Looper 跑在独立守护线程上，`post/postDelayed` 真的会执行；
  在没 prepare 的线程上 `new Handler()` 回退到主 Looper（安卓会抛异常，jar 里更常见的是
  期望它能用）。
- **桩的边界**：`getSystemService` 返回 null；`Bitmap` 只有尺寸没有像素
  （`BitmapFactory.decode*` 返回 1×1 空图，`compress` 写空）；没有 WebView；
  jar 内置 `.so` 无法加载（`UnsatisfiedLinkError` 明确报错）。引用了未桩的 android 类时
  以 `NoClassDefFoundError: 缺失类 ...` 报错，按需往 `src/android/` 补桩即可。
