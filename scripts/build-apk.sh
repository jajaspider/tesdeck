#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export JAVA_HOME="${JAVA_HOME:-$HOME/Android/jdk-17}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
export PATH="$JAVA_HOME/bin:$PATH"

PUBLIC_MODE=0
if [[ "${1:-}" == "--public" ]]; then
  PUBLIC_MODE=1
fi

echo "[tesdeck] 1/2 Building web-client static bundle..."
(cd "$ROOT_DIR/web-client" && npm run build)

if [[ "$PUBLIC_MODE" == "1" ]]; then
  echo "[tesdeck] 2/2 Building clean PUBLIC Android APK (zero local.properties TLS secrets)..."
  (cd "$ROOT_DIR/android-app" && ./gradlew assembleDebug -PtesdeckPublicBuild=true)
  SRC_APK="$ROOT_DIR/android-app/app/build/outputs/apk/debug/app-debug.apk"
  OUT_APK="$ROOT_DIR/tesdeck-v0.2.0-beta-public.apk"
  cp "$SRC_APK" "$OUT_APK"
  ls -lh "$OUT_APK"
  echo "[tesdeck] Public shareable APK ready: $OUT_APK"
else
  echo "[tesdeck] 2/2 Building Android debug APK..."
  (cd "$ROOT_DIR/android-app" && ./gradlew assembleDebug)
  APK="$ROOT_DIR/android-app/app/build/outputs/apk/debug/app-debug.apk"
  ls -lh "$APK"
  echo "[tesdeck] APK ready: $APK"
  echo "[tesdeck] Install via: adb install -r \"$APK\""
fi
