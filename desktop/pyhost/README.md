# pyhost —— TVBox Python spider 桌面宿主

在桌面端运行 TVBox 的 Python 站点（`type: 3`，api 为 `.py` 地址、`py_*` 前缀，
或 `csp_*` 带 `.py` ext）：Rust 侧下载并缓存脚本，以子进程方式拉起本宿主，
stdin/stdout 一行一个 JSON 通信，与 jarhost 同构。spider 协议与安卓端完全一致：
打包时把 `shared/tvbox/py` 的 `idj_runner.py` + `base/spider.py` 拷进 `lib/`，
基类 `Spider` 的 `homeContent/categoryContent/detailContent/searchContent/
playerContent/localProxy` 等方法、返回值形态都走同一套代码。

## 目录

```
host.py       协议入口（init/call/shutdown），加载 spider 并转发调用
lib/
  _idj_host.py  桌面版 HOST_ABI 半边：proxyUrl / local.get/set/delete / log
                （base/spider.py 只用这几个；HTTP/HTML/加解密在桌面端原生跑）
  idj_runner.py、base/   打包时从 shared/tvbox/py 拷入，不进仓库
shims/        依赖兜底垫片（requests over urllib、fake_useragent）：
              仅当 site-packages 与系统 Python 都没有真包时才生效
python/       打包时下载的 embeddable CPython 3.12.10（不进仓库）
site-packages/ 打包时下载的固定版本 wheel（不进仓库）
```

## 依赖（不进仓库，CI/打包时下载并校验 sha256）

`desktop/scripts/build_windows.ps1` 的 pyhost 段负责：

- embeddable Python `python-3.12.10-embed-amd64.zip`（python.org，
  sha256 `4acbed6dd1c744b0376e3b1cf57ce906f9dc9e95e68824584c8099a63025a3c3`），
  解压到 `pyhost/python/` 并写 `python312._pth` 指向 `../lib` 与
  `../site-packages`；
- 与安卓 Chaquopy pip 集对齐的 wheel（win_amd64/cp312，版本与 sha256 在
  脚本里逐个固定，`pip download --no-deps` 后逐个校验再解压）：
  requests / urllib3 / certifi / charset-normalizer / idna（requests 依赖）、
  beautifulsoup4 / soupsieve、lxml、pycryptodome、pyquery / cssselect。
  解压后删 `Crypto/SelfTest`、`bs4/tests`、`certifi/tests` 瘦身。

运行时缺失（没有 `pyhost/host.py`，或找不到任何解释器）时 Rust 侧明确报错
「桌面端 Python 运行时缺失（pyhost），请使用完整 Windows 包…」，不会静默失败。

## 开发运行

不需要打包：装了系统 Python 3 即可，Rust 侧用环境变量指向本目录：

```sh
IDJ_PYHOST_DIR=desktop/pyhost   # host.py 所在目录
IDJ_PYTHON=python3              # 可选，默认依次找打包的 python/、python3、python
```

开发布局下 `lib/` 里只有 `_idj_host.py`，host 会自动回退到仓库的
`shared/tvbox/py` 加载 `idj_runner`/`base`；依赖用系统 Python 的包，
没有则落到 `shims/` 垫片（requests 可用，lxml/bs4/Crypto 需自行安装）。

## 协议

一行一个 JSON（UTF-8）：

```jsonc
// 首行 init
{"op":"init","script":"<脚本本地缓存路径>","sandbox":"<沙盒目录>",
 "proxyPort":12345,"siteKey":"...","api":"...","ext":"<init 参数>","scriptUrl":"..."}
// -> {"ok":true} 或 {"ok":false,"error":"..."}

// 后续调用
{"op":"call","id":1,"method":"home","args":{"filter":true}}
// -> {"id":1,"ok":true,"result":"<spider 返回的 JSON 字符串>"} 或 {"id":1,"ok":false,"error":"..."}

{"op":"shutdown"}   // 退出（无回复）；stdin EOF 同样退出
```

`method` 与 `args`：`home{filter}`、`homeVideo{}`、`category{tid,pg,filter,extend{}}`、
`detail{ids[]}`、`search{key,quick,pg}`、`player{flag,id,vipFlags[]}`、
`action{action}`、`proxy{params{}}`。proxy 的 `result` 是对象：
`{"code":200,"type":"...","b64":"<响应体 base64>","headers":{}}`
（spider 没给结果时 code=404 空体）。参数形态与安卓 `PySpider` 一致
（pg 为字符串、extend/vipFlags 为 JSON 值），由 host 转成
`idj_runner.call(key, 方法名, args_json)`。

## 行为说明

- **stdout 只输出协议行**：spider 的 `print` 被重定向到 stderr（Rust 侧记日志）。
- **代理**：Rust 按应用代理策略给子进程设 `HTTP_PROXY/HTTPS_PROXY`
  （去掉凭据，与 jarhost 一致），`NO_PROXY` 含 loopback；requests/urllib 自动跟随。
- **localProxy**：spider 用 `getProxyUrl()` 拿到
  `http://127.0.0.1:<port>/proxy?do=py&siteKey=<key>`，请求经 Rust 的
  `/proxy` 路由转发回本宿主的 `localProxy(params)`。
- **缓存**：`getCache/setCache/delCache` 落到沙盒 `cache/<siteKey>.json`。
- **沙箱**：cwd 为 `data_dir/tvbox/py-sandbox`。这只是收拢不是安全边界：
  spider 是普通 Python 代码，能直达全盘，与 jarhost 同级，是否放行由
  导入配置的信任决定（桌面端与 JAR 站点同一策略）。
- **缺模块**：脚本 import 了未打包的第三方包时，错误明确写
  「缺少 Python 模块 X（脚本名 第 N 行）」，不静默吞掉。
