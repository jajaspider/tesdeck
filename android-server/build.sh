#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JAVA_HOME="${JAVA_HOME:-$HOME/Android/jdk-17}"
ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
ANDROID_JAR="${ANDROID_JAR:-$ANDROID_HOME/platforms/android-35/android.jar}"
D8_BIN="${D8_BIN:-$ANDROID_HOME/build-tools/35.0.0/d8}"

if [ ! -x "$JAVA_HOME/bin/javac" ]; then
  echo "Error: javac not found at $JAVA_HOME/bin/javac" >&2
  exit 1
fi
if [ ! -f "$ANDROID_JAR" ]; then
  echo "Error: android.jar not found at $ANDROID_JAR" >&2
  exit 1
fi
if [ ! -x "$D8_BIN" ]; then
  echo "Error: d8 not found at $D8_BIN" >&2
  exit 1
fi

BUILD_DIR="$SCRIPT_DIR/build"
CLASSES_DIR="$BUILD_DIR/classes"
rm -rf "$BUILD_DIR"
mkdir -p "$CLASSES_DIR"

export PATH="$JAVA_HOME/bin:$PATH"

echo "[build] Compiling Java sources against android-35..."
javac --release 11 \
  -cp "$ANDROID_JAR" \
  -d "$CLASSES_DIR" \
  "$SCRIPT_DIR"/src/com/tesdeck/server/*.java

echo "[build] Dexing with d8 (min-api 30)..."
"$D8_BIN" \
  --min-api 30 \
  --lib "$ANDROID_JAR" \
  --output "$BUILD_DIR" \
  $(find "$CLASSES_DIR" -name "*.class")

mv "$BUILD_DIR/classes.dex" "$BUILD_DIR/tesdeck-server.dex"
ls -lh "$BUILD_DIR/tesdeck-server.dex"
