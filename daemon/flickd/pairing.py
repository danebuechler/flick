"""Sans-IO pairing state machines (protocol.md section 6).

Each machine consumes payloads of `pair_request` / `pair_confirm` frames and returns the
list of (type, payload) tuples to send. When `done` is True, `pair_key` holds the result.
Any failure raises PairingFailed; the caller sends `pair_confirm {stage:result, ok:false}`
and closes the connection with 4004.
"""

from __future__ import annotations

import secrets
import time

from . import crypto
from .protocol import b64d, b64e

Out = list[tuple[str, dict]]


class PairingFailed(Exception):
    pass


class _Base:
    role: bytes
    peer_role: bytes

    def __init__(self, code: int, own: crypto.Party, own_key, rng=secrets.token_bytes):
        if not 0 <= code < crypto.CODE_SPACE:
            raise ValueError("code out of range")
        self._code = code
        self.own = own
        self._key = own_key
        self._rng = rng
        self.peer: crypto.Party | None = None
        self.t: bytes | None = None
        self.round = 0
        self._own_nonce: bytes | None = None
        self._peer_commit: bytes | None = None
        self.pair_key: bytes | None = None
        self.done = False
        self.failed = False
        self.started = time.monotonic()

    def _commit(self) -> dict:
        self._own_nonce = self._rng(16)
        c = crypto.commitment(self.role, self.t, self.round, crypto.code_bit(self._code, self.round),
                              self._own_nonce)
        return {"stage": "commit", "round": self.round, "commit": b64e(c)}

    def _reveal(self) -> dict:
        return {"stage": "reveal", "round": self.round, "nonce": b64e(self._own_nonce)}

    def _check_reveal(self, payload: dict) -> None:
        nonce = b64d(payload["nonce"], 16)
        expect = crypto.commitment(self.peer_role, self.t, self.round,
                                   crypto.code_bit(self._code, self.round), nonce)
        if self._peer_commit is None or not crypto.ct_equal(expect, self._peer_commit):
            self._fail("code mismatch")
        self._peer_commit = None

    def _fail(self, why: str):
        self.failed = True
        raise PairingFailed(why)

    def _expect_round(self, payload: dict):
        if payload.get("round") != self.round:
            self._fail("round out of order")


class Initiator(_Base):
    """The device where the user types the code (the phone, or `flickd pair --code`)."""

    role, peer_role = b"I", b"R"

    def __init__(self, code: int, own: crypto.Party, own_key, rng=secrets.token_bytes):
        super().__init__(code, own, own_key, rng)
        self._nonce_i = self._rng(32)
        self._state = "start"

    def start(self, responder: crypto.Party) -> Out:
        if self._state != "start":
            self._fail("already started")
        self.peer = responder
        self._state = "await_nonce"
        return [("pair_request", {"nonce": b64e(self._nonce_i)})]

    def on_pair_request(self, payload: dict) -> Out:
        if self._state != "await_nonce":
            self._fail("unexpected pair_request")
        nonce_r = b64d(payload["nonce"], 32)
        self.t = crypto.transcript(self.own, self.peer, self._nonce_i, nonce_r)
        self._state = "await_commit"
        return [("pair_confirm", self._commit())]

    def on_pair_confirm(self, payload: dict) -> Out:
        stage = payload.get("stage")
        if stage == "result" and not payload.get("ok"):
            self._fail("peer rejected pairing")
        if self._state == "await_commit" and stage == "commit":
            self._expect_round(payload)
            self._peer_commit = b64d(payload["commit"], 32)
            self._state = "await_reveal"
            return [("pair_confirm", self._reveal())]
        if self._state == "await_reveal" and stage == "reveal":
            self._expect_round(payload)
            self._check_reveal(payload)
            self.round += 1
            if self.round < crypto.PAIR_ROUNDS:
                self._state = "await_commit"
                return [("pair_confirm", self._commit())]
            self.pair_key = crypto.derive_pair_key(self._key, self.peer.xpub, self.t)
            self._state = "await_result"
            mac = crypto.confirm_mac(self.pair_key, b"I", self.t)
            return [("pair_confirm", {"stage": "result", "ok": True, "mac": b64e(mac)})]
        if self._state == "await_result" and stage == "result":
            mac = b64d(payload["mac"], 32)
            if not crypto.ct_equal(mac, crypto.confirm_mac(self.pair_key, b"R", self.t)):
                self.pair_key = None
                self._fail("key confirmation failed")
            self._state = "done"
            self.done = True
            return []
        self._fail(f"unexpected pair_confirm {stage} in state {self._state}")


class Responder(_Base):
    """The device that shows the code (flickd)."""

    role, peer_role = b"R", b"I"
    TIMEOUT_S = 30.0

    def __init__(self, code: int, own: crypto.Party, own_key, rng=secrets.token_bytes):
        super().__init__(code, own, own_key, rng)
        self._state = "await_request"

    def check_timeout(self) -> None:
        if not self.done and time.monotonic() - self.started > self.TIMEOUT_S:
            self._fail("pairing timed out")

    def on_pair_request(self, payload: dict, initiator: crypto.Party) -> Out:
        if self._state != "await_request":
            self._fail("unexpected pair_request")
        self.peer = initiator
        nonce_i = b64d(payload["nonce"], 32)
        nonce_r = self._rng(32)
        self.t = crypto.transcript(initiator, self.own, nonce_i, nonce_r)
        self._state = "await_commit"
        return [("pair_request", {"nonce": b64e(nonce_r)})]

    def on_pair_confirm(self, payload: dict) -> Out:
        self.check_timeout()
        stage = payload.get("stage")
        if stage == "result" and not payload.get("ok"):
            self._fail("peer rejected pairing")
        if self._state == "await_commit" and stage == "commit":
            self._expect_round(payload)
            self._peer_commit = b64d(payload["commit"], 32)
            self._state = "await_reveal"
            return [("pair_confirm", self._commit())]
        if self._state == "await_reveal" and stage == "reveal":
            self._expect_round(payload)
            self._check_reveal(payload)
            out = [("pair_confirm", self._reveal())]
            self.round += 1
            self._state = "await_commit" if self.round < crypto.PAIR_ROUNDS else "await_result"
            return out
        if self._state == "await_result" and stage == "result":
            mac = b64d(payload["mac"], 32)
            key = crypto.derive_pair_key(self._key, self.peer.xpub, self.t)
            if not crypto.ct_equal(mac, crypto.confirm_mac(key, b"I", self.t)):
                self._fail("key confirmation failed")
            self.pair_key = key
            self._state = "done"
            self.done = True
            mac_r = crypto.confirm_mac(key, b"R", self.t)
            return [("pair_confirm", {"stage": "result", "ok": True, "mac": b64e(mac_r)})]
        self._fail(f"unexpected pair_confirm {stage} in state {self._state}")
