#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PORT="${PORT:-8080}"
WIDTH="${WIDTH:-1280}"
HEIGHT="${HEIGHT:-800}"
DPI="${DPI:-240}"
FPS="${FPS:-30}"
BITRATE="${BITRATE:-4000000}"
SERIAL="${ADB_SERIAL:-}"
EXTRA_ARGS=("$@")

ADB=(adb)
if [ -n "$SERIAL" ]; then
  ADB=(adb -s "$SERIAL")
fi

echo "[tesdeck] 1/4 Building android-server DEX..."
"$ROOT_DIR/android-server/build.sh"

echo "[tesdeck] 2/4 Building web-client static bundle..."
(cd "$ROOT_DIR/web-client" && npm run build)

echo "[tesdeck] 3/4 Pushing server + web bundle to Android device..."
"${ADB[@]}" wait-for-device
"${ADB[@]}" push "$ROOT_DIR/android-server/build/tesdeck-server.dex" /data/local/tmp/tesdeck-server.dex >/dev/null
"${ADB[@]}" shell "rm -rf /data/local/tmp/tesdeck-web && mkdir -p /data/local/tmp/tesdeck-web"
"${ADB[@]}" push "$ROOT_DIR/web-client/dist/." /data/local/tmp/tesdeck-web/ >/dev/null
"${ADB[@]}" forward "tcp:$PORT" "tcp:$PORT"

cleanup() {
  echo ""
  echo "[tesdeck] Stopping server and cleaning port forward..."
  "${ADB[@]}" shell 'pkill -f "[c]om.tesdeck.server.ServerMain" 2>/dev/null || true' >/dev/null 2>&1 || true
  "${ADB[@]}" forward --remove "tcp:$PORT" >/dev/null 2>&1 || true
}
trap cleanup EXIT INT TERM

echo "[tesdeck] 4/4 Launching tesdeck daemon..."
echo "=========================================================="
echo "  Open in Chrome: http://localhost:$PORT"
echo "  Force WASM test: http://localhost:$PORT/?decoder=wasm"
echo "=========================================================="

"${ADB[@]}" shell \
  "CLASSPATH=/data/local/tmp/tesdeck-server.dex app_process / com.tesdeck.server.ServerMain \
  --port $PORT --width $WIDTH --height $HEIGHT --dpi $DPI --fps $FPS --bitrate $BITRATE \
  --web-dir /data/local/tmp/tesdeck-web ${EXTRA_ARGS[*]:-}"
