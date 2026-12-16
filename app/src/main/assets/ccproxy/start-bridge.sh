#!/bin/bash
# Starts the OpenAI -> Anthropic bridge inside Linux. Usage: OPENAI_BASE=https://host/path start-bridge.sh PORT
# Exit 0 = bridge answers on 127.0.0.1:PORT, non-zero = caller keeps the normal address.
PORT="$1"
D=/root/.cc-proxy
LOG="$D/bridge-$PORT.log"
mkdir -p "$D"
find "$D" -maxdepth 1 \( -name 'proxy-*.log' -o -name 'bridge-*.log' \) -mtime +2 -delete 2>/dev/null   # old per-session logs

if ! command -v python3 >/dev/null 2>&1; then
  echo "[bridge] first run: installing python3 (one time, needs internet)..."
  if command -v apk >/dev/null 2>&1; then
    apk add --no-cache python3 >/dev/null 2>&1
  else
    DEBIAN_FRONTEND=noninteractive apt-get update -qq >/dev/null 2>&1
    DEBIAN_FRONTEND=noninteractive apt-get install -y -qq python3 >/dev/null 2>&1
  fi
fi
command -v python3 >/dev/null 2>&1 || { echo "[bridge] python3 is not available, cannot translate"; exit 1; }
[ -n "$OPENAI_BASE" ] || { echo "[bridge] no Base URL set"; exit 1; }

nohup python3 "$D/openai_bridge.py" --port "$PORT" >"$LOG" 2>&1 &

for _ in $(seq 1 30); do
  if python3 -c "import urllib.request as u; u.urlopen('http://127.0.0.1:$PORT/healthz', timeout=1)" 2>/dev/null; then
    echo "[bridge] OpenAI format ON  http://127.0.0.1:$PORT"
    exit 0
  fi
  sleep 0.5
done
echo "[bridge] did not start, see $LOG"
exit 1
