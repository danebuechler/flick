"""Daemon orchestration: devices, connections, pairing sessions, transfers and events."""

from __future__ import annotations

import asyncio
import collections
import json
import logging
import os
import time
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Callable

from . import crypto, transport
from .protocol import (
    CHUNK_SIZE, CLOSE_DUPLICATE, CLOSE_NOT_PAIRED, MAX_UNACKED, Frame, ProtocolError,
    pack_chunk, unpack_chunk, valid_url,
)
from .storage import ConfigFile, PairedDevice, PairingStore, SecretStore, load_identity, open_secret_store
from .transfer import IncomingTransfer, OutgoingJob, cleanup_stale_partials, prepare_outgoing, read_chunks
from .opener import Opener
from .transport import HandshakeError, short
from websockets.exceptions import ConnectionClosed

log = logging.getLogger("flickd")

NOT_REACHABLE = "not reachable on this network"
PAIR_CODE_TTL = 120.0
OFFER_TIMEOUT = 120.0
OUTGOING_TTL = 24 * 3600


class FlickError(Exception):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code
        self.message = message


@dataclass
class Device:
    id: str
    name: str
    platform: str
    host: str | None = None
    port: int | None = None
    paired: bool = False
    online: bool = False
    seen: float = 0.0  # last mDNS sighting (monotonic)


@dataclass
class PairSession:
    code: str
    expires: float
    in_use: bool = False


class Core:
    def __init__(self, home: Path | None = None, *, store: SecretStore | None = None,
                 bind_host: str = "0.0.0.0", port: int | None = None, discovery: bool = True,
                 debug: bool = False):
        self.cfg_file = ConfigFile(home)
        self.home = self.cfg_file.dir
        self.config = self.cfg_file.config
        self.store = store or open_secret_store(self.home, self.config.secret_backend)
        self.identity = load_identity(self.config, self.home, self.store)
        self.pairings = PairingStore(self.store)
        self.bind_host = bind_host
        self.port_override = port
        self.use_discovery = discovery
        self.debug = debug
        self.devices: dict[str, Device] = {}
        self.conns: dict[str, transport.Connection] = {}
        self.pair_session: PairSession | None = None
        self.outgoing: dict[str, OutgoingJob] = {}
        self.incoming: dict[str, IncomingTransfer] = {}
        self.pending_offers: dict[str, tuple[transport.Connection, IncomingTransfer, asyncio.TimerHandle]] = {}
        self.history: collections.deque = collections.deque(maxlen=50)
        self.inbox: collections.deque = collections.deque(maxlen=20)
        self._job_events: dict[str, asyncio.Event] = {}
        self._job_tasks: dict[str, asyncio.Task] = {}
        self._text_waiters: dict[str, asyncio.Future] = {}
        self._progress_at: dict[str, float] = {}
        self._listeners: list[Callable[..., None]] = []
        self._tasks: set[asyncio.Task] = set()
        self._connecting: set[str] = set()
        self.opener = Opener()
        self.server = None
        self.port = 0
        self.discovery = None
        for rec in self.pairings.all():
            self.devices[rec.device_id] = Device(rec.device_id, rec.name, rec.platform,
                                                 rec.last_host, rec.last_port, paired=True)

    # ------------------------------------------------------------ lifecycle
    async def start(self) -> None:
        port = self.port_override if self.port_override is not None else self.config.port
        try:
            self.server = await transport.serve(self, self.bind_host, port)
        except OSError:
            if port == 0 or self.port_override is not None:
                raise
            log.warning("port %d is busy; picking another", port)
            self.server = await transport.serve(self, self.bind_host, 0)
        self.port = self.server.sockets[0].getsockname()[1]
        if self.port_override is None and self.config.port != self.port:
            # Keep the same port across restarts so remembered addresses stay valid.
            self.cfg_file.update("port", self.port)
        log.info("flickd %s listening on port %d (device %s, secrets: %s)", _version(), self.port,
                 short(self.identity.device_id), self.store.name)
        dest = Path(self.config.download_dir)
        removed = cleanup_stale_partials(dest)
        if removed:
            log.info("removed %d stale partial files", removed)
        self._load_outgoing()
        if self.use_discovery:
            from .discovery import Discovery
            self.discovery = Discovery(self)
            try:
                await self.discovery.start()
            except Exception as exc:
                log.warning("mDNS unavailable (%s); manual host:port still works", exc)
                self.discovery = None
        self.spawn(self._reconnect_loop())

    async def stop(self) -> None:
        for t in list(self._tasks):
            t.cancel()
        for conn in list(self.conns.values()):
            await conn.close(1001, "shutdown")
        for inc in self.incoming.values():
            inc.close_all()
        if self.discovery:
            await self.discovery.stop()
        if self.server:
            self.server.close()
            await self.server.wait_closed()

    def spawn(self, coro) -> asyncio.Task:
        task = asyncio.create_task(coro)
        self._tasks.add(task)
        task.add_done_callback(self._task_done)
        return task

    def _task_done(self, task: asyncio.Task) -> None:
        self._tasks.discard(task)
        if not task.cancelled() and task.exception() is not None:
            exc = task.exception()
            log.error("background task failed: %s", type(exc).__name__, exc_info=self.debug and exc)

    # ------------------------------------------------------------ events
    def add_listener(self, fn: Callable[..., None]) -> None:
        self._listeners.append(fn)

    def emit(self, name: str, *args) -> None:
        for fn in self._listeners:
            try:
                fn(name, *args)
            except Exception:
                log.exception("event listener failed")

    # ------------------------------------------------------------ pairing session
    def start_pairing(self) -> str:
        old = self.pair_session
        if old is not None and time.monotonic() < old.expires:
            # Tell whoever is showing the old code that it no longer works, so they do not
            # mistake the next pairing (with the new code) for their own.
            log.info("pairing code replaced by a newer one")
            self.emit("PairingFinished", "", "superseded", False)
        self.pair_session = PairSession(crypto.new_code(), time.monotonic() + PAIR_CODE_TTL)
        log.info("pairing code issued, valid %ds", int(PAIR_CODE_TTL))
        return self.pair_session.code

    def pairing_session_take(self) -> int | None:
        s = self.pair_session
        if s is None or s.in_use or time.monotonic() > s.expires:
            return None
        s.in_use = True
        return int(s.code)

    def pairing_session_failed(self) -> None:
        log.info("pairing failed; code invalidated")
        self.pair_session = None
        self.emit("PairingFinished", "", "", False)
        self.emit("Error", "pairing_failed", "Pairing failed. Start pairing again for a new code.")

    def pairing_session_done(self, peer_id: str, name: str) -> None:
        self.pair_session = None
        log.info("paired with %s", short(peer_id))
        self.emit("PairingFinished", peer_id, name, True)

    def store_pairing(self, rec: PairedDevice) -> None:
        self.pairings.put(rec)
        dev = self.devices.get(rec.device_id) or Device(rec.device_id, rec.name, rec.platform)
        dev.paired = True
        dev.name = rec.name
        self.devices[rec.device_id] = dev

    async def join_pairing(self, address: str, code: str) -> str:
        host, port = _parse_address(address, self.devices)
        try:
            conn = await transport.connect(self, host, port, code=crypto.parse_code(code))
        except ValueError as exc:
            raise FlickError("bad_code", str(exc))
        except HandshakeError as exc:
            raise FlickError(exc.code, exc.message)
        except (OSError, asyncio.TimeoutError):
            raise FlickError("not_reachable", NOT_REACHABLE)
        self._remember_address(conn)
        self.emit("PairingFinished", conn.peer_id, conn.peer_name, True)
        return conn.peer_id

    def forget_device(self, device_id: str) -> bool:
        device_id = self.resolve_device(device_id)
        existed = self.pairings.remove(device_id)
        conn = self.conns.get(device_id)
        if conn:
            self.spawn(self._close_revoked(conn))
        dev = self.devices.get(device_id)
        if dev:
            dev.paired = False
            if not dev.host:
                self.devices.pop(device_id, None)
        log.info("forgot device %s", short(device_id))
        return existed

    async def _close_revoked(self, conn: transport.Connection) -> None:
        await conn.error("not_paired", "This device was removed from the other device's paired list.")
        await conn.close(CLOSE_NOT_PAIRED, "not paired")

    def on_revoked_by_peer(self, peer_id: str) -> None:
        log.info("device %s no longer accepts this device", short(peer_id))
        self.emit("Error", "revoked", "The other device removed this pairing. Pair again.")

    # ------------------------------------------------------------ connections
    async def on_connected(self, conn: transport.Connection) -> bool:
        pid = conn.peer_id
        existing = self.conns.get(pid)
        if existing is not None and not existing.closed.is_set():
            keep_initiator = min(self.identity.device_id, pid)
            if existing.initiator_id == keep_initiator and conn.initiator_id != keep_initiator:
                await conn.close(CLOSE_DUPLICATE, "duplicate")
                return False
            await existing.close(CLOSE_DUPLICATE, "duplicate")
        self.conns[pid] = conn
        rec = self.pairings.get(pid)
        dev = self.devices.get(pid) or Device(pid, conn.peer_name, conn.peer_platform)
        dev.name, dev.platform, dev.online, dev.paired = conn.peer_name, conn.peer_platform, True, True
        self.devices[pid] = dev
        if rec and rec.name != conn.peer_name:
            rec.name = conn.peer_name
            self.pairings.put(rec)
        if conn.role == "initiator":
            self._remember_address(conn)
        log.info("device %s online (%s)", short(pid), conn.peer_platform)
        self.emit("DeviceOnline", pid, conn.peer_name)
        for job in list(self.outgoing.values()):
            if job.peer_id == pid and job.state in ("waiting", "offered"):
                self.spawn(self._offer(conn, job))
        return True

    async def on_disconnected(self, conn: transport.Connection) -> None:
        pid = conn.peer_id
        if self.conns.get(pid) is not conn:
            return
        del self.conns[pid]
        dev = self.devices.get(pid)
        if dev:
            dev.online = False
        for tid, inc in list(self.incoming.items()):
            if inc.peer_id == pid:
                inc.close_all()
                del self.incoming[tid]
                self.emit("TransferDone", tid, pid, False, "interrupted; will resume when the device reconnects")
        for tid, (c, _inc, timer) in list(self.pending_offers.items()):
            if c is conn:
                timer.cancel()
                del self.pending_offers[tid]
        for job in self.outgoing.values():
            if job.peer_id == pid and job.state in ("sending", "offered"):
                job.state = "waiting"
                t = self._job_tasks.pop(job.transfer_id, None)
                if t:
                    t.cancel()
        for ref, fut in list(self._text_waiters.items()):
            if not fut.done():
                fut.set_exception(FlickError("not_reachable", NOT_REACHABLE))
        log.info("device %s offline", short(pid))
        self.emit("DeviceOffline", pid)

    def _remember_address(self, conn: transport.Connection) -> None:
        rec = self.pairings.get(conn.peer_id)
        if rec and conn.address and conn.role == "initiator":
            host, port = conn.address
            if (rec.last_host, rec.last_port) != (host, port):
                rec.last_host, rec.last_port = host, port
                self.pairings.put(rec)
            dev = self.devices.get(conn.peer_id)
            if dev:
                dev.host, dev.port = host, port

    async def ensure_connection(self, device_id: str) -> transport.Connection:
        conn = self.conns.get(device_id)
        if conn and not conn.closed.is_set():
            return conn
        dev = self.devices.get(device_id)
        rec = self.pairings.get(device_id)
        if rec is None:
            raise FlickError("not_paired", "That device is not paired.")
        if dev and dev.host and dev.port and dev.platform == "linux":
            try:
                return await transport.connect(self, dev.host, dev.port)
            except HandshakeError as exc:
                raise FlickError(exc.code, exc.message)
            except (OSError, asyncio.TimeoutError):
                pass
        raise FlickError("not_reachable", NOT_REACHABLE)

    async def _reconnect_loop(self) -> None:
        while True:
            await asyncio.sleep(10)
            for dev in list(self.devices.values()):
                if dev.paired and dev.platform == "linux" and dev.host and dev.port and \
                        dev.id not in self.conns:
                    self.spawn(self.try_connect(dev.id))

    async def try_connect(self, device_id: str) -> None:
        if device_id in self._connecting or device_id in self.conns:
            return
        self._connecting.add(device_id)
        try:
            await self.ensure_connection(device_id)
        except FlickError:
            pass
        finally:
            self._connecting.discard(device_id)

    # discovery callbacks
    def on_service_found(self, dev_id: str, name: str, platform: str, host: str, port: int) -> None:
        if dev_id == self.identity.device_id:
            return
        dev = self.devices.get(dev_id) or Device(dev_id, name, platform)
        dev.name, dev.platform, dev.host, dev.port, dev.seen = name, platform, host, port, time.monotonic()
        dev.paired = self.pairings.get(dev_id) is not None
        self.devices[dev_id] = dev
        if dev.paired and platform == "linux" and dev_id not in self.conns:
            self.spawn(self.try_connect(dev_id))

    def on_service_lost(self, dev_id: str) -> None:
        dev = self.devices.get(dev_id)
        if dev and not dev.paired and dev_id not in self.conns:
            self.devices.pop(dev_id, None)

    def device_list_payload(self) -> dict:
        devs = []
        for d in self.devices.values():
            if d.platform == "linux" and d.host and d.port:
                devs.append({"id": d.id, "name": d.name, "platform": d.platform, "host": d.host,
                             "port": d.port, "paired": d.paired, "online": d.online})
        return {"devices": devs}

    def on_device_list(self, conn, frame: Frame) -> None:
        pass  # Desktops rely on mDNS; phones use device_list as a discovery fallback.

    def resolve_device(self, name_or_id: str) -> str:
        """Exact id, exact name, unique name prefix, or unique id prefix (case-insensitive)."""
        if name_or_id in self.devices:
            return name_or_id
        q = name_or_id.strip().lower()
        devs = list(self.devices.values())
        for match in (lambda d: d.name.lower() == q, lambda d: d.name.lower().startswith(q),
                      lambda d: d.id.startswith(q)):
            hits = [d.id for d in devs if q and match(d)]
            if len(hits) == 1:
                return hits[0]
            if len(hits) > 1:
                raise FlickError("ambiguous_device", "Several devices match; use more of the name or the device id.")
        raise FlickError("unknown_device", "No paired or visible device has that name or id.")

    def list_devices(self) -> list[dict]:
        out = []
        for d in self.devices.values():
            item = asdict(d)
            item.pop("seen")
            item["reachable"] = d.online
            item["status"] = "online" if d.online else (NOT_REACHABLE if d.paired else "not paired")
            out.append(item)
        return sorted(out, key=lambda x: (not x["online"], not x["paired"], x["name"].lower()))

    # ------------------------------------------------------------ sending
    async def send_files(self, paths: list[str], device: str) -> str:
        device_id = self.resolve_device(device)
        conn = await self.ensure_connection(device_id)
        try:
            files = await asyncio.to_thread(prepare_outgoing, paths)
        except FileNotFoundError as exc:
            raise FlickError("bad_path", str(exc))
        job = OutgoingJob(_new_id(), device_id, files)
        self.outgoing[job.transfer_id] = job
        self._save_outgoing(job)
        log.info("transfer %s: offering %d files, %s to %s", short(job.transfer_id), len(files),
                 _size(job.total), short(device_id))
        await self._offer(conn, job)
        return job.transfer_id

    async def _offer(self, conn, job: OutgoingJob) -> None:
        job.state = "offered"
        self._job_events[job.transfer_id] = asyncio.Event()
        await conn.send("offer", job.offer_payload())

    async def _run_send(self, conn, job: OutgoingJob, offsets: dict[int, int]) -> None:
        tid = job.transfer_id
        event = self._job_events.setdefault(tid, asyncio.Event())
        job.state = "sending"
        try:
            for f in job.files:
                start = offsets.get(f.index, 0)
                job.acked[f.index] = start
                if start >= f.size and f.size > 0:
                    await conn.send("done", {"transfer_id": tid, "index": f.index, "size": f.size,
                                             "sha256": f.sha256})
                    continue
                sent = start
                gen = read_chunks(f.path, start, f.size)
                while True:
                    item = await asyncio.to_thread(next, gen, None)
                    if item is None:
                        break
                    off, data = item
                    while sent - job.acked.get(f.index, 0) >= MAX_UNACKED:
                        event.clear()
                        await asyncio.wait_for(event.wait(), 60)
                    await conn.send_binary(pack_chunk(tid, f.index, off, data))
                    sent += len(data)
                    self._progress(tid, job.peer_id, self._sent_total(job, f.index, sent), job.total)
                await conn.send("done", {"transfer_id": tid, "index": f.index, "size": f.size,
                                         "sha256": f.sha256})
        except asyncio.CancelledError:
            raise
        except (OSError, asyncio.TimeoutError, ConnectionClosed) as exc:
            log.warning("transfer %s: send interrupted (%s)", short(tid), type(exc).__name__)
            job.state = "waiting"

    def _sent_total(self, job: OutgoingJob, index: int, sent_in_file: int) -> int:
        return sum(f.size for f in job.files if f.index < index) + sent_in_file

    def _progress(self, tid: str, peer: str, done: int, total: int, force: bool = False) -> None:
        now = time.monotonic()
        if force or done >= total or now - self._progress_at.get(tid, 0) > 0.25:
            self._progress_at[tid] = now
            self.emit("TransferProgress", tid, peer, done, total)

    async def send_text(self, kind: str, content: str, device: str) -> str:
        if kind == "url" and not valid_url(content):
            raise FlickError("bad_url", "Only http, https and mailto links can be sent.")
        device_id = self.resolve_device(device)
        conn = await self.ensure_connection(device_id)
        payload = {"text": content} if kind == "text" else {"url": content}
        fut = asyncio.get_running_loop().create_future()
        ref = await conn.send(kind, payload)
        self._text_waiters[ref] = fut
        log.info("%s %s sent to %s", kind, short(ref), short(device_id))
        self.spawn(self._await_text_ack(ref, device_id, fut))
        return ref

    async def _await_text_ack(self, ref: str, device_id: str, fut: asyncio.Future) -> None:
        try:
            await asyncio.wait_for(fut, 15)
            self.emit("TransferDone", ref, device_id, True, "delivered")
            self.history.appendleft({"id": ref, "direction": "out", "kind": "text", "peer": device_id,
                                     "ok": True, "time": time.time()})
        except (asyncio.TimeoutError, FlickError):
            self.emit("TransferDone", ref, device_id, False, NOT_REACHABLE)
        finally:
            self._text_waiters.pop(ref, None)

    def cancel_transfer(self, tid: str) -> bool:
        job = self.outgoing.get(tid)
        inc = self.incoming.get(tid) or (self.pending_offers.get(tid) or (None, None, None))[1]
        peer = job.peer_id if job else (inc.peer_id if inc else None)
        if peer is None:
            return False
        conn = self.conns.get(peer)
        if conn:
            self.spawn(conn.send("cancel", {"transfer_id": tid, "reason": "user"}))
        self._finish_outgoing(tid, False, "cancelled") if job else None
        if inc:
            inc.discard()
            self.incoming.pop(tid, None)
            p = self.pending_offers.pop(tid, None)
            if p:
                p[2].cancel()
            self.emit("TransferDone", tid, peer, False, "cancelled")
        return True

    def _finish_outgoing(self, tid: str, ok: bool, detail: str) -> None:
        job = self.outgoing.pop(tid, None)
        if job is None:
            return
        job.state = "done" if ok else "failed"
        t = self._job_tasks.pop(tid, None)
        if t and t is not asyncio.current_task():
            t.cancel()
        self._job_events.pop(tid, None)
        (self.home / "outgoing" / f"{tid}.json").unlink(missing_ok=True)
        self.history.appendleft({"id": tid, "direction": "out", "kind": "files", "peer": job.peer_id,
                                 "files": len(job.files), "size": job.total, "ok": ok, "time": time.time()})
        log.info("transfer %s: %s", short(tid), "complete" if ok else detail)
        self.emit("TransferDone", tid, job.peer_id, ok, detail)

    def _save_outgoing(self, job: OutgoingJob) -> None:
        d = self.home / "outgoing"
        d.mkdir(exist_ok=True, mode=0o700)
        (d / f"{job.transfer_id}.json").write_text(json.dumps(job.to_state()))

    def _load_outgoing(self) -> None:
        d = self.home / "outgoing"
        if not d.is_dir():
            return
        for p in d.glob("*.json"):
            try:
                job = OutgoingJob.from_state(json.loads(p.read_text()))
            except (ValueError, KeyError):
                p.unlink(missing_ok=True)
                continue
            if time.time() - job.created > OUTGOING_TTL or not all(f.path.is_file() for f in job.files):
                p.unlink(missing_ok=True)
                continue
            job.state = "waiting"
            self.outgoing[job.transfer_id] = job
            log.info("transfer %s: will resume when the device reconnects", short(job.transfer_id))

    # ------------------------------------------------------------ receiving
    async def on_frame(self, conn: transport.Connection, frame: Frame) -> None:
        handler = getattr(self, f"_on_{frame.type}", None)
        if handler is None:
            if frame.type in ("hello", "pair_request", "pair_confirm"):
                await conn.error("bad_frame", "already authenticated", frame.id)
            return
        try:
            await handler(conn, frame)
        except ProtocolError as exc:
            await conn.error(exc.code, exc.message, frame.id)
        except FlickError as exc:
            await conn.error("internal", exc.message, frame.id)

    async def _on_offer(self, conn, frame: Frame) -> None:
        p = frame.payload
        tid = p["transfer_id"]
        if tid in self.incoming or tid in self.pending_offers:
            return
        dest = Path(self.config.download_dir)
        inc = IncomingTransfer(tid, conn.peer_id, p, dest)
        resuming = inc.state_path.exists()
        if not await asyncio.to_thread(inc.free_space_ok):
            await conn.send("decline", {"transfer_id": tid, "reason": "no_space"})
            return
        log.info("transfer %s: offer of %d files, %s from %s%s", short(tid), len(inc.files),
                 _size(inc.total), short(conn.peer_id), " (resume)" if resuming else "")
        if resuming or self.config.auto_accept:
            await self._accept(conn, inc)
            return
        timer = asyncio.get_running_loop().call_later(
            OFFER_TIMEOUT, lambda: self.spawn(self._expire_offer(tid)))
        self.pending_offers[tid] = (conn, inc, timer)
        first = inc.files[0].name
        self.emit("IncomingOffer", tid, conn.peer_id, conn.peer_name, len(inc.files), inc.total, first)

    async def _expire_offer(self, tid: str) -> None:
        item = self.pending_offers.pop(tid, None)
        if item:
            await item[0].send("decline", {"transfer_id": tid, "reason": "timeout"})
            self.emit("TransferDone", tid, item[1].peer_id, False, "offer expired")

    async def accept_offer(self, tid: str) -> None:
        item = self.pending_offers.pop(tid, None)
        if not item:
            raise FlickError("unknown_transfer", "No pending offer with that id.")
        conn, inc, timer = item
        timer.cancel()
        await self._accept(conn, inc)

    async def decline_offer(self, tid: str) -> None:
        item = self.pending_offers.pop(tid, None)
        if not item:
            raise FlickError("unknown_transfer", "No pending offer with that id.")
        conn, inc, timer = item
        timer.cancel()
        await conn.send("decline", {"transfer_id": tid, "reason": "user"})
        log.info("transfer %s: declined", short(tid))
        self.emit("TransferDone", tid, inc.peer_id, False, "declined")

    async def _accept(self, conn, inc: IncomingTransfer) -> None:
        resume = await asyncio.to_thread(inc.prepare)
        self.incoming[inc.transfer_id] = inc
        await conn.send("accept", {"transfer_id": inc.transfer_id, "resume": resume})
        self._progress(inc.transfer_id, inc.peer_id, inc.bytes_done(), inc.total, force=True)

    async def on_chunk(self, conn, data: bytes) -> None:
        tid, index, offset, body = unpack_chunk(data)
        inc = self.incoming.get(tid)
        if inc is None or inc.peer_id != conn.peer_id:
            raise ProtocolError("unknown_transfer", "chunk for unknown transfer")
        try:
            ack = inc.write_chunk(index, offset, body)
        except ProtocolError:
            await conn.send("cancel", {"transfer_id": tid, "reason": "protocol"})
            inc.discard()
            self.incoming.pop(tid, None)
            self.emit("TransferDone", tid, inc.peer_id, False, "protocol error")
            return
        except OSError:
            await conn.send("cancel", {"transfer_id": tid, "reason": "io"})
            inc.close_all()
            self.incoming.pop(tid, None)
            self.emit("TransferDone", tid, inc.peer_id, False, "write error")
            return
        if ack is not None:
            await conn.send("chunk", {"transfer_id": tid, "index": index, "received": ack})
        self._progress(tid, inc.peer_id, inc.bytes_done(), inc.total)

    async def _on_accept(self, conn, frame: Frame) -> None:
        tid = frame.payload["transfer_id"]
        job = self.outgoing.get(tid)
        if job is None or job.peer_id != conn.peer_id:
            raise ProtocolError("unknown_transfer", "accept for unknown transfer")
        offsets = job.resume_offsets(frame.payload)
        resumed = sum(offsets.values())
        log.info("transfer %s: accepted%s", short(tid), f", resuming at {_size(resumed)}" if resumed else "")
        old = self._job_tasks.pop(tid, None)
        if old:
            old.cancel()
        self._job_tasks[tid] = self.spawn(self._run_send(conn, job, offsets))

    async def _on_decline(self, conn, frame: Frame) -> None:
        tid = frame.payload["transfer_id"]
        if tid in self.outgoing and self.outgoing[tid].peer_id == conn.peer_id:
            self._finish_outgoing(tid, False, f"declined ({frame.payload['reason']})")

    async def _on_chunk(self, conn, frame: Frame) -> None:  # JSON acknowledgement
        p = frame.payload
        job = self.outgoing.get(p["transfer_id"])
        if job and job.peer_id == conn.peer_id:
            job.acked[p["index"]] = max(job.acked.get(p["index"], 0), p["received"])
            ev = self._job_events.get(job.transfer_id)
            if ev:
                ev.set()

    async def _on_done(self, conn, frame: Frame) -> None:
        p = frame.payload
        if "ref" in p:
            fut = self._text_waiters.get(p["ref"])
            if fut and not fut.done():
                fut.set_result(True)
            return
        tid = p["transfer_id"]
        if "status" in p:  # receiver's verdict on one of our files
            job = self.outgoing.get(tid)
            if job is None or job.peer_id != conn.peer_id:
                return
            if p["status"] == "verified":
                job.verified.add(p["index"])
                self._progress(tid, job.peer_id, job.bytes_done(), job.total, force=True)
                if len(job.verified) == len(job.files):
                    self._finish_outgoing(tid, True, "verified")
            else:
                self._finish_outgoing(tid, False, "hash mismatch")
            return
        inc = self.incoming.get(tid)
        if inc is None or inc.peer_id != conn.peer_id:
            raise ProtocolError("unknown_transfer", "done for unknown transfer")
        status = await asyncio.to_thread(inc.finish_file, p["index"], p["size"], p["sha256"])
        await conn.send("done", {"transfer_id": tid, "index": p["index"], "status": status})
        if status != "verified":
            log.warning("transfer %s: hash mismatch on file %d", short(tid), p["index"])
            inc.discard()
            self.incoming.pop(tid, None)
            self.emit("TransferDone", tid, inc.peer_id, False, "hash mismatch")
            return
        if inc.complete:
            inc.cleanup_done()
            self.incoming.pop(tid, None)
            first = inc.files[0].final_path
            self.history.appendleft({"id": tid, "direction": "in", "kind": "files", "peer": inc.peer_id,
                                     "files": len(inc.files), "size": inc.total, "ok": True,
                                     "time": time.time(), "path": str(first)})
            log.info("transfer %s: received and verified", short(tid))
            self._progress(tid, inc.peer_id, inc.total, inc.total, force=True)
            self.emit("TransferDone", tid, inc.peer_id, True, str(first))
            if self.config.auto_open:
                self.spawn(self.opener.files([f.final_path for f in inc.files]))

    async def _on_cancel(self, conn, frame: Frame) -> None:
        tid = frame.payload["transfer_id"]
        inc = self.incoming.pop(tid, None)
        if inc and inc.peer_id == conn.peer_id:
            inc.discard()
            self.emit("TransferDone", tid, inc.peer_id, False, "cancelled by sender")
        pend = self.pending_offers.pop(tid, None)
        if pend:
            pend[2].cancel()
            self.emit("TransferDone", tid, conn.peer_id, False, "cancelled by sender")
        if tid in self.outgoing and self.outgoing[tid].peer_id == conn.peer_id:
            self._finish_outgoing(tid, False, f"cancelled by receiver ({frame.payload['reason']})")

    async def _on_text(self, conn, frame: Frame) -> None:
        await self._incoming_text(conn, frame, "text", frame.payload["text"])

    async def _on_url(self, conn, frame: Frame) -> None:
        url = frame.payload["url"]
        if not valid_url(url):
            await conn.error("bad_url", "Only http, https and mailto links are accepted.", frame.id)
            return
        await self._incoming_text(conn, frame, "url", url)

    async def _incoming_text(self, conn, frame: Frame, kind: str, content: str) -> None:
        self.inbox.appendleft({"id": frame.id, "kind": kind, "from": conn.peer_id,
                               "from_name": conn.peer_name, "content": content, "time": time.time()})
        self.history.appendleft({"id": frame.id, "direction": "in", "kind": kind, "peer": conn.peer_id,
                                 "ok": True, "time": time.time()})
        log.info("%s %s received from %s", kind, short(frame.id), short(conn.peer_id))
        await conn.send("done", {"ref": frame.id, "status": "delivered"})
        self.emit("IncomingText", conn.peer_id, conn.peer_name, kind, content)
        if kind == "url" and self.config.auto_open:
            self.spawn(self.opener.link(content))

    async def _on_device_list(self, conn, frame: Frame) -> None:
        pass

    async def _on_error(self, conn, frame: Frame) -> None:
        code = frame.payload.get("code")
        if code == "not_paired":
            self.on_revoked_by_peer(conn.peer_id)
        else:
            log.info("peer %s reported error %s", short(conn.peer_id), code)

    # ------------------------------------------------------------ status
    def status(self) -> dict:
        return {
            "version": _version(), "device_id": self.identity.device_id, "name": self.config.name,
            "fingerprint": self.identity.fingerprint, "port": self.port,
            "addresses": _local_addresses(), "download_dir": self.config.download_dir,
            "auto_accept": self.config.auto_accept, "auto_open": self.config.auto_open,
            "secret_backend": self.store.name,
            "paired": len(self.pairings.all()), "online": len(self.conns),
            "mdns": self.discovery is not None,
            "pairing_active": bool(self.pair_session and time.monotonic() < self.pair_session.expires),
        }

    def transfers(self) -> list[dict]:
        active = []
        for job in self.outgoing.values():
            active.append({"id": job.transfer_id, "direction": "out", "peer": job.peer_id,
                           "state": job.state, "done": job.bytes_done(), "total": job.total,
                           "files": len(job.files)})
        for inc in self.incoming.values():
            active.append({"id": inc.transfer_id, "direction": "in", "peer": inc.peer_id,
                           "state": "receiving", "done": inc.bytes_done(), "total": inc.total,
                           "files": len(inc.files)})
        for tid, (_c, inc, _t) in self.pending_offers.items():
            active.append({"id": tid, "direction": "in", "peer": inc.peer_id, "state": "pending",
                           "done": 0, "total": inc.total, "files": len(inc.files),
                           "first_name": inc.files[0].name})
        return active

    def set_config(self, key: str, value) -> None:
        self.cfg_file.update(key, value)
        if key == "name" and self.discovery:
            self.spawn(self.discovery.republish())


def _new_id() -> str:
    import uuid
    return str(uuid.uuid4())


def _version() -> str:
    from . import __version__
    return __version__


def _size(n: int) -> str:
    for unit in ("B", "KiB", "MiB", "GiB"):
        if n < 1024 or unit == "GiB":
            return f"{n:.1f} {unit}" if unit != "B" else f"{n} B"
        n /= 1024
    return f"{n} B"


def _local_addresses() -> list[str]:
    import socket
    addrs = set()
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("192.0.2.1", 9))  # TEST-NET, no packet is sent for UDP connect
        addrs.add(s.getsockname()[0])
        s.close()
    except OSError:
        pass
    return sorted(addrs)


def _parse_address(address: str, devices: dict[str, Device]) -> tuple[str, int]:
    address = address.strip()
    for d in devices.values():
        if address in (d.id, d.name) and d.host and d.port:
            return d.host, d.port
    if address.startswith("["):
        host, _, rest = address[1:].partition("]")
        port = rest.lstrip(":")
    else:
        host, _, port = address.rpartition(":")
    if not host or not port.isdigit():
        raise FlickError("bad_address", "Use host:port, or the name of a device seen on this network.")
    return host, int(port)
