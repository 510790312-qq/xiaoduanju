# -*- coding: utf-8 -*-
"""Desktop half of shared/tvbox/HOST_ABI.md for Python spiders.

`base/spider.py` (shared with Android/iOS) only needs `proxyUrl`,
`local.get/set/delete` and `log` from the host; everything else a
desktop spider does (HTTP via requests/urllib, HTML via lxml/bs4,
crypto via pycryptodome) runs natively in this process, unlike iOS
where those route through the ABI. State is set by host.py at init.
"""
import json
import os
import sys
import threading
import urllib.parse

_state = {"proxy_port": 0, "site_key": "", "cache_dir": ""}
_lock = threading.Lock()


def configure(proxy_port=0, site_key="", cache_dir=""):
    _state["proxy_port"] = int(proxy_port or 0)
    _state["site_key"] = site_key or ""
    _state["cache_dir"] = cache_dir or ""


def get_key():
    return _state["site_key"]


def set_key(key):
    _state["site_key"] = key or ""


def _cache_file(ns):
    base = _state["cache_dir"]
    if not base:
        return None
    safe = "".join(c if c.isalnum() or c in "-_" else "_" for c in str(ns or "py"))
    return os.path.join(base, safe + ".json")


def _cache_read(ns):
    path = _cache_file(ns)
    if not path:
        return {}
    try:
        with open(path, "r", encoding="utf-8") as fh:
            data = json.load(fh)
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def _cache_write(ns, data):
    path = _cache_file(ns)
    if not path:
        return
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as fh:
        json.dump(data, fh, ensure_ascii=False)
    os.replace(tmp, path)


def call(name, args_json):
    try:
        args = json.loads(args_json or "{}")
        if name == "proxyUrl":
            kind = args.get("kind") or "py"
            site_key = args.get("siteKey") or _state["site_key"]
            value = "http://127.0.0.1:%d/proxy?do=%s&siteKey=%s" % (
                _state["proxy_port"],
                kind,
                urllib.parse.quote(str(site_key), safe=""),
            )
        elif name == "local.get":
            with _lock:
                value = _cache_read(args.get("ns")).get(str(args.get("k")))
        elif name == "local.set":
            with _lock:
                data = _cache_read(args.get("ns"))
                data[str(args.get("k"))] = args.get("v")
                _cache_write(args.get("ns"), data)
            value = None
        elif name == "local.delete":
            with _lock:
                data = _cache_read(args.get("ns"))
                data.pop(str(args.get("k")), None)
                _cache_write(args.get("ns"), data)
            value = None
        elif name == "log":
            print("[py] %s" % args.get("m", ""), file=sys.stderr, flush=True)
            value = None
        else:
            return json.dumps(
                {"e": "桌面端 Python 宿主不支持接口 %s" % name}, ensure_ascii=False
            )
        return json.dumps({"v": value}, ensure_ascii=False)
    except Exception as exc:  # host errors travel as {"e": ...}, never raise
        return json.dumps({"e": "%s: %s" % (type(exc).__name__, exc)}, ensure_ascii=False)
