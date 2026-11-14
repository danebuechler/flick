# Flick

Flick sends files, text and links directly between your own devices on the same Wi-Fi network.
The signature move is the **flick**: pick an item up and throw it toward a device. It flies there
along a short glowing arc. Speed and direction decide where it goes, not only distance.

- No cloud service, relay or account. Devices talk directly over TLS on the local network.
- If two devices cannot reach each other on the current network, Flick says
  **"not reachable on this network"** and sends nothing.
- Standalone: it does not use or interoperate with any other sharing app.

| Part | Path | Tech |
|---|---|---|
| Daemon `flickd` | [`daemon/`](daemon/) | Python ≥ 3.12, asyncio, websockets, dbus-fast, cryptography, Avahi, libsecret |
| GNOME Shell extension `flick@local` | [`extension/`](extension/) | GJS ES modules, GNOME Shell 50 |
| Android app | [`android/`](android/) | Kotlin, Jetpack Compose, minSdk 29, targetSdk 37 |
| Protocol and security | [`protocol/`](protocol/) | `protocol.md`, `security.md`, `gesture.json`, JSON Schema, test vectors |
| Scripts | [`scripts/`](scripts/) | preflight, install, adb, nested shell, end-to-end, verify |
| Docs and evidence | [`docs/`](docs/) | setup, device, preflight, checklist, verification report, screenshots, test logs |

## Build order

1. **Preflight**: `scripts/preflight.sh` writes [`docs/preflight.md`](docs/preflight.md). It reports PASS, FAIL or MISSING per tool and installs nothing.
2. **Protocol**: read [`protocol/protocol.md`](protocol/protocol.md) and [`protocol/security.md`](protocol/security.md). Gesture thresholds are in [`protocol/gesture.json`](protocol/gesture.json), and both clients copy that file at build or install time.
3. **Daemon**: `scripts/install_daemon.sh` creates a venv in `~/.local/share/flickd`, installs `flickd`, and enables `flickd.service` with `systemctl --user`. No sudo.
4. **Android**: `scripts/adb_install.sh` runs `./gradlew assembleDebug`, then `adb -s <serial> install -r`, and checks the installed version with `dumpsys`.
5. **Extension**: `scripts/install_extension.sh --enable`, then log out and back in (Wayland loads new extensions at login).
6. **Second Ubuntu machine**: repeat steps 1, 3 and 5 there, then pair it with the first (see [`docs/setup.md`](docs/setup.md)).

## How to test

```bash
scripts/verify_all.sh            # daemon tests, Android unit tests, extension checks, nested shell, journal checks
```

```bash
scripts/verify_all.sh --phone    # plus connectedDebugAndroidTest and the phone end-to-end runs over adb
```

Individual pieces:

| What | Command |
|---|---|
| Daemon unit and loopback tests | `daemon/.venv/bin/python -m pytest daemon/tests` |
| Android unit tests (gesture classifier, protocol, crypto vectors from flickd) | `cd android && ./gradlew testDebugUnitTest` |
| Android instrumented tests on the phone, including a live pairing | `scripts/android_instrumented.sh` |
| Extension syntax, metadata and zone tests | `gjs -m extension/tests/syntax_check.js` and `gjs -m extension/tests/zone_test.js` |
| Extension in a nested GNOME Shell (no logout) | `scripts/dev_nested_shell.sh` (window) or `scripts/dev_nested_shell.sh --test` (headless, automated) |
| Phone end-to-end: text, flick thresholds, 5 MB and 200 MB, resume | `scripts/phone_e2e.sh text\|flick\|files\|resume` |

Results land in [`docs/test-results/`](docs/test-results/) and [`docs/verification_report.md`](docs/verification_report.md).
The manual end-to-end checklist is [`docs/e2e_checklist.md`](docs/e2e_checklist.md).

## Using it

- **Desktop**: `flickd status`, `flickd pair`, `flickd send FILE... --to NAME`, `flickd send --text "..." --to NAME`,
  `flickd send --url URL --to NAME`, `flickd inbox`, `flickd forget NAME`, `flickd config auto_accept true`.
  Received files go to `~/Downloads/Flick` (`flickd config download_dir PATH` to change it).
  When something arrives from your phone, a single image opens in your image viewer, other files
  open selected in the file manager, and links open in a new browser tab
  (`flickd config auto_open false` to turn that off). Text shows as a notification.
- **Top bar**: the Flick menu lists devices (click one to make it the flick target), transfers in flight,
  and **Pair new device**, which shows a 6-digit code. Incoming files ask with Accept and Decline.
- **Flick zone**: push the pointer quickly into the right screen edge (at least 1400 px/s, within 35° of
  straight on) to send the current selection, or else the clipboard. Copied files are sent as files,
  links as links, and anything else as text. Dragging a file near the edge highlights the devices you can reach.
- **Phone**: keep Flick open to send or receive (when it is in the background Android pauses it, and
  it reconnects within about a second when you open it again). Share anything to Flick, or add a photo, file or text in the app. Throw the card upward to
  send to the last-used desktop. Throw it left or right to open the device carousel, then throw toward a card.
  Slow releases on a target count as a normal drop.
  **Wrist flick:** with something in your hand on the Throw screen, snap the top of the phone away
  from you to send it to the destination (Settings › Wrist flick; thresholds in
  `protocol/gesture.json` under `gyro`). The gyroscope is only read while the Throw screen is in
  front with an item in hand. The card on top of the hand can be thrown straight away;
  items in the tray are picked up with a long press.
