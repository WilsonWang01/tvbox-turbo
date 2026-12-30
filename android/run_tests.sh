#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JAVA_HOME="${JAVA_HOME:-/usr/local/opt/openjdk@17}"
JAVAC="$JAVA_HOME/bin/javac"
JAVA="$JAVA_HOME/bin/java"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

"$JAVAC" --release 8 -d "$TMP" \
  "$ROOT/android/src/main/java/io/tvboxturbo/RecoveryPolicy.java" \
  "$ROOT/android/src/main/java/io/tvboxturbo/ThermalFramePolicy.java" \
  "$ROOT/android/src/main/java/io/tvboxturbo/SegmentIntegrity.java" \
  "$ROOT/android/tests/RecoveryPolicyTest.java" \
  "$ROOT/android/tests/ThermalFramePolicyTest.java" \
  "$ROOT/android/tests/SegmentIntegrityTest.java"

"$JAVA" -ea -cp "$TMP" io.tvboxturbo.RecoveryPolicyTest
"$JAVA" -ea -cp "$TMP" io.tvboxturbo.ThermalFramePolicyTest
"$JAVA" -ea -cp "$TMP" io.tvboxturbo.SegmentIntegrityTest
