#!/usr/bin/env bash
# Records the phone's model, Android version, fingerprint and Wi-Fi address in docs/device.md.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
. "$ROOT/scripts/lib_adb.sh"
pick_serial
a() { "$ADB" -s "$SERIAL" "$@"; }
model="$(a shell getprop ro.product.model | tr -d '\r')"
rel="$(a shell getprop ro.build.version.release | tr -d '\r')"
sdk="$(a shell getprop ro.build.version.sdk | tr -d '\r')"
fp="$(a shell getprop ro.build.fingerprint | tr -d '\r')"
ipline="$(a shell ip addr show wlan0 2>/dev/null | tr -d '\r' | awk '/inet /{print $2}' | head -1)"
phone_net="${ipline%.*}"
lap="$(ip -4 -o addr show scope global | awk '$2 ~ /^wl/ {print $4}' | head -1)"
same="no"
if [ -n "$ipline" ] && [ "${ipline%.*}" = "${lap%.*}" ]; then same="yes (same /24 prefix)"; fi
cat > "$ROOT/docs/device.md" <<MD
# Test device

Recorded by \`scripts/device_info.sh\` on $(date -Iseconds).

| Property | Value |
|---|---|
| adb serial | \`$SERIAL\` |
| ro.product.model | $model |
| ro.build.version.release | $rel (SDK $sdk) |
| ro.build.fingerprint | \`$fp\` |
| wlan0 address | ${ipline:-none (Wi-Fi off?)} |
| Laptop Wi-Fi address | $lap |
| Same Wi-Fi subnet as laptop | $same |

The second Ubuntu machine records its address with \`flickd status\`; see docs/e2e_checklist.md.
MD
cat "$ROOT/docs/device.md"
