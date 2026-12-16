"""End-to-end tests against a fake upstream (no network, no real API key needed)."""
import asyncio
import json
from dataclasses import replace

import httpx
import pytest
from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse, StreamingResponse

from app.compress import dedup_system, squeeze, trim_history
from app.config import Settings
from app.main import create_app
from app.tokens import TokenCounter


def make_upstream(calls: list, delay: float = 0.0) -> FastAPI:
    up = FastAPI()

    @up.post("/v1/messages")
    async def messages(request: Request):
        body = await request.json()
        calls.append({"body": body, "headers": dict(request.headers)})
        if delay:
            await asyncio.sleep(delay)
        if body.get("stream"):
            async def sse():
                yield b'event: message_start\ndata: {"type":"message_start","message":{"id":"m1","usage":{"input_tokens":100,"output_tokens":1}}}\n\n'
                yield b'event: content_block_delta\ndata: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"hi"}}\n\n'
                yield b'event: message_delta\ndata: {"type":"message_delta","delta":{},"usage":{"output_tokens":20}}\n\n'
                yield b'event: message_stop\ndata: {"type":"message_stop"}\n\n'
            return StreamingResponse(sse(), media_type="text/event-stream")
        return JSONResponse({"id": "m1", "type": "message", "content": [{"type": "text", "text": "hi"}],
                             "usage": {"input_tokens": 100, "output_tokens": 20}})

    @up.get("/v1/models")
    async def models():
        return {"data": [{"id": "claude-x"}]}

    return up


def settings(**over) -> Settings:
    base = Settings(
        api_key="sk-server", base_url="http://upstream", upstream_auth="x-api-key", upstream_timeout=30,
        proxy_auth_token="", cache_ttl=60, cache_max_entries=100, cache_max_bytes=10_000_000,
        cache_only_deterministic=False, max_history_tokens=0, trim_target_ratio=0.7, keep_first_message=True,
        compress_whitespace=True, collapse_inner_spaces=False, dedup_system=True,
        tiktoken_encoding="cl100k_base", token_multiplier=1.0, log_level="WARNING",
    )
    return replace(base, **over)


@pytest.fixture
def calls():
    return []


def client_for(calls, delay=0.0, **over):
    app = create_app(settings(**over), transport=httpx.ASGITransport(app=make_upstream(calls, delay)))
    return app, httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://proxy")


REQ = {"model": "claude-x", "max_tokens": 50, "temperature": 0,
       "messages": [{"role": "user", "content": "hello"}]}


async def test_cache_hit_and_whitespace_normalisation(calls):
    app, c = client_for(calls)
    r1 = await c.post("/v1/messages", json=REQ)
    assert r1.status_code == 200 and r1.headers["x-proxy-cache"] == "MISS"
    # Same prompt with extra whitespace and different metadata -> HIT, upstream not called again.
    noisy = {**REQ, "messages": [{"role": "user", "content": "hello   \n\n\n\n"}], "metadata": {"user_id": "zzz"}}
    r2 = await c.post("/v1/messages", json=noisy)
    assert r2.headers["x-proxy-cache"] == "HIT" and r2.json() == r1.json()
    assert len(calls) == 1
    # Different temperature -> different key.
    r3 = await c.post("/v1/messages", json={**REQ, "temperature": 0.5})
    assert r3.headers["x-proxy-cache"] == "MISS" and len(calls) == 2
    snap = app.state.stats.snapshot()
    assert snap["hits"] == 1 and snap["saved_by_cache"] == 120


async def test_cache_ttl_zero_disables(calls):
    _, c = client_for(calls, cache_ttl=0)
    await c.post("/v1/messages", json=REQ)
    await c.post("/v1/messages", json=REQ)
    assert len(calls) == 2


async def test_server_key_replaces_client_key(calls):
    _, c = client_for(calls)
    await c.post("/v1/messages", json=REQ, headers={"x-api-key": "client-key", "authorization": "Bearer x"})
    assert calls[0]["headers"]["x-api-key"] == "sk-server"
    assert "authorization" not in calls[0]["headers"]


async def test_inflight_coalescing(calls):
    app, c = client_for(calls, delay=0.3)
    rs = await asyncio.gather(*[c.post("/v1/messages", json=REQ) for _ in range(4)])
    assert len(calls) == 1
    assert sorted(r.headers["x-proxy-cache"] for r in rs) == ["COALESCED"] * 3 + ["MISS"]
    assert all(r.json()["usage"]["output_tokens"] == 20 for r in rs)
    assert app.state.coalescer.inflight_count == 0


async def test_streaming_proxy_cache_and_usage(calls):
    app, c = client_for(calls)
    body = {**REQ, "stream": True}
    r1 = await c.post("/v1/messages", json=body)
    assert r1.headers["content-type"].startswith("text/event-stream")
    assert b"message_stop" in r1.content
    r2 = await c.post("/v1/messages", json=body)
    assert r2.headers["x-proxy-cache"] == "HIT" and r2.content == r1.content
    assert len(calls) == 1
    snap = app.state.stats.snapshot()
    assert snap["upstream_input_tokens"] == 100 and snap["upstream_output_tokens"] == 20


async def test_bypass_header(calls):
    _, c = client_for(calls)
    await c.post("/v1/messages", json=REQ)
    await c.post("/v1/messages", json=REQ, headers={"x-proxy-no-cache": "1"})
    assert len(calls) == 2


async def test_only_deterministic(calls):
    _, c = client_for(calls, cache_only_deterministic=True)
    hot = {**REQ, "temperature": 1}
    await c.post("/v1/messages", json=hot)
    await c.post("/v1/messages", json=hot)
    assert len(calls) == 2


async def test_passthrough_and_auth(calls):
    _, c = client_for(calls)
    assert (await c.get("/v1/models")).json()["data"][0]["id"] == "claude-x"
    _, c2 = client_for(calls, proxy_auth_token="secret")
    assert (await c2.post("/v1/messages", json=REQ)).status_code == 401
    ok = await c2.post("/v1/messages", json=REQ, headers={"x-api-key": "secret"})
    assert ok.status_code == 200


async def test_upstream_failure_gives_502():
    def boom(request):
        raise httpx.ConnectError("down")
    app = create_app(settings(), transport=httpx.MockTransport(boom))
    c = httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://proxy")
    r = await c.post("/v1/messages", json=REQ)
    assert r.status_code == 502 and r.json()["type"] == "error"


async def test_history_trimmed_before_forwarding(calls):
    msgs = []
    for i in range(30):
        msgs.append({"role": "user", "content": f"question {i} " + "word " * 200})
        msgs.append({"role": "assistant", "content": f"answer {i} " + "word " * 200})
    msgs.append({"role": "user", "content": "final"})
    app, c = client_for(calls, max_history_tokens=3000)
    await c.post("/v1/messages", json={**REQ, "messages": msgs})
    sent = calls[0]["body"]["messages"]
    assert len(sent) < len(msgs) and sent[0]["content"].startswith("question 0") and sent[-1]["content"] == "final"
    assert app.state.stats.saved_by_trim > 0


# ---------------------------------------------------------------- unit tests
def test_squeeze_keeps_indentation():
    assert squeeze("def f():  \n\n\n\n    return 1   \n") == "def f():\n\n    return 1"


def test_dedup_system():
    blocks = [{"type": "text", "text": "Be concise."}, {"type": "text", "text": "Be   concise."}]
    assert len(dedup_system(blocks)) == 1
    para = "Always answer in the user's language and keep answers short."
    assert dedup_system(f"{para}\n\nOther.\n\n{para}") == f"{para}\n\nOther."


def test_trim_never_orphans_tool_result():
    counter = TokenCounter(multiplier=1.0)
    big = "x " * 400
    msgs = [
        {"role": "user", "content": "task " + big},
        {"role": "assistant", "content": [{"type": "tool_use", "id": "t1", "name": "ls", "input": {}}]},
        {"role": "user", "content": [{"type": "tool_result", "tool_use_id": "t1", "content": big}]},
        {"role": "assistant", "content": [{"type": "tool_use", "id": "t2", "name": "ls", "input": {}}]},
        {"role": "user", "content": [{"type": "tool_result", "tool_use_id": "t2", "content": big}]},
    ]
    for keep_first in (True, False):
        kept, dropped = trim_history(msgs, 700, counter, 0.7, keep_first)
        first_tail = kept[1:] if keep_first else kept
        assert kept[-1] is msgs[-1]
        first = first_tail[0]
        has_tr = isinstance(first["content"], list) and any(b["type"] == "tool_result" for b in first["content"])
        assert not has_tr
