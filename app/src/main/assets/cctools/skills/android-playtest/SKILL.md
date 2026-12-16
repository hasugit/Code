---
name: android-playtest
description: Play-test an Android game or app on a connected emulator/device with the emu_* tools: play it, look at screenshots, find crashes, freezes, visual and logic bugs, and write a bug report. Use when the user asks to test, play, QA or find bugs in an Android app or game.
---

# Android play-test

Tools come from the `android-emu` MCP server (emu_*). If they are missing, tell the user to add
MCP servers > Presets > "Android emulator (play-test)" and run `cc-emu setup`.

## Setup
1. `emu_devices`; if empty, ask the user to run `cc-emu setup`. `emu_info` for resolution and Android version.
2. `emu_wake`. If an APK path was given: `emu_install`. Otherwise `emu_packages` to find the package.
3. `emu_logcat_clear`, then `emu_launch`. Take a screenshot and describe what you see before acting.

## Loop (repeat)
1. Look at the screenshot. Decide ONE goal (start game, dismiss popup, next level).
2. Act with `emu_tap` / `emu_swipe` / `emu_actions` (use emu_actions for timing-sensitive input).
   Coordinates are in the last screenshot's pixels. Use `emu_screenshot` with `region` to zoom into small text.
   Maps, photos and zoomable views: `emu_pinch` (zoom in/out) and `emu_gesture` (two-finger scroll, rotate).
   Typing accents, CJK or emoji with `emu_text` needs the helper keyboard (the user runs `cc-emu keyboard` once).
   A "BLACK FRAME" note says why a screenshot is black. For FLAG_SECURE screens it lists the UI tree instead; do not try
   to bypass the block, and tell the user to test a debug build without FLAG_SECURE if they own the app.
3. Compare with what you expected. Watch the "% changed" note: IDENTICAL twice while things should move = freeze.
4. Every ~10 actions, and after any odd behaviour, run `emu_scan_bugs` with the package.
5. If the app is gone from the foreground (`emu_info` with package), treat it as a crash: scan, report, relaunch.

## What to look for
Crashes, ANRs, freezes and soft-locks; buttons that do nothing; text cut off, overlapping, untranslated or wrong;
wrong scores/counters/currency; broken progression (cannot continue, repeatable exploits); UI off-screen in
landscape (`emu_rotate`); state lost after HOME and return; back button behaviour; low frame rate (`emu_perf`);
memory growth over a long session; ad or network failures with no fallback.

## Reporting
For each CONFIRMED bug call `emu_bug_report` with exact numbered steps, expected and actual. Try to reproduce once
before reporting. Severity: blocker (crash/cannot progress), major, minor, cosmetic. Do not file duplicates.
At the end: `emu_bug_list`, give a short summary, and send the files: `cc-send /root/emu/bugs`.

## Rules
Only touch the app the user named. No real purchases, no real accounts or personal data, no permission grants beyond
what the test needs. Stop and ask if a screen asks for payment or credentials. Stay within the time or step budget the
user gives; if none, stop after about 60 actions and summarise.
