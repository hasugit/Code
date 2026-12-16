#!/bin/sh
# Runs once inside the Alpine guest (under proot) on first launch.
echo "nameserver 1.1.1.1"  > /etc/resolv.conf
echo "nameserver 8.8.8.8" >> /etc/resolv.conf

echo "== [1/3] Installing packages"
apk update && apk add --no-cache bash git curl ca-certificates libgcc libstdc++ ripgrep nodejs npm openssh-client nano python3 \
  || { echo "!! apk failed. Check your connection, then use  ⋮ > Re-run setup."; exit 1; }

mkdir -p /root/work /root/.local/bin /etc/profile.d
cat > /etc/profile.d/claude.sh <<'EOS'
export PATH="$HOME/.local/bin:$PATH"
export USE_BUILTIN_RIPGREP=0
export DISABLE_AUTOUPDATER=1
claude() { mkdir -p /tmp/cc-msg && chmod 700 /tmp/cc-msg; /root/.local/bin/claude --messaging-socket-path "/tmp/cc-msg/$$.sock" "$@"; }
EOS
export PATH="/root/.local/bin:$PATH" USE_BUILTIN_RIPGREP=0 DISABLE_AUTOUPDATER=1

echo "== [2/3] Installing Claude Code"
npm config set prefix /root/.local
# 2.1.247 is the last version whose background sessions work on Android (2.1.248+ wrongly refuse the daemon socket).
npm install -g --no-audit --no-fund @anthropic-ai/claude-code@2.1.247 \
  || { echo "!! Claude Code install failed. Check your connection, then use  ⋮ > Re-run setup."; exit 1; }

echo "== [3/3] Verifying"
claude --version && touch /root/.bootstrapped && echo "DONE - Claude Code is ready."
