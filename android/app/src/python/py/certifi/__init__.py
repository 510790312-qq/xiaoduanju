# -*- coding: utf-8 -*-
"""certifi-compatible shim for TVBox PY spiders on Android.

The pip certifi package was dropped in slimming round 2, but PY
spiders / requests call certifi.where() and open() the returned path
directly. Chaquopy's own assets/chaquopy/cacert.pem is NOT reliably a
real file at the SSL_CERT_FILE location on device (build 148:
FileNotFoundError from 独播库.py), so this package bundles a real
cacert.pem next to __init__.py and where() only ever returns a path
that exists -- materialising the bundle into a cache dir if the
package itself was imported from a zip (.imy) without extraction.
"""

import os as _os

__version__ = "2024.08.30"
__all__ = ["where", "contents"]


def _bundle_bytes():
    try:
        import pkgutil

        data = pkgutil.get_data(__package__, "cacert.pem")
        if data:
            return data
    except Exception:
        pass
    here = _os.path.dirname(_os.path.abspath(__file__))
    with open(_os.path.join(here, "cacert.pem"), "rb") as f:
        return f.read()


def where():
    """Path to the CA bundle; guaranteed to be an existing file."""
    here = _os.path.dirname(_os.path.abspath(__file__))
    cand = _os.path.join(here, "cacert.pem")
    if _os.path.isfile(cand):
        return cand
    env = _os.environ.get("SSL_CERT_FILE")
    if env and _os.path.isfile(env):
        return env
    # Package imported from zip without extraction: write the bundled
    # PEM to a stable cache location and return that real path.
    import hashlib
    import tempfile

    data = _bundle_bytes()
    digest = hashlib.sha256(data).hexdigest()[:16]
    cache_dir = _os.path.join(tempfile.gettempdir(), "idj-certifi")
    _os.makedirs(cache_dir, exist_ok=True)
    path = _os.path.join(cache_dir, "cacert-%s.pem" % digest)
    if not (_os.path.isfile(path) and _os.path.getsize(path) == len(data)):
        tmp = path + ".tmp"
        with open(tmp, "wb") as f:
            f.write(data)
        _os.replace(tmp, path)
    return path


def contents():
    with open(where(), "r", encoding="ascii") as f:
        return f.read()
