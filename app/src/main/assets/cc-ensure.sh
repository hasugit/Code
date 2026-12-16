#!/bin/bash
# Self-repair: make sure /root/.local/bin/claude exists and runs. Reinstalls the pinned version if not.
export PATH=/root/.local/bin:/usr/local/bin:$PATH USE_BUILTIN_RIPGREP=0 DISABLE_AUTOUPDATER=1
CC=/root/.local/bin/claude
PKG=/root/.local/lib/node_modules/@anthropic-ai/claude-code
VER=2.1.247

# Fast check only (no Node start): running `claude --version` here cost a full Node startup under proot on EVERY message start.
quick() { [ -x "$CC" ] && [ -f "$PKG/package.json" ]; }
ok() { [ -x "$CC" ] && "$CC" --version >/dev/null 2>&1; }
quick && exit 0

echo "[Claude Code is missing or broken - reinstalling $VER]"
if ! command -v npm >/dev/null 2>&1; then
  echo "!! npm not found. Use  ⋮ > Re-run setup."
  exit 1
fi
mkdir -p /root/.local/bin /root/work
npm config set prefix /root/.local >/dev/null 2>&1
# PRoot fakes hard links: always install from an empty folder.
npm uninstall -g @anthropic-ai/claude-code >/dev/null 2>&1
rm -rf "$PKG"; rm -f "$CC"
npm install -g --no-audit --no-fund "@anthropic-ai/claude-code@$VER" \
  || { npm cache clean --force >/dev/null 2>&1; rm -rf "$PKG"; rm -f "$CC"; npm install -g --no-audit --no-fund "@anthropic-ai/claude-code@$VER"; }
if ok; then
  touch /root/.bootstrapped
  echo "[Claude Code repaired: $("$CC" --version)]"
else
  echo "!! Repair failed. Check your connection / Network access (registry.npmjs.org), then use  ⋮ > Re-run setup."
  exit 1
fi
