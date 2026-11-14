#!/usr/bin/env bash
# Phone end-to-end tests over adb (Flick app + local flickd). Writes evidence to docs/test-results/.
#
#   scripts/phone_e2e.sh text        text and link both ways
#   scripts/phone_e2e.sh files       5 MB each way, then 200 MB each way
#   scripts/phone_e2e.sh resume      200 MB phone -> desktop, flickd restarted mid-transfer
#   scripts/phone_e2e.sh flick       input swipe above and below 1400 px/s
#   scripts/phone_e2e.sh gyro        wrist flick while holding the item (replayed gyroscope samples)
#   scripts/phone_e2e.sh open        thrown image/file/link open on the laptop
#   scripts/phone_e2e.sh foreground  Flick reconnects quickly when brought back to the front
#   scripts/phone_e2e.sh all
#
# Phone safety: only the Flick app is driven. Test files are generated inside Flick's own cache
# (debug build extra `debug_generate_mb`), never pushed to shared storage. Files the desktop sends
# land in Downloads/Flick, which is Flick's normal receive location.
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
. "$ROOT/scripts/lib_adb.sh"
pick_serial || exit 1
A() { "$ADB" -s "$SERIAL" "$@"; }
PKG=org.flick.android
OUT="$ROOT/docs/test-results/phone-e2e.txt"
WORK="${FLICK_TEST_DIR:-$(mktemp -d)}"
DL="$(flickd status --json | python3 -c 'import json,sys;print(json.load(sys.stdin)["status"]["download_dir"])')"
PHONE="$(flickd status --json | python3 -c 'import json,sys;d=[x for x in json.load(sys.stdin)["devices"] if x["platform"]=="android" and x["paired"]];print(d[0]["name"] if d else "")')"
pass=0; fail=0
log() { echo "$*" | tee -a "$OUT"; }
result() { if [ "$1" = PASS ]; then pass=$((pass+1)); else fail=$((fail+1)); fi; log "[$1] $2"; }

ui_bounds() { # center of the element whose content-desc is $1
  A exec-out uiautomator dump /dev/tty 2>/dev/null | grep -oE "content-desc=\"$1\"[^>]*bounds=\"\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]\"" \
    | grep -oE '\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]' | head -1 | sed 's/\]\[/,/; s/[][]//g' | tr ',' ' ' | awk '{print int(($1+$3)/2), int(($2+$4)/2)}'
}

open_devices() { A shell am start -n $PKG/.ui.MainActivity --es tab devices >/dev/null 2>&1; sleep 2; }

flick_up() { # swipe the hand card upward: $1 distance px, $2 duration ms
  local c; c="$(ui_bounds 'hand card')"
  [ -z "$c" ] && { log "hand card not found"; return 1; }
  set -- "$1" "$2" $c
  A shell input swipe "$3" "$4" "$3" $(( $4 - $1 )) "$2"
}

stage_generated() { # $1 MiB
  A shell am start -n $PKG/.ui.MainActivity --ei debug_generate_mb "$1" >/dev/null 2>&1
  for _ in $(seq 1 60); do
    A logcat -d -s Flick:I | grep -q "staged generated test file of $1 MiB" && break; sleep 1
  done
  sleep 2
}

phone_sha() { A shell run-as $PKG sha256sum "cache/$1" 2>/dev/null | awk '{print $1}'; }

wait_log() { # wait until logcat has $1 (regex), up to $2 s
  for _ in $(seq 1 "$2"); do A logcat -d -s Flick:* | grep -qE "$1" && return 0; sleep 1; done; return 1
}

crash_check() {
  local c; c="$(A logcat -d -s AndroidRuntime:E | grep -c 'FATAL EXCEPTION' || true)"
  if [ "$c" -gt 0 ]; then result FAIL "fatal exception in logcat"; A logcat -d -s AndroidRuntime:E | tail -30 | tee -a "$OUT"; fi
}

newest_in_dl() { ls -t "$DL" 2>/dev/null | grep -v '^\.' | head -1; }

t_text() {
  log "== text and links =="
  A logcat -c
  A shell am start -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT "'e2e text from phone $$'" -n $PKG/.ui.MainActivity >/dev/null
  sleep 4; flick_up 800 150
  sleep 3
  if flickd inbox | grep -q "e2e text from phone $$"; then result PASS "phone -> desktop text"; else result FAIL "phone -> desktop text"; fi
  A shell am start -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT "https://example.org/e2e-$$" -n $PKG/.ui.MainActivity >/dev/null
  sleep 4; flick_up 800 150; sleep 3
  if flickd inbox | grep -q "url from .*https://example.org/e2e-$$"; then result PASS "phone -> desktop link"; else result FAIL "phone -> desktop link"; fi
  A logcat -c
  flickd send --text "e2e text from desktop $$" --to "$PHONE" | tee -a "$OUT"
  flickd send --url "https://example.org/desk-$$" --to "$PHONE" | tee -a "$OUT"
  sleep 1
  if A logcat -d -s Flick:* | grep -q "text .* received"; then result PASS "desktop -> phone text"; else result FAIL "desktop -> phone text"; fi
  if A logcat -d -s Flick:* | grep -q "url .* received"; then result PASS "desktop -> phone link"; else result FAIL "desktop -> phone link"; fi
  crash_check
}

send_phone_to_desktop() { # $1 MiB ; returns via globals
  local mb="$1" name="flick-test-${1}mb.bin"
  A logcat -c
  stage_generated "$mb"
  local want; want="$(phone_sha "$name")"
  open_devices
  if ! flick_up 800 150; then result FAIL "${mb} MB phone -> desktop: item card not on screen"; return; fi
  local t0=$SECONDS
  if wait_log "complete, SHA-256 verified|SHA-256 mismatch|interrupted" 900 && A logcat -d -s Flick:* | grep -q "complete, SHA-256 verified"; then
    local got; got="$(sha256sum "$DL/$(ls -t "$DL" | grep "flick-test-${mb}mb" | head -1)" | awk '{print $1}')"
    log "phone sha256   $want"; log "desktop sha256 $got  ($((SECONDS - t0)) s)"
    [ -n "$want" ] && [ "$want" = "$got" ] && result PASS "${mb} MB phone -> desktop, SHA-256 match" || result FAIL "${mb} MB phone -> desktop hash"
  else
    result FAIL "${mb} MB phone -> desktop did not complete"; A logcat -d -s Flick:* | tail -5 | tee -a "$OUT"
  fi
  crash_check
}

send_desktop_to_phone() { # $1 MiB
  local mb="$1" f="$WORK/desk-${1}mb-$$.bin"
  head -c $((mb * 1048576)) /dev/urandom > "$f"
  local want; want="$(sha256sum "$f" | awk '{print $1}')"
  A logcat -c
  local t0=$SECONDS
  flickd send "$f" --to "$PHONE" --timeout 900 | tee -a "$OUT"
  sleep 2
  local got; got="$(A shell sha256sum "/sdcard/Download/Flick/$(basename "$f")" 2>/dev/null | awk '{print $1}')"
  log "desktop sha256 $want"; log "phone sha256   $got  ($((SECONDS - t0)) s)"
  [ "$want" = "$got" ] && result PASS "${mb} MB desktop -> phone, SHA-256 match" || result FAIL "${mb} MB desktop -> phone hash"
  crash_check
}

t_files() {
  log "== files =="
  send_phone_to_desktop 5
  send_desktop_to_phone 5
  send_phone_to_desktop 200
  send_desktop_to_phone 200
}

t_resume() {
  log "== interrupt and resume (200 MB phone -> desktop, flickd restarted mid-transfer) =="
  local mb=200 name="flick-test-200mb.bin"
  A logcat -c
  stage_generated $mb
  local want; want="$(phone_sha "$name")"
  open_devices
  journalctl --user -u flickd --since now -f -o cat > "$WORK/journal.txt" 2>/dev/null &
  local jpid=$!
  flick_up 800 150
  # wait until a quarter has been received, then restart the daemon
  local part=""
  for _ in $(seq 1 300); do
    part="$(ls -S "$DL/.flick-partial/"*.part 2>/dev/null | head -1)"
    [ -n "$part" ] && [ "$(stat -c %s "$part")" -gt $((50 * 1048576)) ] && break; sleep 0.2
  done
  local at; at="$(stat -c %s "$part" 2>/dev/null || echo 0)"
  log "restarting flickd with $((at / 1048576)) MiB of $mb MiB on disk"
  systemctl --user restart flickd
  if wait_log "complete, SHA-256 verified|SHA-256 mismatch" 900 && A logcat -d -s Flick:* | grep -q "complete, SHA-256 verified"; then
    kill $jpid 2>/dev/null
    grep -E "resuming at|resume at|\(resume\)" "$WORK/journal.txt" | tee -a "$OUT"
    A logcat -d -s Flick:* | grep -E "interrupted|resuming at" | tee -a "$OUT"
    local got; got="$(sha256sum "$DL/$(ls -t "$DL" | grep "flick-test-200mb" | head -1)" | awk '{print $1}')"
    log "phone sha256   $want"; log "desktop sha256 $got"
    if [ "$want" = "$got" ] && A logcat -d -s Flick:* | grep -q "resuming at"; then result PASS "200 MB interrupted and resumed, SHA-256 match"
    else result FAIL "resume (hash or no resume offset)"; fi
  else
    kill $jpid 2>/dev/null; result FAIL "resume did not complete"; A logcat -d -s Flick:* | tail -8 | tee -a "$OUT"
  fi
  crash_check
}

t_flick() {
  log "== flick threshold via input swipe (1400 px/s) =="
  open_devices
  # [distance px, duration ms, expect send?]
  # Expected class: flick (>= 1400 px/s, >= 60 px, within 35 deg) / drop (slow release on a
  # target, which also sends) / none. 800 px from the hand card ends inside the big target.
  for spec in "800 150 flick" "800 400 flick" "800 520 flick" "300 120 flick" "800 600 drop" \
              "300 300 none" "150 700 none" "200 1000 none" "50 20 none" "400 700 drop"; do
    set -- $spec
    A logcat -c
    A shell am start -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT "'flick-test $1px/$2ms'" -n $PKG/.ui.MainActivity >/dev/null
    sleep 4  # let the hand settle after the previous case
    flick_up "$1" "$2"
    sleep 2
    local g; g="$(A logcat -d -s Flick:I | grep 'gesture:' | tail -1 | sed 's/.*gesture: //')"
    local sent=no cls=none
    A logcat -d -s Flick:I | grep -qE "text .* sent to" && sent=yes
    case "$g" in *"flick speed"*) cls=flick;; *"drop ->"*) cls=drop;; esac
    local want_sent=yes; [ "$3" = none ] && want_sent=no
    log "swipe ${1}px in ${2}ms (nominal $(( $1 * 1000 / $2 )) px/s): ${g:-no gesture logged} => class=$cls sent=$sent"
    if [ "$cls" = "$3" ] && [ "$sent" = "$want_sent" ]; then result PASS "swipe ${1}px/${2}ms -> $3"
    else result FAIL "swipe ${1}px/${2}ms expected $3 (sent=$want_sent), got $cls (sent=$sent)"; fi
    if [ "$sent" = no ]; then A shell am force-stop $PKG; sleep 1; fi
  done
  crash_check
}

journal_since() { journalctl --user -u flickd --since "$1" --no-pager -o cat; }

t_open() {
  log "== received items open on the laptop (image viewer, file manager, browser tab) =="
  local since app_pid cg
  flickd config auto_open true >/dev/null
  # 1. image
  A logcat -c; since="$(date '+%Y-%m-%d %H:%M:%S')"
  A shell am start -n $PKG/.ui.MainActivity --ez debug_generate_photo true >/dev/null 2>&1; sleep 4
  flick_up 800 150
  for _ in $(seq 1 30); do journal_since "$since" | grep -q "opened received image" && break; sleep 0.5; done
  if journal_since "$since" | grep -q "opened received image in the image viewer"; then
    result PASS "thrown image opened in the image viewer"
    app_pid="$(pgrep -n -f '(loupe|eog)' || true)"
    cg="$(cat /proc/$app_pid/cgroup 2>/dev/null | head -1)"; log "  viewer pid $app_pid cgroup ${cg:-?}"
    case "$cg" in *flickd.service*) result FAIL "viewer runs inside flickd.service";; *) result PASS "viewer runs in its own scope, not inside flickd";; esac
  else result FAIL "thrown image was not opened"; journal_since "$since" | tail -5 | tee -a "$OUT"; fi
  # 2. other file
  A logcat -c; since="$(date '+%Y-%m-%d %H:%M:%S')"
  stage_generated 1; open_devices
  flick_up 800 150
  for _ in $(seq 1 30); do journal_since "$since" | grep -q "opened received file" && break; sleep 0.5; done
  journal_since "$since" | grep -q "opened received file(s) in the file manager" \
    && result PASS "thrown file shown selected in the file manager" || { result FAIL "thrown file not shown"; journal_since "$since" | tail -5 | tee -a "$OUT"; }
  # 3. link
  A logcat -c; since="$(date '+%Y-%m-%d %H:%M:%S')"
  A shell am start -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT "https://example.org/flick-open-test" -n $PKG/.ui.MainActivity >/dev/null; sleep 4
  flick_up 800 150
  for _ in $(seq 1 30); do journal_since "$since" | grep -q "opened received link" && break; sleep 0.5; done
  journal_since "$since" | grep -q "opened received link in the browser" \
    && result PASS "thrown link opened in the browser" || { result FAIL "thrown link not opened"; journal_since "$since" | tail -5 | tee -a "$OUT"; }
  flickd config auto_open false >/dev/null
  crash_check
}

t_gyro() {
  log "== wrist flick (gyroscope samples replayed through the detector while holding the item) =="
  local c marker="wrist flick $$"
  gyro() { A shell am broadcast -a org.flick.android.DEBUG_GYRO --efa samples "$1" >/dev/null; sleep 1.2; }
  sent() { A logcat -d -s Flick:I | grep -qE "text .* sent to"; }
  A logcat -c
  A shell am start -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT "'$marker'" -n $PKG/.ui.MainActivity >/dev/null
  sleep 4
  c="$(ui_bounds 'hand card')"; [ -z "$c" ] && { result FAIL "hand card not found"; return; }
  set -- $c
  A shell input motionevent DOWN "$1" "$2"; sleep 0.6
  gyro "-4,0,0,-4.5,0.2,0,-4,0,0,-3,0,0"
  sent && result FAIL "4.5 rad/s flick sent (below 6)" || result PASS "slow wrist turn (4.5 rad/s) does not send"
  gyro "8,0,0,12,0.3,0,9,0,0"
  sent && result FAIL "wind-up sent" || result PASS "wind-up (top toward you) does not send"
  gyro "-2,0,0,-8,0.5,0.3,-11,0.4,0.2,-7,0,0,-2,0,0"
  A shell input motionevent UP "$1" "$2"; sleep 2
  local g; g="$(A logcat -d -s Flick:I | grep 'wrist flick' | tail -1 | sed 's/.*gesture: //')"
  log "  ${g:-no wrist flick logged}"
  if sent && flickd inbox | grep -q "$marker"; then result PASS "forward wrist flick while holding sends; desktop received it"
  else result FAIL "forward wrist flick did not send"; fi
  # No finger needed: with an item in hand on the Throw screen, a wrist flick sends it.
  A logcat -c
  local m2="no hold $$"
  A shell am start -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT "'$m2'" -n $PKG/.ui.MainActivity >/dev/null
  sleep 4
  gyro "-2,0,0,-9,0,0,-12,0,0,-8,0,0"
  sleep 1
  if sent && flickd inbox | grep -q "$m2"; then result PASS "wrist flick without touching sends the item in hand"
  else result FAIL "wrist flick without touching did not send"; fi
  # On another tab the gyroscope is not read, so nothing is sent.
  A logcat -c
  A shell am start -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT "'other tab $$'" -n $PKG/.ui.MainActivity >/dev/null
  sleep 3
  A shell am start -n $PKG/.ui.MainActivity --es tab activity >/dev/null 2>&1; sleep 2
  gyro "-2,0,0,-9,0,0,-12,0,0,-8,0,0"
  sent && result FAIL "wrist flick sent from the Activity tab" || result PASS "wrist flick on another tab does not send"
  A shell am force-stop $PKG; sleep 1
  crash_check
}

t_foreground() {
  log "== reconnect when Flick comes back to the front =="
  A shell input keyevent KEYCODE_HOME; sleep 45
  local t0; t0=$(date +%s%N)
  A shell am start -n $PKG/.ui.MainActivity >/dev/null 2>&1
  local ok=no
  for _ in $(seq 1 40); do flickd status | grep -E "android +paired +online" -q && { ok=yes; break; }; sleep 0.25; done
  local ms=$(( ($(date +%s%N) - t0) / 1000000 ))
  log "  online again after ${ms} ms"
  [ "$ok" = yes ] && [ "$ms" -lt 6000 ] && result PASS "back online within 6 s of opening Flick (${ms} ms)" || result FAIL "not online within 6 s (${ms} ms)"
}

# Bulk tests would pop up file manager windows and browser tabs for every received item, so
# auto_open is off while they run; t_open turns it on for its own checks. Your setting is restored.
ORIG_OPEN="$(flickd status --json | python3 -c 'import json,sys;print(str(json.load(sys.stdin)["status"]["auto_open"]).lower())')"
flickd config auto_open false >/dev/null
trap 'flickd config auto_open "$ORIG_OPEN" >/dev/null' EXIT

mkdir -p "$(dirname "$OUT")"
log ""
log "#### phone_e2e $(date -Iseconds) serial=$SERIAL target=$PHONE downloads=$DL"
case "${1:-all}" in
  text) t_text ;; files) t_files ;; resume) t_resume ;; flick) t_flick ;; open) t_open ;; foreground) t_foreground ;; gyro) t_gyro ;;
  all) t_text; t_flick; t_gyro; t_files; t_resume; t_open; t_foreground ;;
  *) echo "usage: $0 text|files|resume|flick|gyro|open|foreground|all"; exit 2 ;;
esac
log "summary: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
