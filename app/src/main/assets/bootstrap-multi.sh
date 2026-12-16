#!/bin/sh
# Runs once inside an Arch / Manjaro / Fedora / AlmaLinux / Rocky / openSUSE guest (under proot) on first launch.
echo "nameserver 1.1.1.1"  > /etc/resolv.conf
echo "nameserver 8.8.8.8" >> /etc/resolv.conf
export LC_ALL=C.UTF-8
export PATH="/usr/local/bin:/usr/local/sbin:$PATH"

fail() { echo "!! $1 Check your connection, then use  ⋮ > Re-run setup."; exit 1; }

if command -v pacman >/dev/null 2>&1; then PM=pacman
elif command -v dnf >/dev/null 2>&1; then PM=dnf
elif command -v zypper >/dev/null 2>&1; then PM=zypper
else echo "!! No supported package manager found (pacman, dnf, zypper)."; exit 1; fi
echo "Package manager: $PM"

echo "== [1/3] Installing packages"
case "$PM" in
  pacman)
    # proot has no landlock/seccomp sandbox and cannot report free space per mount point.
    sed -i -e 's/^#\?DisableSandbox.*//' -e 's/^CheckSpace/#CheckSpace/' /etc/pacman.conf 2>/dev/null
    grep -q '^DisableSandbox' /etc/pacman.conf || sed -i 's/^\[options\]/[options]\nDisableSandbox/' /etc/pacman.conf
    if ! [ -s /etc/pacman.d/mirrorlist ] || ! grep -q '^Server' /etc/pacman.d/mirrorlist 2>/dev/null; then
      if grep -qi manjaro /etc/os-release 2>/dev/null; then
        echo 'Server = https://mirror.init7.net/manjaro/arm-stable/$repo/$arch' > /etc/pacman.d/mirrorlist
      else
        echo 'Server = http://mirror.archlinuxarm.org/$arch/$repo' > /etc/pacman.d/mirrorlist
      fi
    fi
    echo "== Initialising the pacman keyring (this can take a few minutes)"
    pacman-key --init >/dev/null 2>&1
    if grep -qi manjaro /etc/os-release 2>/dev/null; then pacman-key --populate archlinux manjaro >/dev/null 2>&1
    else pacman-key --populate archlinuxarm >/dev/null 2>&1; fi
    pacman -Syu --noconfirm --needed bash git curl ca-certificates ripgrep openssh nano python xz procps-ng less tar gzip \
      || fail "pacman failed."
    ;;
  dnf)
    dnf install -y --allowerasing --setopt=install_weak_deps=False \
      bash git curl ca-certificates openssh-clients nano python3 xz procps-ng less tar gzip findutils which \
      || fail "dnf failed."
    # ripgrep lives in EPEL on AlmaLinux / Rocky; best effort.
    dnf install -y ripgrep >/dev/null 2>&1 || { dnf install -y epel-release >/dev/null 2>&1 && dnf install -y ripgrep >/dev/null 2>&1; }
    ;;
  zypper)
    zypper --non-interactive --gpg-auto-import-keys refresh >/dev/null 2>&1
    zypper --non-interactive install --no-recommends \
      bash git curl ca-certificates openssh-clients nano python3 xz procps less tar gzip ripgrep which \
      || fail "zypper failed."
    ;;
esac

# ripgrep fallback: static binary from the official release when the distro has no package.
if ! command -v rg >/dev/null 2>&1; then
  echo "== Installing ripgrep (static build)"
  RGV=14.1.1
  if curl -fsSL "https://github.com/BurntSushi/ripgrep/releases/download/$RGV/ripgrep-$RGV-aarch64-unknown-linux-gnu.tar.gz" -o /tmp/rg.tgz; then
    mkdir -p /tmp/rg && tar -xzf /tmp/rg.tgz -C /tmp/rg --strip-components=1 && cp /tmp/rg/rg /usr/local/bin/rg && chmod 755 /usr/local/bin/rg
    rm -rf /tmp/rg /tmp/rg.tgz
  else
    echo "!! Could not install ripgrep. Claude Code search may be slower."
  fi
fi

# Claude Code needs Node 22 or newer. Use the official build.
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
  case "$PM" in
    pacman) pacman -S --noconfirm --needed nodejs npm ;;
    dnf) dnf install -y nodejs npm ;;
    zypper) zypper --non-interactive install nodejs22 npm22 || zypper --non-interactive install nodejs npm ;;
  esac
fi
NODE_MAJOR=$(node -p 'process.versions.node.split(".")[0]' 2>/dev/null || echo 0)
echo "Node major version: $NODE_MAJOR"
[ "$NODE_MAJOR" -ge 22 ] || fail "Node $NODE_MAJOR is too old for Claude Code (needs 22+)."

mkdir -p /root/work /root/.local/bin /etc/profile.d
cat > /etc/profile.d/claude.sh <<'EOS'
export PATH="$HOME/.local/bin:/usr/local/bin:/opt/cc/bin:$PATH"
export USE_BUILTIN_RIPGREP=0
export DISABLE_AUTOUPDATER=1
claude() { mkdir -p /tmp/cc-msg && chmod 700 /tmp/cc-msg; /root/.local/bin/claude --messaging-socket-path "/tmp/cc-msg/$$.sock" "$@"; }
EOS
# Non-Debian systems read /etc/profile.d too, but make sure bash login shells see it.
grep -qs 'profile.d' /etc/bash.bashrc /root/.bashrc 2>/dev/null || echo '[ -r /etc/profile.d/claude.sh ] && . /etc/profile.d/claude.sh' >> /root/.bashrc
export PATH="/root/.local/bin:/usr/local/bin:$PATH" USE_BUILTIN_RIPGREP=0 DISABLE_AUTOUPDATER=1

echo "== [2/3] Installing Claude Code"
npm config set prefix /root/.local
# 2.1.247 is the last version whose background sessions work on Android (2.1.248+ wrongly refuse the daemon socket).
npm install -g --no-audit --no-fund @anthropic-ai/claude-code@2.1.247 \
  || fail "Claude Code install failed."

echo "== [3/3] Verifying"
claude --version && touch /root/.bootstrapped && echo "DONE - Claude Code is ready."
