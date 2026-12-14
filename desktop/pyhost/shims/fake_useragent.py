# -*- coding: utf-8 -*-
"""Tiny `fake_useragent` fallback: spiders only read `.random`/`.chrome`."""

_UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
)


class UserAgent:
    def __init__(self, *args, **kwargs):
        pass

    @property
    def random(self):
        return _UA

    chrome = _UA
    firefox = _UA
    safari = _UA
    edge = _UA
    opera = _UA
