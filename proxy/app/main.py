"""FastAPI app: caching / coalescing / compressing proxy for POST /v1/messages (+ transparent passthrough)."""
from __future__ import annotations

import hmac
import json
import logging
import time
import uuid
from contextlib import asynccontextmanager
from typing import Optional

import httpx
from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse, Response, StreamingResponse
from starlette.background import BackgroundTask

from .cache import ResponseCache, build_cache_key, tenant_id
from .coalesce import Coalescer
from .compress import optimize_request
from .config import Settings
from .tokens import TokenCounter
from .upstream import build_upstream_headers, error_body, filter_response_headers, run_flight
from .usage import Stats, log_request

log = logging.getLogger("proxy")


def create_app(settings: Optional[Settings] = None, transport: Optional[httpx.AsyncBaseTransport] = None) -> FastAPI:
    """App factory. `transport` lets tests plug in a fake upstream."""
    s = settings or Settings.from_env()
    logging.basicConfig(level=getattr(logging, s.log_level, logging.INFO),
                        format="%(asctime)s %(levelname)s %(message)s")
    logging.getLogger("httpx").setLevel(logging.WARNING)  # keep one log line per proxied request

    client = httpx.AsyncClient(
        transport=transport,
        timeout=httpx.Timeout(s.upstream_timeout, connect=15.0),
        limits=httpx.Limits(max_connections=200, max_keepalive_connections=50),
    )

    @asynccontextmanager
    async def lifespan(_: FastAPI):
        yield
        await client.aclose()

    app = FastAPI(title="Claude token-saving proxy", lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)
    st = app.state
    st.settings = s
    st.client = client
    st.cache = ResponseCache(s.cache_ttl, s.cache_max_entries, s.cache_max_bytes)
    st.coalescer = Coalescer()
    st.stats = Stats()
    st.counter = TokenCounter(s.tiktoken_encoding, s.token_multiplier)
    log.info("proxy ready: upstream=%s cache_ttl=%ss max_history_tokens=%s tokenizer=%s server_key=%s",
             s.base_url, s.cache_ttl, s.max_history_tokens, st.counter.backend, bool(s.api_key))

    # ------------------------------------------------------------------ helpers
    def unauthorized(request: Request) -> Optional[Response]:
        if not s.proxy_auth_token:
            return None
        auth = request.headers.get("authorization", "")
        presented = request.headers.get("x-api-key") or (auth[7:] if auth.lower().startswith("bearer ") else "")
        if hmac.compare_digest(presented.encode(), s.proxy_auth_token.encode()):
            return None
        return Response(error_body("proxy: invalid or missing PROXY_AUTH_TOKEN"), 401, media_type="application/json")

    def upstream_url(request: Request) -> str:
        q = request.url.query
        return f"{s.base_url}{request.url.path}" + (f"?{q}" if q else "")

    async def passthrough(request: Request, raw: Optional[bytes] = None) -> Response:
        """Forward any other endpoint unchanged (streamed, never cached)."""
        raw = await request.body() if raw is None else raw
        req = client.build_request(request.method, upstream_url(request),
                                   headers=build_upstream_headers(request.headers, s), content=raw)
        try:
            resp = await client.send(req, stream=True)
        except httpx.HTTPError as exc:
            return Response(error_body(f"proxy: upstream request failed ({type(exc).__name__})"), 502,
                            media_type="application/json")
        return StreamingResponse(resp.aiter_bytes(), status_code=resp.status_code,
                                 headers=filter_response_headers(resp.headers),
                                 background=BackgroundTask(resp.aclose))

    # ------------------------------------------------------------------ routes
    @app.get("/healthz")
    async def healthz():
        return {"status": "ok"}

    @app.get("/stats")
    async def stats_endpoint(request: Request):
        if (denied := unauthorized(request)) is not None:
            return denied
        return JSONResponse({**st.stats.snapshot(), "cache": st.cache.info(),
                             "inflight": st.coalescer.inflight_count, "tokenizer": st.counter.backend})

    @app.post("/v1/messages")
    async def messages(request: Request):
        if (denied := unauthorized(request)) is not None:
            return denied
        t0 = time.perf_counter()
        rid = uuid.uuid4().hex[:8]
        raw = await request.body()
        try:
            body = json.loads(raw)
            if not isinstance(body, dict):
                raise ValueError
        except ValueError:
            return await passthrough(request, raw)  # let upstream produce its own validation error

        # 1) compress / trim, 2) build key, 3) cache lookup, 4) coalesce or call upstream
        processed, report = optimize_request(body, s, st.counter)
        payload = json.dumps(processed, ensure_ascii=False, separators=(",", ":")).encode()
        headers = build_upstream_headers(request.headers, s)
        model = str(processed.get("model", "?"))

        bypass = (request.headers.get("x-proxy-no-cache") == "1"
                  or "no-cache" in request.headers.get("cache-control", "").lower())
        eligible = not bypass and (not s.cache_only_deterministic or processed.get("temperature") == 0)
        key = build_cache_key(processed, request.url.query, request.headers,
                              tenant_id(request.headers, bool(s.api_key)))
        path = request.url.path

        if eligible and st.cache.enabled:
            entry = st.cache.get(key)
            if entry is not None:
                saved = entry.usage.total
                st.stats.record("HIT", entry.usage, saved, report.saved)
                log_request(rid, path, model, "HIT", entry.status, entry.usage, saved, report.saved,
                            report.dropped_messages, (time.perf_counter() - t0) * 1000)

                async def replay():
                    for chunk in entry.chunks:
                        yield chunk

                return StreamingResponse(replay(), status_code=entry.status,
                                         headers={**entry.headers, "x-proxy-cache": "HIT"})

        meta = {"rid": rid, "t0": t0, "path": path, "model": model,
                "saved_trim": report.saved, "dropped": report.dropped_messages}

        def factory(flight):
            return run_flight(flight, client=client, url=upstream_url(request), headers=headers,
                              payload=payload, key=key, cacheable=eligible, cache=st.cache,
                              coalescer=st.coalescer, stats=st.stats, meta=meta)

        flight, coalesced = st.coalescer.acquire(key, factory, share=eligible)
        try:
            await flight.head_ready.wait()
        except BaseException:
            st.coalescer.release(flight)  # client left before the response head arrived
            raise

        async def body_iter():
            try:
                async for chunk in flight.stream():
                    yield chunk
            finally:
                st.coalescer.release(flight)
                if coalesced and flight.done and not flight.error:
                    saved = flight.usage.total
                    st.stats.record("COALESCED", flight.usage, saved, report.saved)
                    log_request(rid, path, model, "COALESCED", flight.status or 0, flight.usage, saved,
                                report.saved, report.dropped_messages, (time.perf_counter() - t0) * 1000)

        return StreamingResponse(body_iter(), status_code=flight.status or 502,
                                 headers={**flight.headers, "x-proxy-cache": "COALESCED" if coalesced else "MISS"})

    # Everything else (count_tokens, models, batches, ...) is forwarded untouched. Registered last.
    @app.api_route("/{full_path:path}", methods=["GET", "POST", "PUT", "PATCH", "DELETE"])
    async def catch_all(request: Request, full_path: str):
        if (denied := unauthorized(request)) is not None:
            return denied
        return await passthrough(request)

    return app


app = create_app()
