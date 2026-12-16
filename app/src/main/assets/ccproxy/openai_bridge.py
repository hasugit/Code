#!/usr/bin/env python3
"""
OpenAI -> Anthropic bridge for Claude Code.

Claude Code only speaks the Anthropic Messages API (POST /v1/messages). Many gateways only speak the OpenAI
Chat Completions API. This small server (Python standard library only) sits on 127.0.0.1, accepts Anthropic requests
and forwards them as OpenAI chat/completions requests, then converts the answer (including streaming and tool calls)
back to the Anthropic format.

Environment:
  OPENAI_BASE   upstream base URL, e.g. https://host/functions/v1/gonka   (required)
  OPENAI_PATH   path appended to the base (default /chat/completions; /v1/chat/completions is tried on a 404)
  OPENAI_MODEL  if set, replaces the model name Claude Code asks for
  OPENAI_KEY    if set, replaces the key Claude Code sends
  BRIDGE_DEBUG  1 = log request and response bodies
"""
from __future__ import annotations

import argparse
import json
import os
import sys
import threading
import time
import urllib.error
import urllib.request
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

BASE = os.environ.get("OPENAI_BASE", "").strip().rstrip("/")
PATH = os.environ.get("OPENAI_PATH", "/chat/completions").strip() or "/chat/completions"
FORCE_MODEL = os.environ.get("OPENAI_MODEL", "").strip()
FORCE_KEY = os.environ.get("OPENAI_KEY", "").strip()
DEBUG = os.environ.get("BRIDGE_DEBUG", "") == "1"
GOOGLE = "generativelanguage.googleapis.com" in BASE      # Gemini's OpenAI-compatible endpoint is picky about schemas
TIMEOUT = 600

_state = {"path": PATH}          # the path that worked last, so a 404 fallback is only paid once
_lock = threading.Lock()


def log(*a):
    print(time.strftime("%H:%M:%S"), *a, flush=True)


# ----------------------------------------------------------------------------- request: Anthropic -> OpenAI
def _text_of(content) -> str:
    if isinstance(content, str):
        return content
    out = []
    for b in content or []:
        if isinstance(b, dict) and b.get("type") == "text":
            out.append(b.get("text", ""))
    return "\n".join(out)


def _tool_result_text(content) -> str:
    if isinstance(content, str):
        return content
    parts = []
    for b in content or []:
        if isinstance(b, dict):
            if b.get("type") == "text":
                parts.append(b.get("text", ""))
            elif b.get("type") == "image":
                parts.append("[image]")
    return "\n".join(parts)


def _image_part(b: dict):
    src = b.get("source") or {}
    if src.get("type") == "base64":
        return {"type": "image_url", "image_url": {"url": f"data:{src.get('media_type', 'image/png')};base64,{src.get('data', '')}"}}
    if src.get("type") == "url":
        return {"type": "image_url", "image_url": {"url": src.get("url", "")}}
    return None


_GEMINI_DROP = {"$schema", "$id", "$ref", "$defs", "definitions", "additionalProperties", "exclusiveMinimum", "exclusiveMaximum",
                "propertyNames", "patternProperties", "const", "examples", "default", "if", "then", "else", "not", "contentEncoding",
                "contentMediaType", "unevaluatedProperties", "minProperties", "maxProperties", "title"}


def gemini_schema(s):
    """Gemini only understands a subset of JSON Schema; drop the rest and collapse unions so tool calls are accepted."""
    if isinstance(s, list):
        return [gemini_schema(x) for x in s]
    if not isinstance(s, dict):
        return s
    out = {}
    for k, v in s.items():
        if k in _GEMINI_DROP:
            continue
        if k == "properties" and isinstance(v, dict):
            out[k] = {pk: gemini_schema(pv) for pk, pv in v.items()}     # property NAMES may equal dropped keywords
        else:
            out[k] = gemini_schema(v)
    for u in ("anyOf", "oneOf"):
        if u in out and isinstance(out[u], list):
            alts = [x for x in out.pop(u) if isinstance(x, dict) and x.get("type") != "null"]
            if alts:
                for k, v in alts[0].items():
                    out.setdefault(k, v)
    if isinstance(out.get("type"), list):
        t = [x for x in out["type"] if x != "null"]
        out["type"] = t[0] if t else "string"
    if out.get("type") == "object" and "properties" not in out:
        out["properties"] = {}
    if isinstance(out.get("required"), list) and isinstance(out.get("properties"), dict):
        out["required"] = [r for r in out["required"] if r in out["properties"]]
    return out


def convert_request(a: dict) -> dict:
    msgs = []
    system = a.get("system")
    if system:
        s = _text_of(system)
        if s.strip():
            msgs.append({"role": "system", "content": s})

    for m in a.get("messages", []):
        role = m.get("role")
        content = m.get("content")
        if isinstance(content, str):
            msgs.append({"role": role, "content": content})
            continue
        blocks = content or []
        if role == "assistant":
            text = "\n".join(b.get("text", "") for b in blocks if b.get("type") == "text").strip()
            calls = []
            for b in blocks:
                if b.get("type") == "tool_use":
                    calls.append({"id": b.get("id", "call_" + uuid.uuid4().hex[:12]), "type": "function",
                                  "function": {"name": b.get("name", ""), "arguments": json.dumps(b.get("input", {}), ensure_ascii=False)}})
            msg = {"role": "assistant", "content": text or None}
            if calls:
                msg["tool_calls"] = calls
            if text or calls:
                msgs.append(msg)
        else:  # user
            parts, tool_msgs = [], []
            for b in blocks:
                t = b.get("type")
                if t == "tool_result":
                    txt = _tool_result_text(b.get("content"))
                    if b.get("is_error"):
                        txt = "Error: " + txt
                    tool_msgs.append({"role": "tool", "tool_call_id": b.get("tool_use_id", ""), "content": txt})
                elif t == "text":
                    if b.get("text", "").strip():
                        parts.append({"type": "text", "text": b["text"]})
                elif t == "image":
                    p = _image_part(b)
                    if p:
                        parts.append(p)
            msgs.extend(tool_msgs)          # tool results must directly follow the assistant's tool calls
            if parts:
                if all(p["type"] == "text" for p in parts):
                    msgs.append({"role": "user", "content": "\n".join(p["text"] for p in parts)})
                else:
                    msgs.append({"role": "user", "content": parts})

    mdl = FORCE_MODEL or a.get("model", "")
    if GOOGLE and mdl.startswith("models/"):
        mdl = mdl[7:]
    out = {"model": mdl, "messages": msgs}
    if a.get("max_tokens"):
        out["max_tokens"] = a["max_tokens"]
    for k in ("temperature", "top_p"):
        if a.get(k) is not None:
            out[k] = a[k]
    if a.get("stop_sequences"):
        out["stop"] = a["stop_sequences"]
    if a.get("tools"):
        out["tools"] = [{"type": "function", "function": {
            "name": t.get("name", ""), "description": t.get("description", ""),
            "parameters": (gemini_schema(t.get("input_schema")) if GOOGLE else t.get("input_schema")) or {"type": "object", "properties": {}}}} for t in a["tools"]]
        tc = a.get("tool_choice") or {}
        kind = tc.get("type")
        if kind == "any":
            out["tool_choice"] = "required"
        elif kind == "none":
            out["tool_choice"] = "none"
        elif kind == "tool":
            out["tool_choice"] = {"type": "function", "function": {"name": tc.get("name", "")}}
        else:
            out["tool_choice"] = "auto"
    if a.get("stream"):
        out["stream"] = True
    return out


# ----------------------------------------------------------------------------- response: OpenAI -> Anthropic
STOP = {"stop": "end_turn", "length": "max_tokens", "tool_calls": "tool_use", "function_call": "tool_use",
        "content_filter": "end_turn"}


def _args(s):
    if isinstance(s, dict):
        return s
    try:
        v = json.loads(s or "{}")
        return v if isinstance(v, dict) else {"value": v}
    except Exception:
        return {}


def convert_response(o: dict, model: str) -> dict:
    ch = (o.get("choices") or [{}])[0]
    msg = ch.get("message") or {}
    content = []
    text = msg.get("content")
    if isinstance(text, list):
        text = "".join(p.get("text", "") for p in text if isinstance(p, dict))
    if text:
        content.append({"type": "text", "text": text})
    for tc in msg.get("tool_calls") or []:
        fn = tc.get("function") or {}
        content.append({"type": "tool_use", "id": tc.get("id") or "toolu_" + uuid.uuid4().hex[:20],
                        "name": fn.get("name", ""), "input": _args(fn.get("arguments"))})
    if not content:
        content.append({"type": "text", "text": ""})
    u = o.get("usage") or {}
    return {"id": "msg_" + uuid.uuid4().hex[:24], "type": "message", "role": "assistant", "model": model,
            "content": content, "stop_reason": STOP.get(ch.get("finish_reason"), "end_turn"), "stop_sequence": None,
            "usage": {"input_tokens": u.get("prompt_tokens", 0), "output_tokens": u.get("completion_tokens", 0)}}


def err_type(code: int) -> str:
    return {400: "invalid_request_error", 401: "authentication_error", 403: "permission_error", 404: "not_found_error",
            413: "request_too_large", 429: "rate_limit_error", 529: "overloaded_error"}.get(code, "api_error")


def err_body(code: int, msg: str) -> bytes:
    return json.dumps({"type": "error", "error": {"type": err_type(code), "message": msg}}).encode()


def estimate_tokens(obj) -> int:
    return max(1, len(json.dumps(obj, ensure_ascii=False)) // 4)


# ----------------------------------------------------------------------------- upstream call
def open_upstream(payload: dict, key: str):
    """POST to the OpenAI endpoint. Returns (response, None) or (None, (status, message))."""
    data = json.dumps(payload, ensure_ascii=False).encode()
    paths = [_state["path"]]
    for alt in ("/chat/completions", "/v1/chat/completions"):
        if alt not in paths:
            paths.append(alt)
    last = (502, "no upstream path worked")
    for i, p in enumerate(paths):
        req = urllib.request.Request(BASE + p, data=data, method="POST")
        req.add_header("Content-Type", "application/json")
        req.add_header("Accept", "text/event-stream" if payload.get("stream") else "application/json")
        if key:
            req.add_header("Authorization", "Bearer " + key)
        try:
            resp = urllib.request.urlopen(req, timeout=TIMEOUT)
            with _lock:
                _state["path"] = p
            return resp, None
        except urllib.error.HTTPError as e:
            body = e.read().decode("utf-8", "replace")
            last = (e.code, body[:600] or e.reason)
            if e.code in (404, 405) and i + 1 < len(paths):
                continue                       # wrong path, try the other one
            return None, last
        except Exception as e:                 # network error
            return None, (502, f"upstream unreachable: {e}")
    return None, last


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.0"      # one request per connection; streaming ends by closing it

    def log_message(self, *a):
        pass

    # --- helpers
    def _json(self, code: int, body: bytes):
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _key(self) -> str:
        if FORCE_KEY:
            return FORCE_KEY
        auth = self.headers.get("Authorization", "")
        k = auth[7:].strip() if auth.lower().startswith("bearer ") else self.headers.get("x-api-key", "").strip()
        # "No auth" in the app hands Claude Code this placeholder; an open endpoint must not receive it as a credential.
        return "" if k == "no-key-needed" else k

    def _read(self) -> bytes:
        n = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(n) if n else b""

    # --- routes
    def do_GET(self):
        p = self.path.split("?")[0]
        if p == "/healthz":
            return self._json(200, b'{"ok":true}')
        if p.rstrip("/") in ("/v1/models", "/models"):
            req = urllib.request.Request(BASE + "/models")
            if self._key():
                req.add_header("Authorization", "Bearer " + self._key())
            try:
                raw = urllib.request.urlopen(req, timeout=30).read()
                d = json.loads(raw)
                items = d.get("data") if isinstance(d, dict) else d
                out = [{"type": "model", "id": (m.get("id") if isinstance(m, dict) else str(m)),
                        "display_name": (m.get("id") if isinstance(m, dict) else str(m)), "created_at": "2024-01-01T00:00:00Z"}
                       for m in (items or [])]
                return self._json(200, json.dumps({"data": out, "has_more": False, "first_id": None, "last_id": None}).encode())
            except Exception:
                return self._json(200, json.dumps({"data": [], "has_more": False}).encode())
        self._json(404, err_body(404, "not found: " + p))

    def do_POST(self):
        p = self.path.split("?")[0].rstrip("/")
        body = self._read()
        if p == "/v1/messages/count_tokens":
            try:
                a = json.loads(body or b"{}")
            except Exception:
                a = {}
            return self._json(200, json.dumps({"input_tokens": estimate_tokens(a.get("messages", [])) + estimate_tokens(a.get("system", "")) + estimate_tokens(a.get("tools", []))}).encode())
        if p != "/v1/messages":
            return self._json(404, err_body(404, "not found: " + p))
        try:
            a = json.loads(body)
        except Exception:
            return self._json(400, err_body(400, "invalid JSON"))
        try:
            payload = convert_request(a)
        except Exception as e:
            return self._json(400, err_body(400, f"could not convert request: {e}"))
        stream = bool(a.get("stream"))
        model = a.get("model", "")
        if DEBUG:
            log("REQ", json.dumps(payload)[:2000])
        t0 = time.time()
        resp, err = open_upstream(payload, self._key())
        if err:
            log(f"upstream error {err[0]}: {err[1][:200]}")
            return self._json(err[0] if 400 <= err[0] < 600 else 502, err_body(err[0], err[1]))
        try:
            if stream:
                self._stream(resp, model, payload)
            else:
                raw = resp.read()
                if DEBUG:
                    log("RES", raw[:2000])
                try:
                    out = convert_response(json.loads(raw), model)
                except Exception as e:
                    return self._json(502, err_body(502, f"upstream sent something that is not an OpenAI answer: {raw[:200]!r} ({e})"))
                self._json(200, json.dumps(out).encode())
            log(f"ok {model} stream={stream} {time.time() - t0:.1f}s")
        except (BrokenPipeError, ConnectionResetError):
            pass
        except Exception as e:                 # e.g. the upstream stalled or dropped mid-answer
            log(f"error while relaying: {e}")
            try:
                if stream:
                    self._send("error", {"type": "error", "error": {"type": "api_error", "message": f"upstream failed: {e}"}})
                else:
                    self._json(502, err_body(502, f"upstream failed: {e}"))
            except Exception:
                pass
        finally:
            try:
                resp.close()
            except Exception:
                pass

    # --- streaming
    def _send(self, event: str, data: dict):
        self.wfile.write(f"event: {event}\ndata: {json.dumps(data, ensure_ascii=False)}\n\n".encode())
        self.wfile.flush()

    def _stream(self, resp, model: str, payload: dict):
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-cache")
        self.end_headers()
        in_tokens = estimate_tokens(payload.get("messages", [])) + estimate_tokens(payload.get("tools", []))
        self._send("message_start", {"type": "message_start", "message": {
            "id": "msg_" + uuid.uuid4().hex[:24], "type": "message", "role": "assistant", "model": model, "content": [],
            "stop_reason": None, "stop_sequence": None, "usage": {"input_tokens": in_tokens, "output_tokens": 1}}})

        idx = -1                  # index of the content block that is currently open
        kind = None               # "text" while a text block is open
        calls = {}                # upstream tool-call key -> {"id", "name", "args"}; kept in arrival order
        stop = "end_turn"
        out_chars = 0
        usage = {}

        def close():
            nonlocal kind
            if kind is not None:
                self._send("content_block_stop", {"type": "content_block_stop", "index": idx})
                kind = None

        for raw in resp:
            line = raw.decode("utf-8", "replace").strip()
            if not line.startswith("data:"):
                continue
            data = line[5:].strip()
            if data == "[DONE]":
                break
            try:
                ch = json.loads(data)
            except Exception:
                continue
            if ch.get("usage"):
                usage = ch["usage"]
            choices = ch.get("choices") or []
            if not choices:
                continue
            c = choices[0]
            d = c.get("delta") or {}
            text = d.get("content")
            if isinstance(text, str) and text:
                if kind != "text":
                    close()
                    idx += 1
                    kind = "text"
                    self._send("content_block_start", {"type": "content_block_start", "index": idx, "content_block": {"type": "text", "text": ""}})
                out_chars += len(text)
                self._send("content_block_delta", {"type": "content_block_delta", "index": idx, "delta": {"type": "text_delta", "text": text}})
            for tc in d.get("tool_calls") or []:
                fn = tc.get("function") or {}
                cid = tc.get("id")
                key = tc.get("index") if tc.get("index") is not None else cid
                if key in calls and cid and calls[key]["id"] and cid != calls[key]["id"]:
                    key = (key, cid)                       # some servers reuse one index for several calls
                if key not in calls:
                    calls[key] = {"id": cid or "toolu_" + uuid.uuid4().hex[:20], "name": "", "args": ""}
                if fn.get("name"):
                    calls[key]["name"] += fn["name"]
                if fn.get("arguments"):
                    calls[key]["args"] += fn["arguments"]
                    out_chars += len(fn["arguments"])
            if c.get("finish_reason"):
                stop = STOP.get(c["finish_reason"], "end_turn")

        close()
        # Tool calls are sent whole, after any text: Claude Code only needs the finished call, and this stays
        # correct even for servers that interleave several calls.
        for call in calls.values():
            idx += 1
            self._send("content_block_start", {"type": "content_block_start", "index": idx, "content_block": {
                "type": "tool_use", "id": call["id"], "name": call["name"], "input": {}}})
            self._send("content_block_delta", {"type": "content_block_delta", "index": idx,
                                               "delta": {"type": "input_json_delta", "partial_json": call["args"] or "{}"}})
            self._send("content_block_stop", {"type": "content_block_stop", "index": idx})
        if idx < 0:               # the model said nothing: Claude Code still expects one block
            self._send("content_block_start", {"type": "content_block_start", "index": 0, "content_block": {"type": "text", "text": ""}})
            self._send("content_block_stop", {"type": "content_block_stop", "index": 0})
        if calls and stop == "end_turn":
            stop = "tool_use"
        self._send("message_delta", {"type": "message_delta", "delta": {"stop_reason": stop, "stop_sequence": None},
                                     "usage": {"output_tokens": usage.get("completion_tokens") or max(1, out_chars // 4)}})
        self._send("message_stop", {"type": "message_stop"})


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=8800)
    args = ap.parse_args()
    if not BASE:
        print("OPENAI_BASE is not set", file=sys.stderr)
        sys.exit(2)
    srv = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    srv.daemon_threads = True
    log(f"bridge ready on 127.0.0.1:{args.port}  upstream={BASE}{_state['path']}")
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
