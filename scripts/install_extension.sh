#!/usr/bin/env bash
# Installs the Flick GNOME Shell extension for the current user (no sudo).
#   scripts/install_extension.sh          build the zip and install it
#   scripts/install_extension.sh --enable  also enable it (it loads after you log out and back in)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
EXT="$ROOT/extension"
cp "$ROOT/protocol/gesture.json" "$EXT/gesture.json"
glib-compile-schemas "$EXT/schemas"
OUTDIR="$ROOT/extension/dist"
mkdir -p "$OUTDIR"
gnome-extensions pack "$EXT" --force --out-dir="$OUTDIR" \
  --extra-source=zone.js --extra-source=dbus.js --extra-source=gesture.json --extra-source=icons \
  --schema=schemas/org.gnome.shell.extensions.flick.gschema.xml
ZIP="$OUTDIR/flick@local.shell-extension.zip"
gnome-extensions install --force "$ZIP"
echo "Installed $ZIP"
if [ "${1:-}" = "--enable" ]; then
  gnome-extensions enable flick@local 2>/dev/null || \
    gsettings set org.gnome.shell enabled-extensions "$(python3 -c "import ast,sys; l=ast.literal_eval(sys.argv[1]); l+=[] if 'flick@local' in l else ['flick@local']; print(l)" "$(gsettings get org.gnome.shell enabled-extensions)")"
  echo "Enabled. On Wayland, log out and back in to load it."
else
  echo "Enable with: gnome-extensions enable flick@local   (then log out and back in on Wayland)"
fi
