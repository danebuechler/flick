#!/usr/bin/env bash
# Runs the Flick extension in a nested GNOME Shell (no logout needed), isolated from your session:
# its own D-Bus session bus, dconf database, extension directory and flickd instance.
#
#   scripts/dev_nested_shell.sh            interactive: a mutter devkit window you can use
#   scripts/dev_nested_shell.sh --test     headless automated check, results in
#                                          docs/test-results/extension-nested.txt
#
# The --test run pairs the nested flickd with your real flickd (via your real session bus),
# throws the clipboard through the flick zone, checks it arrives, then forgets the test pairing.
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MODE="${1:-interactive}"
WORK="$(mktemp -d /tmp/flick-nested.XXXXXX)"
OUT="$ROOT/docs/test-results/extension-nested.txt"
FLICKD="$(command -v flickd || echo "$HOME/.local/bin/flickd")"
REAL_BUS="${DBUS_SESSION_BUS_ADDRESS:-}"

glib-compile-schemas "$ROOT/extension/schemas"
cp "$ROOT/protocol/gesture.json" "$ROOT/extension/gesture.json"
mkdir -p "$WORK/data/gnome-shell/extensions" "$WORK/config" "$WORK/flickd"
ln -s "$ROOT/extension" "$WORK/data/gnome-shell/extensions/flick@local"

inner() {
  set -uo pipefail
  gsettings set org.gnome.shell disable-user-extensions false
  gsettings set org.gnome.shell enabled-extensions "['flick@local']"
  gsettings set org.gnome.shell welcome-dialog-last-shown-version '999'
  FLICKD_SECRET_BACKEND=file "$FLICKD" run --home "$WORK/flickd" > "$WORK/flickd.log" 2>&1 &
  FPID=$!
  if [ "$MODE" = "--test" ]; then
    FLICK_EXTENSION_TEST=1 gnome-shell --headless --wayland --no-x11 --virtual-monitor 1600x900 \
      > "$WORK/shell.log" 2>&1 &
  else
    FLICK_EXTENSION_TEST=1 gnome-shell --devkit --wayland > "$WORK/shell.log" 2>&1 &
  fi
  SPID=$!
  if [ "$MODE" != "--test" ]; then
    echo "Nested shell running (log: $WORK/shell.log). Close the devkit window or press Ctrl-C to stop."
    wait $SPID
    kill $FPID 2>/dev/null
    return 0
  fi

  T() { gdbus call --session --dest org.flick.ExtensionTest --object-path /org/flick/ExtensionTest --method "org.flick.ExtensionTest.$@" 2>&1; }
  pass=0; fail=0
  r() { if [ "$1" = PASS ]; then pass=$((pass+1)); else fail=$((fail+1)); fi; echo "[$1] $2"; }
  for _ in $(seq 1 60); do T GetState >/dev/null 2>&1 && break; sleep 0.5; done
  echo "shell: $(gnome-shell --version)"
  info="$(gnome-extensions info flick@local 2>&1)"
  echo "$info" | sed 's/^/  /'
  echo "$info" | grep -qE "State: (ACTIVE|ENABLED)" && r PASS "extension loaded and active in nested shell" || r FAIL "extension not active"
  st="$(T GetState)"
  echo "$st" | grep -q '"daemon":true' && r PASS "extension sees nested flickd over D-Bus" || r FAIL "extension does not see flickd: $st"
  echo "$st" | grep -q '"barrier":true' && r PASS "Meta.Barrier flick zone created" || r FAIL "no barrier"

  sleep 1
  lbl="$(T CodeLabelEllipsized)"; echo "  pairing code label -> $lbl"
  echo "$lbl" | grep -q '"ellipsized":false' && echo "$lbl" | grep -q '324 012' && r PASS "pairing code shows in full in the menu" || r FAIL "pairing code label: $lbl"

  # Pair nested flickd (initiator) with the real flickd (shows the code) over the LAN.
  # Never take over a pairing you are doing yourself: starting a new code replaces yours.
  if DBUS_SESSION_BUS_ADDRESS="$REAL_BUS" "$FLICKD" status --json | grep -q '"pairing_active": true'; then
    r FAIL "your flickd has a pairing code active; rerun after you finish pairing"
    kill $SPID $FPID 2>/dev/null; return 1
  fi
  # The test sends text and a file to your flickd; don't pop them open on your desktop.
  orig_open="$(DBUS_SESSION_BUS_ADDRESS="$REAL_BUS" "$FLICKD" status --json | python3 -c 'import json,sys;print(str(json.load(sys.stdin)["status"]["auto_open"]).lower())')"
  DBUS_SESSION_BUS_ADDRESS="$REAL_BUS" "$FLICKD" config auto_open false >/dev/null
  tmp="$WORK/pair.out"
  DBUS_SESSION_BUS_ADDRESS="$REAL_BUS" "$FLICKD" pair > "$tmp" 2>&1 &
  for _ in $(seq 1 20); do grep -q "Manual address" "$tmp" && break; sleep 0.3; done
  code="$(grep -oE '[0-9]{3} [0-9]{3}' "$tmp" | tr -d ' ')"
  addr="$(grep -oE 'Manual address for the other device: [0-9.]+:[0-9]+' "$tmp" | awk '{print $NF}')"
  "$FLICKD" config name "Nested test shell" >/dev/null
  if "$FLICKD" pair --code "$code" --to "$addr"; then r PASS "nested flickd paired with real flickd"; else r FAIL "pairing"; fi
  sleep 2
  real_id="$(DBUS_SESSION_BUS_ADDRESS="$REAL_BUS" "$FLICKD" status --json | python3 -c 'import json,sys;print(json.load(sys.stdin)["status"]["device_id"])')"
  nested_id="$("$FLICKD" status --json | python3 -c 'import json,sys;print(json.load(sys.stdin)["status"]["device_id"])')"
  for _ in $(seq 1 20); do T GetState | grep -q "\"target\":\"$real_id\"" && break; sleep 0.5; done
  T GetState | grep -q "\"target\":\"$real_id\"" && r PASS "flick target is the real flickd" || r FAIL "target not set: $(T GetState)"

  marker="zone clipboard test $RANDOM$RANDOM"
  T SetClipboard "\"$marker\"" >/dev/null
  res="$(T SimulateFlick 900.0 0.0)"; echo "  slow push 900 px/s -> $res"
  echo "$res" | grep -q "none:below_threshold" && r PASS "push below 1400 px/s does not send" || r FAIL "slow push: $res"
  res="$(T SimulateFlick 2600.0 50.0)"; echo "  fast push at 50 deg -> $res"
  echo "$res" | grep -q "none:below_threshold" && r PASS "push at 50 deg off-normal does not send" || r FAIL "angled push: $res"
  sleep 1.5
  res="$(T SimulateFlick 2600.0 10.0)"; echo "  fast push 2600 px/s at 10 deg -> $res"
  echo "$res" | grep -q "('flick',)" && r PASS "fast push is a flick" || r FAIL "fast push: $res"
  sleep 2
  echo "  last: $(T GetState | grep -oE '"last":"[^"]*"')"
  if DBUS_SESSION_BUS_ADDRESS="$REAL_BUS" "$FLICKD" inbox | grep -q "$marker"; then
    r PASS "flick zone sent the clipboard; real flickd received it"
  else r FAIL "clipboard text did not arrive"; fi

  dragres="$(T SimulateDragOver true)"; echo "  drag over zone -> $dragres"
  echo "$dragres" | grep -q "$real_id" && r PASS "dragging over the zone highlights the online target" || r FAIL "drag highlight"
  T SimulateDragOver false >/dev/null

  # Files copied in a file manager arrive as text/uri-list on the clipboard.
  head -c 300000 /dev/urandom > "$WORK/zone-file-$$.bin"
  want="$(sha256sum "$WORK/zone-file-$$.bin" | awk '{print $1}')"
  printf 'file://%s\r\n' "$WORK/zone-file-$$.bin" > "$WORK/uris"
  DBUS_SESSION_BUS_ADDRESS="$REAL_BUS" "$FLICKD" config auto_accept true >/dev/null
  T SetClipboardUris "\"$(cat "$WORK/uris")\"" >/dev/null
  sleep 1.5
  res="$(T SimulateFlick 3000.0 0.0)"; echo "  flick with a copied file -> $res"
  got=""
  for _ in $(seq 1 30); do
    f="$(DBUS_SESSION_BUS_ADDRESS="$REAL_BUS" "$FLICKD" status --json | python3 -c 'import json,sys;print(json.load(sys.stdin)["status"]["download_dir"])')/zone-file-$$.bin"
    [ -f "$f" ] && got="$(sha256sum "$f" | awk '{print $1}')" && [ "$got" = "$want" ] && break; sleep 0.5
  done
  echo "  sent sha256 $want"; echo "  recv sha256 ${got:-none}"
  [ "$got" = "$want" ] && r PASS "flick zone sent a copied file; SHA-256 matches" || r FAIL "copied file did not arrive intact"
  rm -f "$f"  # test artifact
  dl="$(DBUS_SESSION_BUS_ADDRESS="$REAL_BUS" "$FLICKD" status --json | python3 -c 'import json,sys;print(json.load(sys.stdin)["status"]["download_dir"])')"
  last() { for _ in $(seq 1 40); do v="$(T LastResult)"; echo "$v" | grep -q "pending" || { echo "$v"; return; }; sleep 0.25; done; echo "$v"; }
  inbox() { DBUS_SESSION_BUS_ADDRESS="$REAL_BUS" "$FLICKD" inbox; }

  # A link highlighted long ago must not beat something copied afterwards (the "always sends a
  # GitHub page" bug), and a newer highlight must beat an older copy.
  stale="https://github.com/stale-highlight-$RANDOM"
  fresh="fresh copy $RANDOM$RANDOM"
  T SetPrimary "\"$stale\"" >/dev/null; sleep 0.3
  T SetClipboard "\"$fresh\"" >/dev/null; sleep 1.5
  T SimulateFlick 3000.0 0.0 >/dev/null; echo "  highlight then copy -> $(last)"; sleep 1.5
  if inbox | grep -q "$fresh" && ! inbox | grep -q "$stale"; then r PASS "newer copy beats an older highlighted link"
  else r FAIL "stale highlight still sent"; inbox | head -3; fi
  sel="newer highlight $RANDOM$RANDOM"
  T SetClipboard "\"old copy\"" >/dev/null; sleep 0.3
  T SetPrimary "\"$sel\"" >/dev/null; sleep 1.5
  T SimulateFlick 3000.0 0.0 >/dev/null; echo "  copy then highlight -> $(last)"; sleep 1.5
  inbox | grep -q "$sel" && r PASS "newer highlight beats an older copy" || r FAIL "newer highlight not sent"

  # A copied image (for example "Copy image" in a browser) is sent as a PNG file.
  png="$(ls /usr/share/icons/hicolor/48x48/apps/*.png 2>/dev/null | head -1)"
  want="$(sha256sum "$png" | awk '{print $1}')"
  T SetClipboardImage "\"$(base64 -w0 "$png")\"" >/dev/null; sleep 1.5
  T SimulateFlick 3000.0 0.0 >/dev/null; echo "  copied image -> $(last)"
  got=""
  for _ in $(seq 1 30); do
    img="$(ls -t "$dl"/Copied\ image*.png 2>/dev/null | head -1)"
    [ -n "$img" ] && got="$(sha256sum "$img" | awk '{print $1}')" && [ "$got" = "$want" ] && break; sleep 0.5
  done
  [ "$got" = "$want" ] && r PASS "copied image arrives as a PNG file; SHA-256 matches" || r FAIL "copied image did not arrive"
  [ -n "${img:-}" ] && rm -f "$img"

  # Dragging a file and throwing it at the edge sends that file.
  head -c 200000 /dev/urandom > "$WORK/dragged-$$.bin"
  want="$(sha256sum "$WORK/dragged-$$.bin" | awk '{print $1}')"
  sleep 1.5
  T SimulateDragThrow "\"file://$WORK/dragged-$$.bin\"" >/dev/null; echo "  drag and throw -> $(last)"
  got=""
  for _ in $(seq 1 30); do
    [ -f "$dl/dragged-$$.bin" ] && got="$(sha256sum "$dl/dragged-$$.bin" | awk '{print $1}')" && [ "$got" = "$want" ] && break; sleep 0.5
  done
  [ "$got" = "$want" ] && r PASS "dragged file thrown at the edge arrives; SHA-256 matches" || r FAIL "dragged file did not arrive"
  rm -f "$dl/dragged-$$.bin"

  # Clean up: forget the test pairing on both sides.
  DBUS_SESSION_BUS_ADDRESS="$REAL_BUS" "$FLICKD" forget "$nested_id" >/dev/null && echo "  forgot nested test device on the real flickd"
  "$FLICKD" forget "$real_id" >/dev/null
  DBUS_SESSION_BUS_ADDRESS="$REAL_BUS" "$FLICKD" config auto_open "$orig_open" >/dev/null

  errs="$(grep -E "JS ERROR|JS WARNING|flick@local" "$WORK/shell.log" | grep -viE "test interface exported|zone test:" || true)"
  if [ -z "$errs" ]; then r PASS "no JS errors or warnings from the extension in the shell log"
  else r FAIL "shell log has extension errors"; echo "$errs" | head -20; fi
  echo "--- shell log lines mentioning Flick"
  grep -i "flick" "$WORK/shell.log" | head -20
  echo "summary: $pass passed, $fail failed"
  kill $SPID $FPID 2>/dev/null
  wait $SPID 2>/dev/null
  [ "$fail" -eq 0 ]
}
export -f inner
export WORK MODE FLICKD REAL_BUS ROOT

# Isolation: everything inside the nested D-Bus session (including services it activates) uses
# temporary XDG dirs and the GSettings keyfile backend, so your real dconf is never written.
# Keys the nested shell could write if isolation failed (other extensions' own settings under
# /org/gnome/shell/extensions/ change on their own while you use the desktop, so they are skipped).
real_shell_settings() {
  for k in enabled-extensions disabled-extensions disable-user-extensions welcome-dialog-last-shown-version favorite-apps; do
    echo "$k=$(DBUS_SESSION_BUS_ADDRESS="$REAL_BUS" GSETTINGS_BACKEND= XDG_CONFIG_HOME= gsettings get org.gnome.shell $k 2>/dev/null)"
  done
}
BEFORE="$(real_shell_settings)"
check_real_settings() {
  local now; now="$(real_shell_settings)"
  if [ "$now" != "$BEFORE" ]; then
    echo "WARNING: your real org.gnome.shell settings changed during the nested run:" >&2
    diff <(echo "$BEFORE") <(echo "$now") >&2
    return 1
  fi
  echo "real org.gnome.shell settings unchanged (isolation check)"
}
export XDG_DATA_HOME="$WORK/data" XDG_CONFIG_HOME="$WORK/config" GSETTINGS_BACKEND=keyfile

if [ "$MODE" = "--test" ]; then
  mkdir -p "$(dirname "$OUT")"
  since="$(date '+%Y-%m-%d %H:%M:%S')"
  { echo "nested GNOME Shell extension test $(date -Iseconds)"; dbus-run-session -- bash -c inner; } > "$WORK/raw.txt" 2>&1
  rc=$?
  # Keep the report readable: drop unrelated noise from session services in the nested bus.
  grep -vE "evolution|libedbus|CalendarServer|Gdk-Message|connection to the bus|^\s*$" "$WORK/raw.txt" > "$OUT"
  check_real_settings >> "$OUT" 2>&1 || rc=1
  jerr="$(journalctl --user --since "$since" --no-pager -o cat 2>/dev/null | grep -iE "flick@local|JS ERROR.*flick" || true)"
  { echo "--- journalctl --user since $since (flick@local / JS errors)"; echo "${jerr:-(none)}"; } >> "$OUT"
  cat "$OUT"
  rm -rf "$WORK"
  exit $rc
fi
dbus-run-session -- bash -c inner
check_real_settings
rm -rf "$WORK"
