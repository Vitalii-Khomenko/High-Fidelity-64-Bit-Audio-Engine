#!/usr/bin/env bash
# Starts the debug app waiting for a debugger and forwards its JDWP port to
# localhost:8700, for the "Android USB Attach (Java)" launch configuration.
set -euo pipefail
ADB="${ADB:-${ANDROID_HOME:-$HOME/Android/Sdk}/platform-tools/adb}"
PACKAGE="${1:-com.aiproject.musicplayer}"
PORT="${2:-8700}"

state=$("$ADB" get-state 2>&1 || true)
if [[ "$state" != "device" ]]; then
    echo "No authorised device (adb: $state). Unlock the phone and allow USB debugging." >&2
    exit 1
fi
"$ADB" shell am force-stop "$PACKAGE"
"$ADB" forward --remove "tcp:$PORT" 2>/dev/null || true
"$ADB" shell am start -D -n "$PACKAGE/com.aiproject.musicplayer.MainActivity" >/dev/null
pid=""
for _ in $(seq 1 15); do
    pid=$("$ADB" shell pidof -s "$PACKAGE" 2>/dev/null | tr -d '\r' || true)
    [[ -n "$pid" ]] && break
    sleep 1
done
[[ -n "$pid" ]] || { echo "$PACKAGE did not start" >&2; exit 1; }
"$ADB" forward "tcp:$PORT" "jdwp:$pid" >/dev/null
echo "Debugger can attach to localhost:$PORT (pid $pid)"
