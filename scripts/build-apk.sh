#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export JAVA_HOME="${JAVA_HOME:-$HOME/Android/jdk-17}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
export PATH="$JAVA_HOME/bin:$PATH"

echo "[tesdeck] 1/2 Building web-client static bundle..."
(cd "$ROOT_DIR/web-client" && npm run build)

echo "[tesdeck] 2/2 Building Android debug APK..."
(cd "$ROOT_DIR/android-app" && ./gradlew assembleDebug)

APK="$ROOT_DIR/android-app/app/build/outputs/apk/debug/app-debug.apk"
ls -lh "$APK"
echo "[tesdeck] APK ready: $APK"
echo "[tesdeck] Install via: adb install -r \"$APK\""
