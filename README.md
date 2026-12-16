# Claude Code for Android

Runs real **Claude Code** on your phone (Alpine Linux under PRoot, no root) against **your own API endpoint**.

## 5.3: Android emulator for AI play-testing

Claude can now play a game or app on an Android emulator (or a real device), look at screenshots, tap and swipe, and write bug reports.

* **Setup:** Menu > Developer tools > **Android emulator (AI play-test)** installs `adb` and runs `cc-emu setup`. Then MCP servers > Presets > **Android emulator (play-test)**.
* **Where the emulator runs** (a full Android emulator cannot run inside PRoot without KVM, so it is reached over adb):
  1. *Emulator on a computer* (Android Studio, or `emulator -avd NAME`), same Wi-Fi. On the computer: `adb kill-server; adb -a nodaemon server` (listens on the whole network, so use a trusted network). On the phone: `cc-emu host <computer-ip>`.
  2. *Cloud / Docker emulator* (redroid and similar) or any device with TCP debugging: `cc-emu connect <ip:port>`.
  3. *This phone* through Wireless debugging (`cc-adb-setup`).
* **Tools** (MCP server `android-emu`, standard-library Python at `/opt/cc/scripts/android_emu_mcp_server.py`): `emu_screenshot` (Claude sees it; `region` zooms in), `emu_tap`, `emu_long_press`, `emu_swipe`, `emu_key`, `emu_text`, `emu_actions` (several timed steps in one call), `emu_launch`, `emu_install`, `emu_ui_dump`, `emu_logcat`, `emu_scan_bugs` (crashes, ANRs, native signals, OOM, engine and graphics errors), `emu_perf`, `emu_record`, `emu_rotate`, `emu_bug_report`, `emu_shell` and more (33 tools).
* **Coordinates** are in the pixel space of the last screenshot; the server converts to real screen pixels, also after a zoomed region. Each screenshot says how much the screen changed since the previous one, so a frozen game shows up as IDENTICAL.
* **Bug reports** go to `/root/emu/bugs` (`REPORT.md`, one folder per bug with screenshot and logcat). Claude sends them to the Outbox with `cc-send /root/emu/bugs`.
* A bundled skill, `android-playtest`, is copied to `/root/.claude/skills` and gives Claude the test loop. Say "play-test com.example.game and report bugs".
* New commands: `cc-emu [setup|host|connect|pair|devices|use|info|shot|scan|bugs|mcp]`; `cc-doctor` also reports emulator status.

Checks done: the MCP server was driven over stdio against a fake `adb` (initialize, tools/list, screenshot with 16-byte raw header, downscale, zoom, coordinate mapping, taps, swipes, text quoting, key names, batched actions, UI dump, crash/ANR scan, bug report with duplicate check) and the PNG output was viewed. **Not tested against a real emulator or on a phone**, and the Kotlin changes (DevTools, DevToolsActivity, Mcp) were not compiled here (no Kotlin compiler available); they only add list entries and one `copyDir` call.

### 5.3 follow-up: the four limits from the first 5.3 build

* **Pinch and multi-finger gestures:** `emu_pinch` and `emu_gesture` (1 to 5 fingers) write touch events straight to the touch panel with `sendevent`, because `adb input` has no multi-touch. The server finds the panel with `getevent -p` (slot protocol B or the older protocol A), reads the display rotation and converts screen pixels to panel units for all four rotations. `cc-emu touch` shows what it found. Duration is approximate (each `sendevent` is a process). If the device does not let adb shell write `/dev/input`, the tool says so instead of failing silently.
* **Unicode typing:** ASCII still uses `input text`. Accents, CJK and emoji go through the ADBKeyboard helper (`am broadcast ADB_INPUT_B64`, UTF-8 base64). It is GPL-2.0 and third party, so it is not bundled: `cc-emu keyboard` asks first, downloads from the upstream repository, refuses the file unless its SHA-256 matches the pinned value, installs it and makes it the input method. `emu_keyboard action=restore` brings back the previous keyboard.
* **Black screenshots:** now explained instead of just black: screen off or locked (use `emu_wake`), `FLAG_SECURE`, or the app really drawing black (a bug worth reporting). For `FLAG_SECURE` windows Android itself blocks capture and this tool does **not** bypass it (that would defeat protection on banking, DRM and similar apps); the result lists the UI tree so Claude can still navigate, and for your own app the fix is a debug build without `FLAG_SECURE`.
* **Sharper screenshots:** replaced the nearest-neighbour resize with an area average (every k x k block is averaged, done with big-integer lane arithmetic so it stays fast in pure Python: about 0.1 s for 1080x2400), then a small nearest-neighbour step to the exact size. Thin lines and small text no longer drop out. If Pillow is installed (Developer tools > Android emulator installs it when the distro has a package) Lanczos is used instead; `EMU_NO_PIL=1` forces the built-in path. `region` still gives the most detail.

Checks done for the follow-up, against the fake `adb`: pinch events for rotation 0 and 1 (slot, tracking id, x/y in panel units, BTN_TOUCH down and up), a refused `sendevent`, ASCII versus Unicode text with and without the keyboard installed, black frames for screen on / not secure / secure (named flags and hex flags), UI-tree fallback, and both resize paths (the line test showed the old resize losing lines, the new one keeping them). **Still not run on a real emulator or phone**: panel and rotation mapping on real hardware and the ADBKeyboard install are the parts most likely to need adjusting.

## 5.1: faster start

The start-up check no longer launches Node (`claude --version`) before every chat start, which removes one full Node startup under proot. Claude Code is also prewarmed when the chat opens.

## 5.0: instant first reply

Claude Code now starts in the background as soon as the chat screen (or a tab) opens, instead of waiting for the first message. The first message goes to an already-running process, so the reply starts right away.

## 4.8: send and receive images, videos, ZIPs and any file

- **Phone → Claude:** tap **+** next to the message box (or Menu → Attach files, or Share → Claude Code from any app). Files are copied to `/root/inbox` and their paths are put into your message. Claude is told how to read images, pull frames out of videos with ffmpeg, and unpack ZIPs into a new folder.
- **Claude → phone:** Claude runs `cc-send <file or folder>` (folders are zipped). Files land in the **Outbox** (chip above the message box, shows a count): preview, open, save, share or delete. You can run `cc-send` yourself too.
- **Chat screen:** tapping Claude Code now opens a chat (bubbles, Markdown, tool cards, files Claude sends appear inline) instead of the terminal. Claude Code runs headless (`claude -p`, stream-json). The ⌨ button switches the same conversation to the terminal. Menu → "Use terminal for Claude Code" turns the chat screen off. Chats resume from Saved chats.
- **Permissions in chat:** follows Settings. With "Never ask" on, Claude can edit and run commands. With it off, chat is read-only (headless mode cannot show Yes/No prompts).
- Claude is only told about this when a system prompt is allowed; "No system prompt" mode leaves it out (the commands still work).

## 4.7: WanXiang-style console and a Workspace with direct file access

* **Console looks like WanXiang's Matrix console.** Header with title, `Distro · PRoot runtime` subtitle and four buttons (Workspace, New session, Sessions list, Menu). The terminal sits in a rounded window with the three coloured dots, a `PTY <DISTRO> <ABI>` title and Copy / Paste. Under it is WanXiang's key grid, two rows of eight: `ESC TAB / - ~ HOME ▲ END` and `CTRL ALT | ^C ^D ◀ ▼ ▶`. Arrows repeat while held, CTRL and ALT stay armed for the next key, **hold TAB for Shift+Tab, HOME for PageUp, END for PageDown**. The message box and quick chips (Enter, Esc, ⇧Tab, ^L, /commands) stay above the grid in text mode; switch to raw keys from Menu > Terminal. Session tabs became the **≡ Sessions** list (switch, rename, copy, close). Colours were sampled from a WanXiang screenshot; the terminal background follows (new sessions).
* **Workspace** (▣ in the header, or Menu > Workspace): *Phone storage (/sdcard)* and *Linux system (/)* cards open a file manager, with quick folders (`/root`, `~/.claude`, `/root/work`, `/etc`, `/tmp`, `/usr/local`, `/opt`), and your projects under `/root/work`. The ⋯ menu creates, clones or imports a project.
* **File manager** (works in both Linux and phone storage): browse with a path bar, filter, show hidden files; create file or folder; rename; delete; **multi-select** (long-press); **copy / cut / paste, also between Linux and phone storage**; permissions (chmod, Linux); properties; copy path; **open a shell or Claude Code in any folder**. Symbolic links are shown, followed and copied as links.
* **Editor**: open, edit and save text files up to 1 MB (binary files are refused rather than damaged), with a symbol row for code. Saves go through a temp file and keep the permission bits.
* **Safety**: all paths are resolved like a chroot, so `..` and absolute links such as `/bin/sh -> /usr/bin/dash` stay inside Linux and can never reach Android's own folders. Deleting never follows a link (the old project delete did; it now uses the same safe delete).

Checks done: the whole app compiles against the Android 34 SDK jar and the Termux terminal libraries (built from the v0.118.0 source). The file layer was run on a real directory tree (28 checks: link handling, escape attempts, delete-through-link, copy/move/clash names, binary and over-size refusal, cross-storage copy). **None of the screens were run on a phone**, so layout, colours and touch behaviour are untested on-device.

Not included: bottom navigation bar on the console itself (WanXiang's console is a sub-screen; here it is the home screen, so Workspace has the bar: Console, Workspace, Settings). The old key row's Enter, Backspace, ^L (now a chip), Paste (now in the title bar), Type… and Files (both in the Menu) were moved out of the grid to keep it identical to WanXiang's.

## 4.6: features ported from WanXiang

WanXiang is built on Taixu like 4.5, but it grew its own workspace, Git and ops tooling. These ideas were added here, re-implemented for a Claude Code terminal app (no code copied from WanXiang, which is closed source). Things Claude Code already does itself (rewind / checkpoints, memory, subagents) were left out.

* **Projects** (Menu > Projects): every folder in `/root/work` is a project. Clone a Git URL (live progress in a terminal tab), import a project ZIP (Zip Slip safe, size-limited, a single top folder is unwrapped), create an empty project, then *Start Claude Code here*, open a shell, open Git or delete.
* **Git** (Projects > a project > Git): branch and tracking status, changed files with colored line diffs, stage / unstage / discard, commit (message and "stage all first"), branches (switch, create, check out a remote branch), history graph with tap-for-details, author identity, and a saved sign-in token for private repos. Pull, push and fetch run in a terminal tab so you see progress and prompts.
* **Skills** (Menu > Skills): list the Claude Code skills in `/root/.claude/skills`, read one, delete one, import one or many from a ZIP, or scan your project folders for `SKILL.md` and import them. Existing skills are never overwritten.
* **SSH server** (Developer tools > SSH server): installs OpenSSH, sets a key and/or password and serves port 8022. Prints a ready `ssh -p 8022 root@<phone-ip>` and gives you scp / SFTP file copy. Command: `cc-sshd [setup|start|stop|status]`.
* **Fastest package mirrors** (Developer tools): `cc-mirror auto` probes mirrors and switches apt (Ubuntu, Debian, Kali), apk, npm and pip to the quickest one that answers, validates with an update, and rolls apt/apk back on failure. `cc-mirror status`, `cc-mirror reset`.
* **Background keep-alive**: the session service now also holds a CPU wake lock (12 h cap) and a Wi-Fi lock, so installs, builds and long answers survive screen-off.

Not ported: the agent engine, workflows, in-app browser with CDP, LAN web chat, FTP server (SSH/SFTP covers file copy), notification-based wireless-ADB pairing (use `cc-adb-setup`), local llama.cpp, Git commit-graph drawing (the history is a text graph), in-app self-update.

Checks done: every Kotlin file except MainActivity.kt was compiled against the Android 34 SDK jar (MainActivity needs the Termux libraries, so its few new lines were only reviewed by eye), the ZIP extractor was run against Zip Slip, absolute-path and oversize archives, and `cc-mirror` / `cc-sshd` were run for syntax, usage and the fastest-mirror picker. Nothing was run on a phone yet, so treat 4.6 as untested on-device.

## 4.5: features ported from Taixu

* **10 Linux systems**: Alpine, Debian, Ubuntu, Kali, Arch (ARM), Fedora, AlmaLinux, Rocky, openSUSE, Manjaro. Docker Hub images are pulled as arm64 layers with SHA-256 checks; Arch uses the Arch Linux ARM tarball (MD5). Setup scripts: `bootstrap.sh` (apk), `bootstrap-apt.sh`, `bootstrap-multi.sh` (pacman/dnf/zypper).
* **Several systems side by side**: Menu > Linux systems and folders. Install another, switch (the active one lives in `files/rootfs`, others are parked and swapped by rename), delete.
* **Folder bindings**: bind any phone folder into Linux (extra proot `-b`).
* **Developer tools** (Menu > Developer tools): Android toolchain, NDK, Flutter, JADX, Rust, pnpm/yarn, wireless ADB, health check. Scripts live in `assets/cctools` and are copied to `/opt/cc` in Linux; `cc-build`, `cc-doctor`, `cc-adb-setup`, `logcat-tail`, `logcat-export`, `adb` are on PATH.
* **Built-in MCP servers** (MCP servers > Presets): SQLite, Git, CodeGraph, Web search, APK audit (bundled, stdlib Python) plus Open-WebSearch, CodeGraph tree-sitter and Context7 via npm.
* **Backup and profiles**: ZIP backup/restore of settings, presets, MCP servers, snippets, Claude config and chats (additive, with preview, secrets off by default) and model-profile JSON import/export.

Not ported (Taixu has its own agent engine, so these are redundant or out of scope): agent loop, workflows, subagent teams, plugin platform, in-app browser, LAN web chat, pixel office, HostBridge. Taixu is GPL-3.0; the ported scripts keep that licence.

No Anthropic account, no login screen.

## What's new in 4.4 (bug-fix release)
* **File transfer**: a Linux path such as `/../../x` can no longer point outside the Linux folder (paths are now resolved like a chroot).
* **MCP**: importing and exporting servers no longer loses backslashes in arguments (a regex like `\d` turned into `d`). *Copy as JSON* no longer crashes on a local server with an empty command. The remote *Test connection* always closes its connection. Switching on a server that still has a `YOUR_…` placeholder now tells you it is skipped until you replace it.
* **Linux install**: a hard-linked program from the Debian/Ubuntu image keeps its executable bit. A failed download now says the HTTP error instead of "FileNotFound". Install checks free space first (about 1.5 GB) and says how much is missing.
* **Sessions**: a failed *Setup* tab can now be closed, and *Re-run setup* replaces it instead of piling up tabs. If Android refuses to start the keep-alive service from the background, the session still opens.
* **Config safety**: if Claude Code's `.claude.json` or `settings.json` is unreadable, the app now saves the old bytes as `.broken` before replacing it.
* **OpenAI/Google translator**: *No authentication* now really sends no `Authorization` header (it used to forward the placeholder token `no-key-needed`). If the upstream drops or stalls mid-answer, Claude Code now gets a proper error instead of a cut-off stream.
* **Network filter**: a persistent socket error no longer spins a CPU core. Old proxy/translator logs are deleted after two days.

## What's new in 4.3
* **Test connection sends a real message** (from 4.2). Settings → Connection → *Test connection* checks the endpoint, then sends a tiny request to your Main model (and the Small / fast model if different) in the API format you chose, and shows a pass/fail report with HTTP code, response time, the provider's own error and a plain-language fix. *Copy* puts the report on the clipboard. A gateway without a model list still passes if messages work. Fill in the model first. The test asks you to choose API format and authentication first, since nothing is preselected.
* **Google Gemini** (from 4.1): choose *Google Gemini* in the Provider dropdown (or paste `https://generativelanguage.googleapis.com/v1beta/openai`). It uses Google's OpenAI-compatible endpoint through the built-in translator with a Bearer token (key from aistudio.google.com/apikey). Tool schemas are cleaned for Gemini, a `models/` prefix is removed from model ids, and a Google URL switches the translator on even if the format dropdown says Anthropic.
* Every Settings section now starts collapsed; tap a header to open it.

## What's new in 4.0
* **Settings: everything is a dropdown, nothing is preselected.** Provider, API format, authentication, phone storage, internet access, permission prompts, each bypass rule, typing mode, telemetry, the AI prompt, the system prompt and the token-saving proxy are all dropdowns that start on "Select…". A choice you never made is never written. Unchosen settings use a safe built-in behaviour, written under each dropdown. **Save** asks you to choose API format and authentication (marked *) before it saves a connection, and outlines the missing ones in red.
* Settings is now called **Settings** (it used to say "API settings"). Sections: Connection, Models, Presets, AI prompt, System prompt, Behavior, Phone storage, Token-saving proxy, Network access, Chats, MCP servers, Advanced.
* **Presets** now remember the API format too. Using a preset used to leave the format on whatever it was before.
* **MCP**: the server type is a dropdown with no default.
* **Chat**: an unsent message is kept if you leave the app and is put back when you return. A hardware keyboard's Enter sends, Shift+Enter does not. The screen is only kept awake while a terminal is open.
* **Fixes**: the crash logger no longer stacks a new handler every time the screen is rebuilt; the notification permission is asked once, not on every start; sessions that ended while the app was closed are removed from the tabs; the storage permission return check used the wrong default.
* **Build**: Android Gradle Plugin 8.13.0, Kotlin 2.1.21, compileSdk 36, Gradle 8.13. targetSdk stays 34 on purpose (proot needs it). Claude Code itself stays pinned to 2.1.247, see *Background sessions fix* below.

## Polish and fixes (3.9)
* Every secondary screen (Settings, Chats, MCP servers, Transfer) now shares one header, and primary and secondary buttons have the same 48 dp height.
* **No auth** now really sends no credentials when you test a connection or browse models. HTTP connections are always closed.
* Deleting a preset asks first. The model picker scrolls smoothly with hundreds of models and says so when nothing matches.
* **Chats** opens instantly (titles are cached), has a search box once you have 6+ chats, and *Export all* no longer fails if two chats share an id.
* **MCP**: flipping a switch no longer redraws the whole list. *Copy as JSON* keeps disabled servers disabled when you import them again.
* **Transfer**: *Cancel* shows "Cancelling…" straight away.
* Config files Claude Code reads are written atomically, so a crash can't leave a half-written file. The install progress bar no longer floods the UI, and a half-open connection can no longer hold a network-filter thread for minutes.
* Settings, Chats, MCP and Transfer resize correctly when the keyboard opens.
* **No system prompt at all** (Settings → System prompt): starts Claude Code with its whole built-in system prompt removed. Your separate AI prompt still works. Tabs show ∅. Claude loses its tool guidance, so it may work worse.
* **OpenAI-compatible endpoints**: Settings → Connection → *API format* → OpenAI-compatible. A small translator (Python, standard library only) starts inside Linux with each Claude session and converts Claude Code's Anthropic requests to OpenAI chat/completions and back, including streaming and tool calls. Paste the full base address as the other app uses it. Tabs show ⇆. The translator tries `/chat/completions` first and `/v1/chat/completions` if that is a 404.
* **Check for updates** (⋮ menu): shows your Claude Code version next to the latest, and lets you update or install 2.1.247.
* **Background sessions fix**: Claude Code 2.1.248+ refuses its background service on Android ("refusing to use the daemon socket… uid mapping"). New installs now use 2.1.247. If you already installed a newer one, open ⋮ → *Fix background sessions* once to switch to 2.1.247. Auto-update is already off.
* **API settings redesign**: a status banner at the top (live endpoint, auth type and model), an icon on every section, tap a section header to fold it (rarely used ones start folded), round provider tiles, and a save bar that shows "All changes saved" or "Unsaved changes".

## Choose your Linux
On the first screen pick **Alpine** (smallest), **Debian** (current stable) or **Ubuntu** (24.04 LTS) before tapping Install. Debian and Ubuntu are full glibc systems using `apt`, so prebuilt Linux programs that don't run on Alpine usually work. They are bigger and slower to install. To switch later: ⋮ → *Reset / change Linux* (this deletes everything in Linux), then pick again. Installs made with older versions are Alpine.
Debian and Ubuntu are installed with `apt-get install ...` (use `apt install`, not `apk`). Setup downloads the official Node 22 from nodejs.org (Claude Code needs Node 22+, newer than what Debian/Ubuntu ship).

## Use
1. Install the APK, open it, tap **API settings**: enter Base URL, key (optional), model. Tap **Test connection**, **Save**.
2. Tap **Install** (one time, a few hundred MB).
3. Claude Code opens in the work folder, already past onboarding. Tabs on top for multiple sessions (long-press a tab to rename, copy screen text or close); **＋** for a new Claude session or shell.

## MCP servers (new in 3.3)
⋮ → *MCP servers* (or Settings → *MCP servers*) lets you give Claude extra tools.
* **Add server**: *Local (stdio)* runs a command inside Linux (for example `npx -y @modelcontextprotocol/server-memory`); *Remote (http / sse)* connects to a URL, with optional headers such as `Authorization: Bearer …`.
* **Presets**: Context7 (live library docs), DeepWiki, GitHub, Memory, Filesystem, Sequential Thinking, Brave Search. Presets that need a key are added switched off and turn on once you replace the `YOUR_…` placeholder.
* **Import JSON**: paste the usual `{"mcpServers": {...}}` block from a server's README. **Copy as JSON** exports your list.
* **Test connection** checks that a remote server answers. Local servers are checked inside Claude with `/mcp`.
* Enabled servers are written into Claude Code's user config (`/root/.claude.json`) whenever you open a session, and the first `npx` start gets a longer timeout (`MCP_TIMEOUT=90000`, overridable in Advanced). Servers you add yourself with `claude mcp add` in the terminal are never touched.
* Local servers need internet the first time to fetch their package. In *Custom allow list* mode make sure `registry.npmjs.org` is listed. Python-based servers (`uvx`) are not installed by default.
* Keys you type here are stored in app-private preferences, like your API key.

## System prompt, extract command and provider presets (new in 3.6)
* **⋮ → Extract Claude Code's system prompt**: runs a small helper inside Linux that starts a local capture server on `127.0.0.1`, runs `claude -p "hi"` against it and saves the exact `system` field Claude Code sends to `/root/.cc-default-system.txt`. Your real API and key are not used. Note: `claude -p` reports itself as the Agent SDK entrypoint, so the first line can read "You are a Claude agent, built on Anthropic's Claude Agent SDK." where an interactive session may say "You are Claude Code…".
* **Settings → System prompt**: a separate option from *AI prompt*. *AI prompt* is **appended** (`--append-system-prompt`); *System prompt* **replaces** Claude Code's built-in one (`--system-prompt`). Tap **Load Claude Code default** to start from the extracted text and edit it. Sessions using it show ⚙ in the tab name. Both can be on together.
* **Settings → Presets**: **Save current as preset** stores Base URL, key, authentication type and both models under a name. Tap a preset to **Use** (fills the fields; tap Save to apply), **Overwrite** or **Delete**. Presets (including keys) are stored in app-private preferences.

## AI prompt and chat export / import (new in 3.4)
* **Settings → AI prompt**: write your own instructions once. A switch turns it on or off (the text stays saved). It is added to Claude Code's system prompt with `--append-system-prompt`.
* **Ask for each new session** (on by default): when you start a Claude session, a dialog shows your prompt in an editable box. Change it and tap **Use** (this session only, the saved prompt is untouched), **Reset** to restore the saved text, or **No prompt**. Turn the option off to always use the prompt.
* Sessions started with the prompt show a ✦ in the tab name.
* **⋮ → Chats** (or Settings → Chats): lists chats saved inside Linux. Tap one to **Continue** it, **Export** it as `.jsonl` (to import later), export as readable `.md`, or delete it. **Export all** makes one `.zip`.
* **Import chat…** accepts a `.jsonl` or `.zip` from Export, puts it in the current starting folder's history and offers to continue it (`claude --resume`). Do this before *Reset / change Linux*, which erases chats.

## Command palette, snippets, history (new in 3.3)
Tap **⌘ Commands** above the message box (or ⋮ → *Command palette*): search Claude's slash commands (`/mcp`, `/init`, `/compact`, `/context`, …), save your own **snippets** (long-press to delete) and re-use **recent messages**. Other additions: **Continue last conversation** (`claude --continue`) from ＋, a **starting folder** setting (Advanced), a close ✕ on the active tab, bottom-sheet menus and a refreshed look. The **API settings** screen is reorganised: provider tiles (Anthropic / OpenRouter / Local), a segmented auth selector with explanations, a *Browse* button next to each model field, a collapsible *Advanced* section, and a fixed Save bar that shows *Unsaved changes* and asks before discarding.

## Phone storage
Settings → *Phone storage* exposes your phone's files to Claude as `/sdcard`: **Off** (default), **Downloads folder only** (recommended), or **All files**. Android will ask you to allow file access. Claude can then save into e.g. `/sdcard/Download/`.

## Permissions
Settings → *Permissions* → **Never ask me**: Claude Code runs commands and edits without asking (it starts with `--dangerously-skip-permissions`, and the app sets `IS_SANDBOX=1` so it works as root). Applies to new sessions.

**Bypass rules** (Settings → Behavior): instead of approving everything, switch on single rules (read-only shell, git, package installs, file edits, web, all shell). Each one pre-approves only that kind of action; the rest still asks. Combine with a Custom/Off network mode and Phone storage Off if you want some safety net.

## Network access
Settings → *Network access* controls what Claude's Linux can reach:
* **Allow all domains** (default): no limits, so Claude can download and install whatever it needs.
* **Custom allow list**: only the domains you list (subdomains included). **+ Add common package sites** fills in npm, PyPI, GitHub, Alpine, crates.io, Go, RubyGems and Maven. Blocked domains show up as tap-to-allow chips.
* **Off**: no internet except your API endpoint.

Your API endpoint is always reachable. The first-time install always has full access. Changes apply to sessions you open afterwards.
How it works: in Custom/Off, the guest gets `HTTP(S)_PROXY` pointing at a filter inside the app and its DNS is disabled, so npm, pip, apk, git, curl and Claude Code are filtered (a blocked site returns a 403 that says why). It is a guardrail, not a firewall: PRoot has no network namespace, so a program built to dodge it (hard-coded IPs, editing `/etc/resolv.conf`) can still connect.

## Transfer files (phone ⇄ Linux)
Tap **⇄ Files** on the key row, or ⋮ → *Transfer files…*.
* **Phone → Linux**: choose a Linux destination folder (default `/root/work`), then **Pick files…** or **Pick a folder…** with Android's file picker.
* **Linux → Phone**: **Choose files / folders…** in the built-in Linux browser (tap a name to open a folder, tick boxes to select), then pick a phone folder.
* **Copy** keeps the original; **Move** deletes each original only after it was copied successfully. Anything skipped or failed stays where it is.
* If a file already exists: **Keep both** (adds ` (1)`), **Overwrite**, or **Skip**. Folders are merged.
* Works without the *Phone storage* setting (it uses Android's picker). Android won't let apps pick the top level of Download or internal storage as a folder: pick a subfolder, or pick files instead.
* Symlinks are followed for files and skipped for folders. Keep the screen on while a big transfer runs; Cancel stops cleanly.

## Keyboard modes
* **Text mode** (default): a message box with quick chips (`/clear`, `/compact`, `/model`, Esc, ⇧Tab, …) sits above the key row.
* **Raw keys mode**: the message box is hidden completely and your keyboard types straight into the terminal. Toggle it from the **⌨** button on the key row, from ⋮ → *Raw keys*, or in Settings. The choice is remembered.
* Arrow keys and ⌫ repeat while held. Pinch or ⋮ → *Text size* to change the font; it is remembered.

## Build (no Android Studio)
Push this folder to a GitHub repo, then **Actions → build-apk → Run workflow** and download `claude-code-apk`.

## Notes
* arm64 phones only, Android 8+.
* Base URL: enter the host only (a trailing `/v1` is stripped). Gateway must speak the Anthropic Messages API (`/v1/messages`).
* Key is stored in app-private preferences, passed to the guest as env vars.
* If `apk`/`apt`/`npm` fail with permission errors, add `PROOT_NO_SECCOMP=1` in Advanced, then ⋮ → Re-run setup.
* Set battery to "Unrestricted" so Android doesn't kill the session in the background.
* PRoot binaries are GPL-2.0 (Termux); if you distribute the APK, ship their source.
* This build is untested on-device. If Gradle complains about Termux interface methods, add or remove the overrides it names.

## Token-saving proxy (new in 3.7)
**Settings → Token-saving proxy → Use proxy**, then Save and open a *new* Claude session. A small Python proxy starts inside Linux
(one per session, `127.0.0.1` only) and Claude Code talks to it instead of your API. It caches repeated requests, merges identical
simultaneous ones, trims whitespace and old history, and streams normally. Your real endpoint and key are still used upstream.
* **First start** installs Python + packages (a minute, needs internet). If anything fails the session uses your API directly, so Claude is never blocked.
* **How to see it working:** the tab name shows **◈**, the terminal prints `[proxy] ON http://127.0.0.1:PORT`, and **⋮ → Token-saving proxy**
  (or *Show proxy stats* in Settings) shows requests, cache hits, tokens billed and tokens saved plus the latest requests.
* **Cache lifetime** (seconds, 0 = off) and **Max history tokens** (0 = never trim) are set in the same card. Cache is per session (lost when it closes).
* **Add preset** (Settings → Presets): create a provider preset (name, URL, key, auth, models) directly, without filling the main form first.
* The same proxy can also run as a standalone server (Docker): see `proxy/README.md`. The copy used by the app lives in `app/src/main/assets/ccproxy/` (keep it in sync with `proxy/app/`).

## 3.8 polish
* Consistent control sizes: 48dp primary buttons, 46dp secondary, 34dp+ chips, 44dp dialog buttons, 52dp menu rows, uniform minimum width on terminal keys.
* Key row is grouped with thin dividers (mode, essentials, arrows, modifiers, ctrl shortcuts, navigation, symbols) and the duplicate ⇧Tab key was removed.
* Setup / status screen now scrolls, so buttons are never cut off on small screens or in landscape.
* Fixes: closed sessions no longer leak their names, held-key repeat and delayed Enter stop when the app is paused, long tab names are truncated, dialogs are width-capped on tablets.
