"""Header handling and the background task that performs the single upstream call."""
from __future__ import annotations

import asyncio
import json
import logging
import time
from typing import Mapping, Optional

import httpx

from .cache import CacheEntry, ResponseCache
from .coalesce import Coalescer, Flight
from .config import Settings
from .usage import SSEUsageParser, Stats, Usage, log_request, parse_json_response

log = logging.getLogger("proxy")

_HOP_BY_HOP = {
    "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
    "te", "trailers", "transfer-encoding", "upgrade",
}
_DROP_REQUEST = _HOP_BY_HOP | {"host", "content-length", "accept-encoding"}
_DROP_RESPONSE = _HOP_BY_HOP | {"content-length", "content-encoding"}  # httpx already decoded the body


def build_upstream_headers(client_headers: Mapping[str, str], s: Settings) -> dict[str, str]:
    out: dict[str, str] = {}
    for k, v in client_headers.items():
        lk = k.lower()
        if lk in _DROP_REQUEST:
            continue
        if s.api_key and lk in {"x-api-key", "authorization"}:
            continue  # the configured API_KEY replaces whatever the client sent
        out[lk] = v
    if s.api_key:
        if s.upstream_auth == "bearer":
            out["authorization"] = f"Bearer {s.api_key}"
        else:
            out["x-api-key"] = s.api_key
    out["accept-encoding"] = "identity"
    out.setdefault("anthropic-version", "2023-06-01")
    return out


def filter_response_headers(headers: httpx.Headers) -> dict[str, str]:
    keep = {}
    for k, v in headers.items():
        lk = k.lower()
        if lk in _DROP_RESPONSE:
            continue
        if lk in {"content-type", "retry-after", "request-id"} or lk.startswith(("anthropic-", "x-")):
            keep[lk] = v
    return keep


def error_body(message: str) -> bytes:
    return json.dumps({"type": "error", "error": {"type": "api_error", "message": message}}).encode()


async def run_flight(
    flight: Flight,
    *,
    client: httpx.AsyncClient,
    url: str,
    headers: dict[str, str],
    payload: bytes,
    key: str,
    cacheable: bool,
    cache: ResponseCache,
    coalescer: Coalescer,
    stats: Stats,
    meta: dict,
) -> None:
    """Perform the upstream call, fan chunks out to subscribers, then cache + log the result."""
    parser: Optional[SSEUsageParser] = None
    collected: list[bytes] = []
    error: Optional[str] = None
    cancelled = False
    try:
        async with client.stream("POST", url, headers=headers, content=payload) as resp:
            is_sse = "text/event-stream" in resp.headers.get("content-type", "")
            parser = SSEUsageParser() if is_sse else None
            flight.set_head(resp.status_code, filter_response_headers(resp.headers))
            async for chunk in resp.aiter_bytes():
                if not chunk:
                    continue
                if parser:
                    parser.feed(chunk)
                collected.append(chunk)
                flight.push(chunk)
    except asyncio.CancelledError:
        cancelled = True
        error = "cancelled"
        raise
    except Exception as exc:
        log.warning("[%s] upstream error: %s: %s", meta["rid"], type(exc).__name__, exc)
        if flight.status is None:
            # Nothing was sent yet: answer with a clean 502 in Anthropic's error format.
            flight.set_head(502, {"content-type": "application/json"})
            flight.push(error_body(f"proxy: upstream request failed ({type(exc).__name__})"))
            collected = []
        else:
            error = f"upstream stream broke: {type(exc).__name__}"
    finally:
        status = flight.status or 502
        usage = Usage()
        complete = False
        if not cancelled and error is None:
            if parser is not None:
                usage, complete = parser.usage, parser.complete and not parser.errored
            elif status == 200:
                usage, complete = parse_json_response(b"".join(collected))
        flight.usage = usage
        if complete and status == 200 and cacheable and cache.enabled:
            cache.put(key, CacheEntry(status, dict(flight.headers), tuple(collected), usage))
        coalescer.discard(key, flight)   # after cache.put: no window where neither holds the answer
        flight.finish(error)
        latency = (time.perf_counter() - meta["t0"]) * 1000
        if cancelled:
            log.info("[%s] %s cache=ABORT client disconnected, upstream cancelled (%.0f ms)",
                     meta["rid"], meta["path"], latency)
        else:
            stats.record("MISS", usage, 0, meta["saved_trim"])
            log_request(meta["rid"], meta["path"], meta["model"], "MISS", status, usage,
                        0, meta["saved_trim"], meta["dropped"], latency)
