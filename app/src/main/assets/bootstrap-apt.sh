#!/bin/sh
# Runs once inside the Debian / Ubuntu guest (under proot) on first launch.
echo "nameserver 1.1.1.1"  > /etc/resolv.conf
echo "nameserver 8.8.8.8" >> /etc/resolv.conf
export DEBIAN_FRONTEND=noninteractive LC_ALL=C.UTF-8

# proot has no real users/groups or fsync: let apt run as root and skip syncs.
mkdir -p /etc/apt/apt.conf.d
cat > /etc/apt/apt.conf.d/99proot <<'EOA'
APT::Sandbox::User "root";
Acquire::Retries "3";
Dpkg::Options { "--force-unsafe-io"; "--force-confold"; };
EOA

echo "== [1/3] Installing packages"
apt-get update && apt-get install -y --no-install-recommends \
  bash git curl ca-certificates ripgrep openssh-client nano python3 xz-utils procps less \
  || { echo "!! apt failed. Check your connection, then use  ⋮ > Re-run setup."; exit 1; }

# Claude Code needs Node 22 or newer, and Debian/Ubuntu's own Node is older (20 / 18).
# Use the official Node build (it includes npm); fall back to apt only if the download fails.
echo "== Installing Node 22"
if ! (
  set -e
  B=https://nodejs.org/dist/latest-v22.x
  F=$(curl -fsSL $B/SHASUMS256.txt | awk '/linux-arm64\.tar\.xz$/ {print $2; exit}')
  [ -n "$F" ]
  curl -fL --progress-bar "$B/$F" -o /tmp/node.tar.xz
  tar -xJf /tmp/node.tar.xz -C /usr/local --strip-components=1
  rm -f /tmp/node.tar.xz
); then
  echo "!! Could not download Node 22, trying the distro package"
  apt-get install -y --no-install-recommends nodejs npm
fi
export PATH="/usr/local/bin:$PATH"
NODE_MAJOR=$(node -p 'process.versions.node.split(".")[0]' 2>/dev/null || echo 0)
echo "Node major version: $NODE_MAJOR"
if [ "$NODE_MAJOR" -lt 22 ]; then
  echo "!! Node $NODE_MAJOR is too old for Claude Code (needs 22+). Check your connection, then use  ⋮ > Re-run setup."
  exit 1
fi

mkdir -p /root/work /root/.local/bin /etc/profile.d
cat > /etc/profile.d/claude.sh <<'EOS'
export PATH="$HOME/.local/bin:/usr/local/bin:$PATH"
export USE_BUILTIN_RIPGREP=0
export DISABLE_AUTOUPDATER=1
claude() { mkdir -p /tmp/cc-msg && chmod 700 /tmp/cc-msg; /root/.local/bin/claude --messaging-socket-path "/tmp/cc-msg/$$.sock" "$@"; }
EOS
export PATH="/root/.local/bin:/usr/local/bin:$PATH" USE_BUILTIN_RIPGREP=0 DISABLE_AUTOUPDATER=1

echo "== [2/3] Installing Claude Code"
npm config set prefix /root/.local
# 2.1.247 is the last version whose background sessions work on Android (2.1.248+ wrongly refuse the daemon socket).
npm install -g --no-audit --no-fund @anthropic-ai/claude-code@2.1.247 \
  || { echo "!! Claude Code install failed. Check your connection, then use  ⋮ > Re-run setup."; exit 1; }

echo "== [3/3] Verifying"
claude --version && touch /root/.bootstrapped && echo "DONE - Claude Code is ready."
