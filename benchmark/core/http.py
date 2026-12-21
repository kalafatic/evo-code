"""Small HTTP/JSON helpers using the Python standard library."""
from __future__ import annotations

import json
import time
import urllib.error
import urllib.request
from typing import Any


def request_json(method: str, url: str, body: Any = None, timeout: float = 30.0,
                 headers: dict | None = None) -> tuple[int, Any, float]:
    data = None
    hdrs = {"Accept": "application/json"}
    if body is not None:
        data = json.dumps(body).encode("utf-8")
        hdrs["Content-Type"] = "application/json"
    if headers:
        hdrs.update(headers)
    req = urllib.request.Request(url, data=data, method=method, headers=hdrs)
    started = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            status = resp.status
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", errors="replace")
        status = e.code
    elapsed = time.perf_counter() - started
    try:
        parsed = json.loads(raw) if raw.strip() else None
    except ValueError:
        parsed = raw
    return status, parsed, elapsed


def get_json(url: str, timeout: float = 10.0) -> Any:
    status, data, _ = request_json("GET", url, timeout=timeout)
    if status >= 400:
        raise RuntimeError(f"GET {url} -> HTTP {status}: {str(data)[:300]}")
    return data


def post_json(url: str, body: Any, timeout: float = 60.0) -> Any:
    status, data, _ = request_json("POST", url, body=body, timeout=timeout)
    if status >= 400:
        raise RuntimeError(f"POST {url} -> HTTP {status}: {str(data)[:400]}")
    return data
