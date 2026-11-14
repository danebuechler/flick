"""flickd command line: `flickd run` is the service; the other commands talk to it over D-Bus."""

from __future__ import annotations

import argparse
import asyncio
import json
import logging
import os
import signal
import sys
import time
from pathlib import Path

BUS_NAME = "org.flick.Daemon"
OBJECT_PATH = "/org/flick/Daemon"
IFACE = "org.flick.Daemon"


# ---------------------------------------------------------------- service

async def _run(args) -> int:
    from .core import Core
    from .dbus_service import export

    core = Core(Path(args.home) if args.home else None, port=args.port, discovery=not args.no_mdns,
                debug=args.debug, bind_host=args.bind)
    await core.start()
    bus = None
    if not args.no_dbus:
        bus = await export(core, args.bus_name)
        core.opener.set_bus(bus)
    stop = asyncio.Event()
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGINT, signal.SIGTERM):
        loop.add_signal_handler(sig, stop.set)
    _sd_notify("READY=1")
    log = logging.getLogger("flickd")
    waiters = [asyncio.create_task(stop.wait())]
    if bus:
        # The session bus is restarted when you log out and back in. Without it the top bar and
        # the CLI cannot reach flickd, so exit with an error and let systemd start a fresh one.
        waiters.append(asyncio.create_task(bus.wait_for_disconnect()))
    done, pending = await asyncio.wait(waiters, return_when=asyncio.FIRST_COMPLETED)
    for t in pending:
        t.cancel()
    for t in done:
        if not t.cancelled():
            t.exception()  # a dropped bus ends wait_for_disconnect() with EOFError; that is expected
    lost_bus = not stop.is_set()
    if lost_bus:
        log.warning("lost the session D-Bus connection; exiting so systemd restarts flickd")
    else:
        log.info("stopping")
    await core.stop()
    if bus and not lost_bus:
        bus.disconnect()
    return 1 if lost_bus else 0


def _sd_notify(state: str) -> None:
    addr = os.environ.get("NOTIFY_SOCKET")
    if not addr:
        return
    import socket
    if addr.startswith("@"):
        addr = "\0" + addr[1:]
    with socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM) as s:
        try:
            s.connect(addr)
            s.sendall(state.encode())
        except OSError:
            pass


# ---------------------------------------------------------------- client helpers

class Client:
    def __init__(self, bus_name: str):
        self.bus_name = bus_name
        self.bus = None

    async def __aenter__(self):
        from dbus_fast import BusType
        from dbus_fast.aio import MessageBus
        self.bus = await MessageBus(bus_type=BusType.SESSION).connect()
        return self

    async def __aexit__(self, *exc):
        self.bus.disconnect()

    async def call(self, member: str, signature: str = "", *body):
        from dbus_fast import Message, MessageType
        reply = await self.bus.call(Message(destination=self.bus_name, path=OBJECT_PATH, interface=IFACE,
                                            member=member, signature=signature, body=list(body)))
        if reply.message_type == MessageType.ERROR:
            msg = reply.body[0] if reply.body else reply.error_name
            if reply.error_name in ("org.freedesktop.DBus.Error.ServiceUnknown",
                                    "org.freedesktop.DBus.Error.NameHasNoOwner"):
                msg = "flickd is not running. Start it with: systemctl --user start flickd"
            raise SystemExit(f"flickd: {msg}")
        return reply.body[0] if len(reply.body) == 1 else reply.body

    async def subscribe(self, handler):
        from dbus_fast import Message, MessageType
        await self.bus.call(Message(destination="org.freedesktop.DBus", path="/org/freedesktop/DBus",
                                    interface="org.freedesktop.DBus", member="AddMatch", signature="s",
                                    body=[f"type='signal',sender='{self.bus_name}',interface='{IFACE}',path='{OBJECT_PATH}'"]))

        owner = await self.bus.call(Message(destination="org.freedesktop.DBus", path="/org/freedesktop/DBus",
                                            interface="org.freedesktop.DBus", member="GetNameOwner",
                                            signature="s", body=[self.bus_name]))
        unique = owner.body[0] if owner.message_type != MessageType.ERROR else None

        def on_msg(msg):
            if msg.message_type == MessageType.SIGNAL and msg.interface == IFACE and msg.sender == unique:
                handler(msg.member, msg.body)
        self.bus.add_message_handler(on_msg)


def _human(n: int) -> str:
    for unit in ("B", "KiB", "MiB", "GiB"):
        if n < 1024 or unit == "GiB":
            return f"{n:.1f} {unit}" if unit != "B" else f"{int(n)} B"
        n /= 1024
    return str(n)


async def _status(c: Client, args) -> int:
    st = json.loads(await c.call("GetStatus"))
    devs = json.loads(await c.call("ListDevices"))
    if args.json:
        print(json.dumps({"status": st, "devices": devs}, indent=2))
        return 0
    print(f"flickd {st['version']}  {st['name']}  ({st['device_id']})")
    print(f"  listening   {', '.join(st['addresses']) or '?'} port {st['port']}"
          f"  mDNS {'on' if st['mdns'] else 'off'}")
    print(f"  fingerprint {st['fingerprint']}")
    print(f"  downloads   {st['download_dir']}  (auto-accept {'on' if st['auto_accept'] else 'off'})")
    print(f"  secrets     {st['secret_backend']}")
    print(f"  devices     {st['paired']} paired, {st['online']} online")
    for d in devs:
        flag = "paired" if d["paired"] else "seen"
        state = "online" if d["online"] else d["status"]
        print(f"    {d['name']:<24} {d['platform']:<8} {flag:<7} {state}   {d['id']}")
    return 0


async def _pair(c: Client, args) -> int:
    if args.code:
        if not args.to:
            raise SystemExit("flickd pair --code needs --to <host:port or device name>")
        dev = await c.call("JoinPairing", "ss", args.to, args.code)
        print(f"Paired with {dev}")
        return 0
    done = asyncio.get_running_loop().create_future()
    started = [False]

    def on_sig(member, body):
        # Signals that arrive before our code is issued belong to an older code (D-Bus delivers
        # the "superseded" signal for the previous code before the StartPairing reply).
        if member == "PairingFinished" and started[0] and not done.done():
            done.set_result(body)
    await c.subscribe(on_sig)
    code = await c.call("StartPairing")
    started[0] = True
    st = json.loads(await c.call("GetStatus"))
    print(f"Pairing code: {code[:3]} {code[3:]}")
    print("Type it on the other device. It expires in 2 minutes.")
    print(f"Manual address for the other device: {', '.join(st['addresses']) or '<this IP>'}:{st['port']}",
          flush=True)
    try:
        dev_id, name, ok = await asyncio.wait_for(done, 125)
    except asyncio.TimeoutError:
        print("The code expired. Run `flickd pair` again.", file=sys.stderr)
        return 1
    if ok:
        print(f"Paired with {name} ({dev_id})")
        return 0
    if name == "superseded":
        print("This code was replaced by a newer one (from the top-bar menu or another `flickd pair`).",
              file=sys.stderr)
        return 1
    print("Pairing failed. Run `flickd pair` for a new code.", file=sys.stderr)
    return 1


async def _send(c: Client, args) -> int:
    finished = asyncio.get_running_loop().create_future()
    state = {"id": None, "pending": []}
    last = [0.0]

    def on_sig(member, body):
        if member == "TransferProgress" and body[0] == state["id"]:
            now = time.monotonic()
            if now - last[0] > 0.5 or body[2] >= body[3]:
                last[0] = now
                pct = 100 * body[2] / body[3] if body[3] else 100
                print(f"\r  {_human(body[2])} / {_human(body[3])}  {pct:5.1f}%", end="", file=sys.stderr)
        elif member == "TransferDone":
            if state["id"] is None:
                state["pending"].append(body)
            elif body[0] == state["id"] and not finished.done():
                finished.set_result(body)
    await c.subscribe(on_sig)
    if args.text is not None:
        state["id"] = await c.call("SendText", "ss", args.text, args.to)
    elif args.url is not None:
        state["id"] = await c.call("SendUrl", "ss", args.url, args.to)
    else:
        if not args.files:
            raise SystemExit("flickd send: give files, --text or --url")
        paths = [str(Path(p).expanduser().absolute()) for p in args.files]
        state["id"] = await c.call("SendFiles", "ass", paths, args.to)
    for body in state["pending"]:
        if body[0] == state["id"] and not finished.done():
            finished.set_result(body)
    if args.no_wait:
        print(state["id"])
        return 0
    try:
        _tid, _dev, ok, detail = await asyncio.wait_for(finished, args.timeout)
    except asyncio.TimeoutError:
        print(f"\nstill running: {state['id']}", file=sys.stderr)
        return 2
    print(file=sys.stderr)
    print(f"{'sent' if ok else 'failed'}: {state['id']} ({detail})")
    return 0 if ok else 1


async def _client_main(args) -> int:
    async with Client(args.bus_name) as c:
        cmd = args.cmd
        if cmd == "status":
            return await _status(c, args)
        if cmd == "devices":
            print(json.dumps(json.loads(await c.call("ListDevices")), indent=2))
        elif cmd == "pair":
            return await _pair(c, args)
        elif cmd == "send":
            return await _send(c, args)
        elif cmd == "accept":
            await c.call("AcceptOffer", "s", args.transfer_id)
        elif cmd == "decline":
            await c.call("DeclineOffer", "s", args.transfer_id)
        elif cmd == "cancel":
            print("cancelled" if await c.call("CancelTransfer", "s", args.transfer_id) else "unknown transfer")
        elif cmd == "forget":
            ok = await c.call("ForgetDevice", "s", args.device)
            print("forgot device" if ok else "device was not paired")
        elif cmd == "inbox":
            for item in json.loads(await c.call("GetInbox")):
                print(f"[{time.strftime('%H:%M:%S', time.localtime(item['time']))}] "
                      f"{item['kind']} from {item['from_name']}: {item['content']}")
        elif cmd == "transfers":
            print(json.dumps(json.loads(await c.call("ListTransfers")), indent=2))
        elif cmd == "config":
            if args.key:
                await c.call("SetConfig", "ss", args.key, args.value or "")
            st = json.loads(await c.call("GetStatus"))
            print(json.dumps({k: st[k] for k in ("name", "download_dir", "auto_accept", "auto_open", "port")}, indent=2))
        return 0


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(prog="flickd", description="Flick: send files, text and links on your local network.")
    p.add_argument("--bus-name", default=os.environ.get("FLICKD_BUS_NAME", BUS_NAME), help=argparse.SUPPRESS)
    sub = p.add_subparsers(dest="cmd")
    r = sub.add_parser("run", help="run the daemon (used by flickd.service)")
    r.add_argument("--debug", action="store_true", help="log frame types and timings (never contents)")
    r.add_argument("--port", type=int, default=None, help="listen port (default: config, 0 = any)")
    r.add_argument("--bind", default="0.0.0.0")
    r.add_argument("--home", default=None, help="config dir (default ~/.config/flickd)")
    r.add_argument("--no-mdns", action="store_true")
    r.add_argument("--no-dbus", action="store_true")
    s = sub.add_parser("status", help="show this device and known devices")
    s.add_argument("--json", action="store_true")
    sub.add_parser("devices", help="list devices as JSON")
    pr = sub.add_parser("pair", help="show a pairing code, or join with --code")
    pr.add_argument("--code")
    pr.add_argument("--to", help="host:port or device name to join")
    se = sub.add_parser("send", help="send files, text or a link")
    se.add_argument("files", nargs="*")
    se.add_argument("--to", required=True, help="device name or id")
    se.add_argument("--text")
    se.add_argument("--url")
    se.add_argument("--no-wait", action="store_true")
    se.add_argument("--timeout", type=float, default=3600)
    for name in ("accept", "decline", "cancel"):
        x = sub.add_parser(name, help=f"{name} a transfer")
        x.add_argument("transfer_id")
    f = sub.add_parser("forget", help="remove a paired device and its keys")
    f.add_argument("device")
    sub.add_parser("inbox", help="recently received text and links")
    sub.add_parser("transfers", help="active transfers and history")
    c = sub.add_parser("config", help="show or set name, download_dir, auto_accept, auto_open, port")
    c.add_argument("key", nargs="?")
    c.add_argument("value", nargs="?")
    return p


def main(argv=None) -> int:
    args = build_parser().parse_args(argv)
    if args.cmd is None:
        build_parser().print_help()
        return 2
    if args.cmd == "run":
        level = logging.DEBUG if args.debug else logging.INFO
        under_journal = bool(os.environ.get("JOURNAL_STREAM"))
        fmt = "%(levelname)s %(name)s: %(message)s" if under_journal else \
            "%(asctime)s %(levelname)s %(name)s: %(message)s"
        logging.basicConfig(level=level, format=fmt, stream=sys.stderr)
        for noisy in ("websockets", "asyncio"):
            logging.getLogger(noisy).setLevel(logging.WARNING)
        return asyncio.run(_run(args))
    return asyncio.run(_client_main(args))


if __name__ == "__main__":
    sys.exit(main())
