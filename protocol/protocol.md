# Flick protocol, version 1

Flick moves files, text and links directly between devices on one local network.
There is no relay, cloud service or account. If two devices cannot reach each other
on the local network, the sender reports **"not reachable on this network"** and stops.

Machine-readable companions:

- `protocol/schema/frame.schema.json`: JSON Schema for every control frame.
- `protocol/gesture.json`: gesture thresholds shared by the phone and the extension.
- `protocol/security.md`: threat model, pairing analysis and key storage.

## 1. Roles and identities

Every device has:

| Item | Description |
|---|---|
| `device_id` | Random UUID v4, created once and persisted. |
| Device name | Human readable, user editable. |
| Platform | `linux` or `android`. |
| TLS certificate | Self-signed ECDSA P-256 certificate, 10-year validity. Its **fingerprint** is the lowercase hex SHA-256 of the DER encoding. |
| Identity key | Long-term X25519 key pair. `xpub` is the raw 32-byte public key, base64url without padding. |

A connection has an **initiator** (opens the TCP connection) and a **responder** (listens).

- **Linux (flickd)** always listens and may also initiate.
- **Android** only initiates. It connects to the paired desktops it can reach while the app
  is open or a transfer is running. Desktop-to-phone traffic uses that connection. If the
  phone has no connection open, the desktop reports the phone as offline.

Between two Linux daemons, both sides may try to connect at once. If two authenticated
connections exist for the same pair, the one opened by the device with the
lexicographically smaller `device_id` stays and the other is closed with code 4009.

## 2. Discovery

Listening devices advertise the DNS-SD service `_flick._tcp` on the local link
(Avahi on Linux, `NsdManager` on Android for browsing). The instance name is the
device name. TXT records:

| Key | Value |
|---|---|
| `id` | `device_id` |
| `name` | Device name (UTF-8, at most 63 bytes) |
| `platform` | `linux` or `android` |
| `v` | Highest protocol version spoken, `1` |
| `fp` | First 16 hex characters of the TLS fingerprint (a hint only; the full fingerprint is checked in `hello`) |

**Manual fallback.** Users may enter `host:port` (IPv4, IPv6 in brackets, or a `.local`
name). The connection then proceeds as if the service had been discovered.

**Reachability.** A device is *reachable* if it was resolved on the current network and a
TCP connection succeeds within 3 seconds. Clients do not try any other route. Android
treats the network as unusable when the active network is not Wi-Fi or Ethernet, and
shows "not reachable on this network" for every device.

The listening port is chosen by the OS at startup (bind to port 0) unless configured.

## 3. Transport

- TLS 1.3 only, over TCP. The responder presents its self-signed certificate.
- The initiator does **not** use the CA system. Before pairing it records the presented
  fingerprint. After pairing it requires the presented fingerprint to equal the pinned one
  and closes the connection otherwise.
- On top of TLS: a WebSocket (RFC 6455) at path `/flick`, subprotocol `flick.v1`.
- **Text WebSocket messages** carry JSON control frames (section 4). At most 64 KiB.
- **Binary WebSocket messages** carry file chunks (section 7). At most 32 + 262144 bytes.
- Any frame over its limit closes the connection with code 1009.

### Close codes

| Code | Meaning |
|---|---|
| 4001 | Malformed frame |
| 4002 | Incompatible protocol version |
| 4003 | Not paired, or authentication failed |
| 4004 | Pairing failed |
| 4005 | Certificate fingerprint mismatch (sent by the initiator before it closes) |
| 4009 | Duplicate connection (section 1) |

## 4. Control frame envelope

Every text message is one JSON object:

```json
{
  "type": "offer",
  "id": "6f1c2a9e-3f9b-4d5e-9a51-0d8c2f9b1e44",
  "from": "<sender device_id>",
  "to": "<receiver device_id or null when not yet known>",
  "timestamp": 1763100000000,
  "payload": { }
}
```

- `id` is a fresh UUID per frame. Replies reference other frames by `transfer_id`
  or `ref`, never by reusing `id`.
- `timestamp` is milliseconds since the Unix epoch. It is informational only;
  receivers do not reject frames for clock skew.
- Unknown `type` values: reply with `error` code `unknown_type` and keep the connection.
- Unknown payload fields are ignored, so minor additions do not need a version bump.

Message types: `hello`, `pair_request`, `pair_confirm`, `offer`, `accept`, `decline`,
`chunk` (binary data plus a JSON acknowledgement), `done`, `cancel`, `ping`, `text`, `url`,
`device_list`, and `error`. `error` is added to the required set so refusals can carry a
reason.

## 5. Handshake

```
Initiator (I)                                   Responder (R)
   |------------- TLS 1.3 + WebSocket ------------>|
   |<------------- hello {challenge} --------------|
   |-- hello {proof} ----------------------------->|   I and R already paired
   |<------------- device_list --------------------|   authenticated
or
   |-- hello {} + pair_request {nonce} ----------->|   pairing (section 6)
```

`hello` payload:

| Field | Type | Notes |
|---|---|---|
| `protocol` | int | Highest version spoken, `1` |
| `min_protocol` | int | Lowest version accepted, `1` |
| `name` | string | Device name |
| `platform` | `linux` \| `android` | |
| `app_version` | string | e.g. `0.1.0` |
| `fingerprint` | hex string | Sender's TLS certificate fingerprint |
| `xpub` | base64url | Sender's X25519 identity public key |
| `challenge` | base64url, 32 bytes | Responder only |
| `proof` | base64url, 32 bytes | Initiator only, when paired |

**Version check.** The agreed version is `min(I.protocol, R.protocol)`. If it is lower than
either side's `min_protocol`, that side sends `error` with code `incompatible_version`
and a readable message, for example
`"This device speaks Flick protocol 1. The other device needs protocol 2 or later. Update the older device."`,
then closes with 4002.

**Fingerprint check (initiator).** `hello.fingerprint` from R must equal the fingerprint of
the certificate observed in the TLS handshake. For paired devices it must also equal
the pinned fingerprint.

**Proof (initiator).**
`proof = HMAC-SHA256(pair_key, "flick-auth-v1" || challenge || R.fingerprint || I.device_id)`.
R looks up I by `from`, checks that `hello.fingerprint` and `hello.xpub` equal the stored
values, and verifies the proof in constant time. On success R sends `device_list`.
On failure R sends `error` code `not_paired` and closes with 4003.
Each challenge is used for one handshake only.

An unauthenticated connection may only send `hello`, `pair_request`, `pair_confirm` and
`ping`. Anything else closes the connection with 4003.

## 6. Pairing

The responder shows a 6-digit code `c` (uniform over 000000 to 999999), for example in
`flickd pair` or in the extension panel. The user types it on the initiator.

Rules for the code:

- Valid for 120 seconds, single use, one pairing session at a time.
- Any failed pairing session invalidates the code on the responder. The responder
  then needs a new code.
- The initiator never retries a code that failed once; it asks the user for a new one.

### Transcript

After the hello exchange, I sends `pair_request {nonce_i}` and R replies with
`pair_request {nonce_r}` (32 random bytes each, base64url). Both compute:

```
T = SHA-256( "flick-pair-v1" ||
             len16(I.id) || I.id || len16(R.id) || R.id ||
             I.fingerprint_raw(32) || R.fingerprint_raw(32) ||
             I.xpub(32) || R.xpub(32) ||
             nonce_i(32) || nonce_r(32) )
```

`len16` is a 2-byte big-endian length. Each side uses the fingerprint it observed for the
peer where possible: the TLS fingerprint on the initiator side, and the `hello` value on the
responder side.

### Code authentication (20 commit-and-reveal rounds)

Let `b_k = (c >> k) & 1` for `k = 0..19` (`c < 2^20`). For each round `k`:

1. I → R: `pair_confirm {stage:"commit", round:k, commit: C_I}` where
   `C_I = SHA-256("I" || T || k(1 byte) || b_k(1 byte) || n_I)` and `n_I` is 16 fresh random bytes.
2. R → I: `pair_confirm {stage:"commit", round:k, commit: C_R}`, with `"R"` and its own `n_R`.
3. I → R: `pair_confirm {stage:"reveal", round:k, nonce: n_I}`. R recomputes `C_I` with its
   own `b_k`. On mismatch it sends `pair_confirm {stage:"result", ok:false}` and closes with 4004.
4. R → I: `pair_confirm {stage:"reveal", round:k, nonce: n_R}`. I checks the same way.

A side sends its reveal only after it holds the peer's commitment for that round.
The responder abandons the session if all 20 rounds do not finish within 30 seconds.

### Key derivation and confirmation

```
shared   = X25519(own_identity_private, peer_xpub)
pair_key = HKDF-SHA256(ikm = shared, salt = T, info = "flick pair key v1", L = 32)
mac_I    = HMAC-SHA256(pair_key, "flick-confirm-I" || T)
mac_R    = HMAC-SHA256(pair_key, "flick-confirm-R" || T)
```

I sends `pair_confirm {stage:"result", ok:true, mac: mac_I}`. R verifies, stores the pairing,
and replies `pair_confirm {stage:"result", ok:true, mac: mac_R}`. I verifies and stores.
If either MAC fails, the pairing is discarded on both sides.

Each side stores: peer `device_id`, name, platform, fingerprint, `xpub`, `pair_key`, and the
pairing time. After pairing, the connection continues as an authenticated session.
R sends `device_list` next.

## 7. File transfers

### Offer

Sender → receiver:

```json
{"type":"offer","payload":{
  "transfer_id":"<uuid>",
  "files":[{"index":0,"name":"IMG_0042.jpg","size":5242880,"mime":"image/jpeg","sha256":"<hex>"}],
  "total_size":5242880
}}
```

- `transfer_id` stays the same across reconnects. Offering the same id again is how a sender resumes.
- `name` is a base name only. Receivers sanitize it (section 9).
- `sha256` is the hex digest of the whole file, computed before the offer.

### Accept or decline

Receiver → sender:

- `accept {transfer_id, resume:[{index, offset}]}`. For each file, `offset` is the number of
  bytes already held from an earlier attempt with the same `transfer_id` (0 if none).
  Offsets are always multiples of 262144, except an offset equal to the file size, which means
  the file is complete.
- `decline {transfer_id, reason}` with reason `user`, `busy`, `too_large`, or `no_space`.

Linux shows a notification with Accept and Decline and auto-accepts when the setting is on.
Android auto-accepts from paired devices while the app is open, and the activity screen shows
the transfer. A receiver that does not answer within 120 seconds counts as `decline {reason:"timeout"}`.

### Chunks

Binary WebSocket message:

| Bytes | Field |
|---|---|
| 0 to 3 | ASCII `FLK1` |
| 4 to 19 | `transfer_id`, 16 raw UUID bytes |
| 20 to 23 | File index, u32 big-endian |
| 24 to 31 | Byte offset of this chunk in the file, u64 big-endian |
| 32 onward | Data, 1 to 262144 bytes |

Chunks of one file are sent in order with no gaps. Every chunk except the last carries
exactly 262144 bytes. A receiver that sees an offset other than the one it expects sends
`cancel {reason:"protocol"}`.

The receiver acknowledges progress with a JSON `chunk` frame at least every 4 MiB and at
the end of each file: `chunk {transfer_id, index, received}`. Senders keep at most 16 MiB
unacknowledged. Senders use acknowledgements for progress and as the resume floor.

### Done and hash check

After the last chunk of each file, the sender sends
`done {transfer_id, index, size, sha256}`. The receiver hashes the whole file on disk
(including any resumed prefix) and replies `done {transfer_id, index, status}` with
`status` set to `verified` or `hash_mismatch`. On `hash_mismatch` the receiver deletes the
partial file, and both sides report an error. A transfer is complete when every file is `verified`.

### Cancel

`cancel {transfer_id, reason}` can be sent by either side at any time. Reasons: `user`,
`protocol`, `io`, `revoked`. Receivers delete partial data on cancel. They keep it on
connection loss.

### Resume

If the connection drops, the receiver keeps `<dest>/.flick-partial/<transfer_id>.<index>.part`
and a small state file for 24 hours. The sender keeps the job and offers the same
`transfer_id` again once it reconnects (on Android, within the same app process; flickd also
across restarts). The receiver answers with `accept {resume}`, and the sender continues from
those offsets. The final hash covers the full file, so a corrupted resumed prefix is detected.

## 8. Text and links

- `text {text}`: at most 48 KiB of UTF-8.
- `url {url}`: an absolute `http`, `https` or `mailto` URL, at most 8 KiB. Anything else is
  rejected with `error {code:"bad_url"}`.

The receiver acknowledges with `done {ref: <frame id>, status:"delivered"}`. Text is placed in
a notification with a copy action. On Linux, flickd opens received `http`/`https` links in the
default browser when `auto_open` is on (the default); links on Android and `mailto` links get an
open action instead.

**Received files on Linux (`auto_open`).** A single received image opens in the default image
viewer. Any other file, or several files, is shown selected in the file manager
(`org.freedesktop.FileManager1.ShowItems`). A received file is never executed or opened in any
other app. `flickd config auto_open false` turns this off.

## 9. Receiver file handling

- Default destination: `~/Downloads/Flick` on Linux (configurable), and `Downloads/Flick`
  via MediaStore on Android.
- Names: strip directory components and NUL and control characters, replace `/` and `\`,
  reject `.` and `..`, cap at 200 bytes, and add ` (1)`, ` (2)` and so on when the name exists.
- Free space is checked before `accept`. If there is not enough, the receiver declines with `no_space`.

## 10. Keepalive and device list

- `ping {}` every 15 seconds from each side. A peer answers with `ping {reply_to:<id>}`.
  45 seconds without any frame closes the connection.
- `device_list {devices:[{id, name, platform, host, port, paired, online}]}` lists the devices
  the sender currently sees on the local network. The responder sends it after
  authentication. Senders may send it again when the list changes. Receivers may use it to
  find desktops when multicast is blocked, but they connect only to addresses on their own subnet.

## 11. Errors

`error {code, message, ref?}`. Codes: `incompatible_version`, `not_paired`, `pairing_failed`,
`code_expired`, `unknown_type`, `bad_frame`, `bad_url`, `unknown_transfer`, `internal`.
`message` is plain English for people. It never contains payload contents.

## 12. Revocation

Clearing a paired device deletes its record (fingerprint, `xpub`, `pair_key`) locally.
Open connections to it are closed with `error {code:"not_paired"}` and 4003. Its later
connection attempts fail at the proof check. A device that receives `not_paired` over a
connection it initiated to a pinned responder marks that pairing as revoked by the peer and
shows "Pair again".
