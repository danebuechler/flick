#!/usr/bin/env bash
# Flick preflight: checks the host toolchain and writes docs/preflight.md.
# Each item is reported as PASS, FAIL or MISSING with the detected version.
# This script never installs anything and never needs sudo.
set -u
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${1:-$ROOT/docs/preflight.md}"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
ADB="$SDK/platform-tools/adb"
[ -x "$ADB" ] || ADB="$(command -v adb || true)"
TARGET_SDK=37

rows=()
fixes=()
row() { rows+=("| $1 | $2 | $3 |"); }

# OS and GNOME
os="$(lsb_release -ds 2>/dev/null || echo unknown)"
case "$os" in *"Ubuntu 24.04"*|*"Ubuntu 26.04"*) row "Ubuntu release" PASS "$os";; *) row "Ubuntu release" FAIL "$os (expected 24.04+)";; esac
gs="$(gnome-shell --version 2>/dev/null || true)"
if [ -n "$gs" ]; then
  major="$(echo "$gs" | grep -oE '[0-9]+' | head -1)"
  if [ "${major:-0}" -ge 46 ]; then row "GNOME Shell" PASS "$gs"; else row "GNOME Shell" FAIL "$gs (need 46+)"; fi
else row "GNOME Shell" MISSING "-"; fi
row "Session type" "$([ "${XDG_SESSION_TYPE:-}" = wayland ] && echo PASS || echo FAIL)" "${XDG_SESSION_TYPE:-unset}"

# Python
py="$(command -v python3.12 || true)"
if [ -n "$py" ]; then row "Python 3.12" PASS "$($py --version)"; else row "Python 3.12" MISSING "not installed"; fi
py3v="$(python3 -c 'import sys;print("%d.%d.%d"%sys.version_info[:3])' 2>/dev/null)"
if python3 -c 'import sys; sys.exit(0 if sys.version_info>=(3,12) else 1)' 2>/dev/null; then
  row "Python >= 3.12 (python3)" PASS "Python $py3v"
else row "Python >= 3.12 (python3)" FAIL "Python ${py3v:-none}"; fi
if python3 -m pip --version >/dev/null 2>&1; then row "pip" PASS "$(python3 -m pip --version | cut -d' ' -f1-2)"; else row "pip" MISSING "-"; fi
if command -v uv >/dev/null; then row "uv" PASS "$(uv --version)"; else row "uv" MISSING "optional (pip is used)"; fi
if python3 -c 'import ensurepip' 2>/dev/null; then row "python3-venv (ensurepip)" PASS "available"
else row "python3-venv (ensurepip)" MISSING "venv works with --without-pip; pip is driven with 'pip --python'"; fi
for mod in cryptography gi; do
  v="$(python3 -c "import $mod;print(getattr($mod,'__version__','present'))" 2>/dev/null)"
  if [ -n "$v" ]; then row "python3 module $mod" PASS "$v"; else row "python3 module $mod" MISSING "-"; fi
done
if python3 -c 'import gi; gi.require_version("Secret","1"); from gi.repository import Secret' 2>/dev/null; then
  row "libsecret GI typelib" PASS "Secret-1"; else row "libsecret GI typelib" MISSING "fallback: encrypted file store"; fi

# Services
a="$(systemctl is-active avahi-daemon 2>/dev/null)"
row "avahi-daemon" "$([ "$a" = active ] && echo PASS || echo FAIL)" "$a ($(avahi-daemon --version 2>/dev/null))"
if [ "$a" != active ]; then fixes+=("sudo systemctl enable --now avahi-daemon"); fi
u="$(systemctl --user is-system-running 2>/dev/null)"
row "systemd --user" "$([ "$u" = running ] || [ "$u" = degraded ] && echo PASS || echo FAIL)" "$u ($(systemctl --version | head -1))"
if command -v openssl >/dev/null; then row "OpenSSL CLI" PASS "$(openssl version | cut -d' ' -f1-2)"; else row "OpenSSL CLI" MISSING "-"; fixes+=("sudo apt install openssl"); fi

# GNOME extension tooling
for t in gjs gnome-extensions; do
  if command -v $t >/dev/null; then row "$t" PASS "$($t --version 2>/dev/null | head -1)"; else row "$t" MISSING "-"; fi
done
if command -v mutter-devkit >/dev/null || [ -x /usr/libexec/mutter-devkit ]; then row "mutter devkit (nested shell)" PASS "mutter-dev-bin $(dpkg-query -W -f='${Version}' mutter-dev-bin 2>/dev/null)"
else row "mutter devkit (nested shell)" MISSING "-"; fixes+=("sudo apt install mutter-dev-bin"); fi

# Java / Android
jv="$(java -version 2>&1 | head -1)"
jmaj="$(echo "$jv" | grep -oE '"[0-9]+' | tr -d '"')"
if [ "${jmaj:-0}" -ge 17 ]; then row "Java 17+" PASS "$jv"; else row "Java 17+" MISSING "${jv:-none}"; fi
if [ -d "$SDK" ]; then row "Android SDK" PASS "$SDK (ANDROID_HOME=${ANDROID_HOME:-unset, defaulted})"; else row "Android SDK" MISSING "$SDK"; fi
if [ -x "$SDK/platform-tools/adb" ]; then row "platform-tools" PASS "$(grep Pkg.Revision "$SDK/platform-tools/source.properties" | cut -d= -f2)"; else row "platform-tools" MISSING "-"; fi
bt="$(ls "$SDK/build-tools" 2>/dev/null | sort -V | tail -1)"
if [ -n "$bt" ]; then row "build-tools" PASS "$(ls "$SDK/build-tools" | tr '\n' ' ')"; else row "build-tools" MISSING "-"; fi
if ls -d "$SDK/platforms/android-$TARGET_SDK"* >/dev/null 2>&1; then row "platform android-$TARGET_SDK (targetSdk)" PASS "$(ls "$SDK/platforms" | tr '\n' ' ')"
else row "platform android-$TARGET_SDK (targetSdk)" MISSING "$(ls "$SDK/platforms" 2>/dev/null | tr '\n' ' ')"; fi
if [ -x "$SDK/cmdline-tools/latest/bin/sdkmanager" ]; then row "cmdline-tools" PASS "$(grep Pkg.Revision "$SDK/cmdline-tools/latest/source.properties" | cut -d= -f2)"; else row "cmdline-tools" MISSING "-"; fi
if ls "$HOME/.gradle/wrapper/dists" 2>/dev/null | grep -q gradle; then row "Gradle distribution (cached)" PASS "$(ls "$HOME/.gradle/wrapper/dists" | grep gradle | tr '\n' ' ')"; else row "Gradle distribution (cached)" MISSING "wrapper downloads it"; fi

# adb
if [ -n "$ADB" ]; then
  row "adb version" PASS "$("$ADB" version | sed -n 2p) ($ADB)"
  devs="$("$ADB" devices -l 2>/dev/null | tail -n +2 | sed '/^$/d')"
  n="$(echo -n "$devs" | grep -c . || true)"
  if [ "$n" = 0 ]; then row "adb devices -l" FAIL "no device attached"
  else
    ok="$(echo "$devs" | grep -c ' device ' || true)"
    row "adb devices -l" "$([ "$ok" -ge 1 ] && echo PASS || echo FAIL)" "$(echo "$devs" | tr '\n' ';' | sed 's/|/\\|/g')"
  fi
else row "adb" MISSING "-"; fi

# git
gn="$(git config --global user.name 2>/dev/null)"; ge="$(git config --global user.email 2>/dev/null)"
row "git" PASS "$(git --version)"
if [ -n "$gn" ] && [ -n "$ge" ]; then row "git config (global user)" PASS "user.name and user.email set"
else row "git config (global user)" MISSING "global identity not set; repo-local identity used for commits"; fi

# Network
wifi="$(nmcli -t -f active,ssid dev wifi 2>/dev/null | grep '^yes' | cut -d: -f2- | head -1)"
ip4="$(ip -4 -o addr show scope global 2>/dev/null | awk '$2 ~ /^wl/ {print $4}' | head -1)"
row "Wi-Fi" "$([ -n "$wifi" ] && echo PASS || echo FAIL)" "SSID ${wifi:-none}, ${ip4:-no wlan address}"

{
  echo "# Preflight"
  echo
  echo "Generated by \`scripts/preflight.sh\` on $(date -Iseconds) on host \`$(hostname)\`."
  echo
  echo "| Item | Result | Version / detail |"
  echo "|---|---|---|"
  printf '%s\n' "${rows[@]}"
  echo
  if [ ${#fixes[@]} -gt 0 ]; then
    echo "## Commands that need sudo"
    echo
    echo '```bash'
    printf '%s\n' "${fixes[@]}"
    echo '```'
  fi
} > "$OUT.tmp"
cat "$OUT.tmp" >&2
# Keep any hand-written notes below the marker.
if [ -f "$OUT" ] && grep -q '^<!-- notes -->' "$OUT"; then
  sed -n '/^<!-- notes -->/,$p' "$OUT" >> "$OUT.tmp"
fi
mv "$OUT.tmp" "$OUT"
