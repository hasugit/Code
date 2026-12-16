"""In-memory TTL + LRU response cache and cache-key construction."""
from __future__ import annotations

import hashlib
import json
import time
from collections import OrderedDict
from dataclasses import dataclass
from typing import Any, Optional
from urllib.parse import parse_qsl

from .usage import Usage

# Fields that never influence the model output and vary between otherwise identical calls.
_IGNORED_KEYS = {"cache_control", "metadata"}


@dataclass
class CacheEntry:
    status: int
    headers: dict[str, str]
    chunks: tuple[bytes, ...]
    usage: Usage
    expires: float = 0.0

    @property
    def size(self) -> int:
        return sum(len(c) for c in self.chunks) + 512


class ResponseCache:
    def __init__(self, ttl: int, max_entries: int, max_bytes: int) -> None:
        self.ttl = ttl
        self.max_entries = max_entries
        self.max_bytes = max_bytes
        self._data: "OrderedDict[str, CacheEntry]" = OrderedDict()
        self._bytes = 0

    @property
    def enabled(self) -> bool:
        return self.ttl > 0

    def get(self, key: str) -> Optional[CacheEntry]:
        entry = self._data.get(key)
        if entry is None:
            return None
        if entry.expires <= time.monotonic():
            self._delete(key)
            return None
        self._data.move_to_end(key)
        return entry

    def put(self, key: str, entry: CacheEntry) -> None:
        if not self.enabled or entry.size > self.max_bytes:
            return
        entry.expires = time.monotonic() + self.ttl
        self._delete(key)
        self._data[key] = entry
        self._bytes += entry.size
        while self._data and (len(self._data) > self.max_entries or self._bytes > self.max_bytes):
            oldest = next(iter(self._data))
            self._delete(oldest)

    def _delete(self, key: str) -> None:
        old = self._data.pop(key, None)
        if old is not None:
            self._bytes -= old.size

    def info(self) -> dict:
        return {"entries": len(self._data), "bytes": self._bytes, "ttl_seconds": self.ttl}


def _strip_ignored(value: Any) -> Any:
    if isinstance(value, dict):
        return {k: _strip_ignored(v) for k, v in value.items() if k not in _IGNORED_KEYS}
    if isinstance(value, list):
        return [_strip_ignored(v) for v in value]
    return value


def tenant_id(headers, server_key_configured: bool) -> str:
    """Partition the cache per credential so one client never reads another client's answers."""
    if server_key_configured:
        return "server"
    cred = headers.get("x-api-key") or headers.get("authorization") or ""
    return hashlib.sha256(cred.encode()).hexdigest()[:16]


def build_cache_key(body: dict, query: str, headers, tenant: str) -> str:
    """sha256 over the *normalised* request + model + temperature (+ stream flag, query, beta headers)."""
    payload = {
        "model": body.get("model"),
        "temperature": body.get("temperature"),
        "stream": bool(body.get("stream")),
        "query": sorted(parse_qsl(query)),
        "beta": headers.get("anthropic-beta", ""),
        "version": headers.get("anthropic-version", ""),
        "tenant": tenant,
        "body": _strip_ignored(body),
    }
    blob = json.dumps(payload, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
    return hashlib.sha256(blob.encode("utf-8")).hexdigest()
