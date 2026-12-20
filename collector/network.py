import hashlib
import ipaddress
import json
import re
import socket
import time
from email.utils import parsedate_to_datetime
from functools import lru_cache
from urllib.parse import urljoin, urlsplit, urlunsplit, unquote_plus
from urllib.robotparser import RobotFileParser

import httpx

AGENT = "KultCatalog/0.1 (+https://github.com/LoserInProgramming/Kult)"
MAX = 4_000_000


def canonical(url, base=""):
    if re.search(r"[\x00-\x1f\\]", url):
        raise ValueError("unsafe URL")
    u = urlsplit(urljoin(base, url.strip()))
    host = (u.hostname or "").rstrip(".").lower()
    if (
        u.scheme not in ("http", "https")
        or u.username is not None
        or not host
        or u.port not in (None, 80, 443)
        or "%" in host
        or host.endswith((".local", ".internal", ".localhost"))
        or "." not in host
    ):
        raise ValueError("unsafe URL")
    try:
        addr = ipaddress.ip_address(socket.inet_ntoa(socket.inet_aton(host)))
    except OSError:
        if not re.fullmatch(r"[a-z0-9.-]+", host):
            raise ValueError("host")
    else:
        if not addr.is_global or addr.is_multicast:
            raise ValueError("nonpublic IP")
    query = "&".join(
        x
        for x in u.query.split("&")
        if not re.match(
            r"^(utm_|gclid$|fbclid$|yclid$)", unquote_plus(x.split("=")[0]), re.I
        )
    )
    return urlunsplit((u.scheme, u.netloc.lower(), u.path or "/", query, ""))


@lru_cache(maxsize=256)
def check_host(host):
    for item in socket.getaddrinfo(host, 443, type=socket.SOCK_STREAM):
        ip = ipaddress.ip_address(item[4][0])
        if not ip.is_global or ip.is_multicast:
            raise ValueError("nonpublic DNS")


class Fetcher:
    def __init__(self, cache):
        self.cache = cache
        cache.mkdir(exist_ok=True, parents=True)
        self.client = httpx.Client(
            headers={"User-Agent": AGENT}, timeout=15, follow_redirects=False
        )
        self.last = {}
        self.robots = {}

    def request(self, url, delay):
        host = urlsplit(url).hostname
        check_host(host)
        key = self.cache / hashlib.sha256(url.encode()).hexdigest()
        meta = key.with_suffix(".json")
        headers = json.loads(meta.read_text()) if key.exists() and meta.exists() else {}
        for attempt in range(3):
            time.sleep(max(0, self.last.get(host, 0) + delay - time.monotonic()))
            self.last[host] = time.monotonic()
            wait = 2**attempt
            try:
                with self.client.stream("GET", url, headers=headers) as res:
                    if res.status_code == 304:
                        return key.read_bytes()
                    if res.is_redirect:
                        raise ValueError("redirect: verify registry URL")
                    if res.status_code not in (429, 500, 502, 503, 504):
                        res.raise_for_status()
                        buf = bytearray()
                        for block in res.iter_bytes(65536):
                            buf.extend(block)
                            if len(buf) > MAX:
                                raise ValueError("response too large")
                        key.write_bytes(buf)
                        meta.write_text(
                            json.dumps(
                                {
                                    a: res.headers[b]
                                    for a, b in [
                                        ("If-None-Match", "etag"),
                                        ("If-Modified-Since", "last-modified"),
                                    ]
                                    if b in res.headers
                                }
                            )
                        )
                        return bytes(buf)
                    retry = res.headers.get("Retry-After")
                    if retry:
                        wait = max(
                            wait,
                            int(retry)
                            if retry.isdigit()
                            else parsedate_to_datetime(retry).timestamp() - time.time(),
                        )
                        if wait > 30:
                            raise TimeoutError("Retry-After")
            except httpx.TransportError:
                if attempt == 2:
                    raise
            if attempt < 2:
                time.sleep(wait)
        raise TimeoutError("retry limit")

    def get(self, url, src):
        url = canonical(url)
        origin = urlsplit(src["homepage"])
        if urlsplit(url).netloc != origin.netloc or not url.startswith("https://"):
            raise ValueError("origin")
        delay = src["rate_limit"]
        if origin.netloc not in self.robots:
            rules = RobotFileParser()
            data = self.request(urljoin(url, "/robots.txt"), delay).decode("utf-8-sig")
            if "user-agent:" not in data.lower():
                raise ValueError("robots unavailable")
            rules.parse(data.splitlines())
            self.robots[origin.netloc] = rules
        rules = self.robots[origin.netloc]
        if not rules.can_fetch(AGENT, url):
            raise PermissionError("robots")
        return self.request(url, max(delay, rules.crawl_delay(AGENT) or 0))
