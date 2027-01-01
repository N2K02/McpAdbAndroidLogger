#!/usr/bin/env bash
# Executed against the signed, R8-shrunk RELEASE APK on an Android emulator.
# Build+unit-test success cannot detect initializer/Room constructor failures.
set -euo pipefail
: "${APP:?APP required}"
: "${VERSION:?VERSION required}"
APK="${APK_NAME:-$APP-$VERSION}.apk"
test -s "$APK"
PACKAGE="dev.n2k02.mcplogger"
ACTIVITY="$PACKAGE/.MainActivity"
adb install -r "$APK"
mkdir -p ui-tour
# Regression: inspect the actual merged installed manifest, not just source.
# Dependency manifests must not silently reintroduce notification permission.
adb shell dumpsys package "$PACKAGE" > ui-tour/installed-package-permissions.txt
if grep -q 'android.permission.POST_NOTIFICATIONS' ui-tour/installed-package-permissions.txt; then
  echo "::error::Logger must not declare POST_NOTIFICATIONS"
  exit 1
fi
echo 'Signed APK: notification permission absent; foreground and MCP tests run without it'
# A process logs native metadata use once; retain only the boolean marker
# across the existing cold-launch logcat clears, never the feed or user data.
rm -f ui-tour/updater-native-active.txt
for attempt in 1 2 3; do
  adb shell am force-stop "$PACKAGE" || true
  adb logcat -c
  adb shell am start -W -n "$ACTIVITY" | tee "ui-tour/launch-$attempt.txt"
  sleep 4
  PID=$(adb shell pidof "$PACKAGE" | tr -d '\r' || true)
  if [ -z "$PID" ]; then
    echo "::error::Release APK exited during cold-launch attempt $attempt"
    adb logcat -d -b crash -v threadtime | sed -n '/FATAL EXCEPTION/,+85p' | head -90
    echo "----- crash footer -----"
    adb logcat -d -b crash -v threadtime | tail -30
    exit 1
  fi
  if adb logcat -d -b crash -v threadtime | grep -qE "Process: $PACKAGE(,|$)"; then
    echo "::error::Crash logged for app on cold-launch attempt $attempt"
    adb logcat -d -b crash -v threadtime | sed -n '/FATAL EXCEPTION/,+85p' | head -90
    echo "----- crash footer -----"
    adb logcat -d -b crash -v threadtime | tail -30
    exit 1
  fi
  if adb logcat -d -s N2K02Updater | grep -E "Rust metadata (array|object) scan active" >/dev/null; then
    echo 'Signed updater metadata scanner active' > ui-tour/updater-native-active.txt
  fi
  echo "Cold-launch $attempt: app process $PID still running"
done
# The foreground connection must survive the user leaving the app to use
# Claude/ChatGPT. Do this before probing the actual signed APK's MCP server.
adb shell input keyevent KEYCODE_HOME
sleep 3
adb shell pidof "$PACKAGE" | grep -q '[0-9]'
adb shell dumpsys activity services "$PACKAGE" | grep -q "LogMonitorService"
# End-to-end loopback verification against the SIGNED R8-minified APK.
# It must be started by the app's actual foreground service, not a unit-test stub.
adb forward tcp:18765 tcp:8765
python - <<'PY'
import urllib.error
import urllib.request
import json
base = "http://127.0.0.1:18765"
with urllib.request.urlopen(base + "/health", timeout=8) as response:
    data = json.load(response)
    assert data == {"service": "mcp-adb-logger", "status": "ok"}, data
request = urllib.request.Request(
    base + "/mcp",
    method="POST",
    data=json.dumps({"jsonrpc": "2.0", "method": "tools/list", "id": 1}).encode(),
    headers={"Content-Type": "application/json", "Accept": "application/json, text/event-stream"},
)
try:
    urllib.request.urlopen(request, timeout=8)
    raise AssertionError("Unauthenticated MCP tool list was exposed")
except urllib.error.HTTPError as exc:
    assert exc.code == 401, "Unexpected unauthenticated status: " + str(exc.code)
print("Signed APK still hosts authenticated local MCP after Android Home background transition")
PY
adb forward --remove tcp:18765
echo 'Signed minified APK: 3 successful cold launches plus background foreground-service MCP smoke test'
python3 .github/scripts/ui_tour.py "$PACKAGE" .github/scripts/ui_tour.txt
PYTHONPATH=.github/scripts python3 .github/scripts/live_logs.py
PYTHONPATH=.github/scripts python3 -m unittest discover -s .github/scripts -p test_reliability_smoke.py
python3 .github/scripts/test_system_palette.py
python3 .github/scripts/reliability_smoke.py "$PACKAGE"
