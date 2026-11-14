# Flick security notes

## Scope and goals

Flick sends files, text and links between a person's own devices on one local network.

Goals:

1. Only paired devices can send to or receive from each other.
2. Someone on the same Wi-Fi network cannot read, change, or inject transfers, even
   during pairing.
3. Nothing leaves the local network. There is no relay, cloud service, telemetry, or account.
4. Logs never contain file names, file contents, text, or links.

Out of scope: a compromised device or user account, denial of service by someone on the
network (they can always jam or drop traffic), and traffic analysis (an observer can see that
two devices exchanged a given number of bytes).

## Attacker model

The attacker is on the same network and can watch, block, delay, change and inject packets.
They can run their own Flick-speaking device, advertise fake mDNS records, and try to
connect to any device. They do not know the pairing code shown on the desktop's screen.

## Layers

| Layer | Purpose |
|---|---|
| TLS 1.3 with a self-signed ECDSA P-256 server certificate | Confidentiality and integrity on the wire. The certificate is not trusted until pairing has checked its fingerprint. |
| Fingerprint pinning (initiator) | After pairing, the initiator only talks to the exact certificate it paired with. A spoofed mDNS record or ARP or DHCP trick leads to a fingerprint mismatch and a closed connection. |
| `pair_key` proof (responder) | The responder checks every initiator with an HMAC over a fresh 32-byte challenge, the responder's fingerprint, and the initiator's id. TLS already authenticates the responder to the initiator through the pin, so the proof cannot be relayed through a man in the middle. |
| Code-authenticated pairing | Binds both fingerprints and both X25519 identity keys to the 6-digit code without exposing the code to offline guessing. |

## Why not SPAKE2

SPAKE2 is preferred if a well-tested library exists. For Flick, both ends need the
**same** SPAKE2 variant. The Python `spake2` package and the JVM options do not share
group parameters or transcript encoding, and no maintained Kotlin or Java SPAKE2 library
interoperates with a maintained Python one. Writing our own SPAKE2 on one side would be a
new, untested implementation, which is worse than a simple construction built from
well-tested primitives.

Flick therefore uses the specified **X25519 + HKDF** exchange and authenticates it with the
code through a commit-and-reveal protocol. The design follows Bluetooth LE Secure Connections
Passkey Entry. Primitives: X25519, SHA-256, HMAC-SHA256 and HKDF-SHA256, from `cryptography`
(OpenSSL) on Linux and BouncyCastle plus the JCA on Android.

## Pairing analysis

A plain "X25519, then MAC with the code" design is broken. A man in the middle receives
one MAC computed from the code and tries all 10^6 codes offline in under a second.
Flick avoids this:

- In each of 20 rounds, both sides **commit** to one bit of the code under a fresh 128-bit
  nonce before either side reveals. The commitment is hiding (random nonce) and binding (SHA-256).
- A side reveals only after it holds the peer's commitment for that round, so a man in the
  middle must commit to a guess before learning the bit. A wrong guess is caught at the reveal,
  and that side aborts.
- The attacker therefore learns at most one bit more than they guessed correctly. To finish
  pairing with either honest side they must guess about 20 bits, which succeeds with
  probability about 2^-20 (about 1 in a million) per code.
- Commitments include `T`, which covers both device ids, both certificate fingerprints, both
  X25519 identity keys, and both nonces. A man in the middle presents different keys and
  fingerprints to each side, so the two transcripts differ and every commitment it forwards
  unchanged fails.
- The known Passkey Entry weakness is reusing a code: an attacker who watched a failed run
  learns some bits. Flick makes codes single use. The responder invalidates the code after any
  failed session, and the initiator refuses to retry a failed code. Codes also expire after 120
  seconds, and the responder runs one pairing session at a time with a 30-second limit.
- The final key confirmation (`mac_I`, `mac_R`) proves both sides derived the same `pair_key`
  from their identity keys and `T`.

`pair_key` comes from the **static** identity keys and a fresh transcript. It is an
authentication key only. Confidentiality comes from TLS 1.3's ephemeral key exchange, so
forward secrecy of transfer contents does not depend on `pair_key`.

## Key and secret storage

### Linux (flickd)

| Secret | Where |
|---|---|
| Paired device records (fingerprint, `xpub`, `pair_key`, name) | libsecret (GNOME Keyring) with schema `org.flick.Pairing`, one item per device, attribute `device_id`. |
| Own X25519 identity private key | libsecret, schema `org.flick.Identity`. |
| TLS private key | `~/.config/flickd/tls/key.pem`, mode 0600, in a 0700 directory. Python's `ssl` module loads keys from a file path, so this file stays on disk. Its fingerprint is pinned by peers, so a stolen key only lets someone impersonate this desktop until the peers revoke it. |
| Fallback when no Secret Service is available (headless sessions, tests) | `~/.config/flickd/secrets.enc`: AES-256-GCM sealed JSON, with the key in `~/.config/flickd/secrets.key` (0600). This protects against accidental copying of one file (for example in a backup that skips dotfiles), not against someone who can read the account's files. flickd logs a warning once when it uses the fallback. |

### Android

- An AES-256-GCM key in the **Android Keystore** (non-exportable, alias `flick_store_v1`)
  seals a file in app-private storage holding the X25519 identity key and paired device records.
- The device's identity certificate is a self-signed EC P-256 certificate generated **inside
  the Android Keystore** (alias `flick_identity_v1`). Its fingerprint is the `hello.fingerprint`.
  The phone only initiates connections, so the certificate is not used as a TLS client
  certificate; the responder authenticates the phone through the `pair_key` proof.
- `android:allowBackup="false"`, so keys are never part of cloud or adb backups.

## Network-facing limits

- Unauthenticated connections may only send `hello`, `pair_request`, `pair_confirm` and `ping`.
  They are closed after 30 seconds if not authenticated.
- JSON frames are capped at 64 KiB and binary frames at 262176 bytes.
- Incoming offers are accepted only from paired devices, and on Linux only after the user
  accepts (unless auto-accept is enabled).
- File names are sanitized (protocol section 9). Writes go only inside the destination
  directory, and the resolved path is checked to stay inside it.
- Only `http`, `https` and `mailto` links are accepted. With `auto_open` on (the default), flickd
  opens `http`/`https` links from **paired** devices in the default browser, opens a single received
  image in the image viewer, and shows other received files in the file manager. It never executes a
  received file or opens it in its default app (a `.desktop` file or a script is only shown in the
  file manager). Unpaired devices cannot send anything, so nothing from them is ever opened.
  `flickd config auto_open false` turns automatic opening off.
- Apps are launched through GLib (`Gio.AppInfo.launch_default_for_uri`, D-Bus activation for
  GNOME apps), so they run in their own scopes, not inside `flickd.service`.

## Revocation

Clearing a device removes its keyring item or sealed record and closes any connection to
it. Its later attempts fail the proof check, so it cannot connect, send, or receive. On Linux
this is `flickd forget <device>` or the extension's Forget item. On Android it is
Settings → Clear paired devices.

## Logging policy

- flickd logs to the journal (stderr under systemd). `--debug` adds frame types, sizes,
  timings and truncated device ids.
- Never logged at any level: file names, paths of received files, file contents, text and
  link contents, pairing codes, nonces, keys, `pair_key`, or proofs. Transfers are logged as
  `transfer <8-char id prefix>: 3 files, 5.0 MiB`.
- Android follows the same rule. Its log tag is `Flick`.
