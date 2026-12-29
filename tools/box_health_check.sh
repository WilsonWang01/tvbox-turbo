#!/usr/bin/env bash
set -euo pipefail

SERIAL="${1:-}"
ADB=(adb)
if [[ -n "$SERIAL" ]]; then
  ADB+=(-s "$SERIAL")
fi

echo "=== DEVICE ==="
"${ADB[@]}" shell "getprop ro.product.model; getprop ro.product.device; getprop ro.hardware; getprop ro.build.version.release; getprop ro.build.version.sdk; getprop ro.product.cpu.abi"

echo "=== MEMORY & STORAGE ==="
"${ADB[@]}" shell "head -n 5 /proc/meminfo; df /sdcard"

echo "=== TELEMETRY (TvBoxTurbo / Living*) ==="
"${ADB[@]}" shell "logcat -d -s TvBoxTurbo TvBoxTurboTune TvBoxTurboHealth TvBoxTurboBoards LivingTune LivingBoost LivingAtlas | tail -n 60"
