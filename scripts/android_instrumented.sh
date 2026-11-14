#!/usr/bin/env bash
# Runs ./gradlew connectedDebugAndroidTest on the phone, with a live pairing code from flickd.
# Keeps the Flick app installed afterwards, removes only Flick's own test APK, and forgets the
# temporary test device on the desktop. Output: docs/test-results/android-instrumented.txt
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
. "$ROOT/scripts/lib_adb.sh"
pick_serial || exit 1
OUT="$ROOT/docs/test-results/android-instrumented.txt"
if flickd status --json | grep -q '"pairing_active": true'; then
  echo "flickd has a pairing code active (you may be pairing); rerun when you are done." >&2
  exit 1
fi
TMP="$(mktemp)"
flickd pair > "$TMP" 2>&1 &
PAIR_PID=$!
for _ in $(seq 1 20); do grep -q "Manual address" "$TMP" && break; sleep 0.3; done
CODE="$(grep -oE '[0-9]{3} [0-9]{3}' "$TMP" | tr -d ' ')"
ADDR="$(grep -oE 'Manual address for the other device: [0-9.]+:[0-9]+' "$TMP" | awk '{print $NF}')"
HOST="${ADDR%:*}"; PORT="${ADDR#*:}"
"$ADB" -s "$SERIAL" logcat -c
(
  echo "connectedDebugAndroidTest on $SERIAL ($(date -Iseconds)); desktop $HOST:$PORT"
  (cd "$ROOT/android" && ANDROID_SERIAL="$SERIAL" ./gradlew connectedDebugAndroidTest \
     -Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true \
     -Pandroid.testInstrumentationRunnerArguments.flickHost="$HOST" \
     -Pandroid.testInstrumentationRunnerArguments.flickPort="$PORT" \
     -Pandroid.testInstrumentationRunnerArguments.flickCode="$CODE" 2>&1)
  rc=$?
  echo "--- results"
  for f in "$ROOT"/android/app/build/outputs/androidTest-results/connected/debug/*.xml; do
    grep -oE '<testsuite [^>]*>' "$f"; grep -oE '<testcase [^>]*>' "$f"; grep -A3 '<failure' "$f" | head -20
  done
  echo "--- logcat (Flick, AndroidRuntime:E)"
  "$ADB" -s "$SERIAL" logcat -d -s Flick:* AndroidRuntime:E | tail -20
  exit $rc
) > "$OUT" 2>&1
rc=$?
wait $PAIR_PID 2>/dev/null
TEST_ID="$(grep -oE 'instrumented test device [0-9a-f-]{36}' "$OUT" | awk '{print $NF}' | tail -1)"
[ -n "$TEST_ID" ] && flickd forget "$TEST_ID" >/dev/null 2>&1 && echo "forgot test device on desktop: $TEST_ID" >> "$OUT"
"$ADB" -s "$SERIAL" uninstall org.flick.android.test >/dev/null 2>&1 && echo "removed Flick test APK (org.flick.android.test)" >> "$OUT"
rm -f "$TMP"
tail -25 "$OUT"
exit $rc
