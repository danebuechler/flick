# End-to-end checklist

Devices: laptop `my-laptop` (Ubuntu 26.04.1, GNOME 50.1, 192.168.1.37) and phone Galaxy S26
`PHONE-MODEL` (Android 17, 192.168.1.40), on the same Wi-Fi (docs/device.md).

**Stand-in PC.** The second Ubuntu machine has not been set up yet. Until it is, "Test PC" is a
second flickd instance on the laptop (its own config dir, keys and port, file secret store, and a
`org.flick.Daemon.Test` bus name). It talks to the other devices over real TLS on the LAN address. Rows
that need the real PC say so.

| # | Item | Result | Evidence |
|---|---|---|---|
| 1 | Pair phone with laptop | **PASS** | Paired from the phone UI with the code from `flickd pair` (21:47). `flickd status` lists "Android phone · paired · online", and the phone logs `paired with desktop 11111111`. A second live pairing runs in `connectedDebugAndroidTest` (`pairWithDesktop`): docs/test-results/android-instrumented.txt. Screens: docs/screens/03-pair.png, 04-flick-in-flight.png |
| 2 | Pair laptop with PC | **PASS (stand-in)**, real PC **PENDING** | `flickd pair` on the laptop plus `flickd pair --code … --to my-laptop` on Test PC: "Paired with Test PC". The nested-shell test also pairs a third flickd with the laptop each run (docs/test-results/extension-nested.txt) |
| 3 | Send 200 MB each way (phone and laptop) | **PASS** | docs/test-results/phone-e2e.txt run 21:58: 200 MB phone → desktop and desktop → phone, about 12 s each, SHA-256 equal on both ends (5 MB each way also PASS). Laptop ↔ Test PC: 200 MB in 1.1 s, `sha256sum` equal |
| 4 | Text and URL both ways | **PASS** | phone-e2e.txt `text` run: phone → desktop text and link (thrown with the gesture), desktop → phone text and link. `flickd inbox` shows the phone's items, the phone Activity screen shows the desktop's items, and `done/delivered` acks are logged on both sides |
| 5 | Flick a photo to the PC | **PENDING** (photo to laptop: PASS) | At 22:04 you sent a 1.2 MiB photo from the phone to the laptop yourself. flickd logged `offer of 1 files, 1.2 MiB from 22222222` and then `received and verified`, and it is in ~/Downloads/Flick. For the PC: paused the phone was in a video call when this step came up, so I stopped using it. Ready to run: a generated test photo (`--ez debug_generate_photo true`, no personal photos), a sideways throw to open the carousel, then a throw at the "Test PC" card. For the real PC: pair the phone with it first |
| 6 | Interrupt and resume | **PASS** | phone-e2e.txt run 21:59: 200 MB phone → desktop. `systemctl --user restart flickd` with 54 MiB on disk; the phone re-offered the same transfer id; the desktop answered `accept` with resume offset 56.0 MiB (chunk aligned); final SHA-256 equal. The loopback tests cover the same flow in-process |
| 7 | Flick zone sends clipboard | **PASS (nested shell)** | docs/test-results/extension-nested.txt: barrier created; 900 px/s and 50° pushes rejected; a 2600 px/s push sends the clipboard text, which the real flickd receives; a copied file (`text/uri-list`) arrives with equal SHA-256; dragging near the edge highlights the online device. Hits are synthesized through the extension's test hook (headless shell, no physical pointer). A real-pointer check in your session needs the extension enabled and a re-login |
| 8 | Second Ubuntu machine receives from the first | **PENDING** | Needs the PC: run the setup.md steps there, pair, then `flickd send FILE --to <PC name>` from the laptop. Stand-in equivalent PASS (row 2, 3) |
| 9 | Out-of-range (phone on mobile data, Wi-Fi off) | **PENDING (needs you)** | Code path: Android treats a non-Wi-Fi network as unusable, shows "not reachable on this network" on the banner, target and rows, and blocks sends (logcat `send blocked: … not reachable on this network`). Waiting for you to switch Wi-Fi off |

## Second Ubuntu machine steps

Fill in as each step is done.

| Step | Command | Result |
|---|---|---|
| Copy repo | `git clone ~/flick.bundle ~/flick` | PENDING |
| Preflight | `scripts/preflight.sh` | PENDING |
| Daemon | `scripts/install_daemon.sh` then `flickd status` | PENDING |
| Extension | `scripts/install_extension.sh --enable`, log out and in | PENDING |
| Nested shell check | `scripts/dev_nested_shell.sh --test` | PENDING |
| Pair with laptop | laptop: `flickd pair`, PC: `flickd pair --code … --to my-laptop` | PENDING |
| Receive from laptop | laptop: `flickd send big.bin --to <PC>` then compare `sha256sum` | PENDING |
| Pair phone | phone: Pair a desktop → pick the PC → code | PENDING |
| Photo flick to PC | phone: throw sideways → throw at the PC card | PENDING |
