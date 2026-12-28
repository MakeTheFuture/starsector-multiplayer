#!/usr/bin/env bash
# Starsector + Multiplayer Helper - Fourth Window (Port 19424) - Linux launcher
set -u
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
STARSECTOR_DIR="$(cd "$SCRIPT_DIR/../../../.." && pwd)"
LOG_DIR="$STARSECTOR_DIR/saves/common/Multiplayer/logs/window-4"
mkdir -p "$LOG_DIR"

echo "Starting Multiplayer Helper (Fourth Window, port 19424)..."
chmod +x "$SCRIPT_DIR/start-multiplayer-helper-fourth-window.sh" "$SCRIPT_DIR/multiplayer-helper" 2>/dev/null || true
MP_NO_TERMINAL=1 bash "$SCRIPT_DIR/start-multiplayer-helper-fourth-window.sh" --no-terminal >"$LOG_DIR/multiplayer-helper.log" 2>&1 &
HELPER_PID=$!
trap 'kill "$HELPER_PID" 2>/dev/null || true' EXIT

sleep 1
echo "Launching Starsector with isolated logs in $LOG_DIR..."
cd "$STARSECTOR_DIR" || exit 1
if [ -f "./starsector.sh" ]; then
  sed "s|-Dcom\.fs\.starfarer\.settings\.paths\.logs=\.|-Dcom.fs.starfarer.settings.paths.logs=./saves/common/Multiplayer/logs/window-4|g" ./starsector.sh | sh -s -- "$@"
else
  echo "Could not find starsector.sh in $STARSECTOR_DIR"
  exit 1
fi
