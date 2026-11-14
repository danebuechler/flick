## Phone checks (run with `--phone`, results from 2026-11-13)

| Check | Command | Result | Log |
|---|---|---|---|
| Phone recorded (model, Android, fingerprint, wlan0 IP) | `scripts/device_info.sh` | PASS | [device.md](device.md) |
| Install and version check | `scripts/adb_install.sh` (`adb -s XXXXXXXXXXX install -r`, `dumpsys package`) | PASS: versionName 0.1.0, versionCode 1 | terminal output |
| Instrumented tests (Keystore store, gesture asset, live pairing with flickd) | `scripts/android_instrumented.sh` → `./gradlew connectedDebugAndroidTest` | PASS: 3/3 | [android-instrumented.txt](test-results/android-instrumented.txt) |
| Crash watch | `adb logcat -c` before and `adb logcat -d -s Flick:* AndroidRuntime:E` after each run | PASS: no FATAL EXCEPTION | [phone-e2e.txt](test-results/phone-e2e.txt) |
| Text and links both ways | `scripts/phone_e2e.sh text` | PASS 4/4 | [phone-e2e.txt](test-results/phone-e2e.txt) |
| Flick thresholds with `adb shell input swipe` | `scripts/phone_e2e.sh flick` | PASS 10/10 (final run) | [phone-e2e.txt](test-results/phone-e2e.txt) |
| 5 MB and 200 MB each way, SHA-256 on both ends | `scripts/phone_e2e.sh files` | PASS 4/4 | [phone-e2e.txt](test-results/phone-e2e.txt) |
| Interrupt 200 MB and resume | `scripts/phone_e2e.sh resume` | PASS | [phone-e2e.txt](test-results/phone-e2e.txt) |

Flick results measured on the S26 (VelocityTracker release speed, as logged by the app):

| Swipe | Nominal | Measured | Classified | Sent |
|---|---|---|---|---|
| 800 px / 150 ms | 5333 px/s | 5388 px/s | flick | yes |
| 800 px / 400 ms | 2000 px/s | 1983 px/s | flick | yes |
| 800 px / 520 ms | 1538 px/s | 1543 px/s | flick | yes |
| 300 px / 120 ms | 2500 px/s | 2487 px/s | flick | yes |
| 800 px / 600 ms | 1333 px/s | 1343 px/s | drop (ends on the target) | yes |
| 300 px / 300 ms | 1000 px/s | 995 px/s | none (slow) | no |
| 150 px / 700 ms | 214 px/s | 214 px/s | none (slow) | no |
| 200 px / 1000 ms | 200 px/s | 200 px/s | none (slow) | no |
| 50 px / 20 ms | 2500 px/s | 2651 px/s | none (travel < 60 px) | no |
| 400 px / 700 ms | 571 px/s | 576 px/s | drop (ends on the device row) | yes |

## Wrist flick (gyroscope)

| Check | Result |
|---|---|
| Detector unit tests: rate 5.9 vs 6.0 rad/s, wind-up sign, axis dominance 1.8x, single-sample spike, 120 ms window, 1200 ms cooldown | PASS (GyroFlickTest, 5 tests, 11-case table) |
| On the S26 with replayed samples: a 4.5 rad/s turn and a 12 rad/s wind-up do not send; an 11 rad/s forward flick sends while holding and without touching; on another tab nothing sends | PASS (`scripts/phone_e2e.sh gyro`, 5 checks, samples replayed through the live detector by a debug-only broadcast) |
| Real wrist flicks by hand (2026-11-14 10:07): peaks of 20.6 and 13.0 rad/s were detected and sent a note and a 578 KB photo; the laptop received both (photo SHA-256 verified, opened in the image viewer). Small wobbles of 3 to 4 rad/s before them did not send | PASS (logcat `gesture: wrist flick`, flickd journal) |
| Real gyroscope (`lsm6dsv_0`) registered only while the Throw screen is in front with an item in hand | PASS (`dumpsys sensorservice` register/unregister entries) |

First version required a finger on the item; real use showed people flick without touching, so the hold requirement was dropped (`gyro.require_hold: false`) and the sensor is instead limited to the resumed Throw screen with an item in hand.

## Failures found and fixed during verification

| Problem | Fix |
|---|---|
| Phone blocked a send as "not reachable" while connected: the drag callbacks kept the device list from the first composition | `rememberUpdatedState` for the release handler ([DevicesScreen.kt](../android/app/src/main/java/org/flick/android/ui/DevicesScreen.kt)) |
| Keyboard covered the pairing code field (edge-to-edge without IME padding) | `imePadding()` on the Pair screen |
| Pairing ran Keystore and file work on the main thread | `withContext(Dispatchers.IO)` around pair and send |
| `--to galaxy` did not match "Android phone" | flickd resolves exact name, then unique name prefix, then id prefix |
| mDNS name collision when two daemons share a host | the instance name gets a short id suffix and is republished |
| CLI waiters picked up signals from other flickd instances on the bus | match rule and handler filter on the daemon's unique bus name |
| GNOME 50 rejects `affectsInputRegion` in `addTopChrome` | dropped the parameter (the overlay is non-reactive) |
| Landing pulse touched a chip already destroyed by a device refresh | liveness guard; timers removed in `disable()` |
| Nested-shell `gsettings` could reach the real dconf | nested session uses `GSETTINGS_BACKEND=keyfile` and temporary XDG dirs; the script checks your real `org.gnome.shell` keys before and after |
| Two test expectations were wrong (slow releases that end on a target are drops, which send) | the flick test asserts the class (flick, drop or none) |

## Not done yet, and why

- **Second Ubuntu machine**: not reachable from this session. Steps and commands are in [setup.md](setup.md) and [e2e_checklist.md](e2e_checklist.md). A second flickd instance on the laptop stands in for pairing and transfer tests.
- **Photo flick to the PC through the carousel**: paused because the phone was in a video call.
- **Out-of-range test**: needs you to turn Wi-Fi off on the phone.
- **Flick zone with a physical pointer in your live session**: the extension is installed but not enabled in your session (that needs a re-login). It was verified in the nested shell with synthesized barrier hits.
