#!/usr/bin/env bash
# Builds (unless --no-build) and installs the Flick debug APK on the Galaxy phone with
# `adb -s <serial> install -r`, then checks the installed version with dumpsys.
# Only the Flick package (org.flick.android) is ever installed.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
. "$ROOT/scripts/lib_adb.sh"
pick_serial
PKG=org.flick.android
APK="$ROOT/android/app/build/outputs/apk/debug/app-debug.apk"
if [ "${1:-}" != "--no-build" ]; then
  (cd "$ROOT/android" && ./gradlew -q assembleDebug)
fi
want_name="$(grep -oP 'versionName = "\K[^"]+' "$ROOT/android/app/build.gradle.kts")"
want_code="$(grep -oP 'versionCode = \K[0-9]+' "$ROOT/android/app/build.gradle.kts")"
echo "Installing $PKG $want_name ($want_code) on $SERIAL"
"$ADB" -s "$SERIAL" install -r "$APK"
dump="$("$ADB" -s "$SERIAL" shell dumpsys package "$PKG" | tr -d '\r')"
got_name="$(echo "$dump" | grep -m1 -oP 'versionName=\K\S+')"
got_code="$(echo "$dump" | grep -m1 -oP 'versionCode=\K[0-9]+')"
echo "dumpsys: versionName=$got_name versionCode=$got_code"
if [ "$got_name" != "$want_name" ] || [ "$got_code" != "$want_code" ]; then
  echo "Installed version does not match the build" >&2
  exit 1
fi
echo "OK: installed version matches"
