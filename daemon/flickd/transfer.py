"""Transfer bookkeeping: outgoing files, incoming partial files, resume and hash checks.

Filesystem only, no network. Blocking calls (hashing, writes) are small per call; callers in
the event loop run `sha256_file` in a worker thread.
"""

from __future__ import annotations

import hashlib
import json
import mimetypes
import os
import re
import shutil
import time
import unicodedata
from dataclasses import dataclass, field
from pathlib import Path

from .protocol import CHUNK_SIZE, ProtocolError

PARTIAL_DIR = ".flick-partial"
PARTIAL_TTL_S = 24 * 3600
_HASH_BLOCK = 4 * 1024 * 1024


def sha256_file(path: str | os.PathLike, limit: int | None = None) -> str:
    h = hashlib.sha256()
    remaining = limit
    with open(path, "rb") as f:
        while True:
            n = _HASH_BLOCK if remaining is None else min(_HASH_BLOCK, remaining)
            if n == 0:
                break
            block = f.read(n)
            if not block:
                break
            h.update(block)
            if remaining is not None:
                remaining -= len(block)
    return h.hexdigest()


def sanitize_name(name: str) -> str:
    """Return a safe base name (protocol.md section 9)."""
    name = unicodedata.normalize("NFC", name)
    name = name.replace("\\", "/").rsplit("/", 1)[-1]
    name = "".join(ch for ch in name if ch.isprintable() and ch not in "\x00")
    name = re.sub(r"[<>:\"|?*]", "_", name).strip().strip(".")
    if name in ("", ".", ".."):
        name = "file"
    encoded = name.encode("utf-8")
    if len(encoded) > 200:
        stem, dot, ext = name.rpartition(".")
        if dot and 0 < len(ext.encode()) <= 16:
            stem_b = stem.encode()[: 200 - len(ext.encode()) - 1].decode("utf-8", "ignore")
            name = f"{stem_b}.{ext}"
        else:
            name = encoded[:200].decode("utf-8", "ignore")
    return name


def unique_path(directory: Path, name: str) -> Path:
    candidate = directory / name
    stem, ext = os.path.splitext(name)
    n = 1
    while candidate.exists():
        candidate = directory / f"{stem} ({n}){ext}"
        n += 1
    resolved = candidate.resolve()
    if resolved.parent != directory.resolve():
        raise ProtocolError("bad_frame", "file name escapes destination")
    return candidate


# ---------------------------------------------------------------- outgoing

@dataclass
class OutFile:
    index: int
    path: Path
    name: str
    size: int
    sha256: str
    mime: str

    def meta(self) -> dict:
        return {"index": self.index, "name": self.name, "size": self.size, "mime": self.mime,
                "sha256": self.sha256}


def prepare_outgoing(paths: list[str]) -> list[OutFile]:
    """Stat and hash the files (blocking; run in a thread)."""
    files = []
    for i, p in enumerate(paths):
        path = Path(p).expanduser()
        if not path.is_file():
            raise FileNotFoundError(f"not a regular file: argument {i + 1}")
        size = path.stat().st_size
        mime = mimetypes.guess_type(path.name)[0] or "application/octet-stream"
        files.append(OutFile(i, path, path.name, size, sha256_file(path), mime))
    return files


def read_chunks(path: Path, offset: int, size: int):
    """Yield (offset, data) chunks of CHUNK_SIZE from `offset` to `size`."""
    with open(path, "rb") as f:
        f.seek(offset)
        pos = offset
        while pos < size:
            data = f.read(min(CHUNK_SIZE, size - pos))
            if not data:
                raise IOError("file shrank while sending")
            yield pos, data
            pos += len(data)


@dataclass
class OutgoingJob:
    transfer_id: str
    peer_id: str
    files: list[OutFile]
    created: float = field(default_factory=time.time)
    acked: dict[int, int] = field(default_factory=dict)
    verified: set[int] = field(default_factory=set)
    state: str = "offered"  # offered, sending, waiting, done, failed, declined, cancelled

    @property
    def total(self) -> int:
        return sum(f.size for f in self.files)

    def offer_payload(self) -> dict:
        return {"transfer_id": self.transfer_id, "files": [f.meta() for f in self.files],
                "total_size": self.total}

    def bytes_done(self) -> int:
        return sum(self.files[i].size if i in self.verified else self.acked.get(i, 0)
                   for i in range(len(self.files)))

    def resume_offsets(self, accept_payload: dict) -> dict[int, int]:
        offsets = {f.index: 0 for f in self.files}
        for r in accept_payload.get("resume", []):
            i, off = r["index"], r["offset"]
            if i not in offsets:
                raise ProtocolError("bad_frame", "resume index out of range")
            size = self.files[i].size
            if off > size or (off != size and off % CHUNK_SIZE):
                raise ProtocolError("bad_frame", "resume offset not chunk aligned")
            offsets[i] = off
        return offsets

    def to_state(self) -> dict:
        return {"transfer_id": self.transfer_id, "peer_id": self.peer_id, "created": self.created,
                "files": [{"path": str(f.path), **f.meta()} for f in self.files]}

    @classmethod
    def from_state(cls, d: dict) -> "OutgoingJob":
        files = [OutFile(f["index"], Path(f["path"]), f["name"], f["size"], f["sha256"], f["mime"])
                 for f in d["files"]]
        return cls(d["transfer_id"], d["peer_id"], files, created=d.get("created", time.time()))


# ---------------------------------------------------------------- incoming

@dataclass
class InFile:
    index: int
    name: str  # sanitized
    size: int
    sha256: str
    mime: str
    received: int = 0
    final_path: Path | None = None
    status: str = "pending"  # pending, verified, hash_mismatch


class IncomingTransfer:
    """Receives the files of one offer into <dest>/.flick-partial and moves them when verified."""

    def __init__(self, transfer_id: str, peer_id: str, offer: dict, dest: Path):
        self.transfer_id = transfer_id
        self.peer_id = peer_id
        self.dest = dest
        self.partial = dest / PARTIAL_DIR
        self.files = [InFile(f["index"], sanitize_name(f["name"]), f["size"], f["sha256"],
                             f.get("mime") or "application/octet-stream") for f in offer["files"]]
        self.total = offer["total_size"]
        self._fh: dict[int, object] = {}
        self._last_ack: dict[int, int] = {}

    # paths
    def part_path(self, index: int) -> Path:
        return self.partial / f"{self.transfer_id}.{index}.part"

    @property
    def state_path(self) -> Path:
        return self.partial / f"{self.transfer_id}.json"

    def free_space_ok(self) -> bool:
        self.dest.mkdir(parents=True, exist_ok=True)
        need = sum(f.size - f.received for f in self.files)
        return shutil.disk_usage(self.dest).free > need + 64 * 1024 * 1024

    def prepare(self) -> list[dict]:
        """Create dirs, look for resumable partial data, return the accept `resume` list."""
        self.partial.mkdir(parents=True, exist_ok=True)
        old = None
        if self.state_path.exists():
            try:
                old = json.loads(self.state_path.read_text())
            except ValueError:
                old = None
        same_offer = bool(old) and old.get("peer_id") == self.peer_id and \
            [(f["size"], f["sha256"]) for f in old.get("files", [])] == \
            [(f.size, f.sha256) for f in self.files]
        resume = []
        for f in self.files:
            part = self.part_path(f.index)
            have = part.stat().st_size if (same_offer and part.exists()) else 0
            done_before = same_offer and old["files"][f.index].get("status") == "verified"
            if done_before:
                f.status = "verified"
                f.received = f.size
                fp = old["files"][f.index].get("final_path")
                f.final_path = Path(fp) if fp else None
                resume.append({"index": f.index, "offset": f.size})
                continue
            if have > f.size:
                have = 0
            if have != f.size:
                have -= have % CHUNK_SIZE
            if part.exists() or have:
                with open(part, "r+b" if part.exists() else "wb") as fh:
                    fh.truncate(have)
            f.received = have
            resume.append({"index": f.index, "offset": have})
        self._save_state()
        return resume

    def _save_state(self) -> None:
        data = {"transfer_id": self.transfer_id, "peer_id": self.peer_id, "created": time.time(),
                "files": [{"size": f.size, "sha256": f.sha256, "status": f.status,
                           "final_path": str(f.final_path) if f.final_path else None}
                          for f in self.files]}
        tmp = self.state_path.with_suffix(".tmp")
        tmp.write_text(json.dumps(data))
        os.replace(tmp, self.state_path)

    def bytes_done(self) -> int:
        return sum(f.received for f in self.files)

    def write_chunk(self, index: int, offset: int, data: memoryview) -> int | None:
        """Append a chunk. Returns the received count when an ack is due, else None."""
        if not 0 <= index < len(self.files):
            raise ProtocolError("bad_frame", "chunk index out of range")
        f = self.files[index]
        if f.status == "verified" or offset != f.received or offset + len(data) > f.size:
            raise ProtocolError("bad_frame", "unexpected chunk offset")
        fh = self._fh.get(index)
        if fh is None:
            part = self.part_path(index)
            fh = open(part, "r+b" if part.exists() else "wb")
            fh.seek(f.received)
            self._fh[index] = fh
        fh.write(data)
        f.received += len(data)
        last = self._last_ack.get(index, 0)
        if f.received - last >= 4 * 1024 * 1024 or f.received == f.size:
            self._last_ack[index] = f.received
            return f.received
        return None

    def _close(self, index: int) -> None:
        fh = self._fh.pop(index, None)
        if fh is not None:
            fh.flush()
            os.fsync(fh.fileno())
            fh.close()

    def close_all(self) -> None:
        for i in list(self._fh):
            self._close(i)

    def finish_file(self, index: int, size: int, sha256: str) -> str:
        """Verify one file (blocking: hashes the file). Returns 'verified' or 'hash_mismatch'."""
        if not 0 <= index < len(self.files):
            raise ProtocolError("bad_frame", "done index out of range")
        f = self.files[index]
        if f.status == "verified":
            return "verified"
        self._close(index)
        part = self.part_path(index)
        if f.size == 0 and not part.exists():
            part.touch()
        if size != f.size or sha256 != f.sha256 or f.received != f.size:
            ok = False
        else:
            ok = sha256_file(part) == f.sha256
        if not ok:
            f.status = "hash_mismatch"
            part.unlink(missing_ok=True)
            f.received = 0
            self._save_state()
            return "hash_mismatch"
        target = unique_path(self.dest, f.name)
        os.replace(part, target)
        f.final_path = target
        f.status = "verified"
        self._save_state()
        return "verified"

    @property
    def complete(self) -> bool:
        return all(f.status == "verified" for f in self.files)

    def discard(self) -> None:
        self.close_all()
        for f in self.files:
            self.part_path(f.index).unlink(missing_ok=True)
        self.state_path.unlink(missing_ok=True)

    def cleanup_done(self) -> None:
        self.close_all()
        self.state_path.unlink(missing_ok=True)


def cleanup_stale_partials(dest: Path, ttl: float = PARTIAL_TTL_S) -> int:
    partial = dest / PARTIAL_DIR
    if not partial.is_dir():
        return 0
    removed = 0
    cutoff = time.time() - ttl
    for p in partial.iterdir():
        try:
            if p.stat().st_mtime < cutoff:
                p.unlink()
                removed += 1
        except OSError:
            pass
    return removed
