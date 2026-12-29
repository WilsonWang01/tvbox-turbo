#!/usr/bin/env python3
"""
Detects Android TV box hardware over ADB (or offline JSON via --dry-run-json),
selects the closest profile in profiles/*.json, and optionally exports a tuned
tvbox_turbo_profile.json ready for deployment to /sdcard/.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
from typing import Dict, List

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PROFILES_DIR = os.path.join(ROOT, "profiles")


def adb_shell(cmd: str, serial: str = "") -> str:
    base = ["adb"]
    if serial:
        base += ["-s", serial]
    base += ["shell", cmd]
    proc = subprocess.run(base, capture_output=True, text=True, timeout=15)
    return (proc.stdout or "").replace("\r", "").strip()


def probe_box(serial: str = "") -> dict:
    model = adb_shell("getprop ro.product.model", serial)
    device = adb_shell("getprop ro.product.device", serial)
    board = adb_shell("getprop ro.product.board", serial)
    hardware = adb_shell("getprop ro.hardware", serial)
    abi = adb_shell("getprop ro.product.cpu.abi", serial)
    api_str = adb_shell("getprop ro.build.version.sdk", serial)
    release = adb_shell("getprop ro.build.version.release", serial)
    meminfo = adb_shell("cat /proc/meminfo | head -n 3", serial)
    net_if = adb_shell("ip addr 2>/dev/null || netcfg 2>/dev/null", serial)
    codecs = adb_shell("grep -iE 'amlogic|rk|hevc|vp9|avc' /etc/media_codecs*.xml 2>/dev/null | head -n 30", serial)

    ram_kb = 0
    m = re.search(r"MemTotal:\s+(\d+)\s*kB", meminfo)
    if m:
        ram_kb = int(m.group(1))
    api = int(api_str) if api_str.isdigit() else 0
    has_eth = bool(re.search(r"\beth0\b.*(UP|LOWER_UP)", net_if))

    return {
        "model": model,
        "device": device,
        "board": board,
        "hardware": hardware,
        "abi": abi,
        "api": api,
        "release": release,
        "ramMB": round(ram_kb / 1024.0) if ram_kb else 0,
        "hasEthernetUp": has_eth,
        "codecHints": [
            c for c in ("hevc", "vp9", "av1", "amlogic")
            if c in (codecs or "").lower()
        ],
    }


def load_profiles() -> List[dict]:
    out = []
    for name in sorted(os.listdir(PROFILES_DIR)):
        if name.endswith(".json"):
            with open(os.path.join(PROFILES_DIR, name), encoding="utf-8") as f:
                out.append(json.load(f))
    return out


def select_profile(info: dict, profiles: List[dict]) -> dict:
    model_tokens = " ".join([
        str(info.get("model") or ""),
        str(info.get("device") or ""),
        str(info.get("board") or ""),
        str(info.get("hardware") or ""),
    ]).lower()
    api = int(info.get("api") or 0)
    ram_mb = int(info.get("ramMB") or 0)

    best = None
    best_score = -999
    for p in profiles:
        m = p.get("match") or {}
        score = 0
        min_api = int(m.get("minApi") or 0)
        max_api = int(m.get("maxApi") or 99)
        if min_api <= api <= max_api:
            score += 40
        else:
            score -= 30

        for kw in m.get("models") or []:
            if kw.lower() in model_tokens:
                score += 60
                break
        for kw in m.get("socs") or []:
            if kw.lower() in model_tokens:
                score += 25
                break

        if p.get("id") == "generic-tvbox-modern" and api >= 29 and ram_mb >= 3072:
            score += 50

        if score > best_score:
            best_score = score
            best = p

    assert best is not None
    result = json.loads(json.dumps(best))
    # Dynamic fine-tuning based on actual probed RAM / ethernet
    if info.get("hasEthernetUp") and result["id"].startswith("phicomm-n1"):
        result["prefetch"]["maxConc"] = min(8, result["prefetch"]["maxConc"])
        result["network"]["hedgeWaitMs"] = min(1800, result["network"]["hedgeWaitMs"])
    if 0 < ram_mb < 1500:
        result["prefetch"]["maxCapMB"] = min(16, result["prefetch"]["maxCapMB"])
        result["prefetch"]["heapPressureUsedMB"] = min(48, result["prefetch"]["heapPressureUsedMB"])
    return result


def main() -> None:
    parser = argparse.ArgumentParser(description="Detect TV box specs and recommend a tvbox-turbo profile.")
    parser.add_argument("--serial", default="", help="Optional ADB serial")
    parser.add_argument("--dry-run-json", default="", help="Read simulated box specs JSON instead of calling ADB")
    parser.add_argument("--out", default="", help="Write generated profile JSON to this path")
    args = parser.parse_args()

    if args.dry_run_json:
        with open(args.dry_run_json, encoding="utf-8") as f:
            info = json.load(f)
    else:
        info = probe_box(args.serial)

    profiles = load_profiles()
    selected = select_profile(info, profiles)

    summary = {
        "detected": info,
        "selectedProfileId": selected["id"],
        "displayName": selected["displayName"],
        "keyParams": {
            "preferHttpDowngrade": selected["network"]["preferHttpDowngrade"],
            "capMB": f"{selected['prefetch']['minCapMB']}..{selected['prefetch']['maxCapMB']}",
            "maxConc": selected["prefetch"]["maxConc"],
            "maxRenderTargetFps": selected["decoder"]["maxRenderTargetFps"],
            "preferTextureViewFor10Bit": selected["decoder"]["preferTextureViewFor10Bit"],
        },
    }
    print(json.dumps(summary, ensure_ascii=False, indent=2))

    if args.out:
        with open(args.out, "w", encoding="utf-8") as f:
            json.dump(selected, f, ensure_ascii=False, indent=2)
        print(f"Wrote profile override -> {args.out}")


if __name__ == "__main__":
    main()
