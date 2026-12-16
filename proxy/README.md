# Claude token-saving proxy

A drop-in proxy for the Anthropic Messages API (`/v1/messages`). Point any client (Claude Code, the Android app in
this repo, SDKs, curl) at it by changing only the Base URL.

**Why Python/FastAPI:** `tiktoken` is Python-native (no cross-language token counting), `httpx` gives true async
streaming with per-chunk fan-out, and one asyncio process is exactly what the in-memory cache and in-flight
coalescing need (no locks, no shared-state problems). Node/Express would need a WASM tokenizer for no gain.

## What it does
| Feature | Behaviour |
|---|---|
| Cache | key = sha256(normalised request + model + temperature + stream + beta headers + credential). `metadata` and `cache_control` are ignored. Only complete HTTP 200 answers are stored (streams only if `message_stop` arrived). TTL + LRU, `CACHE_TTL`. |
| Coalescing | Identical concurrent requests share ONE upstream call; followers receive SSE chunks live. Upstream is cancelled only when the last subscriber disconnects. |
| Compression | whitespace squeeze (indentation kept), system-prompt dedup, history trimming by token budget. Never splits `tool_use`/`tool_result`; thinking blocks are never touched. |
| Streaming | Byte-exact SSE pass-through, incremental delivery, replay of cached streams. |
| Logging | One line per request: in/out/cache tokens, `cache=HIT|MISS|COALESCED|ABORT`, `saved_cache`, `saved_trim~`, latency. Totals at `GET /stats`. |
| Other routes | `count_tokens`, `/v1/models`, … are forwarded untouched. |

## Run
```bash
cp .env.example .env            # set API_KEY (and PROXY_AUTH_TOKEN)
docker compose up -d --build
# or without Docker:
pip install -r requirements.txt && uvicorn app.main:app --port 8787
```

## Use
```bash
# curl (non-streaming) - run twice: second answer has header x-proxy-cache: HIT
curl -i http://localhost:8787/v1/messages \
  -H "content-type: application/json" -H "x-api-key: $PROXY_AUTH_TOKEN" -H "anthropic-version: 2023-06-01" \
  -d '{"model":"claude-sonnet-4-5","max_tokens":256,"temperature":0,
       "messages":[{"role":"user","content":"Explain SSE in one sentence."}]}'

# streaming
curl -N http://localhost:8787/v1/messages -H "content-type: application/json" -H "x-api-key: $PROXY_AUTH_TOKEN" \
  -d '{"model":"claude-sonnet-4-5","max_tokens":256,"stream":true,
       "messages":[{"role":"user","content":"Count to five."}]}'

# stats
curl -H "x-api-key: $PROXY_AUTH_TOKEN" http://localhost:8787/stats
```
```python
import anthropic
client = anthropic.Anthropic(base_url="http://localhost:8787", api_key="<PROXY_AUTH_TOKEN or your key>")
print(client.messages.create(model="claude-sonnet-4-5", max_tokens=100, temperature=0,
                             messages=[{"role": "user", "content": "hi"}]).content[0].text)
```
**Claude Code / this Android app:** set Base URL to `http://<proxy-host>:8787` (app: *API settings → Base URL*) and use
`PROXY_AUTH_TOKEN` (or your real key, if the proxy has no `API_KEY`) as the key. Cleartext HTTP is already allowed by
the app; use HTTPS (reverse proxy) when the proxy is not on localhost/LAN.

Per-request opt-out: header `x-proxy-no-cache: 1` (or `Cache-Control: no-cache`).

## Notes and limits
* Token counts use tiktoken `cl100k_base` as an approximation of Claude's tokenizer (`TOKEN_MULTIPLIER` compensates).
  `saved_trim` is therefore an estimate; real billed tokens are the `in`/`out` values reported by the API.
* History trimming changes the prompt prefix, which invalidates Anthropic's own prompt cache once. To avoid trimming on
  every turn, the proxy trims down to `MAX_HISTORY_TOKENS × TRIM_TARGET_RATIO`, so the prefix then stays stable.
* Caching responses sampled at `temperature > 0` returns an earlier sample for the same prompt. Set
  `CACHE_ONLY_DETERMINISTIC=true` to limit caching/coalescing to `temperature: 0`.
* Run exactly one worker (state is in memory). The cache is lost on restart.
* Prompts are never logged.

## Layout
```
proxy/
├── app/
│   ├── config.py     env → Settings
│   ├── main.py       FastAPI routes, request pipeline
│   ├── upstream.py   header rules + single upstream call (fan-out, cache write, logging)
│   ├── coalesce.py   in-flight Flight / Coalescer
│   ├── cache.py      TTL+LRU cache, cache-key builder
│   ├── compress.py   whitespace, system dedup, history trimming
│   ├── tokens.py     tiktoken counter (+ fallback)
│   └── usage.py      usage parsing (JSON + SSE), stats, log line
├── tests/test_proxy.py
├── Dockerfile · docker-compose.yml · .env.example · requirements*.txt
```
Tests: `pip install -r requirements-dev.txt && pytest`
