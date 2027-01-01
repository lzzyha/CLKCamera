#!/usr/bin/env python3
"""Recover root + cover-display setup on the folded vivo X Flip.

After a reboot DirtyFrag can end up force-stopped by vivo's power manager (com.vivo.pem).
A stopped package never receives BOOT_COMPLETED, so the exploit never runs, KernelSU never
loads, SuperXflip's service.sh never applies 136 dpi / the rotated lock screen, and - because
the "fold adaptive" whitelist was reset at boot - the cover launcher shows the full-screen
"翻开手机以继续" gate for every third-party app (including DirtyFrag itself).

This script breaks that deadlock without root:
  1. merges all installed packages into the two secure whitelist settings and restarts
     com.vivo.fliplauncher so the cover launcher lets apps start;
  2. opens DirtyFrag on display 1 and taps 运行漏洞利用 -> 确认执行? via uiautomator;
  3. waits for /proc/modules to list kernelsu, then for SuperXflip's service.sh to come up.

Usage:
    python tools/cover_recover.py            # recover
    python tools/cover_recover.py --status   # only print the current state
"""

from __future__ import annotations

import argparse
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

DEFAULT_ADB_CANDIDATES = [
    r"D:\01_Doubao\RemoteCamera\_toolchain\android-sdk\platform-tools\adb.exe",  # CLICK-MB
    r"E:\03_Click_XUAN\toolchain\android-sdk\platform-tools\adb.exe",  # SHCLZD000645L
]
# Shipping identity (spoofpd flavor). The Kotlin namespace is still com.lzzyha.rcam,
# so the activity component is <applicationId>/<namespace>.ui.MainActivity.
PKG = "com.vivo.camera2pd"
ACT = "com.vivo.camera2pd/com.lzzyha.rcam.ui.MainActivity"
COVER = "1"
WHITELIST_KEYS = ("fold_adaptive_screen_app_list", "fold_adaptive_app_not_in_lab")
RUN_TEXT = "运行漏洞利用"
CONFIRM_TEXT = "确认执行"
ROOTED_TEXT = "已提权"


def pick_adb() -> str:
    for candidate in DEFAULT_ADB_CANDIDATES:
        if os.path.exists(candidate):
            return candidate
    return "adb"


def adb(adb_path: str, *args: str, timeout: int = 30, stdin_text: str | None = None) -> str:
    try:
        res = subprocess.run(
            [adb_path, *args], input=stdin_text, capture_output=True, text=True, timeout=timeout,
            env=dict(os.environ, MSYS_NO_PATHCONV="1"),
        )
        return (res.stdout or "") + (res.stderr or "")
    except subprocess.TimeoutExpired:
        return ""


def center(bounds: str) -> tuple[int, int]:
    nums = [int(n) for n in re.findall(r"-?\d+", bounds or "")]
    if len(nums) != 4:
        return (0, 0)
    return ((nums[0] + nums[2]) // 2, (nums[1] + nums[3]) // 2)


def dump_ui(adb_path: str) -> ET.Element | None:
    adb(adb_path, "shell", "uiautomator dump --display %s /sdcard/ui_recover.xml >/dev/null 2>&1" % COVER)
    xml = adb(adb_path, "shell", "cat /sdcard/ui_recover.xml")
    if "<hierarchy" not in xml:
        return None
    try:
        return ET.fromstring(xml)
    except ET.ParseError:
        return None


def find_text(root: ET.Element | None, needle: str):
    if root is None:
        return None
    for node in root.iter("node"):
        if needle in (node.get("text") or ""):
            return node
    return None


def tap_node(adb_path: str, node) -> None:
    x, y = center(node.get("bounds"))
    adb(adb_path, "shell", "input -d %s tap %d %d" % (COVER, x, y))


def merge_whitelist(adb_path: str) -> None:
    # Same merge as SuperXflip's service.sh refresh_apps(), but run through adb shell while
    # root is still missing so DirtyFrag can be launched from the cover screen again.
    script = (
        "packages=$(pm list packages | cut -d: -f2 | sort | tr '\\n' ',' | sed 's/,$//');"
        " for key in %s; do"
        "  existing=$(settings get secure $key); [ \"$existing\" = null ] && existing='';"
        "  merged=$(printf '%%s,%%s' \"$existing\" \"$packages\" | tr ',' '\\n' | sort -u | sed '/^$/d' | tr '\\n' ',' | sed 's/,$//');"
        "  settings put secure $key \"$merged\";"
        " done" % " ".join(WHITELIST_KEYS)
    )
    adb(adb_path, "shell", script, timeout=60)
    # The launcher caches the whitelist; SuperXflip restarts it the same way.
    adb(adb_path, "shell", "am force-stop com.vivo.fliplauncher; sleep 1; am start --display 1 -n com.vivo.fliplauncher/.Launcher >/dev/null 2>&1")


def print_status(adb_path: str) -> bool:
    modules = adb(adb_path, "shell", "cat /proc/modules | grep -c kernelsu")
    rooted = modules.strip() not in ("", "0")
    win = adb(adb_path, "shell", "dumpsys window displays 2>/dev/null | grep -A1 'mDisplayId=1 ' | head -4")
    density = adb(adb_path, "shell", "wm density -d 1; dumpsys window displays 2>/dev/null | grep 'mDisplayId=1' -A1 | grep -o 'base=[0-9x]* [0-9]*dpi'")
    print("kernelsu loaded: %s" % rooted)
    print(density.strip())
    gc = adb(adb_path, "shell", "dumpsys package com.vivo.daemonService | grep -c 'cameraaction.server.CameraActionService'")
    print("daemonService listed (informational): %s" % gc.strip())
    return rooted


def wake_cover(adb_path: str) -> int:
    """Recover a black cover screen: SystemUI can die on an ANR (FlipSystemUIWindow not
    responding), after which the cover keyguard window sits on top and renders black.
    Dismiss the keyguard, kick out SuperXflip's CameraSelector if it grabbed the panel, and
    bring CLKCamera back to the front."""
    adb(adb_path, "shell", "input -d %s keyevent KEYCODE_WAKEUP" % COVER)
    adb(adb_path, "shell", "wm dismiss-keyguard")
    adb(adb_path, "shell", "am force-stop com.superxflip.camera")
    adb(adb_path, "shell", "am force-stop %s" % PKG)
    adb(adb_path, "shell", "am start --display 1 -n %s" % ACT)
    time.sleep(4)
    focus = adb(adb_path, "shell", "dumpsys activity activities | grep topResumedActivity | head -1")
    print(focus.strip())
    return 0 if PKG in focus else 1


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--status", action="store_true")
    parser.add_argument("--wake", action="store_true", help="recover a black cover screen and relaunch CLKCamera")
    parser.add_argument("--timeout", type=int, default=120)
    args = parser.parse_args()
    adb_path = pick_adb()

    if args.status:
        print_status(adb_path)
        return 0
    if args.wake:
        return wake_cover(adb_path)

    if print_status(adb_path):
        print("root already active; nothing to recover")
        return 0

    print("1/3 merging cover whitelist and restarting cover launcher ...")
    adb(adb_path, "shell", "input -d %s keyevent KEYCODE_WAKEUP" % COVER)
    merge_whitelist(adb_path)
    time.sleep(2)

    print("2/3 launching DirtyFrag on the cover screen ...")
    adb(adb_path, "shell", "am start --display 1 -n df.root/.MainActivity >/dev/null 2>&1")
    time.sleep(2.5)

    deadline = time.time() + args.timeout
    tapped_run = False
    tapped_confirm = False
    while time.time() < deadline:
        root = dump_ui(adb_path)
        if find_text(root, ROOTED_TEXT):
            print("DirtyFrag reports root granted")
            break
        confirm = find_text(root, CONFIRM_TEXT)
        if confirm is not None and not tapped_confirm:
            tap_node(adb_path, confirm)
            tapped_confirm = True
            time.sleep(8)
            continue
        run = find_text(root, RUN_TEXT)
        if run is not None and not tapped_run:
            tap_node(adb_path, run)
            tapped_run = True
            time.sleep(1.2)
            continue
        time.sleep(1.5)

    print("3/3 waiting for KernelSU to load ...")
    while time.time() < deadline:
        if adb(adb_path, "shell", "cat /proc/modules | grep -q kernelsu && echo yes").strip() == "yes":
            break
        time.sleep(2)
    time.sleep(12)  # let SuperXflip's service.sh apply density / whitelist / rotate watcher
    rooted = print_status(adb_path)
    if not rooted:
        print("root still not active - open DirtyFrag on the phone and tap 运行漏洞利用 manually")
        return 1
    print("recovered; open the camera app on the cover screen again")
    return 0


if __name__ == "__main__":
    sys.exit(main())
