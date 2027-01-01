#!/usr/bin/env python3
"""Install a debug APK on a vivo / iQOO phone without babysitting the installer.

vivo's "安全守护" intercepts every non-App-Store install and parks the phone on
the PackageInstaller screen ("已了解应用的风险检测结果" checkbox + "继续安装").
`adb install` then blocks until somebody taps those two controls. This helper
runs the install in the background, watches the cover display with uiautomator
and taps the checkbox / confirm button as soon as they show up, so the whole
build -> install cycle stays one command.

Usage:
    python tools/vivo_install.py <apk> [--package com.example.app]

Defaults to the shipping spoofpd build:
    app/build/outputs/apk/spoofpd/debug/app-spoofpd-debug.apk
(applicationId com.vivo.camera2pd — the only identity whose 0.6x ultra-wide works).
"""

from __future__ import annotations

import argparse
import os
import re
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET

HERE = os.path.dirname(os.path.abspath(__file__))
DEFAULT_APK = os.path.join(
    HERE, "..", "app", "build", "outputs", "apk", "spoofpd", "debug", "app-spoofpd-debug.apk"
)
DEFAULT_PACKAGE = "com.vivo.camera2pd"
DEFAULT_ADB_CANDIDATES = [
    r"D:\01_Doubao\RemoteCamera\_toolchain\android-sdk\platform-tools\adb.exe",  # CLICK-MB
    r"E:\03_Click_XUAN\toolchain\android-sdk\platform-tools\adb.exe",  # SHCLZD000645L
]
COVER_DISPLAY = "1"
COVER_SCREENSHOT_ID = "4630946993847360387"

CHECKBOX_TEXT = "已了解应用的风险检测结果"
CONFIRM_TEXTS = ("继续安装", "立即安装", "安装", "确定", "允许")


def pick_adb() -> str:
    for candidate in DEFAULT_ADB_CANDIDATES:
        if os.path.exists(candidate):
            return candidate
    return "adb"


def adb_run(adb: str, *args: str, timeout: int = 25) -> str:
    env = dict(os.environ, MSYS_NO_PATHCONV="1")
    try:
        out = subprocess.run(
            [adb, *args], capture_output=True, text=True, timeout=timeout, env=env
        )
        return (out.stdout or "") + (out.stderr or "")
    except subprocess.TimeoutExpired:
        return ""


def bounds_center(bounds: str) -> tuple[int, int]:
    nums = [int(n) for n in re.findall(r"-?\d+", bounds)]
    if len(nums) != 4:
        return (0, 0)
    x1, y1, x2, y2 = nums
    return ((x1 + x2) // 2, (y1 + y2) // 2)


def dump_ui(adb: str) -> str:
    # Always delete the previous dump first: uiautomator dump fails silently while the UI is
    # animating, and `cat` would otherwise hand back the stale XML from an earlier run.
    adb_run(adb, "shell", "rm -f /sdcard/ui_install.xml; uiautomator dump --display %s /sdcard/ui_install.xml >/dev/null 2>&1" % COVER_DISPLAY)
    return adb_run(adb, "shell", "cat /sdcard/ui_install.xml 2>/dev/null")


def tap(adb: str, x: int, y: int) -> None:
    adb_run(adb, "shell", "input -d %s tap %d %d" % (COVER_DISPLAY, x, y))


def handle_installer_screen(adb: str, xml: str) -> bool:
    """Tap the risk checkbox and the confirm button. Returns True if anything was tapped."""
    if not xml or "<hierarchy" not in xml:
        return False
    try:
        root = ET.fromstring(xml)
    except ET.ParseError:
        return False

    checkbox = None
    confirm = None
    for node in root.iter("node"):
        text = (node.get("text") or "").strip()
        bounds = node.get("bounds") or ""
        if not bounds:
            continue
        if checkbox is None and text.startswith(CHECKBOX_TEXT):
            if node.get("checked") != "true":
                checkbox = bounds_center(bounds)
        elif confirm is None and text in CONFIRM_TEXTS:
            # Prefer an actually clickable node whose own label is the button text.
            if node.get("clickable") == "true" or node.get("text") in ("继续安装", "立即安装"):
                confirm = bounds_center(bounds)

    tapped = False
    if checkbox:
        tap(adb, *checkbox)
        time.sleep(0.6)
        tapped = True
    if confirm:
        # Re-dump is not needed: tapping the checkbox does not move the button.
        tap(adb, *confirm)
        time.sleep(1.0)
        tapped = True
        # Some builds show a second, plain system confirm page right after.
        xml2 = dump_ui(adb)
        for node in ET.fromstring(xml2).iter("node") if "<hierarchy" in xml2 else []:
            text = (node.get("text") or "").strip()
            if text in ("安装", "确定", "允许") and node.get("clickable") == "true":
                tap(adb, *bounds_center(node.get("bounds") or ""))
                time.sleep(1.0)
                break
    return tapped


def last_update_time(adb: str, package: str) -> str:
    out = adb_run(adb, "shell", "dumpsys package %s" % package)
    m = re.search(r"lastUpdateTime=([^\r\n]+)", out)
    return m.group(1).strip() if m else ""


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("apk", nargs="?", default=DEFAULT_APK)
    parser.add_argument("--package", default=DEFAULT_PACKAGE, help="package name, used to verify lastUpdateTime")
    parser.add_argument("--timeout", type=int, default=300, help="seconds to wait for the install")
    args = parser.parse_args()

    apk = os.path.abspath(args.apk)
    if not os.path.exists(apk):
        print("APK not found: %s" % apk)
        return 2
    adb = pick_adb()

    before = last_update_time(adb, args.package) if args.package else ""

    log_path = os.path.join(tempfile.gettempdir(), "vivo_install.log")
    log = open(log_path, "w", encoding="utf-8", errors="ignore")
    print("installing %s ..." % apk)
    proc = subprocess.Popen(
        [adb, "install", "-r", "-t", apk],
        stdout=log, stderr=subprocess.STDOUT,
        env=dict(os.environ, MSYS_NO_PATHCONV="1"),
    )

    deadline = time.time() + args.timeout
    taps = 0
    while proc.poll() is None and time.time() < deadline:
        xml = dump_ui(adb)
        if handle_installer_screen(adb, xml):
            taps += 1
            continue
        time.sleep(1.0)

    if proc.poll() is None:
        proc.kill()
        print("timeout: installer never finished. log: %s" % log_path)
        return 1
    log.close()
    with open(log_path, encoding="utf-8", errors="ignore") as f:
        tail = f.read().strip().splitlines()[-3:]
    print("\n".join(tail))
    if not any("Success" in line for line in tail):
        print("install failed; full log: %s" % log_path)
        return 1

    if args.package:
        after = last_update_time(adb, args.package)
        print("before: %s\nafter : %s" % (before, after))
        if before and before == after:
            print("lastUpdateTime did not change - the same build may already be installed")
    print("done (auto-tapped %d time(s))" % taps)
    return 0


if __name__ == "__main__":
    sys.exit(main())
