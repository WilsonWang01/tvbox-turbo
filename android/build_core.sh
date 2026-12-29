#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/android/build"
JAVA_HOME="${JAVA_HOME:-/usr/local/opt/openjdk@17}"
JAVAC="$JAVA_HOME/bin/javac"
ANDROID_JAR="${ANDROID_JAR:-/usr/local/share/android-commandlinetools/platforms/android-34/android.jar}"

if [[ ! -f "$ANDROID_JAR" ]]; then
  echo "ANDROID_JAR not found at $ANDROID_JAR; pass ANDROID_JAR=/path/to/android.jar" >&2
  exit 1
fi

rm -rf "$OUT" && mkdir -p "$OUT/classes"
SOURCES=()
while IFS= read -r -d '' f; do SOURCES+=("$f"); done < <(find "$ROOT/android/src/main/java" -name "*.java" -print0)

"$JAVAC" --release 8 -cp "$ANDROID_JAR" -d "$OUT/classes" "${SOURCES[@]}"
echo "Compiled ${#SOURCES[@]} source files into $OUT/classes"
