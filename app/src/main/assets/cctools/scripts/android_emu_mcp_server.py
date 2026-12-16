#!/usr/bin/env python3
"""Android emulator / device MCP server for Claude Code. Python standard library only.

Lets the AI drive any Android device that `adb` can reach (an emulator on a computer, a cloud
emulator such as redroid, or this phone through Wireless debugging): take screenshots it can see,
tap / swipe / type, launch and install apps, read logcat, scan for crashes and ANRs, measure
performance, record the screen and write structured bug reports.

Also usable from a shell:  cc-emu help
"""
import base64
import datetime
import hashlib
import json
import math
import operator
import os
import re
import shlex
import shutil
import struct
import subprocess
import sys
import time
import zlib
from array import array

try:
    if os.environ.get("EMU_NO_PIL"):
        raise ImportError
    from PIL import Image  # optional: sharper resampling when Pillow is installed
except Exception:
    Image = None

PROTOCOL_VERSION = "2025-06-18"
OUT = os.environ.get("EMU_OUT", "/root/emu")
CONF = os.environ.get("EMU_CONF", "/root/.cc-emu.json")
MAX_TEXT = 14000

INSTRUCTIONS = """\
Android emulator / device tools (prefix emu_). Use them to play-test games and apps and to find bugs.
- Call emu_devices first. If nothing is listed, ask the user to run `cc-emu setup` (or use emu_connect / emu_use_host).
- emu_screenshot returns an image you can see. ALL x/y coordinates you pass to emu_tap, emu_swipe, emu_actions and
  emu_ui_dump results are in the pixel space of the LAST screenshot you took (the server converts them to the real screen).
  Take a fresh screenshot after anything that may change the layout (rotation, zoom region, new activity).
- Action tools return a new screenshot by default (screenshot=false to skip). The screenshot text says how much the screen
  changed since the previous one: 0% twice in a row while the game should be animating means a freeze or soft-lock.
- emu_pinch / emu_gesture do real multi-finger input (zoom maps, rotate objects). emu_text types accents, CJK and emoji once the
  helper keyboard is installed (the user runs `cc-emu keyboard`).
- A BLACK FRAME note explains why (screen off, locked, FLAG_SECURE, or the app really draws black). FLAG_SECURE screens cannot be
  captured; the result then lists the UI tree instead.
- Games usually draw into one surface, so emu_ui_dump finds nothing there: navigate by looking at screenshots.
- Look for: crashes/ANRs (emu_scan_bugs), visual glitches, stuck screens, wrong text, unresponsive buttons, broken progression,
  performance drops (emu_perf). Record each confirmed issue with emu_bug_report (steps, expected, actual) so it is saved with a
  screenshot and logcat. Do not report the same bug twice. Send the finished report to the user with: cc-send /root/emu/bugs
- Only test apps the user asked you to test. Do not purchase anything, log into real accounts or accept permissions the test needs
  unless the user said so.
"""


class EmuError(Exception):
    pass


# ----------------------------------------------------------------------------- config / adb
def load_conf():
    try:
        with open(CONF, "r", encoding="utf-8") as f:
            d = json.load(f)
            return d if isinstance(d, dict) else {}
    except Exception:
        return {}


def save_conf(d):
    tmp = CONF + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(d, f, indent=2)
    os.replace(tmp, CONF)


def adb_bin():
    return os.environ.get("ADB") or shutil.which("adb") or "adb"


def _env():
    env = os.environ.copy()
    host = load_conf().get("host")
    if host:
        env["ADB_SERVER_SOCKET"] = "tcp:" + host
    return env


def run_adb(args, serial=True, timeout=30, binary=False, stdin=None):
    """Run adb; returns CompletedProcess. Raises EmuError on missing adb or timeout."""
    cmd = [adb_bin()]
    if serial:
        cmd += ["-s", current_serial()]
    cmd += list(args)
    try:
        return subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout,
                              env=_env(), input=stdin, text=not binary,
                              **({} if binary else {"errors": "replace"}))
    except FileNotFoundError:
        raise EmuError("adb is not installed. Run `cc-emu setup` in a terminal tab first.")
    except subprocess.TimeoutExpired:
        raise EmuError("adb timed out after %ss: %s" % (timeout, " ".join(args)[:120]))


def adb_out(args, **kw):
    r = run_adb(args, **kw)
    if r.returncode != 0:
        err = (r.stderr or b"")
        if isinstance(err, bytes):
            err = err.decode("utf-8", "replace")
        out = r.stdout if isinstance(r.stdout, str) else ""
        raise EmuError((err.strip() or out.strip() or "adb failed (%s)" % r.returncode)[:600])
    return r.stdout


def sh(cmd, timeout=30):
    """Run a command in the device shell and return stdout text."""
    r = run_adb(["shell", cmd], timeout=timeout)
    return (r.stdout or "") + (("\n" + r.stderr) if r.stderr and r.returncode != 0 else "")


_dev_cache = {"t": 0.0, "serial": None}


def list_devices():
    r = run_adb(["devices", "-l"], serial=False, timeout=20)
    out = []
    for line in (r.stdout or "").splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and not line.startswith("*"):
            out.append({"serial": parts[0], "state": parts[1], "detail": " ".join(parts[2:])})
    return out


def current_serial():
    pinned = load_conf().get("serial") or os.environ.get("ANDROID_SERIAL")
    if pinned:
        return pinned
    now = time.time()
    if _dev_cache["serial"] and now - _dev_cache["t"] < 5:
        return _dev_cache["serial"]
    devs = [d for d in list_devices() if d["state"] == "device"]
    if not devs:
        raise EmuError("No Android device or emulator connected. Use emu_connect, emu_use_host, or run `cc-emu setup`.")
    if len(devs) > 1:
        raise EmuError("Several devices are connected; pick one with emu_select: " + ", ".join(d["serial"] for d in devs))
    _dev_cache.update(t=now, serial=devs[0]["serial"])
    return devs[0]["serial"]


# ----------------------------------------------------------------------------- screen / coordinates
class Space:
    """Maps coordinates of the last screenshot to device pixels: dev = off + shot * scale."""

    def __init__(self):
        self.sx = self.sy = 1.0
        self.ox = self.oy = 0
        self.dev_w = self.dev_h = 0
        self.shot_w = self.shot_h = 0
        self.valid = False

    def to_dev(self, x, y):
        return int(round(self.ox + x * self.sx)), int(round(self.oy + y * self.sy))

    def to_shot(self, x, y):
        return int(round((x - self.ox) / self.sx)), int(round((y - self.oy) / self.sy))


SPACE = Space()
_last_thumb = {"data": None, "dims": None}
_seq = {"n": 0}


def _png(w, h, rgb):
    stride = w * 3
    raw = b"".join(b"\x00" + rgb[y * stride:(y + 1) * stride] for y in range(h))

    def chunk(t, d):
        c = struct.pack(">I", len(d)) + t + d
        return c + struct.pack(">I", zlib.crc32(t + d) & 0xFFFFFFFF)

    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(raw, 6)) + chunk(b"IEND", b""))


def grab_raw():
    """Full-resolution frame as (w, h, rgba_bytes). Falls back to a PNG passthrough (w, h, None, png)."""
    r = run_adb(["exec-out", "screencap"], binary=True, timeout=25)
    data = r.stdout or b""
    if r.returncode == 0 and len(data) > 16:
        w, h, fmt = struct.unpack("<III", data[:12])
        if 0 < w < 20000 and 0 < h < 20000 and fmt == 1:
            hdr = len(data) - w * h * 4
            if hdr in (12, 16):
                return w, h, data[hdr:], None
    r = run_adb(["exec-out", "screencap", "-p"], binary=True, timeout=25)
    png = r.stdout or b""
    if not png.startswith(b"\x89PNG"):
        err = (r.stderr or b"").decode("utf-8", "replace").strip()
        raise EmuError("screencap failed" + (": " + err[:300] if err else ""))
    w, h = struct.unpack(">II", png[16:24])
    return w, h, None, png


def scale_rgba(rgba, w, h, nw, nh):
    """Nearest-neighbour resample of an RGBA buffer, using 32-bit pixels so it stays fast in pure Python."""
    px = memoryview(rgba).cast("I")
    xs = [min(w - 1, int((i + 0.5) * w / nw)) for i in range(nw)]
    ys = [min(h - 1, int((j + 0.5) * h / nh)) for j in range(nh)]
    out = array("I")
    pick = operator.itemgetter(*xs) if nw > 1 else None
    for y in ys:
        row = px[y * w:(y + 1) * w]
        out.extend(pick(row) if pick else (row[xs[0]],))
    return out.tobytes()


def rgba_to_rgb(rgba):
    n = len(rgba) // 4
    rgb = bytearray(n * 3)
    rgb[0::3] = rgba[0::4]
    rgb[1::3] = rgba[1::4]
    rgb[2::3] = rgba[2::4]
    return bytes(rgb)


def next_path(kind, ext):
    _seq["n"] += 1
    d = os.path.join(OUT, kind)
    os.makedirs(d, exist_ok=True)
    return os.path.join(d, "%s_%s_%03d.%s" % (kind.rstrip("s"), time.strftime("%H%M%S"), _seq["n"], ext))


def target_size(cw, ch, max_side):
    long_side = max(cw, ch)
    if max_side and max_side > 0 and long_side > max_side:
        s = max_side / float(long_side)
        return max(1, round(cw * s)), max(1, round(ch * s))
    return cw, ch


def box_reduce(rgba, w, h, k):
    """Average every k*k block (area filter). Pure Python but vectorised with big-integer lanes:
    each byte is widened to a 32-bit lane, the k*k samples are added as one huge integer, and the
    division is a multiply-and-shift. Returns (rgb, w//k, h//k)."""
    wo, ho = w // k, h // k
    n = wo * ho
    rgb = rgba_to_rgb(rgba)
    stride = w * 3
    M = int(round(65536.0 / (k * k)))
    mask = int.from_bytes(b"\xff\x00\x00\x00" * n, "little")
    rows = [b"".join(rgb[(y * k + i) * stride:(y * k + i) * stride + wo * k * 3] for y in range(ho)) for i in range(k)]
    out = bytearray(n * 3)
    lane = bytearray(4 * n)
    for c in range(3):
        acc = 0
        for i in range(k):
            for j in range(k):
                lane[0::4] = rows[i][(j * 3 + c)::(k * 3)]
                acc += int.from_bytes(lane, "little")
        out[c::3] = (((acc * M) >> 16) & mask).to_bytes(4 * n, "little")[0::4]
    return bytes(out), wo, ho


def resize_to_rgb(rgba, cw, ch, max_side):
    """Returns (rgb, out_w, out_h, used_w, used_h); used_* = source pixels the output covers."""
    nw, nh = target_size(cw, ch, max_side)
    if (nw, nh) == (cw, ch):
        return rgba_to_rgb(rgba), cw, ch, cw, ch
    if Image is not None:
        try:
            im = Image.frombuffer("RGBA", (cw, ch), rgba, "raw", "RGBA", 0, 1).convert("RGB")
            res = getattr(getattr(Image, "Resampling", Image), "LANCZOS")
            return im.resize((nw, nh), res).tobytes(), nw, nh, cw, ch
        except Exception:
            pass
    k = max(1, int(max(cw, ch) / float(max(nw, nh)) + 0.5))
    while k > 1 and max(cw, ch) // k < 0.75 * max(nw, nh):
        k -= 1
    if k >= 2 and cw // k >= 8 and ch // k >= 8:
        rgb, wo, ho = box_reduce(rgba, cw, ch, k)
        uw, uh = wo * k, ho * k
        if wo <= nw and ho <= nh:
            return rgb, wo, ho, uw, uh
        nw2, nh2 = target_size(wo, ho, max_side)
        buf = bytearray(4 * wo * ho)
        buf[0::4], buf[1::4], buf[2::4] = rgb[0::3], rgb[1::3], rgb[2::3]
        return rgba_to_rgb(scale_rgba(bytes(buf), wo, ho, nw2, nh2)), nw2, nh2, uw, uh
    return rgba_to_rgb(scale_rgba(rgba, cw, ch, nw, nh)), nw, nh, cw, ch


def window_secure():
    """(focused window name, True/False/None) whether the focused window sets FLAG_SECURE."""
    focus = sh("dumpsys window 2>/dev/null | grep -m1 mCurrentFocus")
    m = re.search(r"Window\{\S+ \S+ ([^}\s]+)\}", focus)
    name = m.group(1) if m else ""
    if not name:
        return "", None
    dump = sh("dumpsys window windows 2>/dev/null", timeout=40)
    for block in dump.split("Window #")[1:]:
        if name in block.split("\n", 1)[0]:
            fl = re.search(r"\bfl=(#?[0-9a-fA-F]{4,8}\b|[A-Z_]+(?: [A-Z_]+)*)", block)
            if not fl:
                return name, None
            text = fl.group(1)
            if text.startswith("#") or re.fullmatch(r"[0-9a-fA-F]{4,8}", text):
                return name, bool(int(text.lstrip("#"), 16) & 0x2000)
            return name, bool(re.search(r"\bSECURE\b", text))
    return name, None


def diagnose_black():
    """Why is the screenshot black? Returns (reason, extra_text)."""
    power = sh("dumpsys power 2>/dev/null | grep -m1 mWakefulness").strip()
    if power and "Awake" not in power:
        return "screen is not awake (%s). Call emu_wake." % power, ""
    kg = sh("dumpsys window 2>/dev/null | grep -E 'isKeyguardShowing|mShowingLockscreen|mDreamingLockscreen' | head -n 4")
    if re.search(r"(isKeyguardShowing|mShowingLockscreen|mDreamingLockscreen)=true", kg):
        return "the device is locked or dreaming. Call emu_wake.", ""
    name, secure = window_secure()
    if secure:
        rows = []
        try:
            rows = ui_rows(40)
        except EmuError:
            pass
        extra = ("UI tree (the screen cannot be captured, so navigate with these centres):\n" + "\n".join(rows)) if rows else \
            "No UI tree available either. Use emu_logcat to follow what the app does."
        return ("the focused window (%s) sets FLAG_SECURE, so Android itself blocks screenshots and recordings. "
                "This tool does not bypass that. For your own app, test a debug build that does not set "
                "WindowManager.LayoutParams.FLAG_SECURE." % name), extra
    if secure is False:
        return ("screen is awake and unlocked and %s does not block capture: the app really is drawing black "
                "(loading, render bug or crashed surface). Check emu_scan_bugs." % (name or "the focused window")), ""
    return "screen is awake and unlocked; could not read the window flags. The app may block capture or draw black.", ""


def screenshot(max_side=1024, region=None, save=True):
    """Returns (png_bytes, info_text, path). Updates the coordinate space used by the input tools."""
    w, h, rgba, png = grab_raw()
    if rgba is None:
        SPACE.__init__()
        SPACE.dev_w, SPACE.dev_h, SPACE.shot_w, SPACE.shot_h, SPACE.valid = w, h, w, h, True
        path = None
        if save:
            path = next_path("shots", "png")
            with open(path, "wb") as f:
                f.write(png)
        return png, "screen %dx%d (full size, coordinates are real pixels)" % (w, h), path
    x0, y0, x1, y1 = 0, 0, w, h
    if region:
        rx0, ry0, rx1, ry1 = region
        a = SPACE.to_dev(min(rx0, rx1), min(ry0, ry1)) if SPACE.valid else (min(rx0, rx1), min(ry0, ry1))
        b = SPACE.to_dev(max(rx0, rx1), max(ry0, ry1)) if SPACE.valid else (max(rx0, rx1), max(ry0, ry1))
        x0, y0 = max(0, min(w - 1, a[0])), max(0, min(h - 1, a[1]))
        x1, y1 = max(x0 + 1, min(w, b[0])), max(y0 + 1, min(h, b[1]))
        if x1 - x0 < 8 or y1 - y0 < 8:
            raise EmuError("region is too small")
        stride = w * 4
        rgba = b"".join(rgba[(y * stride + x0 * 4):(y * stride + x1 * 4)] for y in range(y0, y1))
    cw, ch = x1 - x0, y1 - y0
    rgb, nw, nh, uw, uh = resize_to_rgb(rgba, cw, ch, max_side)
    SPACE.dev_w, SPACE.dev_h, SPACE.shot_w, SPACE.shot_h = w, h, nw, nh
    SPACE.ox, SPACE.oy, SPACE.sx, SPACE.sy, SPACE.valid = x0, y0, uw / float(nw), uh / float(nh), True
    out = _png(nw, nh, rgb)

    # change detection against the previous frame (tiny thumbnail, only when the same area is shown)
    tw = 48 if cw <= ch else 48 * cw // max(ch, 1)
    tw = max(8, min(tw, 120))
    th = max(8, min(120, round(tw * ch / float(cw))))
    thumb = rgba_to_rgb(scale_rgba(rgba, cw, ch, tw, th))
    note = ""
    prev, dims = _last_thumb["data"], _last_thumb["dims"]
    if prev is not None and dims == (tw, th):
        diff = sum(abs(a - b) for a, b in zip(prev, thumb)) / float(len(thumb) * 255)
        note = ", %.1f%% changed since previous screenshot" % (diff * 100)
        if diff == 0:
            note += " (IDENTICAL)"
    _last_thumb["data"], _last_thumb["dims"] = thumb, (tw, th)
    extra = ""
    if max(thumb) < 8:
        try:
            reason, extra = diagnose_black()
        except EmuError:
            reason = "the frame is black"
        note += "; BLACK FRAME: " + reason
    info = "screen %dx%d; image %dx%d%s%s" % (w, h, nw, nh, " (zoomed region)" if region else "", note)
    if extra:
        info += "\n" + extra
    path = None
    if save:
        path = next_path("shots", "png")
        with open(path, "wb") as f:
            f.write(out)
    return out, info, path


def need_space():
    if not SPACE.valid:
        screenshot(save=False)


def pt(x, y, normalized=False):
    need_space()
    if normalized:
        x, y = x * SPACE.shot_w, y * SPACE.shot_h
    dx, dy = SPACE.to_dev(float(x), float(y))
    if not (0 <= dx < max(SPACE.dev_w, 1) and 0 <= dy < max(SPACE.dev_h, 1)):
        raise EmuError("point (%s, %s) is outside the screen (image is %dx%d)" % (x, y, SPACE.shot_w, SPACE.shot_h))
    return dx, dy


# ----------------------------------------------------------------------------- tool results
def T(text):
    return {"type": "text", "text": str(text)[:MAX_TEXT * 2]}


def IMG(png):
    return {"type": "image", "data": base64.b64encode(png).decode("ascii"), "mimeType": "image/png"}


def clip(s, n=MAX_TEXT):
    s = s or ""
    return s if len(s) <= n else "...(%d chars cut)...\n" % (len(s) - n) + s[-n:]


def with_shot(a, lead):
    """Optionally settle and attach a fresh screenshot after an action."""
    res = [T(lead)]
    if a.get("screenshot", True):
        time.sleep(max(0, min(int(a.get("settle_ms", 400)), 10000)) / 1000.0)
        png, info, path = screenshot(int(a.get("max_side", 1024)))
        res[0] = T("%s\n%s%s" % (lead, info, ("\nsaved: " + path) if path else ""))
        res.append(IMG(png))
    return res


# ----------------------------------------------------------------------------- keys / text
KEYS = {"HOME": 3, "BACK": 4, "CALL": 5, "ENDCALL": 6, "UP": 19, "DOWN": 20, "LEFT": 21, "RIGHT": 22, "CENTER": 23,
        "DPAD_UP": 19, "DPAD_DOWN": 20, "DPAD_LEFT": 21, "DPAD_RIGHT": 22, "DPAD_CENTER": 23,
        "VOLUME_UP": 24, "VOLUME_DOWN": 25, "POWER": 26, "CAMERA": 27, "TAB": 61, "SPACE": 62, "ENTER": 66,
        "DEL": 67, "BACKSPACE": 67, "MENU": 82, "SEARCH": 84, "PLAY_PAUSE": 85, "ESCAPE": 111, "ESC": 111,
        "FORWARD_DEL": 112, "PAGE_UP": 92, "PAGE_DOWN": 93, "APP_SWITCH": 187, "RECENTS": 187, "SLEEP": 223,
        "WAKEUP": 224, "BUTTON_A": 96, "BUTTON_B": 97, "BUTTON_X": 99, "BUTTON_Y": 100, "BUTTON_START": 108,
        "BUTTON_SELECT": 109}


def keycode(k):
    k = str(k).strip().upper().replace("KEYCODE_", "")
    if k.isdigit():
        return int(k)
    if k in KEYS:
        return KEYS[k]
    if re.fullmatch(r"[A-Z0-9]", k):
        return "KEYCODE_" + k
    raise EmuError("unknown key %r. Known: %s (or a number / KEYCODE_NAME)" % (k, ", ".join(sorted(KEYS))))


def quote(s):
    return "'" + str(s).replace("'", "'\\''") + "'"


# ----------------------------------------------------------------------------- tools
def t_devices(a):
    devs = list_devices()
    cfg = load_conf()
    head = "adb server: %s | pinned device: %s" % (cfg.get("host") or "local", cfg.get("serial") or "(auto)")
    if not devs:
        return [T(head + "\nNo devices. Ask the user to run `cc-emu setup`, or use emu_connect / emu_use_host.")]
    return [T(head + "\n" + "\n".join("%s  %s  %s" % (d["serial"], d["state"], d["detail"]) for d in devs))]


def t_use_host(a):
    host = str(a.get("host", "")).strip()
    cfg = load_conf()
    if not host:
        cfg.pop("host", None)
        save_conf(cfg)
        return [T("Using the local adb server again.")]
    if ":" not in host:
        host += ":5037"
    cfg["host"] = host
    cfg.pop("serial", None)
    save_conf(cfg)
    _dev_cache["serial"] = None
    return t_devices(a)


def t_connect(a):
    addr = str(a.get("address", "")).strip()
    if not addr:
        raise EmuError("address is required, e.g. 192.168.1.20:5555")
    msgs = []
    if a.get("pairing_code"):
        pa = str(a.get("pair_address") or addr)
        r = run_adb(["pair", pa, str(a["pairing_code"])], serial=False, timeout=30)
        msgs.append((r.stdout + r.stderr).strip())
    r = run_adb(["connect", addr], serial=False, timeout=30)
    msgs.append((r.stdout + r.stderr).strip())
    _dev_cache["serial"] = None
    return [T("\n".join(msgs) + "\n\n" + t_devices(a)[0]["text"])]


def t_select(a):
    s = str(a.get("serial", "")).strip()
    cfg = load_conf()
    if s:
        cfg["serial"] = s
    else:
        cfg.pop("serial", None)
    save_conf(cfg)
    _dev_cache["serial"] = None
    SPACE.__init__()
    return [T("Pinned device: %s" % (s or "(auto)"))]


def foreground():
    out = sh("dumpsys window 2>/dev/null | grep -E 'mCurrentFocus|mFocusedApp' | head -n 4")
    out += sh("dumpsys activity activities 2>/dev/null | grep -E 'topResumedActivity|mResumedActivity' | head -n 2")
    m = re.search(r"([A-Za-z0-9_.]+)/([A-Za-z0-9_.$]+)", out)
    return (m.group(1), m.group(2)) if m else (None, None)


def t_info(a):
    props = {}
    for k in ("ro.product.model", "ro.product.manufacturer", "ro.build.version.release", "ro.build.version.sdk",
              "ro.product.cpu.abi", "ro.kernel.qemu", "ro.hardware"):
        props[k] = sh("getprop " + k).strip()
    wm = sh("wm size; wm density").strip().replace("\n", " | ")
    pkg, act = foreground()
    wake = sh("dumpsys power 2>/dev/null | grep -m1 mWakefulness").strip()
    lines = ["device: %s %s, Android %s (API %s), abi %s%s" % (
        props["ro.product.manufacturer"], props["ro.product.model"], props["ro.build.version.release"],
        props["ro.build.version.sdk"], props["ro.product.cpu.abi"],
        ", emulator" if props["ro.kernel.qemu"] == "1" or "ranchu" in props["ro.hardware"] else ""),
        "display: " + wm, "power: " + (wake or "?"), "foreground: %s/%s" % (pkg, act)]
    if a.get("package"):
        p = str(a["package"])
        pids = sh("pidof %s" % quote(p)).strip()
        lines.append("%s: %s" % (p, ("running, pid " + pids) if pids else "NOT running (crashed, killed or not started)"))
    return [T("\n".join(lines))]


def t_screenshot(a):
    region = a.get("region")
    if region is not None and (not isinstance(region, list) or len(region) != 4):
        raise EmuError("region must be [x1, y1, x2, y2] in the last screenshot's pixel space")
    png, info, path = screenshot(int(a.get("max_side", 1024)), region)
    return [T(info + ("\nsaved: " + path if path else "")), IMG(png)]


def t_tap(a):
    x, y = pt(a["x"], a["y"], a.get("normalized", False))
    n = max(1, min(int(a.get("count", 1)), 200))
    gap = max(0, int(a.get("interval_ms", 120))) / 1000.0
    if n == 1:
        sh("input tap %d %d" % (x, y))
    else:
        sh("i=0; while [ $i -lt %d ]; do input tap %d %d; sleep %.2f; i=$((i+1)); done" % (n, x, y, gap),
           timeout=60 + int(n * (gap + 0.5)))
    return with_shot(a, "tapped (%s, %s) x%d -> device (%d, %d)" % (a["x"], a["y"], n, x, y))


def t_long_press(a):
    x, y = pt(a["x"], a["y"], a.get("normalized", False))
    ms = max(100, min(int(a.get("duration_ms", 800)), 10000))
    sh("input swipe %d %d %d %d %d" % (x, y, x, y, ms), timeout=30)
    return with_shot(a, "long-pressed (%s, %s) for %d ms" % (a["x"], a["y"], ms))


def t_swipe(a):
    nrm = a.get("normalized", False)
    x1, y1 = pt(a["x1"], a["y1"], nrm)
    x2, y2 = pt(a["x2"], a["y2"], nrm)
    ms = max(50, min(int(a.get("duration_ms", 300)), 10000))
    sh("input swipe %d %d %d %d %d" % (x1, y1, x2, y2, ms), timeout=30)
    return with_shot(a, "swiped (%s,%s) -> (%s,%s) in %d ms" % (a["x1"], a["y1"], a["x2"], a["y2"], ms))


def t_key(a):
    codes = a.get("keys") or [a.get("key")]
    if not codes or codes == [None]:
        raise EmuError("key is required, e.g. BACK, HOME, ENTER")
    cmds = ["input keyevent %s" % keycode(k) for k in codes]
    sh("; ".join(cmds))
    return with_shot(a, "pressed " + ", ".join(str(k) for k in codes))


ADBKB_PKG = "com.android.adbkeyboard"
ADBKB_IME = ADBKB_PKG + "/.AdbIME"
ADBKB_URL = "https://raw.githubusercontent.com/senzhk/ADBKeyBoard/master/ADBKeyboard.apk"
ADBKB_SHA256 = "e698adea5633135a067b038f9a0cf41baa4de09888713a81593fb2b9682cdc59"


def kb_apk():
    return os.path.join(OUT, "ADBKeyboard.apk")


def kb_installed():
    return ADBKB_PKG in sh("pm list packages " + ADBKB_PKG)


def kb_active():
    return ADBKB_IME in sh("settings get secure default_input_method")


def kb_activate():
    cur = sh("settings get secure default_input_method").strip()
    if cur and "null" not in cur and ADBKB_PKG not in cur and "\n" not in cur:
        cfg = load_conf()
        cfg["prev_ime"] = cur
        save_conf(cfg)
    sh("ime enable %s; ime set %s" % (ADBKB_IME, ADBKB_IME))


def kb_fetch(force=False):
    """Download ADBKeyboard (GPL-2.0, third party) after the user agreed; the SHA-256 is pinned."""
    dst = kb_apk()
    if os.path.isfile(dst) and not force:
        return dst
    import urllib.request
    os.makedirs(OUT, exist_ok=True)
    with urllib.request.urlopen(ADBKB_URL, timeout=60) as r:
        data = r.read(2_000_000)
    if hashlib.sha256(data).hexdigest() != ADBKB_SHA256:
        raise EmuError("ADBKeyboard.apk does not match the pinned SHA-256 (the upstream file changed). Not installing it.")
    with open(dst, "wb") as f:
        f.write(data)
    return dst


def t_keyboard(a):
    act = str(a.get("action", "status")).lower()
    if act == "status":
        inst = kb_installed()
        return [T("ADBKeyboard (Unicode / emoji typing): %s, %s.\nIf missing, the user runs `cc-emu keyboard` once (it asks before downloading)."
                  % ("installed" if inst else "not installed", "active" if inst and kb_active() else "not active"))]
    if act == "install":
        if not os.path.isfile(kb_apk()):
            raise EmuError("ADBKeyboard.apk has not been downloaded yet. Ask the user to run `cc-emu keyboard` (it asks for consent first).")
        r = run_adb(["install", "-r", kb_apk()], timeout=120)
        if "Success" not in (r.stdout + r.stderr):
            raise EmuError("install failed: " + (r.stdout + r.stderr)[-300:])
        kb_activate()
        return [T("ADBKeyboard installed and set as the input method.")]
    if act == "enable":
        if not kb_installed():
            raise EmuError("ADBKeyboard is not installed on this device (emu_keyboard action=install, or `cc-emu keyboard`).")
        kb_activate()
        return [T("ADBKeyboard is the active input method.")]
    if act == "restore":
        prev = load_conf().get("prev_ime")
        if not prev:
            sh("ime reset")
            return [T("Input method reset to the default.")]
        sh("ime set " + quote(prev))
        return [T("Input method restored: " + prev)]
    raise EmuError("action: status, install, enable, restore")


def t_text(a):
    s = str(a.get("text", ""))
    if not s:
        raise EmuError("text is required")
    if all(ord(ch) < 127 for ch in s) and not a.get("force_ime"):
        sh("input text %s" % quote(s.replace(" ", "%s")))
    else:
        if not kb_installed():
            raise EmuError("This text has non-ASCII characters (accents, CJK, emoji), which `input text` cannot type. "
                           "Install the helper keyboard once: ask the user to run `cc-emu keyboard` "
                           "(it asks before downloading ADBKeyboard), then try again.")
        if not kb_active():
            kb_activate()
            time.sleep(0.6)
        b64 = base64.b64encode(s.encode("utf-8")).decode("ascii")
        out = sh("am broadcast -a ADB_INPUT_B64 --es msg %s" % b64)
        if "Broadcast completed" not in out:
            raise EmuError("keyboard broadcast failed: " + out.strip()[:200])
        time.sleep(0.3)
    if a.get("enter"):
        sh("input keyevent 66")
    return with_shot(a, "typed %d characters%s" % (len(s), "" if all(ord(c) < 127 for c in s) else " (through ADBKeyboard; a text field must be focused)"))


def t_actions(a):
    steps = a.get("steps")
    if not isinstance(steps, list) or not steps:
        raise EmuError("steps must be a non-empty list")
    need_space()
    cmds, total_wait = [], 0.0
    for i, s in enumerate(steps[:60]):
        k = str(s.get("type", "")).lower()
        nrm = s.get("normalized", a.get("normalized", False))
        if k == "tap":
            x, y = pt(s["x"], s["y"], nrm)
            cmds.append("input tap %d %d" % (x, y))
        elif k in ("swipe", "drag"):
            x1, y1 = pt(s["x1"], s["y1"], nrm)
            x2, y2 = pt(s["x2"], s["y2"], nrm)
            cmds.append("input swipe %d %d %d %d %d" % (x1, y1, x2, y2, max(50, int(s.get("duration_ms", 300)))))
        elif k in ("long_press", "hold"):
            x, y = pt(s["x"], s["y"], nrm)
            cmds.append("input swipe %d %d %d %d %d" % (x, y, x, y, max(100, int(s.get("duration_ms", 800)))))
        elif k == "key":
            cmds.append("input keyevent %s" % keycode(s["key"]))
        elif k == "text":
            cmds.append("input text %s" % quote(str(s["text"]).replace(" ", "%s")))
        elif k in ("wait", "sleep"):
            ms = max(0, min(int(s.get("ms", 500)), 10000))
            total_wait += ms / 1000.0
            cmds.append("sleep %.3f" % (ms / 1000.0))
        else:
            raise EmuError("step %d: unknown type %r (tap, swipe, long_press, key, text, wait)" % (i, k))
    sh("; ".join(cmds), timeout=45 + int(total_wait) + len(cmds) * 2)
    return with_shot(a, "ran %d step(s)" % len(cmds))


# ---- multi-touch (pinch, two-finger gestures) through the kernel input device ----
_touch = {"info": None}


def parse_touch(text):
    devs, cur, section = [], None, None
    for line in text.splitlines():
        m = re.match(r"add device \d+:\s*(\S+)", line)
        if m:
            cur = {"path": m.group(1), "name": "", "abs": {}, "keys": set()}
            devs.append(cur)
            section = None
            continue
        if cur is None:
            continue
        m = re.match(r'\s*name:\s*"(.*)"', line)
        if m:
            cur["name"] = m.group(1)
            continue
        m = re.match(r"\s*([A-Z_]+)\s*\(([0-9a-fA-F]{4})\):(.*)$", line)
        if m:
            section, rest = m.group(1), m.group(3)
        else:
            rest = line
            if re.match(r"\s*[a-z ]+:\s*$", line):
                section = None
        if section == "ABS":
            for mm in re.finditer(r"([0-9a-fA-F]{4})\s*:\s*value\s+-?\d+,\s*min\s+(-?\d+),\s*max\s+(-?\d+)", rest):
                cur["abs"][int(mm.group(1), 16)] = (int(mm.group(2)), int(mm.group(3)))
        elif section == "KEY":
            for mm in re.finditer(r"\b([0-9a-fA-F]{4})\b", rest):
                cur["keys"].add(int(mm.group(1), 16))
    best = None
    for d in devs:
        ab = d["abs"]
        if 0x35 in ab and 0x36 in ab:
            score = (0x2f in ab) + (0x39 in ab) + (330 in d["keys"])
            if best is None or score > best[0]:
                best = (score, d)
    if not best:
        return None
    d = best[1]
    ab = d["abs"]
    return {"path": d["path"], "name": d["name"], "x": ab[0x35], "y": ab[0x36], "slot": 0x2f in ab,
            "tid": 0x39 in ab, "btn": 330 in d["keys"], "pressure": ab.get(0x3a), "major": ab.get(0x30)}


def touch_info(refresh=False):
    if _touch["info"] and not refresh:
        return _touch["info"]
    info = parse_touch(sh("getevent -p 2>&1", timeout=20))
    if not info:
        raise EmuError("No multi-touch input device found with `getevent -p` (adb shell may not be allowed to read /dev/input on this device).")
    _touch["info"] = info
    return info


def display_rotation():
    out = sh("dumpsys input 2>/dev/null | grep -m1 -E 'SurfaceOrientation'")
    m = re.search(r"SurfaceOrientation:\s*(\d)", out)
    if m:
        return int(m.group(1))
    out = sh("dumpsys window displays 2>/dev/null | grep -m1 -oE 'mCurrentRotation=ROTATION_[0-9]+|rotation=[0-9]'")
    m = re.search(r"(\d+)$", out.strip())
    return (int(m.group(1)) // 90 if m and int(m.group(1)) > 3 else int(m.group(1))) if m else 0


def to_raw(dx, dy, rot, info):
    """Display pixel -> raw touch-panel units (the panel is always in the natural orientation)."""
    dw, dh = SPACE.dev_w, SPACE.dev_h
    W, H = (dh, dw) if rot in (1, 3) else (dw, dh)
    if rot == 1:
        nx, ny = W - 1 - dy, dx
    elif rot == 2:
        nx, ny = W - 1 - dx, H - 1 - dy
    elif rot == 3:
        nx, ny = dy, H - 1 - dx
    else:
        nx, ny = dx, dy
    nx, ny = max(0, min(W - 1, nx)), max(0, min(H - 1, ny))
    (x0, x1), (y0, y1) = info["x"], info["y"]
    return int(round(x0 + nx * (x1 - x0) / float(max(W - 1, 1)))), int(round(y0 + ny * (y1 - y0) / float(max(H - 1, 1))))


def multitouch_script(paths, steps, info, rot, tid0):
    """paths: per finger a list of display-pixel points. Returns the shell script text."""
    def at(path, t):
        if len(path) == 1:
            return path[0]
        pos = t * (len(path) - 1)
        i = min(int(pos), len(path) - 2)
        f = pos - i
        return (path[i][0] + (path[i + 1][0] - path[i][0]) * f, path[i][1] + (path[i + 1][1] - path[i][1]) * f)

    dev = info["path"]
    lines = []

    def ev(t, c, v):
        lines.append("sendevent %s %d %d %d" % (dev, t, c, v))

    for st in range(steps + 1):
        t = st / float(steps)
        for f, path in enumerate(paths):
            x, y = to_raw(*at(path, t), rot=rot, info=info)
            if info["slot"]:
                ev(3, 0x2f, f)
                if st == 0 and info["tid"]:
                    ev(3, 0x39, tid0 + f)
            ev(3, 0x35, x)
            ev(3, 0x36, y)
            if st == 0 and info["pressure"]:
                ev(3, 0x3a, max(1, info["pressure"][1] // 2))
            if st == 0 and info["major"]:
                ev(3, 0x30, max(1, info["major"][1] // 10))
            if not info["slot"]:
                ev(0, 2, 0)
        if st == 0 and info["btn"]:
            ev(1, 330, 1)
        ev(0, 0, 0)
    for f in range(len(paths)):
        if info["slot"]:
            ev(3, 0x2f, f)
            ev(3, 0x39, -1)
        else:
            ev(0, 2, 0)
    if info["btn"]:
        ev(1, 330, 0)
    ev(0, 0, 0)
    return "\n".join(lines)


def run_multitouch(paths_shot, duration_ms=500, normalized=False):
    need_space()
    if not 1 <= len(paths_shot) <= 5:
        raise EmuError("1 to 5 fingers")
    info = touch_info()
    rot = display_rotation()
    paths = []
    for p in paths_shot:
        if not isinstance(p, list) or len(p) < 2:
            raise EmuError("every finger needs at least 2 points [[x,y],[x,y],...]")
        paths.append([pt(q[0], q[1], normalized) for q in p])
    steps = max(4, min(30, int(duration_ms) // 40))
    tid0 = 1000 + (_seq["n"] % 50) * 5
    script = multitouch_script(paths, steps, info, rot, tid0)
    out = sh(script + " 2>&1", timeout=60)
    if re.search(r"denied|annot open|an't open|not permitted|No such", out, re.I):
        _touch["info"] = None
        raise EmuError("sendevent was refused on %s: %s. Some devices do not let adb shell write /dev/input; an emulator usually does."
                       % (info["path"], out.strip()[:200]))
    return info, rot, steps


def t_pinch(a):
    cx, cy = float(a["x"]), float(a["y"])
    d0, d1 = float(a.get("start_distance", 80)), float(a.get("end_distance", 300))
    ang = math.radians(float(a.get("angle_deg", 0)))
    dx, dy = math.cos(ang), math.sin(ang)
    mk = lambda d: ((cx - dx * d / 2, cy - dy * d / 2), (cx + dx * d / 2, cy + dy * d / 2))
    (a0, b0), (a1, b1) = mk(d0), mk(d1)
    info, rot, steps = run_multitouch([[list(a0), list(a1)], [list(b0), list(b1)]], int(a.get("duration_ms", 500)), a.get("normalized", False))
    kind = "zoom in (fingers apart)" if d1 > d0 else "zoom out (fingers together)"
    return with_shot(a, "pinch %s at (%s,%s), %s -> %s px, %d steps, panel %s rotation %d" % (kind, a["x"], a["y"], d0, d1, steps, info["name"] or info["path"], rot))


def t_gesture(a):
    fingers = a.get("fingers")
    if not isinstance(fingers, list) or not fingers:
        raise EmuError("fingers must be a list of paths: [[[x,y],[x,y]], [[x,y],[x,y]]]")
    info, rot, steps = run_multitouch(fingers, int(a.get("duration_ms", 500)), a.get("normalized", False))
    return with_shot(a, "%d-finger gesture, %d steps" % (len(fingers), steps))


def t_touch_info(a):
    info = touch_info(refresh=True)
    return [T("multi-touch device: %s (%s)\nx range %s, y range %s, protocol %s, display rotation %d"
              % (info["path"], info["name"], info["x"], info["y"], "B (slots)" if info["slot"] else "A", display_rotation()))]


def t_wait(a):
    ms = max(0, min(int(a.get("ms", 1000)), 30000))
    time.sleep(ms / 1000.0)
    return with_shot(a, "waited %d ms" % ms) if a.get("screenshot") else [T("waited %d ms" % ms)]


def t_launch(a):
    p = str(a.get("package", "")).strip()
    if not re.fullmatch(r"[A-Za-z0-9_.]+", p):
        raise EmuError("package looks invalid: %r" % p)
    if a.get("activity"):
        out = sh("am start -n %s/%s" % (p, quote(a["activity"]).strip("'")))
    else:
        out = sh("monkey -p %s -c android.intent.category.LAUNCHER 1 2>&1" % p)
    if "No activities found" in out or "Error" in out and "Error type" in out:
        raise EmuError("could not launch %s: %s" % (p, out.strip()[:300]))
    time.sleep(max(0, min(int(a.get("wait_ms", 2500)), 20000)) / 1000.0)
    return with_shot(dict(a, settle_ms=0), "launched " + p)


def t_stop_app(a):
    p = str(a.get("package", "")).strip()
    if not re.fullmatch(r"[A-Za-z0-9_.]+", p):
        raise EmuError("package looks invalid")
    sh("am force-stop " + p)
    return [T("force-stopped " + p)]


def t_clear_data(a):
    p = str(a.get("package", "")).strip()
    if not re.fullmatch(r"[A-Za-z0-9_.]+", p):
        raise EmuError("package looks invalid")
    return [T("pm clear %s: %s" % (p, sh("pm clear " + p).strip()))]


def t_install(a):
    path = str(a.get("path", ""))
    if not os.path.isfile(path):
        raise EmuError("file not found: " + path)
    args = ["install", "-r", "-t"]
    if a.get("grant_permissions", True):
        args.append("-g")
    r = run_adb(args + [path], timeout=300)
    out = (r.stdout + r.stderr).strip()
    if "Success" not in out:
        raise EmuError("install failed: " + out[-400:])
    return [T("installed " + os.path.basename(path))]


def t_packages(a):
    out = sh("pm list packages %s" % ("-3" if a.get("third_party", True) else ""))
    names = sorted(l.split(":", 1)[1].strip() for l in out.splitlines() if l.startswith("package:"))
    f = str(a.get("filter", "")).lower()
    if f:
        names = [n for n in names if f in n.lower()]
    return [T("%d packages\n%s" % (len(names), "\n".join(names[:200])))]


def ui_rows(limit=80):
    """Accessible UI elements as text rows, centres in screenshot coordinates. [] when there are none."""
    need_space()
    xml = sh("uiautomator dump /data/local/tmp/cc_ui.xml >/dev/null 2>&1; cat /data/local/tmp/cc_ui.xml", timeout=40)
    if "<hierarchy" not in xml:
        return []
    import xml.etree.ElementTree as ET
    try:
        root = ET.fromstring(xml[xml.index("<hierarchy"):])
    except ET.ParseError as e:
        raise EmuError("could not parse the UI dump: %s" % e)
    rows = []
    for n in root.iter("node"):
        text, desc, rid = n.get("text", ""), n.get("content-desc", ""), n.get("resource-id", "")
        click = n.get("clickable") == "true" or n.get("long-clickable") == "true"
        if not (text or desc or click):
            continue
        m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds", ""))
        if not m:
            continue
        l, t, r, b = (int(v) for v in m.groups())
        cx, cy = SPACE.to_shot((l + r) // 2, (t + b) // 2)
        rows.append("(%d,%d) %s%s%s%s" % (cx, cy, (n.get("class", "").split(".")[-1]),
                                         (" text=%r" % text[:60]) if text else "",
                                         (" desc=%r" % desc[:60]) if desc else "",
                                         (" id=" + rid.split("/")[-1] if rid else "") + (" [clickable]" if click else "")))
    return rows[:limit]


def t_ui_dump(a):
    rows = ui_rows(int(a.get("limit", 80)))
    if not rows:
        return [T("No accessible elements. This looks like a game or a custom-drawn surface (or uiautomator is blocked): use emu_screenshot and tap by coordinates.")]
    return [T("%d elements, centres in screenshot coordinates:\n%s" % (len(rows), "\n".join(rows)))]


def pid_of(pkg):
    return sh("pidof %s" % quote(pkg)).strip().split()


def t_logcat(a):
    lines = max(10, min(int(a.get("lines", 150)), 5000))
    level = str(a.get("level", "W")).upper()[:1] or "W"
    if level not in "VDIWEF":
        level = "W"
    pkg = str(a.get("package", "")).strip()
    cmd = "logcat -d -v threadtime -t %d *:%s" % (lines * (8 if pkg else 1), level)
    if pkg:
        pids = pid_of(pkg)
        if pids:
            cmd = "logcat -d -v threadtime --pid=%s -t %d *:%s" % (pids[0], lines, level)
    out = sh(cmd, timeout=40)
    if a.get("grep"):
        rx = re.compile(str(a["grep"]), re.I)
        out = "\n".join(l for l in out.splitlines() if rx.search(l))
    out = "\n".join(out.splitlines()[-lines:])
    return [T(clip(out) or "(no log lines)")]


def t_logcat_clear(a):
    sh("logcat -c")
    return [T("logcat cleared")]


PATTERNS = [
    ("crash", "App crash (Java exception)", r"FATAL EXCEPTION"),
    ("native", "Native crash (signal / tombstone)", r"Fatal signal \d+|SIGSEGV|SIGABRT|SIGBUS|\*\*\* \*\*\* \*\*\*|backtrace:"),
    ("anr", "ANR (app not responding)", r"ANR in |Application Not Responding|am_anr"),
    ("died", "Process died / force finished", r"Process .* has died|Force finishing activity|has crashed|am_proc_died"),
    ("oom", "Out of memory", r"OutOfMemoryError|lowmemorykiller|Out of memory|Failed to allocate .* bytes"),
    ("engine", "Game engine error (Unity / Unreal / Godot)",
     r"NullReferenceException|UnityException|Unity.*E/|LogOutputDevice: Error|Fatal error:|SCRIPT ERROR|USER ERROR"),
    ("graphics", "Graphics error", r"eglSwapBuffers.*(fail|error)|GL_INVALID|glGetError|VK_ERROR|Vulkan.*ERROR|EGL_BAD_"),
    ("exception", "Other exceptions", r"\b(java|kotlin|android)\.[\w.]+(Exception|Error)\b"),
    ("strict", "StrictMode violation", r"StrictMode policy violation"),
    ("network", "Network errors", r"UnknownHostException|SocketTimeoutException|SSLHandshakeException|ECONNREFUSED"),
    ("jank", "Skipped frames (UI/game stalls)", r"Skipped \d+ frames"),
]


def t_scan_bugs(a):
    pkg = str(a.get("package", "")).strip()
    n = max(200, min(int(a.get("lines", 4000)), 20000))
    raw = sh("logcat -d -v threadtime -t %d" % n, timeout=60).splitlines()
    pids = set(pid_of(pkg)) if pkg else set()
    found = {}
    for i, line in enumerate(raw):
        for key, _title, rx in PATTERNS:
            if not re.search(rx, line):
                continue
            block = raw[max(0, i - 1):i + 12]
            joined = "\n".join(block)
            if pkg and pkg not in joined:
                m = re.match(r"\S+\s+\S+\s+(\d+)\s", line)
                if not (m and m.group(1) in pids):
                    continue
            sig = re.sub(r"\d+", "#", re.sub(r"^\S+\s+\S+\s+\d+\s+\d+\s", "", line))[:140]
            ent = found.setdefault(key, {}).setdefault(sig, {"n": 0, "sample": block})
            ent["n"] += 1
            break
    jank = 0
    for line in raw:
        m = re.search(r"Skipped (\d+) frames", line)
        if m and (not pkg or pkg in line or True):
            jank = max(jank, int(m.group(1)))
    titles = {k: t for k, t, _ in PATTERNS}
    out = []
    serious = 0
    for key, _t, _r in PATTERNS:
        if key not in found:
            continue
        sigs = found[key]
        total = sum(v["n"] for v in sigs.values())
        if key in ("crash", "native", "anr", "died", "oom"):
            serious += total
        out.append("== %s: %d hit(s), %d distinct" % (titles[key], total, len(sigs)))
        for sig, v in sorted(sigs.items(), key=lambda kv: -kv[1]["n"])[:3]:
            out.append("  x%d\n    %s" % (v["n"], "\n    ".join(l[:240] for l in v["sample"][:12 if key in ("crash", "native", "anr") else 4])))
    if pkg:
        out.append("\nprocess %s: %s" % (pkg, ("running, pid " + ",".join(sorted(pids))) if pids else "NOT running"))
    if jank:
        out.append("worst stall: %d skipped frames in one go" % jank)
    if a.get("clear_after"):
        sh("logcat -c")
        out.append("(logcat cleared)")
    head = "%d serious event(s) (crash/ANR/OOM/death)." % serious if out else "No known problem patterns in the last %d log lines." % n
    return [T(head + "\n" + clip("\n".join(out), MAX_TEXT * 2))]


def t_perf(a):
    pkg = str(a.get("package", "")).strip()
    if not pkg:
        pkg, _ = foreground()
    if not pkg:
        raise EmuError("package is required (could not detect the foreground app)")
    lines = ["package: " + pkg]
    pids = pid_of(pkg)
    lines.append("process: " + (("pid " + ",".join(pids)) if pids else "NOT running"))
    mem = sh("dumpsys meminfo %s 2>/dev/null | grep -E 'TOTAL|Native Heap|Java Heap|Graphics' | head -n 6" % quote(pkg))
    lines.append("memory (KB):\n" + (mem.strip() or "  (unavailable)"))
    gfx = sh("dumpsys gfxinfo %s 2>/dev/null | grep -E 'Total frames|Janky|percentile'" % quote(pkg))
    lines.append("frames:\n" + (gfx.strip() or "  (no HWUI stats: engine draws with its own renderer)"))
    top = sh("top -b -n 1 -m 30 2>/dev/null | grep -E 'PID|%s' | head -n 4" % re.escape(pkg))
    if top.strip():
        lines.append("cpu:\n" + top.strip())
    return [T("\n".join(lines))]


def t_record(a):
    secs = max(1, min(int(a.get("seconds", 10)), 60))
    size = str(a.get("size", "")).strip()
    remote = "/sdcard/cc_rec.mp4"
    cmd = "screenrecord --time-limit %d %s %s" % (secs, ("--size " + size) if re.fullmatch(r"\d+x\d+", size) else "", remote)
    run_adb(["shell", cmd], timeout=secs + 40)
    path = next_path("videos", "mp4")
    r = run_adb(["pull", remote, path], timeout=120)
    sh("rm -f " + remote)
    if r.returncode != 0 or not os.path.isfile(path):
        raise EmuError("recording failed: " + (r.stderr or r.stdout)[:300])
    hint = "Extract frames with:  ffmpeg -i %s -vf fps=1 %s_%%03d.jpg   then Read them." % (path, path[:-4])
    return [T("recorded %ds -> %s (%d KB)\n%s" % (secs, path, os.path.getsize(path) // 1024, hint))]


def t_wake(a):
    sh("input keyevent 224; wm dismiss-keyguard 2>/dev/null; input keyevent 82")
    if a.get("stay_awake", True):
        sh("svc power stayon true 2>/dev/null; settings put system screen_off_timeout 1800000 2>/dev/null")
    return with_shot(a, "woke the screen")


def t_rotate(a):
    o = str(a.get("orientation", "")).lower()
    m = {"portrait": 0, "landscape": 1, "reverse_portrait": 2, "reverse_landscape": 3, "auto": None}
    if o not in m:
        raise EmuError("orientation: portrait, landscape, reverse_portrait, reverse_landscape, auto")
    if m[o] is None:
        sh("settings put system accelerometer_rotation 1")
    else:
        sh("settings put system accelerometer_rotation 0; settings put system user_rotation %d" % m[o])
    SPACE.__init__()
    _last_thumb["data"] = None
    time.sleep(1.0)
    return with_shot(a, "orientation -> " + o)


def t_shell(a):
    cmd = str(a.get("command", "")).strip()
    if not cmd:
        raise EmuError("command is required")
    return [T(clip(sh(cmd, timeout=max(5, min(int(a.get("timeout", 60)), 300)))) or "(no output)")]


# ----------------------------------------------------------------------------- bug reports
BUGS = os.path.join(OUT, "bugs")
SEV = ("blocker", "major", "minor", "cosmetic")


def load_bugs():
    p = os.path.join(BUGS, "bugs.jsonl")
    out = []
    if os.path.isfile(p):
        with open(p, "r", encoding="utf-8") as f:
            for line in f:
                try:
                    out.append(json.loads(line))
                except Exception:
                    pass
    return out


def write_summary(bugs):
    order = {s: i for i, s in enumerate(SEV)}
    lines = ["# Bug report", "", "Generated %s. %d bug(s)." % (time.strftime("%Y-%m-%d %H:%M"), len(bugs)), ""]
    for b in sorted(bugs, key=lambda b: (order.get(b["severity"], 9), b["id"])):
        lines += ["## %s [%s] %s" % (b["id"], b["severity"].upper(), b["title"]), "",
                  "- Category: %s" % b.get("category", "-"), "- App: %s" % (b.get("package") or "-"),
                  "- Device: %s" % b.get("device", "-"), "- Time: %s" % b["time"], "", "**Steps**", ""]
        lines += ["%d. %s" % (i + 1, s) for i, s in enumerate(b.get("steps") or ["(none given)"])]
        lines += ["", "**Expected:** %s" % b.get("expected", "-"), "", "**Actual:** %s" % b.get("actual", "-"), ""]
        for key, label in (("screenshot", "Screenshot"), ("logcat", "Log")):
            if b.get(key):
                lines.append("%s: `%s`" % (label, os.path.relpath(b[key], BUGS)))
        lines.append("")
    with open(os.path.join(BUGS, "REPORT.md"), "w", encoding="utf-8") as f:
        f.write("\n".join(lines))


def t_bug_report(a):
    title = str(a.get("title", "")).strip()
    if not title:
        raise EmuError("title is required")
    sev = str(a.get("severity", "major")).lower()
    if sev not in SEV:
        raise EmuError("severity must be one of: " + ", ".join(SEV))
    os.makedirs(BUGS, exist_ok=True)
    bugs = load_bugs()
    for b in bugs:
        if b["title"].strip().lower() == title.lower():
            return [T("Already reported as %s. Not duplicated." % b["id"])]
    bid = "BUG-%03d" % (len(bugs) + 1)
    d = os.path.join(BUGS, bid)
    os.makedirs(d, exist_ok=True)
    rec = {"id": bid, "title": title, "severity": sev, "category": a.get("category", ""),
           "package": a.get("package", ""), "steps": a.get("steps") or [], "expected": a.get("expected", ""),
           "actual": a.get("actual", ""), "time": time.strftime("%Y-%m-%d %H:%M:%S"), "device": ""}
    try:
        rec["device"] = "%s (%s)" % (sh("getprop ro.product.model").strip(), current_serial())
    except EmuError:
        pass
    notes = []
    if a.get("attach_screenshot", True):
        try:
            sp = a.get("screenshot_path")
            dst = os.path.join(d, "screenshot.png")
            if sp and os.path.isfile(sp):
                shutil.copyfile(sp, dst)
            else:
                png, _i, _p = screenshot(save=False)
                with open(dst, "wb") as f:
                    f.write(png)
            rec["screenshot"] = dst
        except Exception as e:
            notes.append("screenshot not attached: %s" % e)
    if a.get("attach_logcat", True):
        try:
            lp = os.path.join(d, "logcat.txt")
            with open(lp, "w", encoding="utf-8") as f:
                f.write(sh("logcat -d -v threadtime -t 300 *:W", timeout=40))
            rec["logcat"] = lp
        except Exception as e:
            notes.append("logcat not attached: %s" % e)
    with open(os.path.join(BUGS, "bugs.jsonl"), "a", encoding="utf-8") as f:
        f.write(json.dumps(rec, ensure_ascii=False) + "\n")
    write_summary(bugs + [rec])
    return [T("Saved %s [%s] %s%s\nReport: %s/REPORT.md. When finished, send it with: cc-send %s"
              % (bid, sev, title, ("\n" + "; ".join(notes)) if notes else "", BUGS, BUGS))]


def t_bug_list(a):
    bugs = load_bugs()
    if not bugs:
        return [T("No bugs reported yet.")]
    return [T("\n".join("%s [%s] %s%s" % (b["id"], b["severity"], b["title"],
                                         (" (" + b["category"] + ")") if b.get("category") else "") for b in bugs))]


# ----------------------------------------------------------------------------- registry
def obj(props, req=()):
    return {"type": "object", "properties": props, "required": list(req)}


S = {"type": "string"}
I = {"type": "integer"}
N = {"type": "number"}
B = {"type": "boolean"}
SHOT = {"screenshot": {"type": "boolean", "description": "Return a screenshot after the action (default true)"},
        "settle_ms": {"type": "integer", "description": "Wait before the screenshot, default 400"}}
XY = {"x": N, "y": N, "normalized": {"type": "boolean", "description": "x,y are 0..1 fractions of the screenshot instead of pixels"}}

TOOLS = [
    ("emu_devices", "List connected Android devices / emulators and which adb server is used.", obj({}), t_devices),
    ("emu_use_host", "Use an adb server on another machine (for example the computer running Android Studio's emulator, started with `adb -a nodaemon server`). Empty host switches back to local.",
     obj({"host": {"type": "string", "description": "ip or ip:port (default port 5037)"}}), t_use_host),
    ("emu_connect", "adb connect to host:port (cloud emulator, redroid, device with TCP debugging). Optionally pair first with a pairing code.",
     obj({"address": S, "pairing_code": S, "pair_address": S}, ["address"]), t_connect),
    ("emu_select", "Pin one device by serial when several are connected. Empty serial = auto.", obj({"serial": S}), t_select),
    ("emu_info", "Device model, Android version, resolution, power state, foreground app; optionally whether a package is running.",
     obj({"package": S}), t_info),
    ("emu_screenshot", "Take a screenshot you can see. Sets the coordinate space for tap/swipe. region=[x1,y1,x2,y2] (in the previous screenshot's pixels) zooms into that area at higher detail to read small text.",
     obj({"max_side": {"type": "integer", "description": "Longest side in pixels, default 1024"},
          "region": {"type": "array", "items": N, "description": "[x1,y1,x2,y2] zoom area"}}), t_screenshot),
    ("emu_tap", "Tap (optionally repeatedly, e.g. tapper games). Coordinates are in the last screenshot's pixels.",
     obj(dict(XY, count=I, interval_ms=I, **SHOT), ["x", "y"]), t_tap),
    ("emu_long_press", "Press and hold at a point.", obj(dict(XY, duration_ms=I, **SHOT), ["x", "y"]), t_long_press),
    ("emu_swipe", "Swipe / drag from one point to another (scroll, slingshot, move a piece).",
     obj(dict(x1=N, y1=N, x2=N, y2=N, duration_ms=I, normalized=B, **SHOT), ["x1", "y1", "x2", "y2"]), t_swipe),
    ("emu_key", "Press Android keys: BACK, HOME, ENTER, MENU, APP_SWITCH, VOLUME_UP, DPAD_*, BUTTON_A... Pass key or keys[].",
     obj(dict(key=S, keys={"type": "array", "items": S}, **SHOT)), t_key),
    ("emu_text", "Type text into the focused field. ASCII uses `input text`; accents, CJK and emoji go through the ADBKeyboard helper (user runs `cc-emu keyboard` once).",
     obj(dict(text=S, enter=B, force_ime=B, **SHOT), ["text"]), t_text),
    ("emu_keyboard", "Status / install / enable / restore of the ADBKeyboard helper used for Unicode typing.",
     obj({"action": {"type": "string", "enum": ["status", "install", "enable", "restore"]}}), t_keyboard),
    ("emu_pinch", "Two-finger pinch/zoom at a point (screenshot coordinates). end_distance > start_distance zooms in, smaller zooms out. angle_deg 0 = fingers side by side, 90 = stacked.",
     obj(dict(x=N, y=N, start_distance=N, end_distance=N, angle_deg=N, duration_ms=I, normalized=B, **SHOT), ["x", "y"]), t_pinch),
    ("emu_gesture", "Multi-finger gesture (1-5 fingers) with custom paths, e.g. two-finger scroll or rotate. fingers: [[[x,y],[x,y],...], ...], one path per finger, points interpolated over duration_ms.",
     obj(dict(fingers={"type": "array", "items": {"type": "array"}}, duration_ms=I, normalized=B, **SHOT), ["fingers"]), t_gesture),
    ("emu_touch_info", "Show the multi-touch input device and display rotation used by emu_pinch / emu_gesture (diagnostics).", obj({}), t_touch_info),
    ("emu_actions", "Run several steps in ONE fast call (for timing-sensitive games). steps: [{type:tap,x,y} | {type:swipe,x1,y1,x2,y2,duration_ms} | {type:long_press,x,y,duration_ms} | {type:key,key} | {type:text,text} | {type:wait,ms}]. Max 60 steps.",
     obj(dict(steps={"type": "array", "items": {"type": "object"}}, normalized=B, **SHOT), ["steps"]), t_actions),
    ("emu_wait", "Wait (ms, up to 30000), optionally with a screenshot afterwards.", obj(dict(ms=I, screenshot=B)), t_wait),
    ("emu_launch", "Start an app by package name (optionally a specific activity).",
     obj(dict(package=S, activity=S, wait_ms=I, **SHOT), ["package"]), t_launch),
    ("emu_stop_app", "Force-stop an app.", obj({"package": S}, ["package"]), t_stop_app),
    ("emu_clear_data", "Erase an app's data (fresh install state). Destructive: only for the app under test.", obj({"package": S}, ["package"]), t_clear_data),
    ("emu_install", "Install an APK from a path inside Linux (replaces an existing install, grants permissions).",
     obj({"path": S, "grant_permissions": B}, ["path"]), t_install),
    ("emu_packages", "List installed packages (third-party by default), optionally filtered.", obj({"filter": S, "third_party": B}), t_packages),
    ("emu_ui_dump", "List on-screen UI elements (text, ids, clickable) with centre coordinates. Empty for most games.", obj({"limit": I}), t_ui_dump),
    ("emu_logcat", "Read recent logcat. level V/D/I/W/E/F, package, grep regex.", obj({"lines": I, "level": S, "package": S, "grep": S}), t_logcat),
    ("emu_logcat_clear", "Clear logcat so the next scan only sees new events.", obj({}), t_logcat_clear),
    ("emu_scan_bugs", "Scan logcat for crashes, ANRs, native signals, OOM, engine errors, graphics errors, network errors and frame stalls. Pass the package to filter.",
     obj({"package": S, "lines": I, "clear_after": B}), t_scan_bugs),
    ("emu_perf", "Memory, frame stats (jank) and CPU of an app. Defaults to the foreground app.", obj({"package": S}), t_perf),
    ("emu_record", "Record the screen (1-60 s) to an mp4 under /root/emu/videos.", obj({"seconds": I, "size": S}), t_record),
    ("emu_wake", "Wake and unlock the screen, keep it on.", obj(dict(stay_awake=B, **SHOT)), t_wake),
    ("emu_rotate", "Set orientation: portrait, landscape, reverse_portrait, reverse_landscape, auto.", obj(dict(orientation=S, **SHOT), ["orientation"]), t_rotate),
    ("emu_shell", "Run any `adb shell` command (power tool).", obj({"command": S, "timeout": I}, ["command"]), t_shell),
    ("emu_bug_report", "Save a confirmed bug with steps, expected, actual, a screenshot and recent logcat to /root/emu/bugs (REPORT.md is regenerated). Duplicate titles are ignored.",
     obj({"title": S, "severity": {"type": "string", "enum": list(SEV)}, "category": S, "package": S,
          "steps": {"type": "array", "items": S}, "expected": S, "actual": S, "attach_screenshot": B,
          "screenshot_path": S, "attach_logcat": B}, ["title", "actual"]), t_bug_report),
    ("emu_bug_list", "List bugs reported so far.", obj({}), t_bug_list),
]
HANDLERS = {t[0]: t[3] for t in TOOLS}


def tool_specs():
    return [{"name": n, "description": d, "inputSchema": s} for n, d, s, _h in TOOLS]


def call_tool(name, args):
    h = HANDLERS.get(name)
    if not h:
        raise EmuError("unknown tool: " + name)
    return h(args or {})


# ----------------------------------------------------------------------------- MCP stdio loop
def reply(req_id, result=None, error=None):
    m = {"jsonrpc": "2.0", "id": req_id}
    if error is not None:
        m["error"] = error
    else:
        m["result"] = result
    sys.stdout.write(json.dumps(m, ensure_ascii=False) + "\n")
    sys.stdout.flush()


def serve():
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            req = json.loads(line)
        except Exception:
            continue
        method, rid = req.get("method"), req.get("id")
        try:
            if method == "initialize":
                reply(rid, {"protocolVersion": PROTOCOL_VERSION, "capabilities": {"tools": {}},
                            "serverInfo": {"name": "cc-android-emu", "version": "1.0.0"}, "instructions": INSTRUCTIONS})
            elif method == "tools/list":
                reply(rid, {"tools": tool_specs()})
            elif method == "tools/call":
                p = req.get("params") or {}
                try:
                    content = call_tool(str(p.get("name", "")), p.get("arguments") or {})
                    reply(rid, {"content": content, "isError": False})
                except EmuError as e:
                    reply(rid, {"content": [T(str(e))], "isError": True})
                except (KeyError, ValueError, TypeError) as e:
                    reply(rid, {"content": [T("bad arguments: %s %s" % (type(e).__name__, e))], "isError": True})
                except Exception as e:  # keep the server alive
                    reply(rid, {"content": [T("%s: %s" % (type(e).__name__, e))], "isError": True})
            elif method == "ping":
                reply(rid, {})
            elif method == "resources/list":
                reply(rid, {"resources": []})
            elif method == "resources/templates/list":
                reply(rid, {"resourceTemplates": []})
            elif method == "prompts/list":
                reply(rid, {"prompts": []})
            elif rid is not None:
                reply(rid, error={"code": -32601, "message": "method not found: %s" % method})
        except Exception as e:
            if rid is not None:
                reply(rid, error={"code": -32603, "message": str(e)})


# ----------------------------------------------------------------------------- command line (cc-emu)
HELP = """\
cc-emu: Android emulator / device control for Claude Code

  cc-emu setup                 guided setup (installs adb, asks how to reach the emulator or device)
  cc-emu host <ip[:port]>      use the adb server of a computer running the emulator ("cc-emu host -" = local again)
  cc-emu connect <ip:port>     adb connect (cloud emulator, redroid, TCP-debugging device)
  cc-emu pair <ip:port> <code> pair Wireless debugging, then run cc-emu connect
  cc-emu keyboard              install the helper keyboard for accents / CJK / emoji typing (asks first)
  cc-emu touch                 show the multi-touch device used for pinch gestures
  cc-emu devices | use <serial> | info | shot [file] | scan [package] | bugs
  cc-emu mcp                   run the MCP server (the app registers it as the "android-emu" preset)

Emulator on a computer (Android Studio or `emulator -avd NAME`), same Wi-Fi as the phone:
  1. On the computer:   adb kill-server; adb -a nodaemon server
     (listens on the whole network: use a trusted network and stop it afterwards)
  2. Here:              cc-emu host <computer-ip>
  3. Ask Claude:        "play-test com.example.game on the emulator and report bugs"

Bug reports are written to /root/emu/bugs (REPORT.md plus a folder per bug). Send them to the phone: cc-send /root/emu/bugs
"""


def cli(argv):
    cmd = argv[0] if argv else "help"
    rest = argv[1:]
    try:
        if cmd in ("help", "-h", "--help"):
            print(HELP)
        elif cmd == "mcp":
            serve()
        elif cmd == "setup":
            cli_setup()
        elif cmd == "host":
            print(t_use_host({"host": "" if not rest or rest[0] == "-" else rest[0]})[0]["text"])
        elif cmd == "connect":
            print(t_connect({"address": rest[0]})[0]["text"])
        elif cmd == "pair":
            print(t_connect({"address": rest[0], "pairing_code": rest[1], "pair_address": rest[0]})[0]["text"] if len(rest) > 1 else "usage: cc-emu pair <ip:port> <code>")
        elif cmd == "devices":
            print(t_devices({})[0]["text"])
        elif cmd == "use":
            print(t_select({"serial": rest[0] if rest else ""})[0]["text"])
        elif cmd == "info":
            print(t_info({})[0]["text"])
        elif cmd == "shot":
            png, info, path = screenshot(save=True)
            if rest:
                shutil.copyfile(path, rest[0])
                path = rest[0]
            print(info + "\nsaved: " + path)
        elif cmd == "scan":
            print(t_scan_bugs({"package": rest[0] if rest else ""})[0]["text"])
        elif cmd == "bugs":
            print(t_bug_list({})[0]["text"])
        elif cmd == "keyboard":
            cli_keyboard()
        elif cmd == "touch":
            print(t_touch_info({})[0]["text"])
        else:
            print(HELP)
            return 2
    except EmuError as e:
        print("cc-emu: %s" % e, file=sys.stderr)
        return 1
    return 0


def cli_keyboard():
    print("""Unicode typing (accents, CJK, emoji) needs a helper keyboard on the device: ADBKeyboard
(github.com/senzhk/ADBKeyBoard, GPL-2.0, third party, not bundled with this app).
  source : %s
  sha256 : %s  (the download is refused if it differs)
It is installed on the connected emulator/device and set as its input method. Undo: emu_keyboard action=restore.
""" % (ADBKB_URL, ADBKB_SHA256))
    if input("Download and install it now? [y/N] ").strip().lower() != "y":
        print("Skipped.")
        return
    print("downloading...")
    print("saved:", kb_fetch())
    print(t_keyboard({"action": "install"})[0]["text"])


def cli_setup():
    print("== Android emulator setup ==")
    if not shutil.which("adb"):
        print("adb is missing. It is installed by Developer tools > Android emulator, or run cc-adb-setup.")
    print("""
How will the emulator or device be reached?
  1) Emulator on a computer (Android Studio or `emulator -avd`) on the same Wi-Fi
  2) Cloud / Docker emulator or any device with TCP debugging (ip:port)
  3) This phone itself (Wireless debugging)
""")
    c = input("Choose 1, 2 or 3 (empty to skip): ").strip()
    if c == "1":
        print("On the computer run:   adb kill-server ; adb -a nodaemon server")
        h = input("Computer IP (e.g. 192.168.1.20): ").strip()
        if h:
            print(t_use_host({"host": h})[0]["text"])
    elif c == "2":
        a = input("Address host:port (e.g. 203.0.113.5:5555): ").strip()
        if a:
            print(t_connect({"address": a})[0]["text"])
    elif c == "3":
        os.system("cc-adb-setup")
    print("\nCheck:  cc-emu devices     Then add the MCP server: MCP servers > Presets > Android emulator (play-test)")


if __name__ == "__main__":
    if len(sys.argv) > 1 and sys.argv[1] == "--cli":
        sys.exit(cli(sys.argv[2:]))
    serve()
