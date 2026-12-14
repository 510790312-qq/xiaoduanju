# -*- coding: utf-8 -*-
"""TVBox Python spider host for desktop (see README.md for the protocol).

One process serves one site: Rust downloads/caches the `.py` script,
spawns this host with the bundled embeddable Python (or a system
Python in development), sends one `init` line, then `call` lines for
home/homeVideo/category/detail/search/player/action/proxy — the same
shape as the JAR host. Spider loading/calling reuses the shared
`idj_runner` + `base.spider` from shared/tvbox/py (copied into `lib/`
at packaging time), so desktop runs the exact protocol Android does.
"""
import json
import os
import sys
import traceback

_HERE = os.path.dirname(os.path.abspath(__file__))


def _setup_paths():
    lib_candidates = []
    env_lib = os.environ.get("IDJ_PY_LIB", "").strip()
    if env_lib:
        lib_candidates.append(env_lib)
    lib_candidates.append(os.path.join(_HERE, "lib"))
    # Development layout: desktop/pyhost -> <repo>/shared/tvbox/py.
    lib_candidates.append(
        os.path.normpath(os.path.join(_HERE, "..", "..", "shared", "tvbox", "py"))
    )
    for cand in lib_candidates:
        if os.path.isfile(os.path.join(cand, "idj_runner.py")):
            if cand not in sys.path:
                sys.path.insert(0, cand)
            break
    # _idj_host (desktop ABI half) always ships in lib/, even when the
    # shared runner comes from the repo tree in development.
    lib_dir = os.path.join(_HERE, "lib")
    if lib_dir not in sys.path:
        sys.path.insert(0, lib_dir)
    site_packages = os.path.join(_HERE, "site-packages")
    if os.path.isdir(site_packages) and site_packages not in sys.path:
        # Bundled pinned wheels win over a system Python's packages.
        sys.path.insert(0, site_packages)
    shims = os.path.join(_HERE, "shims")
    if os.path.isdir(shims) and shims not in sys.path:
        # Fallbacks only: real packages (bundled or system) come first.
        sys.path.append(shims)


_setup_paths()

# Protocol lives on the real stdout; spider prints must not corrupt it.
_proto = sys.stdout
sys.stdout = sys.stderr
sys.argv = [os.path.join(_HERE, "host.py")]


def _send(obj):
    _proto.write(json.dumps(obj, ensure_ascii=False) + "\n")
    _proto.flush()


def _error_text(exc):
    text = str(exc) or type(exc).__name__
    return text[:500]


# Host method -> (idj_runner method, args builder). Argument shapes
# mirror Android PySpider: pg as string, extend/vipFlags as JSON values.
_METHODS = {
    "home": ("homeContent", lambda a: [bool(a.get("filter", True))]),
    "homeVideo": ("homeVideoContent", lambda a: []),
    "category": (
        "categoryContent",
        lambda a: [
            str(a.get("tid", "")),
            str(a.get("pg", "1")),
            bool(a.get("filter", True)),
            a.get("extend") or {},
        ],
    ),
    "detail": ("detailContent", lambda a: [list(a.get("ids") or [])]),
    "search": (
        "searchContent",
        lambda a: [str(a.get("key", "")), bool(a.get("quick", False)), str(a.get("pg", "1"))],
    ),
    "player": (
        "playerContent",
        lambda a: [str(a.get("flag", "")), str(a.get("id", "")), list(a.get("vipFlags") or [])],
    ),
    "action": ("action", lambda a: [str(a.get("action", ""))]),
    "live": ("liveContent", lambda a: [str(a.get("url", ""))]),
    "isVideoFormat": ("isVideoFormat", lambda a: [str(a.get("url", ""))]),
    "manualVideoCheck": ("manualVideoCheck", lambda a: []),
    "proxy": ("proxyLocal", lambda a: [dict(a.get("params") or {})]),
}


def main():
    import _idj_host
    import idj_runner

    key = None
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except ValueError:
            continue
        op = msg.get("op")
        if op == "shutdown":
            break
        if op == "init":
            try:
                sandbox = msg.get("sandbox") or ""
                if sandbox:
                    os.makedirs(sandbox, exist_ok=True)
                    os.chdir(sandbox)
                cache_dir = os.path.join(sandbox, "cache") if sandbox else ""
                _idj_host.configure(
                    proxy_port=msg.get("proxyPort") or 0,
                    site_key=msg.get("siteKey") or "",
                    cache_dir=cache_dir,
                )
                with open(msg["script"], "r", encoding="utf-8-sig") as fh:
                    source = fh.read()
                key = "site"
                idj_runner.load(
                    key,
                    source,
                    msg.get("ext") or "",
                    msg.get("siteKey") or "",
                    msg.get("scriptUrl") or "",
                )
                _send({"ok": True})
            except BaseException as exc:
                traceback.print_exc(file=sys.stderr)
                _send({"ok": False, "error": _error_text(exc)})
                return
            continue
        if op == "call":
            call_id = msg.get("id")
            method = msg.get("method") or ""
            args = msg.get("args") or {}
            try:
                if key is None:
                    raise RuntimeError("脚本还没有加载")
                spec = _METHODS.get(method)
                if spec is None:
                    raise RuntimeError("未知的方法 %s" % method)
                runner_method, build = spec
                result = idj_runner.call(
                    key, runner_method, json.dumps(build(args), ensure_ascii=False)
                )
                if method == "proxy":
                    # idj_runner returns the {code,type,b64,headers} JSON
                    # text ('' when the spider has no proxyLocal).
                    result = json.loads(result) if result else {
                        "code": 404,
                        "type": "text/plain; charset=utf-8",
                        "b64": "",
                        "headers": {},
                    }
                _send({"id": call_id, "ok": True, "result": result})
            except BaseException as exc:
                traceback.print_exc(file=sys.stderr)
                _send({"id": call_id, "ok": False, "error": _error_text(exc)})
            continue
    if key is not None:
        try:
            idj_runner.unload(key)
        except BaseException:
            pass


if __name__ == "__main__":
    main()
