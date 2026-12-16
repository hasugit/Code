"""Usage extraction (JSON + SSE), running statistics and request logging."""
from __future__ import annotations

import json
import logging
import re
from dataclasses import dataclass, asdict
from typing import Optional

log = logging.getLogger("proxy")


@dataclass
class Usage:
    input_tokens: int = 0
    output_tokens: int = 0
    cache_read: int = 0
    cache_write: int = 0

    @property
    def total_input(self) -> int:
        # Anthropic's `input_tokens` excludes cached reads/writes; billable prompt = all three.
        return self.input_tokens + self.cache_read + self.cache_write

    @property
    def total(self) -> int:
        return self.total_input + self.output_tokens

    def merge(self, raw: Optional[dict]) -> None:
        """Overlay a `usage` object from the API (later events carry cumulative values)."""
        if not isinstance(raw, dict):
            return
        for src, dst in (
            ("input_tokens", "input_tokens"),
            ("output_tokens", "output_tokens"),
            ("cache_read_input_tokens", "cache_read"),
            ("cache_creation_input_tokens", "cache_write"),
        ):
            v = raw.get(src)
            if isinstance(v, int):
                setattr(self, dst, v)


class SSEUsageParser:
    """Incrementally parses an SSE byte stream, collecting usage and completion state."""

    _SEP = re.compile(rb"\r?\n\r?\n")

    def __init__(self) -> None:
        self._buf = b""
        self.usage = Usage()
        self.complete = False   # saw message_stop
        self.errored = False    # saw an `error` event

    def feed(self, chunk: bytes) -> None:
        self._buf += chunk
        while True:
            m = self._SEP.search(self._buf)
            if not m:
                break
            block, self._buf = self._buf[: m.start()], self._buf[m.end():]
            self._handle(block)

    def _handle(self, block: bytes) -> None:
        data = b"".join(
            line[5:].lstrip() for line in block.splitlines() if line.startswith(b"data:")
        )
        if not data:
            return
        try:
            ev = json.loads(data)
        except ValueError:
            return
        etype = ev.get("type")
        if etype == "message_start":
            self.usage.merge((ev.get("message") or {}).get("usage"))
        elif etype == "message_delta":
            self.usage.merge(ev.get("usage"))
        elif etype == "message_stop":
            self.complete = True
        elif etype == "error":
            self.errored = True


def parse_json_response(body: bytes) -> tuple[Usage, bool]:
    """Return (usage, is_valid_message) for a non-streaming response body."""
    usage = Usage()
    try:
        obj = json.loads(body)
    except ValueError:
        return usage, False
    if not isinstance(obj, dict) or obj.get("type") != "message":
        return usage, False
    usage.merge(obj.get("usage"))
    return usage, True


class Stats:
    """Process-wide counters exposed on /stats."""

    def __init__(self) -> None:
        self.requests = 0
        self.hits = 0
        self.misses = 0
        self.coalesced = 0
        self.upstream_input_tokens = 0     # tokens actually billed upstream (MISS only)
        self.upstream_output_tokens = 0
        self.saved_by_cache = 0            # input+output tokens not re-billed thanks to HIT / COALESCED
        self.saved_by_trim = 0             # estimated prompt tokens removed by trimming / compression

    def record(self, kind: str, usage: Usage, saved_cache: int, saved_trim: int) -> None:
        self.requests += 1
        if kind == "HIT":
            self.hits += 1
        elif kind == "COALESCED":
            self.coalesced += 1
        else:
            self.misses += 1
            self.upstream_input_tokens += usage.total_input
            self.upstream_output_tokens += usage.output_tokens
        self.saved_by_cache += saved_cache
        self.saved_by_trim += saved_trim

    def snapshot(self) -> dict:
        d = dict(self.__dict__)
        d["total_saved_tokens"] = self.saved_by_cache + self.saved_by_trim
        served = self.hits + self.coalesced + self.misses
        d["cache_hit_ratio"] = round((self.hits + self.coalesced) / served, 4) if served else 0.0
        return d


def log_request(
    rid: str, path: str, model: str, kind: str, status: int, usage: Usage,
    saved_cache: int, saved_trim: int, dropped: int, latency_ms: float,
) -> None:
    """One greppable key=value line per request. Never logs prompts or credentials."""
    log.info(
        "[%s] %s model=%s cache=%s status=%d in=%d out=%d cache_read=%d cache_write=%d "
        "saved_cache=%d saved_trim~%d dropped_msgs=%d saved_total~%d latency_ms=%.0f",
        rid, path, model, kind, status, usage.input_tokens, usage.output_tokens,
        usage.cache_read, usage.cache_write, saved_cache, saved_trim, dropped,
        saved_cache + saved_trim, latency_ms,
    )
