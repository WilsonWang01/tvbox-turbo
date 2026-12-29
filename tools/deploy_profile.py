#!/usr/bin/env python3
"""Safely push a tvbox-turbo profile (and optional hot boards JSON) to /sdcard/ over ADB."""

from __future__ import annotations

import argparse
import os
import subprocess


def run(cmd: list[str]) -> str:
    proc = subprocess.run(cmd, capture_output=True, text=True, check=True)
    return (proc.stdout or "").strip()


def push_and_verify(local_path: str, remote_path: str, serial: str = "") -> None:
    size = os.path.getsize(local_path)
    base = ["adb"] + (["-s", serial] if serial else [])
    run(base + ["push", local_path, remote_path])
    ls_out = run(base + ["shell", f"ls -l {remote_path}"])
    if str(size) not in ls_out:
        raise RuntimeError(f"Size mismatch for {remote_path}: expected {size}, got: {ls_out}")
    print(f"OK {remote_path} ({size} bytes)")


def main() -> None:
    parser = argparse.ArgumentParser(description="Deploy tvbox-turbo profile to Android TV box.")
    parser.add_argument("--profile", required=True, help="Path to profile JSON")
    parser.add_argument("--boards", default="", help="Optional path to hot_boards_box.json")
    parser.add_argument("--serial", default="", help="Optional ADB serial")
    args = parser.parse_args()

    push_and_verify(args.profile, "/sdcard/tvbox_turbo_profile.json", args.serial)
    if args.boards:
        push_and_verify(args.boards, "/sdcard/tvbox_hot_boards.json", args.serial)


if __name__ == "__main__":
    main()
