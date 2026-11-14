# flickd

The Flick daemon for Linux. See the repository README and `protocol/protocol.md`.

Modules:

| Module | Role | Network? |
|---|---|---|
| `protocol.py` | Frame envelope, validation, binary chunk header | no |
| `crypto.py` | Identity keys, certificates, fingerprints, pairing math | no |
| `pairing.py` | Sans-IO pairing state machines (initiator and responder) | no |
| `storage.py` | Config, identity, secret stores (libsecret, encrypted file, memory) | no |
| `transfer.py` | Outgoing jobs, incoming files, resume state, hash checks, name sanitizing | no |
| `transport.py` | TLS WebSocket server and client, handshake, connection loop | yes |
| `discovery.py` | Avahi mDNS publish and browse over D-Bus | yes |
| `core.py` | Daemon orchestration (devices, jobs, events) | yes |
| `dbus_service.py` | `org.flick.Daemon` on the session bus | session bus |
| `cli.py` | `flickd run/status/pair/send/...` | session bus |
