export PATH=/root/.local/bin:/usr/local/bin:$PATH
npm config set prefix /root/.local >/dev/null 2>&1

CC=/root/.local/bin/claude
PKG=/root/.local/lib/node_modules/@anthropic-ai/claude-code

# True only when the real program exists and runs (a shell function or alias called "claude" must not fool this check).
have_cc() { [ -x "$CC" ] && "$CC" --version >/dev/null 2>&1; }

# PRoot fakes hard links, so installing over an existing copy leaves a broken bin/claude.exe. Always start from an empty folder.
clean_cc() {
  npm uninstall -g @anthropic-ai/claude-code >/dev/null 2>&1
  rm -rf "$PKG"
  rm -f "$CC"
}

try_install() {
  clean_cc
  npm install -g --no-audit --no-fund "@anthropic-ai/claude-code@$1" && have_cc
}

# Swap Claude Code to version $1. If anything goes wrong, put the previous version back so claude never disappears.
install_cc() {
  local v="$1" prev="$2"
  echo
  echo "Installing $v ..."
  if try_install "$v"; then
    echo; echo -n "Installed: "; "$CC" --version
    echo "Done. Close this tab and start a new Claude session."
    return 0
  fi
  echo
  echo "Install of $v failed. Cleaning the npm cache and trying once more ..."
  npm cache clean --force >/dev/null 2>&1
  if try_install "$v"; then
    echo; echo -n "Installed: "; "$CC" --version
    echo "Done. Close this tab and start a new Claude session."
    return 0
  fi
  if [ -n "$prev" ] && [ "$prev" != "$v" ]; then
    echo
    echo "Restoring your previous version ($prev) ..."
    try_install "$prev" >/dev/null 2>&1
  fi
  echo
  if have_cc; then
    echo -n "Claude Code is still installed: "; "$CC" --version
  else
    echo "Claude Code is NOT installed right now. Close ALL Claude tabs, then run this again."
    echo "(A Claude tab that is still open can lock the file and make the install fail.)"
  fi
  return 1
}

echo "== Claude Code update =="
echo "Tip: close every other Claude tab first. An open session can block the install."
cur=$("$CC" --version 2>/dev/null | awk '{print $1}')

if [ -n "$CC_TARGET" ]; then
  echo "Installed: ${cur:-none}"
  install_cc "$CC_TARGET" "$cur"
else
  echo "Checking npm for the latest version ..."
  latest=$(npm view @anthropic-ai/claude-code version 2>/dev/null)
  echo
  echo "Installed: ${cur:-none}"
  echo "Latest:    ${latest:-unknown}"
  echo
  if [ -z "$latest" ]; then
    echo "Could not reach npm. Check your connection, and that Network access allows registry.npmjs.org."
  elif [ "$cur" = "$latest" ]; then
    echo "You are up to date."
  else
    echo "Note: versions 2.1.248 and newer break background sessions on Android."
    echo
    echo "  1) Update to $latest"
    echo "  2) Install 2.1.247 (background sessions work)"
    echo "  3) Cancel"
    echo
    read -r -p "Choose 1, 2 or 3: " a
    case "$a" in
      1) install_cc "$latest" "$cur" ;;
      2) install_cc "2.1.247" "$cur" ;;
      *) echo "Cancelled." ;;
    esac
  fi
fi
echo
read -r -p "Press Enter to close " _
