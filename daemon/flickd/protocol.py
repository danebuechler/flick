"""Flick protocol v1: control frames and binary chunk framing. No I/O here."""

from __future__ import annotations

import base64
import json
import re
import struct
import time
import uuid
from dataclasses import dataclass
from typing import Any

from . import MIN_PROTOCOL_VERSION, PROTOCOL_VERSION

CHUNK_SIZE = 256 * 1024
CHUNK_MAGIC = b"FLK1"
CHUNK_HEADER = struct.Struct(">4s16sIQ")  # magic, transfer id, file index, offset
CHUNK_HEADER_SIZE = CHUNK_HEADER.size  # 32
MAX_BINARY_FRAME = CHUNK_HEADER_SIZE + CHUNK_SIZE
MAX_JSON_FRAME = 64 * 1024
MAX_TEXT_BYTES = 48 * 1024
MAX_URL_BYTES = 8 * 1024
ACK_EVERY = 4 * 1024 * 1024
MAX_UNACKED = 16 * 1024 * 1024
WS_PATH = "/flick"
WS_SUBPROTOCOL = "flick.v1"
SERVICE_TYPE = "_flick._tcp"

MESSAGE_TYPES = frozenset({
    "hello", "pair_request", "pair_confirm", "offer", "accept", "decline", "chunk",
    "done", "cancel", "ping", "text", "url", "device_list", "error",
})
UNAUTHENTICATED_TYPES = frozenset({"hello", "pair_request", "pair_confirm", "ping", "error"})

# WebSocket close codes (protocol.md section 3)
CLOSE_MALFORMED = 4001
CLOSE_INCOMPATIBLE = 4002
CLOSE_NOT_PAIRED = 4003
CLOSE_PAIRING_FAILED = 4004
CLOSE_FINGERPRINT = 4005
CLOSE_DUPLICATE = 4009

_UUID_RE = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
_HEX64_RE = re.compile(r"^[0-9a-f]{64}$")


class ProtocolError(Exception):
    """A peer sent something that violates the protocol."""

    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code
        self.message = message


def new_id() -> str:
    return str(uuid.uuid4())


def now_ms() -> int:
    return int(time.time() * 1000)


def b64e(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def b64d(text: str, length: int | None = None) -> bytes:
    if not isinstance(text, str) or not re.fullmatch(r"[A-Za-z0-9_-]*", text):
        raise ProtocolError("bad_frame", "invalid base64url field")
    try:
        data = base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))
    except Exception as exc:  # pragma: no cover - regex above makes this rare
        raise ProtocolError("bad_frame", "invalid base64url field") from exc
    if length is not None and len(data) != length:
        raise ProtocolError("bad_frame", f"field must be {length} bytes")
    return data


def is_uuid(value: Any) -> bool:
    return isinstance(value, str) and bool(_UUID_RE.match(value))


def is_hex64(value: Any) -> bool:
    return isinstance(value, str) and bool(_HEX64_RE.match(value))


@dataclass
class Frame:
    type: str
    payload: dict
    id: str
    sender: str
    to: str | None
    timestamp: int

    def to_json(self) -> str:
        return json.dumps({
            "type": self.type,
            "id": self.id,
            "from": self.sender,
            "to": self.to,
            "timestamp": self.timestamp,
            "payload": self.payload,
        }, separators=(",", ":"), ensure_ascii=False)


def make_frame(ftype: str, payload: dict, sender: str, to: str | None) -> Frame:
    if ftype not in MESSAGE_TYPES:
        raise ValueError(f"unknown frame type {ftype}")
    return Frame(ftype, payload, new_id(), sender, to, now_ms())


def _req(payload: dict, key: str, kind: type | tuple[type, ...]):
    value = payload.get(key)
    if isinstance(value, bool) and kind is int:
        raise ProtocolError("bad_frame", f"{key} has the wrong type")
    if not isinstance(value, kind):
        raise ProtocolError("bad_frame", f"missing or invalid field {key}")
    return value


def _nonneg(payload: dict, key: str) -> int:
    value = _req(payload, key, int)
    if value < 0:
        raise ProtocolError("bad_frame", f"{key} must be >= 0")
    return value


def _validate_payload(ftype: str, p: dict) -> None:
    if ftype == "hello":
        _req(p, "protocol", int)
        _req(p, "min_protocol", int)
        name = _req(p, "name", str)
        if not 1 <= len(name) <= 63:
            raise ProtocolError("bad_frame", "name length")
        if p.get("platform") not in ("linux", "android"):
            raise ProtocolError("bad_frame", "platform")
        _req(p, "app_version", str)
        if not is_hex64(p.get("fingerprint")):
            raise ProtocolError("bad_frame", "fingerprint")
        b64d(_req(p, "xpub", str), 32)
        if "challenge" in p:
            b64d(_req(p, "challenge", str), 32)
        if "proof" in p:
            b64d(_req(p, "proof", str), 32)
    elif ftype == "pair_request":
        b64d(_req(p, "nonce", str), 32)
    elif ftype == "pair_confirm":
        stage = p.get("stage")
        if stage == "commit":
            _check_round(p)
            b64d(_req(p, "commit", str), 32)
        elif stage == "reveal":
            _check_round(p)
            b64d(_req(p, "nonce", str), 16)
        elif stage == "result":
            ok = _req(p, "ok", bool)
            if ok:
                b64d(_req(p, "mac", str), 32)
        else:
            raise ProtocolError("bad_frame", "pair_confirm stage")
    elif ftype == "offer":
        if not is_uuid(p.get("transfer_id")):
            raise ProtocolError("bad_frame", "transfer_id")
        files = _req(p, "files", list)
        if not 1 <= len(files) <= 1000:
            raise ProtocolError("bad_frame", "file count")
        total = 0
        for i, f in enumerate(files):
            if not isinstance(f, dict) or f.get("index") != i:
                raise ProtocolError("bad_frame", "file index order")
            name = _req(f, "name", str)
            if not 1 <= len(name) <= 1024:
                raise ProtocolError("bad_frame", "file name length")
            total += _nonneg(f, "size")
            if not is_hex64(f.get("sha256")):
                raise ProtocolError("bad_frame", "sha256")
        if _nonneg(p, "total_size") != total:
            raise ProtocolError("bad_frame", "total_size mismatch")
    elif ftype == "accept":
        if not is_uuid(p.get("transfer_id")):
            raise ProtocolError("bad_frame", "transfer_id")
        for r in _req(p, "resume", list):
            if not isinstance(r, dict):
                raise ProtocolError("bad_frame", "resume entry")
            _nonneg(r, "index")
            _nonneg(r, "offset")
    elif ftype in ("decline", "cancel"):
        if not is_uuid(p.get("transfer_id")):
            raise ProtocolError("bad_frame", "transfer_id")
        _req(p, "reason", str)
    elif ftype == "chunk":
        if not is_uuid(p.get("transfer_id")):
            raise ProtocolError("bad_frame", "transfer_id")
        _nonneg(p, "index")
        _nonneg(p, "received")
    elif ftype == "done":
        if "ref" in p:
            if not is_uuid(p.get("ref")):
                raise ProtocolError("bad_frame", "ref")
        else:
            if not is_uuid(p.get("transfer_id")):
                raise ProtocolError("bad_frame", "transfer_id")
            _nonneg(p, "index")
            if "status" in p:
                if p["status"] not in ("verified", "hash_mismatch"):
                    raise ProtocolError("bad_frame", "done status")
            else:
                _nonneg(p, "size")
                if not is_hex64(p.get("sha256")):
                    raise ProtocolError("bad_frame", "sha256")
    elif ftype == "text":
        text = _req(p, "text", str)
        if len(text.encode("utf-8")) > MAX_TEXT_BYTES:
            raise ProtocolError("bad_frame", "text too long")
    elif ftype == "url":
        url = _req(p, "url", str)
        if len(url.encode("utf-8")) > MAX_URL_BYTES:
            raise ProtocolError("bad_frame", "url too long")
    elif ftype == "device_list":
        for d in _req(p, "devices", list):
            if not isinstance(d, dict) or not is_uuid(d.get("id")):
                raise ProtocolError("bad_frame", "device entry")
    elif ftype == "error":
        _req(p, "code", str)
        _req(p, "message", str)
    elif ftype == "ping":
        if "reply_to" in p and not is_uuid(p["reply_to"]):
            raise ProtocolError("bad_frame", "reply_to")


def _check_round(p: dict) -> None:
    r = _req(p, "round", int)
    if not 0 <= r <= 19:
        raise ProtocolError("bad_frame", "round out of range")


def parse_frame(text: str | bytes) -> Frame:
    if isinstance(text, bytes):
        text = text.decode("utf-8")
    if len(text.encode("utf-8")) > MAX_JSON_FRAME:
        raise ProtocolError("bad_frame", "frame too large")
    try:
        obj = json.loads(text)
    except json.JSONDecodeError as exc:
        raise ProtocolError("bad_frame", "frame is not JSON") from exc
    if not isinstance(obj, dict):
        raise ProtocolError("bad_frame", "frame is not an object")
    ftype = obj.get("type")
    if not isinstance(ftype, str):
        raise ProtocolError("bad_frame", "missing type")
    if not is_uuid(obj.get("id")) or not is_uuid(obj.get("from")):
        raise ProtocolError("bad_frame", "missing id or from")
    to = obj.get("to")
    if to is not None and not is_uuid(to):
        raise ProtocolError("bad_frame", "invalid to")
    ts = obj.get("timestamp")
    if not isinstance(ts, int) or isinstance(ts, bool) or ts < 0:
        raise ProtocolError("bad_frame", "invalid timestamp")
    payload = obj.get("payload")
    if not isinstance(payload, dict):
        raise ProtocolError("bad_frame", "payload must be an object")
    if ftype not in MESSAGE_TYPES:
        raise ProtocolError("unknown_type", f"unknown frame type {ftype[:32]}")
    _validate_payload(ftype, payload)
    return Frame(ftype, payload, obj["id"], obj["from"], to, ts)


def negotiate_version(peer_protocol: int, peer_min: int) -> int:
    """Return the agreed version or raise ProtocolError(incompatible_version)."""
    agreed = min(PROTOCOL_VERSION, peer_protocol)
    if agreed < MIN_PROTOCOL_VERSION or agreed < peer_min:
        if peer_min > PROTOCOL_VERSION:
            msg = (f"This device speaks Flick protocol {PROTOCOL_VERSION}. The other device needs "
                   f"protocol {peer_min} or later. Update this device.")
        else:
            msg = (f"This device needs Flick protocol {MIN_PROTOCOL_VERSION} or later. The other "
                   f"device speaks protocol {peer_protocol}. Update the other device.")
        raise ProtocolError("incompatible_version", msg)
    return agreed


def pack_chunk(transfer_id: str, index: int, offset: int, data: bytes) -> bytes:
    if not 1 <= len(data) <= CHUNK_SIZE:
        raise ValueError("chunk data must be 1..262144 bytes")
    return CHUNK_HEADER.pack(CHUNK_MAGIC, uuid.UUID(transfer_id).bytes, index, offset) + data


def unpack_chunk(frame: bytes) -> tuple[str, int, int, memoryview]:
    if len(frame) <= CHUNK_HEADER_SIZE or len(frame) > MAX_BINARY_FRAME:
        raise ProtocolError("bad_frame", "chunk frame size")
    magic, tid, index, offset = CHUNK_HEADER.unpack_from(frame, 0)
    if magic != CHUNK_MAGIC:
        raise ProtocolError("bad_frame", "chunk magic")
    return str(uuid.UUID(bytes=tid)), index, offset, memoryview(frame)[CHUNK_HEADER_SIZE:]


def valid_url(url: str) -> bool:
    lowered = url.strip().lower()
    if lowered.startswith("mailto:"):
        return len(url) > 7
    m = re.match(r"^https?://[^\s/?#]+", lowered)
    return bool(m) and not any(c in url for c in "\r\n\t ")
