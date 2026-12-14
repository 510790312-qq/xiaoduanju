# -*- coding: utf-8 -*-
"""Minimal `requests` fallback over urllib, for when the bundled
site-packages (real requests) is absent — e.g. running the host with a
bare system Python in development. The Windows package always ships
the real package ahead of this shim on sys.path; this only covers the
surface TVBox spiders commonly use (get/post/Session/Response)."""
import http.cookiejar
import json as _json
import ssl
import urllib.error
import urllib.parse
import urllib.request


class RequestException(IOError):
    pass


class ConnectionError(RequestException):
    pass


class Timeout(RequestException):
    pass


class HTTPError(RequestException):
    pass


class TooManyRedirects(RequestException):
    pass


class _CaseInsensitiveDict(dict):
    def __init__(self, data=None):
        super().__init__()
        for k, v in dict(data or {}).items():
            self[k] = v

    def __setitem__(self, key, value):
        super().__setitem__(str(key).lower(), value)

    def __getitem__(self, key):
        return super().__getitem__(str(key).lower())

    def get(self, key, default=None):
        return super().get(str(key).lower(), default)

    def __contains__(self, key):
        return super().__contains__(str(key).lower())


class Response:
    def __init__(self, status_code=0, headers=None, content=b"", url=""):
        self.status_code = status_code
        self.headers = _CaseInsensitiveDict(headers)
        self.content = content or b""
        self.url = url
        self.encoding = None
        self.cookies = {}

    @property
    def text(self):
        enc = self.encoding
        if not enc:
            ctype = self.headers.get("content-type", "")
            for part in ctype.split(";"):
                part = part.strip()
                if part.lower().startswith("charset="):
                    enc = part.split("=", 1)[1].strip("\"'")
                    break
        return self.content.decode(enc or "utf-8", "replace")

    @property
    def ok(self):
        return self.status_code < 400

    def json(self, **_kw):
        return _json.loads(self.text)

    def raise_for_status(self):
        if self.status_code >= 400:
            raise HTTPError("HTTP %d" % self.status_code)

    def iter_content(self, chunk_size=8192):
        for i in range(0, len(self.content), chunk_size):
            yield self.content[i : i + chunk_size]

    def close(self):
        pass


class Session:
    def __init__(self):
        self.headers = {"User-Agent": "Mozilla/5.0"}
        self.cookies = {}
        self._jar = http.cookiejar.CookieJar()

    def request(self, method, url, params=None, data=None, json=None,
                headers=None, cookies=None, timeout=30, verify=True,
                allow_redirects=True, stream=False, **_kw):
        if params:
            qs = urllib.parse.urlencode(params, doseq=True)
            url = url + ("&" if "?" in url else "?") + qs
        body = None
        hdrs = dict(self.headers)
        if headers:
            hdrs.update(headers)
        if json is not None:
            body = _json.dumps(json, ensure_ascii=False).encode("utf-8")
            hdrs.setdefault("Content-Type", "application/json")
        elif isinstance(data, dict):
            body = urllib.parse.urlencode(data, doseq=True).encode("utf-8")
            hdrs.setdefault("Content-Type", "application/x-www-form-urlencoded")
        elif isinstance(data, str):
            body = data.encode("utf-8")
        elif isinstance(data, (bytes, bytearray)):
            body = bytes(data)
        cookie = dict(self.cookies)
        if cookies:
            cookie.update(cookies)
        if cookie:
            hdrs.setdefault(
                "Cookie", "; ".join("%s=%s" % kv for kv in cookie.items())
            )
        req = urllib.request.Request(
            url, data=body, headers=hdrs, method=str(method).upper()
        )
        handlers = [urllib.request.HTTPCookieProcessor(self._jar)]
        if not allow_redirects:
            class _NoRedirect(urllib.request.HTTPRedirectHandler):
                def redirect_request(self, *a, **k):
                    return None
            handlers.append(_NoRedirect())
        if verify is False:
            ctx = ssl.create_default_context()
            ctx.check_hostname = False
            ctx.verify_mode = ssl.CERT_NONE
            handlers.append(urllib.request.HTTPSHandler(context=ctx))
        opener = urllib.request.build_opener(*handlers)
        if isinstance(timeout, (tuple, list)):
            timeout = timeout[-1]
        try:
            with opener.open(req, timeout=timeout or 30) as resp:
                content = resp.read()
                return Response(resp.status, dict(resp.headers), content, resp.geturl())
        except urllib.error.HTTPError as exc:
            return Response(exc.code, dict(exc.headers or {}), exc.read(), exc.geturl())
        except (urllib.error.URLError, OSError) as exc:
            raise ConnectionError(str(exc)) from exc

    def get(self, url, **kw):
        return self.request("GET", url, **kw)

    def post(self, url, **kw):
        return self.request("POST", url, **kw)

    def head(self, url, **kw):
        return self.request("HEAD", url, **kw)

    def put(self, url, **kw):
        return self.request("PUT", url, **kw)

    def delete(self, url, **kw):
        return self.request("DELETE", url, **kw)

    def close(self):
        pass


def request(method, url, **kw):
    return Session().request(method, url, **kw)


def get(url, **kw):
    return request("GET", url, **kw)


def post(url, **kw):
    return request("POST", url, **kw)


def head(url, **kw):
    return request("HEAD", url, **kw)
