#!/usr/bin/env bash
# Installs flickd for the current user and enables it with systemctl --user. No sudo.
#   scripts/install_daemon.sh            install or upgrade, enable and (re)start
#   scripts/install_daemon.sh --uninstall
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PREFIX="$HOME/.local/share/flickd"
VENV="$PREFIX/venv"
UNIT_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"

if [ "${1:-}" = "--uninstall" ]; then
  systemctl --user disable --now flickd.service 2>/dev/null || true
  rm -f "$UNIT_DIR/flickd.service" "$HOME/.local/bin/flickd"
  rm -rf "$PREFIX"
  systemctl --user daemon-reload
  echo "flickd removed. Pairings and keys stay in ~/.config/flickd and the keyring."
  exit 0
fi

python3 -c 'import sys; sys.exit(0 if sys.version_info >= (3, 12) else 1)' \
  || { echo "flickd needs Python 3.12 or later" >&2; exit 1; }
mkdir -p "$PREFIX" "$UNIT_DIR" "$HOME/.local/bin"
if [ ! -x "$VENV/bin/python" ]; then
  if python3 -c 'import ensurepip' 2>/dev/null; then
    python3 -m venv --system-site-packages "$VENV"
  else
    # python3-venv is not installed: create the venv without pip and drive the system pip.
    python3 -m venv --without-pip --system-site-packages "$VENV"
  fi
fi
if [ -x "$VENV/bin/pip" ]; then PIP=("$VENV/bin/pip"); else PIP=(python3 -m pip --python "$VENV/bin/python"); fi
"${PIP[@]}" install --quiet --upgrade "$ROOT/daemon"
cp "$ROOT/daemon/README.md" "$PREFIX/README.md"
ln -sf "$VENV/bin/flickd" "$HOME/.local/bin/flickd"
install -m 0644 "$ROOT/daemon/flickd.service" "$UNIT_DIR/flickd.service"
systemctl --user daemon-reload
systemctl --user enable flickd.service >/dev/null
systemctl --user restart flickd.service
sleep 1
systemctl --user --no-pager --lines=0 status flickd.service | head -3
echo "Installed. Try: flickd status   (logs: journalctl --user -u flickd -f)"
case ":$PATH:" in *":$HOME/.local/bin:"*) ;; *) echo "Note: add ~/.local/bin to PATH to use the flickd command.";; esac
