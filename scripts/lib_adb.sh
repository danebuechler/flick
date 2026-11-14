# Sourced by the adb scripts. Picks the Galaxy phone and exports ADB and SERIAL.
# Rules: exactly one device in "device" state, or pick the one whose model starts with SM-.
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
ADB="$SDK/platform-tools/adb"
[ -x "$ADB" ] || ADB="$(command -v adb)"
export ADB

pick_serial() {
  local lines unauthorized ready
  lines="$("$ADB" devices -l | tail -n +2 | sed '/^$/d')"
  unauthorized="$(echo "$lines" | grep -c ' unauthorized' || true)"
  ready="$(echo "$lines" | grep ' device ' || true)"
  if [ -z "$ready" ]; then
    if [ "$unauthorized" -gt 0 ]; then
      echo "Phone is 'unauthorized': accept the USB debugging prompt on the phone, then retry." >&2
    else
      echo "No device in 'device' state. Connect the phone over USB with USB debugging on." >&2
    fi
    return 1
  fi
  if [ "$(echo "$ready" | wc -l)" -eq 1 ]; then
    SERIAL="$(echo "$ready" | awk '{print $1}')"
  else
    SERIAL="$(echo "$ready" | grep -E 'model:SM[-_]' | head -1 | awk '{print $1}')"
    if [ -z "$SERIAL" ]; then echo "Several devices and none is a Galaxy (SM-): $ready" >&2; return 1; fi
  fi
  export SERIAL
}
