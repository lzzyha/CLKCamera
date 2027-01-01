#!/usr/bin/env python3
"""SAT 0.6x 探针一键调用。

用法:
  python tools/sat_probe.py                       # 默认 mid 0.6
  python tools/sat_probe.py --zoom 1.0            # 1x 基线
  python tools/sat_probe.py --tag mytest --extra '{"vivo.control.streamsUsage":"[2,1,0]"}'
  python tools/sat_probe.py --settle 8000 --mode both

自动: adb forward -> 取 token -> raw/close -> raw -> 打印 avgY/activePhysicalId
证据落 hal-evidence/<dir>/<tag>.json
"""
import argparse
import json
import os
import re
import subprocess
import sys
import time
import urllib.request

ADB = r"D:\01_Doubao\RemoteCamera\_toolchain\android-sdk\platform-tools\adb.exe"
BASE = "http://127.0.0.1:8765"
EVROOT = r"D:\01_Doubao\RemoteCamera\hal-evidence"


def sh(args):
    env = dict(os.environ, MSYS_NO_PATHCONV="1")
    return subprocess.run([ADB] + args, capture_output=True, text=True,
                          env=env, encoding="utf-8", errors="replace").stdout


def token():
    subprocess.run([ADB, "forward", "tcp:8765", "tcp:8765"],
                   capture_output=True, text=True)
    html = urllib.request.urlopen(BASE + "/ui", timeout=10).read().decode("utf-8", "replace")
    m = re.search(r"token\s*=\s*'([0-9a-f]+)'", html)
    if not m:
        m = re.search(r"token[\"']?\s*[:=]\s*[\"']([0-9a-f]{32,})", html)
    if not m:
        raise SystemExit("token not found in /ui")
    return m.group(1)


def post(path, body, tok, timeout=120):
    req = urllib.request.Request(
        BASE + path, data=json.dumps(body).encode(),
        headers={"Content-Type": "application/json",
                 "Authorization": "Bearer " + tok}, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return json.loads(r.read().decode())
    except urllib.error.HTTPError as e:
        return {"httpError": e.code, "body": e.read().decode("utf-8", "replace")}


def brief(res):
    if not isinstance(res, dict):
        return str(res)[:400]
    s = res.get("sample") or {}
    r = (res.get("result") or {}).get("keys") or {}
    out = {
        "avgY": s.get("avgY"), "minY": s.get("minY"), "maxY": s.get("maxY"),
        "size": s.get("size"), "frames": res.get("framesInWindow"),
        "activePhysicalId": r.get("android.logicalMultiCamera.activePhysicalId"),
        "cropRegion": r.get("android.scaler.cropRegion"),
        "resultZoom": r.get("android.control.zoomRatio"),
        "sessionError": res.get("sessionError"),
        "rejected": res.get("rejected"),
    }
    for k in ("ok", "error", "httpError", "body", "message"):
        if k in res:
            out[k] = res[k]
    return json.dumps({k: v for k, v in out.items() if v not in (None, {}, "")},
                      ensure_ascii=False)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--zoom", default="0.6")
    ap.add_argument("--mode", default="mid")
    ap.add_argument("--camera", default="1")
    ap.add_argument("--settle", default="6000")
    ap.add_argument("--reopen", default="true")
    ap.add_argument("--tag", default=None)
    ap.add_argument("--dir", default="20270101-rootprobe")
    ap.add_argument("--extra", default="{}")
    ap.add_argument("--no-close", action="store_true")
    a = ap.parse_args()

    tok = token()
    if not a.no_close:
        post("/api/v1/debug/sat/raw/close", {}, tok, timeout=30)
        time.sleep(1.5)

    body = {"cameraId": a.camera, "mode": a.mode, "zoom": a.zoom,
            "reopen": a.reopen, "settleMs": a.settle}
    body.update(json.loads(a.extra))
    res = post("/api/v1/debug/sat/raw", body, tok)

    tag = a.tag or ("%s_%s_z%s" % (a.mode, a.camera, a.zoom.replace(".", "")))
    d = os.path.join(EVROOT, a.dir)
    os.makedirs(d, exist_ok=True)
    with open(os.path.join(d, tag + ".json"), "w", encoding="utf-8") as f:
        json.dump({"request": body, "response": res}, f, ensure_ascii=False, indent=2)
    print(brief(res))
    print("saved:", os.path.join(d, tag + ".json"))


if __name__ == "__main__":
    main()
