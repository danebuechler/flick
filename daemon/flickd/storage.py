"""Config, identity and secret storage. No network.

Secret backends:
  * LibsecretStore: GNOME Keyring through libsecret (default when available).
  * EncryptedFileStore: AES-256-GCM sealed JSON under the config dir (fallback).
  * MemoryStore: tests.
"""

from __future__ import annotations

import base64
import json
import logging
import os
import secrets
import time
import uuid
from dataclasses import asdict, dataclass, field
from pathlib import Path

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from . import crypto

log = logging.getLogger("flickd.storage")

KIND_PAIRING = "pairing"
KIND_IDENTITY = "identity"


def config_dir() -> Path:
    env = os.environ.get("FLICKD_HOME")
    if env:
        return Path(env)
    base = os.environ.get("XDG_CONFIG_HOME") or str(Path.home() / ".config")
    return Path(base) / "flickd"


def default_download_dir() -> Path:
    try:
        import subprocess
        out = subprocess.run(["xdg-user-dir", "DOWNLOAD"], capture_output=True, text=True, timeout=2)
        d = out.stdout.strip()
        if out.returncode == 0 and d and d != str(Path.home()):
            return Path(d) / "Flick"
    except Exception:
        pass
    return Path.home() / "Downloads" / "Flick"


def _private_dir(path: Path) -> Path:
    path.mkdir(parents=True, exist_ok=True)
    os.chmod(path, 0o700)
    return path


def _write_private(path: Path, data: bytes) -> None:
    tmp = path.with_suffix(path.suffix + ".tmp")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "wb") as f:
        f.write(data)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)


# ---------------------------------------------------------------- secret stores

class SecretStore:
    name = "abstract"

    def get(self, kind: str, key: str) -> bytes | None:
        raise NotImplementedError

    def set(self, kind: str, key: str, value: bytes, label: str) -> None:
        raise NotImplementedError

    def delete(self, kind: str, key: str) -> None:
        raise NotImplementedError

    def keys(self, kind: str) -> list[str]:
        raise NotImplementedError


class MemoryStore(SecretStore):
    name = "memory"

    def __init__(self):
        self._d: dict[tuple[str, str], bytes] = {}

    def get(self, kind, key):
        return self._d.get((kind, key))

    def set(self, kind, key, value, label=""):
        self._d[(kind, key)] = bytes(value)

    def delete(self, kind, key):
        self._d.pop((kind, key), None)

    def keys(self, kind):
        return sorted(k for (kd, k) in self._d if kd == kind)


class EncryptedFileStore(SecretStore):
    name = "file"

    def __init__(self, directory: Path):
        self.dir = _private_dir(directory)
        self.path = self.dir / "secrets.enc"
        key_path = self.dir / "secrets.key"
        if not key_path.exists():
            _write_private(key_path, AESGCM.generate_key(bit_length=256))
        self._aead = AESGCM(key_path.read_bytes())
        self._data = self._load()

    def _load(self) -> dict:
        if not self.path.exists():
            return {}
        blob = self.path.read_bytes()
        plain = self._aead.decrypt(blob[:12], blob[12:], b"flickd-secrets-v1")
        return json.loads(plain)

    def _save(self) -> None:
        nonce = secrets.token_bytes(12)
        plain = json.dumps(self._data).encode()
        _write_private(self.path, nonce + self._aead.encrypt(nonce, plain, b"flickd-secrets-v1"))

    def get(self, kind, key):
        v = self._data.get(kind, {}).get(key)
        return base64.b64decode(v) if v is not None else None

    def set(self, kind, key, value, label=""):
        self._data.setdefault(kind, {})[key] = base64.b64encode(value).decode()
        self._save()

    def delete(self, kind, key):
        if self._data.get(kind, {}).pop(key, None) is not None:
            self._save()

    def keys(self, kind):
        return sorted(self._data.get(kind, {}))


class LibsecretStore(SecretStore):
    """One keyring item per secret. Values are base64 text (libsecret stores strings)."""

    name = "libsecret"

    def __init__(self):
        import gi
        gi.require_version("Secret", "1")
        from gi.repository import Secret
        self._S = Secret
        self._schemas = {
            KIND_PAIRING: Secret.Schema.new("org.flick.Pairing", Secret.SchemaFlags.NONE,
                                            {"device_id": Secret.SchemaAttributeType.STRING}),
            KIND_IDENTITY: Secret.Schema.new("org.flick.Identity", Secret.SchemaFlags.NONE,
                                             {"name": Secret.SchemaAttributeType.STRING}),
        }
        self._attr = {KIND_PAIRING: "device_id", KIND_IDENTITY: "name"}
        # Probe: raises if no Secret Service is reachable.
        Secret.Service.get_sync(Secret.ServiceFlags.NONE, None)

    def get(self, kind, key):
        v = self._S.password_lookup_sync(self._schemas[kind], {self._attr[kind]: key}, None)
        return base64.b64decode(v) if v else None

    def set(self, kind, key, value, label=""):
        ok = self._S.password_store_sync(self._schemas[kind], {self._attr[kind]: key},
                                         self._S.COLLECTION_DEFAULT, label or f"Flick {kind}",
                                         base64.b64encode(value).decode(), None)
        if not ok:
            raise RuntimeError("libsecret store failed")

    def delete(self, kind, key):
        self._S.password_clear_sync(self._schemas[kind], {self._attr[kind]: key}, None)

    def keys(self, kind):
        flags = self._S.SearchFlags.ALL | self._S.SearchFlags.UNLOCK
        items = self._S.password_search_sync(self._schemas[kind], {}, flags, None) or []
        return sorted({i.get_attributes().get(self._attr[kind]) for i in items} - {None})


def open_secret_store(directory: Path, backend: str = "auto") -> SecretStore:
    backend = os.environ.get("FLICKD_SECRET_BACKEND", backend)
    if backend == "memory":
        return MemoryStore()
    if backend in ("auto", "libsecret"):
        try:
            return LibsecretStore()
        except Exception as exc:
            if backend == "libsecret":
                raise
            log.warning("Secret Service unavailable (%s); using the encrypted file store",
                        type(exc).__name__)
    return EncryptedFileStore(directory)


# ---------------------------------------------------------------- pairing records

@dataclass
class PairedDevice:
    device_id: str
    name: str
    platform: str
    fingerprint: str  # hex
    xpub: str  # base64url
    pair_key: str  # base64url
    paired_at: float = field(default_factory=time.time)
    last_host: str | None = None
    last_port: int | None = None

    def key_bytes(self) -> bytes:
        from .protocol import b64d
        return b64d(self.pair_key, 32)


class PairingStore:
    def __init__(self, store: SecretStore):
        self.store = store
        self._cache: dict[str, PairedDevice] = {}
        for k in store.keys(KIND_PAIRING):
            raw = store.get(KIND_PAIRING, k)
            if raw:
                try:
                    self._cache[k] = PairedDevice(**json.loads(raw))
                except (TypeError, ValueError):
                    log.warning("ignoring unreadable pairing record %s", k[:8])

    def get(self, device_id: str) -> PairedDevice | None:
        return self._cache.get(device_id)

    def all(self) -> list[PairedDevice]:
        return list(self._cache.values())

    def put(self, rec: PairedDevice) -> None:
        self.store.set(KIND_PAIRING, rec.device_id, json.dumps(asdict(rec)).encode(),
                       f"Flick paired device {rec.name}")
        self._cache[rec.device_id] = rec

    def remove(self, device_id: str) -> bool:
        existed = device_id in self._cache
        self.store.delete(KIND_PAIRING, device_id)
        self._cache.pop(device_id, None)
        return existed


# ---------------------------------------------------------------- config and identity

@dataclass
class Config:
    device_id: str
    name: str
    download_dir: str
    port: int = 0
    auto_accept: bool = False
    secret_backend: str = "auto"
    auto_open: bool = True  # open received images/links, show received files in the file manager

    EDITABLE = ("name", "download_dir", "port", "auto_accept", "auto_open")


class ConfigFile:
    def __init__(self, directory: Path | None = None):
        self.dir = _private_dir(directory or config_dir())
        self.path = self.dir / "config.json"
        if self.path.exists():
            data = json.loads(self.path.read_text())
            known = {k: v for k, v in data.items() if k in Config.__dataclass_fields__}
            self.config = Config(**known)
        else:
            import socket
            self.config = Config(device_id=str(uuid.uuid4()),
                                 name=socket.gethostname()[:63] or "Linux",
                                 download_dir=str(default_download_dir()))
            self.save()

    def save(self) -> None:
        _write_private(self.path, json.dumps(asdict(self.config), indent=2).encode())

    def update(self, key: str, value) -> None:
        if key not in Config.EDITABLE:
            raise KeyError(key)
        if key == "port":
            value = int(value)
            if not 0 <= value <= 65535:
                raise ValueError("port out of range")
        elif key in ("auto_accept", "auto_open"):
            value = value if isinstance(value, bool) else str(value).lower() in ("1", "true", "yes", "on")
        elif key == "name":
            value = str(value).strip()[:63]
            if not value:
                raise ValueError("name must not be empty")
        elif key == "download_dir":
            value = str(Path(os.path.expanduser(str(value))).absolute())
        setattr(self.config, key, value)
        self.save()


@dataclass
class Identity:
    device_id: str
    xkey: object  # X25519PrivateKey
    xpub: bytes
    cert_path: Path
    key_path: Path
    fingerprint: str


def load_identity(cfg: Config, directory: Path, store: SecretStore) -> Identity:
    raw = store.get(KIND_IDENTITY, "x25519")
    if raw is None:
        key = crypto.generate_x25519()
        store.set(KIND_IDENTITY, "x25519", crypto.x25519_private_bytes(key), "Flick identity key")
    else:
        key = crypto.x25519_from_bytes(raw)
    tls = _private_dir(directory / "tls")
    cert_path, key_path = tls / "cert.pem", tls / "key.pem"
    if not cert_path.exists() or not key_path.exists():
        cert_pem, key_pem = crypto.generate_certificate(cfg.device_id)
        _write_private(key_path, key_pem)
        _write_private(cert_path, cert_pem)
    fp = crypto.fingerprint_pem(cert_path.read_bytes())
    return Identity(cfg.device_id, key, crypto.x25519_public_bytes(key), cert_path, key_path, fp)
