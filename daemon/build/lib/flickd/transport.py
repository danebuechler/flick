"""TLS 1.3 WebSocket transport, handshake and per-connection loop (protocol.md sections 3 to 6)."""

from __future__ import annotations

import asyncio
import logging
import secrets
import ssl
from typing import TYPE_CHECKING

from websockets.asyncio.client import connect as ws_connect
from websockets.asyncio.server import serve as ws_serve
from websockets.exceptions import ConnectionClosed

from . import PROTOCOL_VERSION, MIN_PROTOCOL_VERSION, __version__, crypto
from .pairing import Initiator, PairingFailed, Responder
from .protocol import (
    CLOSE_FINGERPRINT, CLOSE_INCOMPATIBLE, CLOSE_MALFORMED, CLOSE_NOT_PAIRED,
    CLOSE_PAIRING_FAILED, MAX_BINARY_FRAME, MAX_JSON_FRAME, UNAUTHENTICATED_TYPES, WS_PATH,
    WS_SUBPROTOCOL, Frame, ProtocolError, b64d, b64e, make_frame, negotiate_version, parse_frame,
)
from .storage import PairedDevice

if TYPE_CHECKING:
    from .core import Core

log = logging.getLogger("flickd.transport")

HANDSHAKE_TIMEOUT = 30.0
PING_INTERVAL = 15.0
IDLE_TIMEOUT = 45.0


class HandshakeError(Exception):
    def __init__(self, code: str, message: str, remote: bool = False):
        super().__init__(message)
        self.code = code
        self.message = message
        self.remote = remote  # True when the peer sent this as an `error` frame


def server_ssl_context(cert_path, key_path) -> ssl.SSLContext:
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_3
    ctx.load_cert_chain(cert_path, key_path)
    return ctx


def client_ssl_context() -> ssl.SSLContext:
    # Trust comes from fingerprint pinning, not the CA system (security.md).
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_3
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    return ctx


def _observed_fingerprint(ws) -> str:
    sslobj = ws.transport.get_extra_info("ssl_object")
    der = sslobj.getpeercert(binary_form=True)
    if not der:
        raise HandshakeError("bad_frame", "peer sent no certificate")
    return crypto.fingerprint_der(der)


def short(device_id: str | None) -> str:
    return (device_id or "?")[:8]


class Connection:
    """One authenticated (or authenticating) WebSocket to a peer."""

    def __init__(self, core: "Core", ws, role: str, address: tuple[str, int] | None):
        self.core = core
        self.ws = ws
        self.role = role  # "initiator" or "responder"
        self.address = address
        self.peer_id: str | None = None
        self.peer_name = ""
        self.peer_platform = ""
        self.authenticated = False
        self.paired_now = False
        self.closed = asyncio.Event()
        self._last_rx = asyncio.get_running_loop().time()
        self._send_lock = asyncio.Lock()

    @property
    def initiator_id(self) -> str:
        return self.core.identity.device_id if self.role == "initiator" else self.peer_id

    # ------------------------------------------------------------ sending
    async def send(self, ftype: str, payload: dict) -> str:
        frame = make_frame(ftype, payload, self.core.identity.device_id, self.peer_id)
        if self.core.debug:
            log.debug("tx %s to %s", ftype, short(self.peer_id))
        async with self._send_lock:
            await self.ws.send(frame.to_json())
        return frame.id

    async def send_binary(self, data: bytes) -> None:
        async with self._send_lock:
            await self.ws.send(data)

    async def error(self, code: str, message: str, ref: str | None = None) -> None:
        payload = {"code": code, "message": message}
        if ref:
            payload["ref"] = ref
        try:
            await self.send("error", payload)
        except ConnectionClosed:
            pass

    async def close(self, code: int = 1000, reason: str = "") -> None:
        try:
            await self.ws.close(code, reason[:120])
        except Exception:
            pass

    # ------------------------------------------------------------ receiving
    async def _recv(self, timeout: float = HANDSHAKE_TIMEOUT) -> Frame:
        msg = await asyncio.wait_for(self.ws.recv(), timeout)
        self._last_rx = asyncio.get_running_loop().time()
        if isinstance(msg, bytes):
            raise HandshakeError("bad_frame", "binary frame before authentication")
        frame = parse_frame(msg)
        if self.core.debug:
            log.debug("rx %s from %s", frame.type, short(frame.sender))
        if frame.type == "error":
            raise HandshakeError(frame.payload.get("code", "internal"), frame.payload.get("message", ""),
                                 remote=True)
        if frame.type not in UNAUTHENTICATED_TYPES and frame.type != "device_list":
            raise HandshakeError("not_paired", "frame type not allowed before authentication")
        return frame

    def _hello_payload(self, **extra) -> dict:
        ident = self.core.identity
        p = {
            "protocol": PROTOCOL_VERSION,
            "min_protocol": MIN_PROTOCOL_VERSION,
            "name": self.core.config.name,
            "platform": "linux",
            "app_version": __version__,
            "fingerprint": ident.fingerprint,
            "xpub": b64e(ident.xpub),
        }
        p.update(extra)
        return p

    def _own_party(self) -> crypto.Party:
        ident = self.core.identity
        return crypto.Party(ident.device_id, bytes.fromhex(ident.fingerprint), ident.xpub)

    def _check_version(self, hello: Frame) -> None:
        negotiate_version(hello.payload["protocol"], hello.payload["min_protocol"])

    def _note_peer(self, hello: Frame) -> None:
        if hello.sender == self.core.identity.device_id:
            raise HandshakeError("bad_frame", "connected to self")
        self.peer_id = hello.sender
        self.peer_name = hello.payload["name"]
        self.peer_platform = hello.payload["platform"]

    async def _run_pairing(self, machine, first_out) -> bytes:
        out = first_out
        while True:
            for ftype, payload in out:
                await self.send(ftype, payload)
            if machine.done:
                return machine.pair_key
            frame = await self._recv()
            if frame.type == "pair_request" and isinstance(machine, Initiator):
                out = machine.on_pair_request(frame.payload)
            elif frame.type == "pair_confirm":
                out = machine.on_pair_confirm(frame.payload)
            elif frame.type == "ping":
                out = []
            else:
                raise PairingFailed("unexpected frame during pairing")

    async def handshake_responder(self) -> None:
        core = self.core
        challenge = secrets.token_bytes(32)
        await self.send("hello", self._hello_payload(challenge=b64e(challenge)))
        hello = await self._recv()
        if hello.type != "hello":
            raise HandshakeError("bad_frame", "expected hello")
        self._check_version(hello)
        self._note_peer(hello)
        p = hello.payload
        if "proof" in p:
            rec = core.pairings.get(self.peer_id)
            proof = b64d(p["proof"], 32)
            ok = rec is not None and rec.fingerprint == p["fingerprint"] and rec.xpub == p["xpub"] and \
                crypto.ct_equal(proof, crypto.auth_proof(rec.key_bytes(), challenge,
                                                          core.identity.fingerprint, self.peer_id))
            if not ok:
                raise HandshakeError("not_paired", "This device is not paired with the other device. Pair again.")
        else:
            req = await self._recv()
            if req.type != "pair_request":
                raise HandshakeError("not_paired", "This device is not paired with the other device. Pair again.")
            session = core.pairing_session_take()
            if session is None:
                raise HandshakeError("code_expired", "No pairing code is active on this desktop. Start pairing to get a code.")
            peer = crypto.Party(self.peer_id, bytes.fromhex(p["fingerprint"]), b64d(p["xpub"], 32))
            machine = Responder(session, self._own_party(), core.identity.xkey)
            try:
                out = machine.on_pair_request(req.payload, peer)
                pair_key = await self._run_pairing(machine, out)
            except (PairingFailed, ProtocolError, asyncio.TimeoutError) as exc:
                core.pairing_session_failed()
                try:
                    await self.send("pair_confirm", {"stage": "result", "ok": False})
                except ConnectionClosed:
                    pass
                raise HandshakeError("pairing_failed", "Pairing failed. Check the code and try again with a new code.") from exc
            core.store_pairing(PairedDevice(self.peer_id, self.peer_name, self.peer_platform,
                                            p["fingerprint"], p["xpub"], b64e(pair_key)))
            core.pairing_session_done(self.peer_id, self.peer_name)
            self.paired_now = True
        self.authenticated = True
        await self.send("device_list", core.device_list_payload())

    async def handshake_initiator(self, observed_fp: str, code: int | None) -> None:
        core = self.core
        hello = await self._recv()
        if hello.type != "hello":
            raise HandshakeError("bad_frame", "expected hello")
        self._check_version(hello)
        p = hello.payload
        if p["fingerprint"] != observed_fp:
            await self.close(CLOSE_FINGERPRINT, "fingerprint mismatch")
            raise HandshakeError("fingerprint", "certificate fingerprint does not match hello")
        self._note_peer(hello)
        if "challenge" not in p:
            raise HandshakeError("bad_frame", "responder hello without challenge")
        challenge = b64d(p["challenge"], 32)
        rec = core.pairings.get(self.peer_id)
        if code is None:
            if rec is None:
                raise HandshakeError("not_paired", "Not paired with this device.")
            if rec.fingerprint != observed_fp or rec.xpub != p["xpub"]:
                await self.close(CLOSE_FINGERPRINT, "fingerprint mismatch")
                raise HandshakeError("fingerprint", "The device presented a different certificate than the one paired. Pair again.")
            proof = crypto.auth_proof(rec.key_bytes(), challenge, observed_fp, core.identity.device_id)
            await self.send("hello", self._hello_payload(proof=b64e(proof)))
        else:
            await self.send("hello", self._hello_payload())
            peer = crypto.Party(self.peer_id, bytes.fromhex(observed_fp), b64d(p["xpub"], 32))
            machine = Initiator(code, self._own_party(), core.identity.xkey)
            try:
                pair_key = await self._run_pairing(machine, machine.start(peer))
            except (PairingFailed, ProtocolError) as exc:
                try:
                    await self.send("pair_confirm", {"stage": "result", "ok": False})
                except ConnectionClosed:
                    pass
                raise HandshakeError("pairing_failed", "Pairing failed. Get a new code on the other device and try again.") from exc
            core.store_pairing(PairedDevice(self.peer_id, self.peer_name, self.peer_platform,
                                            observed_fp, p["xpub"], b64e(pair_key)))
            self.paired_now = True
        frame = await self._recv()
        if frame.type != "device_list":
            raise HandshakeError("bad_frame", "expected device_list")
        self.authenticated = True
        core.on_device_list(self, frame)

    # ------------------------------------------------------------ main loop
    async def run_loop(self) -> None:
        pinger = asyncio.create_task(self._keepalive())
        try:
            async for msg in self.ws:
                self._last_rx = asyncio.get_running_loop().time()
                try:
                    if isinstance(msg, bytes):
                        if len(msg) > MAX_BINARY_FRAME:
                            raise ProtocolError("bad_frame", "binary frame too large")
                        await self.core.on_chunk(self, msg)
                        continue
                    frame = parse_frame(msg)
                except ProtocolError as exc:
                    if exc.code == "unknown_type":
                        await self.error("unknown_type", exc.message)
                        continue
                    log.warning("protocol error from %s: %s", short(self.peer_id), exc.message)
                    await self.error(exc.code, exc.message)
                    await self.close(CLOSE_MALFORMED, "protocol error")
                    break
                if frame.sender != self.peer_id:
                    await self.close(CLOSE_MALFORMED, "sender changed")
                    break
                if self.core.debug:
                    log.debug("rx %s from %s", frame.type, short(self.peer_id))
                if frame.type == "ping":
                    if "reply_to" not in frame.payload:
                        await self.send("ping", {"reply_to": frame.id})
                    continue
                await self.core.on_frame(self, frame)
        except ConnectionClosed:
            pass
        finally:
            pinger.cancel()
            self.closed.set()

    async def _keepalive(self) -> None:
        loop = asyncio.get_running_loop()
        try:
            while True:
                await asyncio.sleep(PING_INTERVAL)
                if loop.time() - self._last_rx > IDLE_TIMEOUT:
                    log.info("connection to %s idle, closing", short(self.peer_id))
                    await self.close(1001, "idle")
                    return
                await self.send("ping", {})
        except (ConnectionClosed, asyncio.CancelledError):
            pass


async def _fail_handshake(conn: Connection, exc: Exception) -> None:
    if isinstance(exc, ProtocolError):
        code, msg = exc.code, exc.message
    elif isinstance(exc, HandshakeError):
        code, msg = exc.code, exc.message
    elif isinstance(exc, asyncio.TimeoutError):
        code, msg = "bad_frame", "handshake timed out"
    else:
        code, msg = "internal", "handshake failed"
    close = {"incompatible_version": CLOSE_INCOMPATIBLE, "pairing_failed": CLOSE_PAIRING_FAILED,
             "not_paired": CLOSE_NOT_PAIRED, "code_expired": CLOSE_NOT_PAIRED}.get(code, CLOSE_MALFORMED)
    await conn.error(code, msg)
    await conn.close(close, code)


async def serve(core: "Core", host: str, port: int):
    ctx = server_ssl_context(core.identity.cert_path, core.identity.key_path)

    async def handler(ws):
        if ws.request.path != WS_PATH:
            await ws.close(1008, "bad path")
            return
        addr = ws.remote_address[:2] if ws.remote_address else None
        conn = Connection(core, ws, "responder", addr)
        try:
            await conn.handshake_responder()
        except (HandshakeError, ProtocolError, asyncio.TimeoutError) as exc:
            log.info("refused connection from %s: %s", short(conn.peer_id),
                     getattr(exc, "code", type(exc).__name__))
            await _fail_handshake(conn, exc)
            return
        except ConnectionClosed:
            return
        if not await core.on_connected(conn):
            return
        try:
            await conn.run_loop()
        finally:
            await core.on_disconnected(conn)

    return await ws_serve(handler, host, port, ssl=ctx, subprotocols=[WS_SUBPROTOCOL],
                          max_size=max(MAX_JSON_FRAME, MAX_BINARY_FRAME), ping_interval=None,
                          compression=None, open_timeout=10)


async def connect(core: "Core", host: str, port: int, code: int | None = None) -> Connection:
    """Open an authenticated connection (or pair when `code` is given). Starts its loop."""
    hostport = f"[{host}]:{port}" if ":" in host else f"{host}:{port}"
    ws = await asyncio.wait_for(
        ws_connect(f"wss://{hostport}{WS_PATH}", ssl=client_ssl_context(),
                   subprotocols=[WS_SUBPROTOCOL], max_size=max(MAX_JSON_FRAME, MAX_BINARY_FRAME),
                   ping_interval=None, compression=None, open_timeout=5),
        timeout=6)
    conn = Connection(core, ws, "initiator", (host, port))
    try:
        observed = _observed_fingerprint(ws)
        await conn.handshake_initiator(observed, code)
    except (HandshakeError, ProtocolError, asyncio.TimeoutError) as exc:
        remote = isinstance(exc, HandshakeError) and exc.remote
        if remote and exc.code == "not_paired" and code is None and conn.peer_id:
            core.on_revoked_by_peer(conn.peer_id)
        if not remote and not (isinstance(exc, HandshakeError) and exc.code == "fingerprint"):
            await _fail_handshake(conn, exc)
        await conn.close()
        raise
    except BaseException:
        await conn.close()
        raise
    if not await core.on_connected(conn):
        raise HandshakeError("bad_frame", "duplicate connection")

    async def loop():
        try:
            await conn.run_loop()
        finally:
            await core.on_disconnected(conn)

    core.spawn(loop())
    return conn
