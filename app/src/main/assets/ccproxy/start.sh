#!/bin/bash
# Starts the token-saving proxy inside Linux. Usage: start.sh PORT
# Exit 0 = proxy answers on 127.0.0.1:PORT, non-zero = caller falls back to the direct API.
PORT="$1"
D=/root/.cc-proxy
PY="$D/venv/bin/python"
LOG="$D/proxy-$PORT.log"
mkdir -p "$D"
find "$D" -maxdepth 1 \( -name 'proxy-*.log' -o -name 'bridge-*.log' \) -mtime +2 -delete 2>/dev/null   # old per-session logs

if ! "$PY" -c "import fastapi, uvicorn, httpx" 2>/dev/null; then
  echo "[proxy] first run: installing Python packages (one time, needs internet)..."
  if command -v apk >/dev/null 2>&1; then
    apk add --no-cache python3 py3-pip >/dev/null 2>&1
  else
    DEBIAN_FRONTEND=noninteractive apt-get update -qq >/dev/null 2>&1
    DEBIAN_FRONTEND=noninteractive apt-get install -y -qq python3 python3-venv python3-pip >/dev/null 2>&1
  fi
  rm -rf "$D/venv"
  python3 -m venv "$D/venv" >/dev/null 2>&1 || { echo "[proxy] python venv failed"; exit 1; }
  "$D/venv/bin/pip" install -q fastapi uvicorn httpx >/dev/null 2>&1 || { echo "[proxy] pip install failed"; exit 1; }
  # tiktoken is optional: without it the proxy counts tokens with a character heuristic.
  "$D/venv/bin/pip" install -q tiktoken >/dev/null 2>&1 || echo "[proxy] tiktoken unavailable, using heuristic counter"
fi

# Upstream = the endpoint configured in the app; the client's own key is forwarded unchanged.
export BASE_URL="${PROXY_UPSTREAM:-$ANTHROPIC_BASE_URL}"
export API_KEY="" PROXY_AUTH_TOKEN=""
export LOG_LEVEL=INFO
cd "$D" || exit 1
nohup "$PY" -m uvicorn app.main:app --host 127.0.0.1 --port "$PORT" --no-access-log >"$LOG" 2>&1 &

for _ in $(seq 1 40); do
  if "$PY" -c "import urllib.request as u; u.urlopen('http://127.0.0.1:$PORT/healthz', timeout=1)" 2>/dev/null; then
    echo "[proxy] ON  http://127.0.0.1:$PORT  (cache + dedup + trim)"
    exit 0
  fi
  sleep 0.5
done
echo "[proxy] did not start, see $LOG. Using the direct API."
exit 1
