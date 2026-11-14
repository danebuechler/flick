"""Loopback tests: two flickd cores in one process talking TLS WebSocket over 127.0.0.1."""

import asyncio
import hashlib
import json
import os
import secrets
from pathlib import Path

import pytest
from websockets.asyncio.client import connect as ws_connect

from flickd import protocol as P
from flickd.core import Core, FlickError
from flickd.opener import Opener, plan_for_files, plan_for_link
from flickd.storage import MemoryStore
from flickd.transport import client_ssl_context


def run(coro):
    return asyncio.run(asyncio.wait_for(coro, 60))


class Events:
    def __init__(self, core):
        self.items = []
        self.cond = asyncio.Condition()
        core.add_listener(self._on)

    def _on(self, name, *args):
        self.items.append((name, args))

        async def notify():
            async with self.cond:
                self.cond.notify_all()
        asyncio.get_running_loop().create_task(notify())

    async def wait(self, pred, timeout=30):
        async def inner():
            async with self.cond:
                while not any(pred(n, a) for n, a in self.items):
                    await self.cond.wait()
        await asyncio.wait_for(inner(), timeout)
        return next(a for n, a in self.items if pred(n, a))


async def make(tmp: Path, name: str, auto_accept=True) -> tuple[Core, Events]:
    home = tmp / name
    core = Core(home, store=MemoryStore(), bind_host="127.0.0.1", port=0, discovery=False)
    core.cfg_file.update("name", name)
    core.cfg_file.update("download_dir", str(tmp / f"{name}-downloads"))
    core.cfg_file.update("auto_accept", auto_accept)
    core.opened = []
    core.opener = Opener(launcher=lambda kind, uris: core.opened.append((kind, uris)))
    ev = Events(core)
    await core.start()
    return core, ev


def record_accepts(sender):
    seen = []
    orig = sender._on_accept

    async def wrapped(conn, frame):
        seen.append(frame.payload["resume"])
        await orig(conn, frame)
    sender._on_accept = wrapped
    return seen


async def paired_pair(tmp):
    a, ea = await make(tmp, "laptop")
    b, eb = await make(tmp, "pc")
    code = a.start_pairing()
    peer = await b.join_pairing(f"127.0.0.1:{a.port}", code)
    assert peer == a.identity.device_id
    await ea.wait(lambda n, x: n == "PairingFinished" and x[2])
    await ea.wait(lambda n, x: n == "DeviceOnline")
    return a, ea, b, eb


def big_file(path: Path, size: int) -> str:
    h = hashlib.sha256()
    with open(path, "wb") as f:
        left = size
        while left:
            block = secrets.token_bytes(min(left, 1 << 20))
            f.write(block)
            h.update(block)
            left -= len(block)
    return h.hexdigest()


def test_pair_and_send_both_ways(tmp_path):
    async def body():
        a, ea, b, eb = await paired_pair(tmp_path)
        assert b.pairings.get(a.identity.device_id).fingerprint == a.identity.fingerprint
        assert a.pairings.get(b.identity.device_id).xpub == P.b64e(b.identity.xpub)
        assert a.pairings.get(b.identity.device_id).pair_key == b.pairings.get(a.identity.device_id).pair_key

        src = tmp_path / "five.bin"
        digest = big_file(src, 5 * 1024 * 1024 + 17)
        tid = await b.send_files([str(src)], a.identity.device_id)  # initiator -> responder
        done = await ea.wait(lambda n, x: n == "TransferDone" and x[0] == tid)
        assert done[2] is True
        got = Path(done[3])
        assert hashlib.sha256(got.read_bytes()).hexdigest() == digest
        await eb.wait(lambda n, x: n == "TransferDone" and x[0] == tid and x[2])

        back = tmp_path / "back.txt"
        back.write_text("hello from laptop")
        tid2 = await a.send_files([str(back)], b.identity.device_id)  # responder -> initiator
        done2 = await eb.wait(lambda n, x: n == "TransferDone" and x[0] == tid2)
        assert done2[2] and Path(done2[3]).read_text() == "hello from laptop"

        ref = await a.send_text("text", "ünïcode text ✓", b.identity.device_id)
        txt = await eb.wait(lambda n, x: n == "IncomingText")
        assert txt[2:] == ("text", "ünïcode text ✓")
        await ea.wait(lambda n, x: n == "TransferDone" and x[0] == ref and x[2])

        await b.send_text("url", "https://example.org/a?b=c", a.identity.device_id)
        u = await ea.wait(lambda n, x: n == "IncomingText" and x[2] == "url")
        assert u[3] == "https://example.org/a?b=c"
        with pytest.raises(FlickError):
            await b.send_text("url", "javascript:alert(1)", a.identity.device_id)
        await a.stop()
        await b.stop()
    run(body())


def test_offer_needs_accept_and_decline(tmp_path):
    async def body():
        a, ea, b, eb = await paired_pair(tmp_path)
        a.cfg_file.update("auto_accept", False)
        f = tmp_path / "x.txt"
        f.write_text("x")
        tid = await b.send_files([str(f)], a.identity.device_id)
        offer = await ea.wait(lambda n, x: n == "IncomingOffer")
        assert offer[0] == tid and offer[3] == 1 and offer[5] == "x.txt"
        await a.decline_offer(tid)
        d = await eb.wait(lambda n, x: n == "TransferDone" and x[0] == tid)
        assert d[2] is False and "declined" in d[3]

        tid2 = await b.send_files([str(f)], a.identity.device_id)
        await ea.wait(lambda n, x: n == "IncomingOffer" and x[0] == tid2)
        await a.accept_offer(tid2)
        d2 = await eb.wait(lambda n, x: n == "TransferDone" and x[0] == tid2)
        assert d2[2] is True
        await a.stop()
        await b.stop()
    run(body())


def test_interrupt_and_resume(tmp_path):
    async def body():
        a, ea, b, eb = await paired_pair(tmp_path)
        src = tmp_path / "big.bin"
        size = 24 * 1024 * 1024 + 99
        digest = big_file(src, size)
        cut = {"done": False, "bytes": 0}
        orig = a.on_chunk

        async def interrupting_on_chunk(conn, data):
            await orig(conn, data)
            cut["bytes"] += len(data)
            if cut["bytes"] > 8 * 1024 * 1024 and not cut["done"]:
                cut["done"] = True
                await conn.close(1001, "test interrupt")
        a.on_chunk = interrupting_on_chunk
        accepts = record_accepts(b)
        tid = await b.send_files([str(src)], a.identity.device_id)
        await ea.wait(lambda n, x: n == "TransferDone" and x[0] == tid and not x[2])  # interrupted
        await ea.wait(lambda n, x: n == "DeviceOffline")
        assert a.incoming.get(tid) is None
        partial = tmp_path / "laptop-downloads" / ".flick-partial" / f"{tid}.0.part"
        assert partial.exists() and partial.stat().st_size > 0
        await asyncio.sleep(0.2)
        await b.try_connect(a.identity.device_id)  # reconnect; b re-offers the waiting job
        done = await ea.wait(lambda n, x: n == "TransferDone" and x[0] == tid and x[2])
        got = Path(done[3])
        assert hashlib.sha256(got.read_bytes()).hexdigest() == digest
        assert not partial.exists()
        # The receiver resumed from a chunk-aligned offset > 0 (it did not start over).
        # first accept starts at 0; the second resumes from a chunk-aligned offset past 0
        assert accepts[0] == [{"index": 0, "offset": 0}]
        off = accepts[1][0]["offset"]
        assert 0 < off < size and off % P.CHUNK_SIZE == 0
        await a.stop()
        await b.stop()
    run(body())


def test_resume_across_receiver_restart(tmp_path):
    async def body():
        a, ea, b, eb = await paired_pair(tmp_path)
        src = tmp_path / "big.bin"
        digest = big_file(src, 12 * 1024 * 1024)
        stopped = asyncio.Event()
        seen = {"bytes": 0}
        orig = a.on_chunk

        async def slow_on_chunk(conn, data):
            await orig(conn, data)
            seen["bytes"] += len(data)
            if seen["bytes"] > 4 * 1024 * 1024:
                stopped.set()
                await asyncio.sleep(10)  # stall so the stop lands mid-transfer
        a.on_chunk = slow_on_chunk
        accepts = record_accepts(b)
        a_id = a.identity.device_id
        port = a.port
        tid = await b.send_files([str(src)], a_id)
        await stopped.wait()
        await a.stop()  # receiver daemon goes away mid-transfer
        await eb.wait(lambda n, x: n == "DeviceOffline")
        # restart the receiver with the same home (pairing kept in its MemoryStore)
        a2 = Core(tmp_path / "laptop", store=a.store, bind_host="127.0.0.1", port=port, discovery=False)
        ea2 = Events(a2)
        await a2.start()
        await b.try_connect(a_id)
        done = await ea2.wait(lambda n, x: n == "TransferDone" and x[0] == tid and x[2])
        assert hashlib.sha256(Path(done[3]).read_bytes()).hexdigest() == digest
        assert len(accepts) == 2 and accepts[1][0]["offset"] >= 4 * 1024 * 1024
        await a2.stop()
        await b.stop()
    run(body())


def test_revoke_blocks_reconnect(tmp_path):
    async def body():
        a, ea, b, eb = await paired_pair(tmp_path)
        assert a.forget_device(b.identity.device_id)
        await eb.wait(lambda n, x: n == "DeviceOffline")
        with pytest.raises(FlickError) as e:
            await b.ensure_connection(a.identity.device_id)
        assert e.value.code == "not_paired"
        assert any(n == "Error" and x[0] == "revoked" for n, x in eb.items)
        f = tmp_path / "x"
        f.write_text("x")
        with pytest.raises(FlickError):
            await a.send_files([str(f)], b.identity.device_id)
        await a.stop()
        await b.stop()
    run(body())


def test_wrong_code_invalidates_session(tmp_path):
    async def body():
        a, ea = await make(tmp_path, "laptop")
        b, eb = await make(tmp_path, "pc")
        code = a.start_pairing()
        wrong = f"{(int(code) + 1) % 1000000:06d}"
        with pytest.raises(FlickError) as e:
            await b.join_pairing(f"127.0.0.1:{a.port}", wrong)
        assert e.value.code == "pairing_failed"
        assert a.pair_session is None  # the code is burned after a failure
        with pytest.raises(FlickError) as e2:
            await b.join_pairing(f"127.0.0.1:{a.port}", code)
        assert e2.value.code == "code_expired"
        assert a.pairings.all() == [] and b.pairings.all() == []
        await a.stop()
        await b.stop()
    run(body())


def test_unpaired_and_incompatible_peers_refused(tmp_path):
    async def body():
        a, ea = await make(tmp_path, "laptop")
        uri = f"wss://127.0.0.1:{a.port}{P.WS_PATH}"
        fake_id = "11111111-2222-4333-8444-555555555555"

        async def hello(ws, **payload):
            base = {"protocol": 1, "min_protocol": 1, "name": "x", "platform": "linux",
                    "app_version": "0", "fingerprint": "ab" * 32, "xpub": P.b64e(b"\x09" * 32)}
            base.update(payload)
            await ws.send(P.make_frame("hello", base, fake_id, None).to_json())

        async with ws_connect(uri, ssl=client_ssl_context(), subprotocols=[P.WS_SUBPROTOCOL]) as ws:
            json.loads(await ws.recv())  # responder hello
            await hello(ws, protocol=9, min_protocol=9)
            err = P.parse_frame(await ws.recv())
            assert err.type == "error" and err.payload["code"] == "incompatible_version"
            assert "protocol" in err.payload["message"]
            await ws.wait_closed()
            assert ws.close_code == P.CLOSE_INCOMPATIBLE

        async with ws_connect(uri, ssl=client_ssl_context(), subprotocols=[P.WS_SUBPROTOCOL]) as ws:
            json.loads(await ws.recv())
            await hello(ws, proof=P.b64e(b"\0" * 32))
            err = P.parse_frame(await ws.recv())
            assert err.payload["code"] == "not_paired"
            await ws.wait_closed()
            assert ws.close_code == P.CLOSE_NOT_PAIRED

        async with ws_connect(uri, ssl=client_ssl_context(), subprotocols=[P.WS_SUBPROTOCOL]) as ws:
            json.loads(await ws.recv())
            await hello(ws)
            await ws.send(P.make_frame("text", {"text": "sneaky"}, fake_id, None).to_json())
            err = P.parse_frame(await ws.recv())
            assert err.payload["code"] == "not_paired"
        assert not a.inbox
        await a.stop()
    run(body())


def test_pinned_fingerprint_mismatch(tmp_path):
    async def body():
        a, ea, b, eb = await paired_pair(tmp_path)
        rec = b.pairings.get(a.identity.device_id)
        rec.fingerprint = "00" * 32  # b now expects a different certificate
        b.pairings.put(rec)
        await b.conns[a.identity.device_id].close()
        await eb.wait(lambda n, x: n == "DeviceOffline")
        with pytest.raises(FlickError):
            await b.ensure_connection(a.identity.device_id)
        await a.stop()
        await b.stop()
    run(body())


def test_offline_device_not_reachable(tmp_path):
    async def body():
        a, ea, b, eb = await paired_pair(tmp_path)
        await a.stop()
        await eb.wait(lambda n, x: n == "DeviceOffline")
        with pytest.raises(FlickError) as e:
            await b.send_text("text", "hi", a.identity.device_id)
        assert e.value.message == "not reachable on this network"
        await b.stop()
    run(body())


def test_new_code_supersedes_old(tmp_path):
    async def body():
        a, ea = await make(tmp_path, "laptop")
        b, eb = await make(tmp_path, "pc")
        first = a.start_pairing()
        assert not any(n == "PairingFinished" for n, _ in ea.items)  # nothing to supersede yet
        a.start_pairing()
        await ea.wait(lambda n, x: n == "PairingFinished" and x == ("", "superseded", False))
        with pytest.raises(FlickError) as e:
            await b.join_pairing(f"127.0.0.1:{a.port}", first)  # the old code no longer works
        assert e.value.code == "pairing_failed"
        assert a.pairings.all() == []
        await a.stop()
        await b.stop()
    run(body())


def test_received_items_open(tmp_path):
    """Image -> image viewer, other files -> file manager, http(s) link -> browser, text -> nothing."""
    async def body():
        a, ea, b, eb = await paired_pair(tmp_path)
        img = tmp_path / "photo.JPG"
        img.write_bytes(b"\xff\xd8\xff" + secrets.token_bytes(5000))
        doc = tmp_path / "notes.pdf"
        doc.write_bytes(secrets.token_bytes(3000))
        for f in (img, doc):
            tid = await b.send_files([str(f)], a.identity.device_id)
            await ea.wait(lambda n, x, t=tid: n == "TransferDone" and x[0] == t and x[2])
        tid = await b.send_files([str(img), str(doc)], a.identity.device_id)
        await ea.wait(lambda n, x, t=tid: n == "TransferDone" and x[0] == t and x[2])
        await b.send_text("url", "https://example.org/x?y=1", a.identity.device_id)
        await b.send_text("url", "mailto:someone@example.org", a.identity.device_id)
        await b.send_text("text", "just words", a.identity.device_id)
        await ea.wait(lambda n, x: n == "IncomingText" and x[3] == "just words")
        await asyncio.sleep(0.2)
        kinds = [k for k, _ in a.opened]
        assert kinds == ["image", "show", "show", "link"], a.opened
        assert a.opened[0][1][0].endswith("/photo.JPG") and a.opened[0][1][0].startswith("file:///")
        assert len(a.opened[2][1]) == 2  # both files selected in the file manager
        assert a.opened[3][1] == ["https://example.org/x?y=1"]
        # auto_open off: nothing opens
        a.cfg_file.update("auto_open", False)
        await b.send_text("url", "https://example.org/again", a.identity.device_id)
        await ea.wait(lambda n, x: n == "IncomingText" and x[3].endswith("/again"))
        await asyncio.sleep(0.1)
        assert len(a.opened) == 4
        await a.stop()
        await b.stop()
    run(body())


def test_open_plans():
    from pathlib import Path
    assert plan_for_files([Path("/x/a.png")])[0] == "image"
    assert plan_for_files([Path("/x/a.HEIC")])[0] == "image"
    assert plan_for_files([Path("/x/a.desktop")])[0] == "show"   # never executed
    assert plan_for_files([Path("/x/run.sh")])[0] == "show"
    assert plan_for_files([Path("/x/a.png"), Path("/x/b.png")])[0] == "show"
    assert plan_for_files([Path("/x/a b.png")])[1] == ["file:///x/a%20b.png"]
    assert plan_for_link("https://a.example/") == "https://a.example/"
    assert plan_for_link("javascript:alert(1)") is None
    assert plan_for_link("file:///etc/passwd") is None
    assert plan_for_link("mailto:a@b.c") is None


def test_port_is_kept_across_restarts(tmp_path):
    async def body():
        c = Core(tmp_path / "p", store=MemoryStore(), bind_host="127.0.0.1", discovery=False)
        await c.start()
        first = c.port
        await c.stop()
        assert c.config.port == first and first > 0
        c2 = Core(tmp_path / "p", store=c.store, bind_host="127.0.0.1", discovery=False)
        await c2.start()
        assert c2.port == first
        await c2.stop()
    run(body())
