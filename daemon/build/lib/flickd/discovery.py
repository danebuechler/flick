"""mDNS publish and browse of _flick._tcp through avahi-daemon's D-Bus API (system bus)."""

from __future__ import annotations

import asyncio
import logging
from typing import TYPE_CHECKING

from dbus_fast import BusType, Message, MessageType
from dbus_fast.aio import MessageBus

from . import PROTOCOL_VERSION
from .protocol import SERVICE_TYPE, is_uuid

if TYPE_CHECKING:
    from .core import Core

log = logging.getLogger("flickd.discovery")

AVAHI = "org.freedesktop.Avahi"
IF_UNSPEC = -1
PROTO_INET = 0
ENTRY_COLLISION = 3


def _txt(items: dict[str, str]) -> list[bytes]:
    return [f"{k}={v}".encode("utf-8")[:255] for k, v in items.items()]


def parse_txt(records: list) -> dict[str, str]:
    out = {}
    for rec in records:
        raw = bytes(rec)
        key, sep, value = raw.partition(b"=")
        if sep:
            out[key.decode("ascii", "replace").lower()] = value.decode("utf-8", "replace")
    return out


class Discovery:
    def __init__(self, core: "Core"):
        self.core = core
        self.bus: MessageBus | None = None
        self.group: str | None = None
        self.browser: str | None = None
        self._name_suffix = ""
        self._names: dict[tuple[int, str], str] = {}  # (interface, instance name) -> device id

    async def _call(self, path: str, interface: str, member: str, signature: str = "", body=None):
        reply = await self.bus.call(Message(destination=AVAHI, path=path, interface=interface,
                                            member=member, signature=signature, body=body or []))
        if reply.message_type == MessageType.ERROR:
            raise RuntimeError(f"avahi {member}: {reply.error_name}")
        return reply.body

    async def start(self) -> None:
        self.bus = await MessageBus(bus_type=BusType.SYSTEM).connect()
        self.bus.add_message_handler(self._on_message)
        await self.bus.call(Message(destination="org.freedesktop.DBus", path="/org/freedesktop/DBus",
                                    interface="org.freedesktop.DBus", member="AddMatch", signature="s",
                                    body=[f"type='signal',sender='{AVAHI}'"]))
        await self.publish()
        (self.browser,) = await self._call("/", f"{AVAHI}.Server", "ServiceBrowserNew", "iissu",
                                           [IF_UNSPEC, PROTO_INET, SERVICE_TYPE, "", 0])
        log.info("mDNS: advertising and browsing %s", SERVICE_TYPE)

    async def publish(self) -> None:
        cfg, ident = self.core.config, self.core.identity
        if self.group is None:
            (self.group,) = await self._call("/", f"{AVAHI}.Server", "EntryGroupNew")
        else:
            await self._call(self.group, f"{AVAHI}.EntryGroup", "Reset")
        txt = _txt({"id": ident.device_id, "name": cfg.name, "platform": "linux",
                    "v": str(PROTOCOL_VERSION), "fp": ident.fingerprint[:16]})
        for attempt in range(2):
            instance = (cfg.name[: 63 - len(self._name_suffix)] + self._name_suffix)
            try:
                await self._call(self.group, f"{AVAHI}.EntryGroup", "AddService", "iiussssqaay",
                                 [IF_UNSPEC, PROTO_INET, 0, instance, SERVICE_TYPE, "", "",
                                  self.core.port, txt])
                break
            except RuntimeError as exc:
                if "Collision" not in str(exc) or attempt:
                    raise
                # Another service on this host already uses the name: add a short id suffix.
                self._name_suffix = f" ({self.core.identity.device_id[:4]})"
        await self._call(self.group, f"{AVAHI}.EntryGroup", "Commit")

    async def republish(self) -> None:
        try:
            await self.publish()
        except Exception as exc:
            log.warning("mDNS republish failed: %s", exc)

    async def stop(self) -> None:
        if self.bus:
            try:
                if self.group:
                    await self._call(self.group, f"{AVAHI}.EntryGroup", "Free")
            except Exception:
                pass
            self.bus.disconnect()

    def _on_message(self, msg: Message):
        if msg.message_type != MessageType.SIGNAL:
            return
        if msg.interface == f"{AVAHI}.EntryGroup" and msg.member == "StateChanged" and msg.path == self.group:
            if msg.body and msg.body[0] == ENTRY_COLLISION:
                self._name_suffix = f" ({self.core.identity.device_id[:4]})"
                asyncio.get_running_loop().create_task(self.republish())
            return
        if msg.interface != f"{AVAHI}.ServiceBrowser" or msg.path != self.browser:
            return
        if msg.member == "ItemNew":
            iface, proto, name, stype, domain, _flags = msg.body
            asyncio.get_running_loop().create_task(self._resolve(iface, proto, name, stype, domain))
        elif msg.member == "ItemRemove":
            iface, _proto, name, *_ = msg.body
            dev_id = self._names.pop((iface, name), None)
            if dev_id and dev_id not in self._names.values():
                self.core.on_service_lost(dev_id)

    async def _resolve(self, iface, proto, name, stype, domain) -> None:
        try:
            body = await self._call("/", f"{AVAHI}.Server", "ResolveService", "iisssiu",
                                    [iface, proto, name, stype, domain, PROTO_INET, 0])
        except RuntimeError as exc:
            log.debug("mDNS resolve failed: %s", exc)
            return
        _i, _p, _n, _t, _d, _host, _ap, address, port, txt, _f = body
        info = parse_txt(txt)
        dev_id = info.get("id", "")
        if not is_uuid(dev_id) or info.get("platform") not in ("linux", "android"):
            return
        try:
            if int(info.get("v", "0")) < 1:
                return
        except ValueError:
            return
        self._names[(iface, name)] = dev_id
        self.core.on_service_found(dev_id, info.get("name", name)[:63] or name, info["platform"],
                                   address, int(port))
