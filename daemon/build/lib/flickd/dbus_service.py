"""org.flick.Daemon on the session bus. Complex values are JSON strings (easy to read from GJS).

No `from __future__ import annotations` here: dbus-fast reads the signature strings from the
annotations at runtime.
"""

import json
import logging

from dbus_fast import BusType, DBusError
from dbus_fast.aio import MessageBus
from dbus_fast.service import ServiceInterface, method, signal

from .core import Core, FlickError

log = logging.getLogger("flickd.dbus")

BUS_NAME = "org.flick.Daemon"
OBJECT_PATH = "/org/flick/Daemon"
INTERFACE = "org.flick.Daemon"


def _err(exc: FlickError) -> DBusError:
    name = "".join(part.capitalize() for part in exc.code.split("_")) or "Failed"
    return DBusError(f"org.flick.Error.{name}", exc.message)


class FlickInterface(ServiceInterface):
    def __init__(self, core: Core):
        super().__init__(INTERFACE)
        self.core = core
        core.add_listener(self._on_event)

    def _on_event(self, name, *args):
        fn = getattr(self, name, None)
        if fn is not None:
            fn(*args)

    # ------------------------------------------------------------ methods
    @method()
    def ListDevices(self) -> "s":
        return json.dumps(self.core.list_devices())

    @method()
    async def SendFiles(self, paths: "as", device_id: "s") -> "s":
        try:
            return await self.core.send_files(list(paths), device_id)
        except FlickError as exc:
            raise _err(exc)

    @method()
    async def SendText(self, text: "s", device_id: "s") -> "s":
        try:
            return await self.core.send_text("text", text, device_id)
        except FlickError as exc:
            raise _err(exc)

    @method()
    async def SendUrl(self, url: "s", device_id: "s") -> "s":
        try:
            return await self.core.send_text("url", url, device_id)
        except FlickError as exc:
            raise _err(exc)

    @method()
    def StartPairing(self) -> "s":
        return self.core.start_pairing()

    @method()
    async def JoinPairing(self, address: "s", code: "s") -> "s":
        try:
            return await self.core.join_pairing(address, code)
        except FlickError as exc:
            raise _err(exc)

    @method()
    def ForgetDevice(self, device_id: "s") -> "b":
        try:
            return self.core.forget_device(device_id)
        except FlickError as exc:
            raise _err(exc)

    @method()
    async def AcceptOffer(self, transfer_id: "s"):
        try:
            await self.core.accept_offer(transfer_id)
        except FlickError as exc:
            raise _err(exc)

    @method()
    async def DeclineOffer(self, transfer_id: "s"):
        try:
            await self.core.decline_offer(transfer_id)
        except FlickError as exc:
            raise _err(exc)

    @method()
    def CancelTransfer(self, transfer_id: "s") -> "b":
        return self.core.cancel_transfer(transfer_id)

    @method()
    def GetStatus(self) -> "s":
        return json.dumps(self.core.status())

    @method()
    def ListTransfers(self) -> "s":
        return json.dumps({"active": self.core.transfers(), "history": list(self.core.history)})

    @method()
    def GetInbox(self) -> "s":
        return json.dumps(list(self.core.inbox))

    @method()
    def SetConfig(self, key: "s", value: "s"):
        try:
            self.core.set_config(key, value)
        except (KeyError, ValueError) as exc:
            raise DBusError("org.flick.Error.BadConfig", f"cannot set {key}: {exc}")

    # ------------------------------------------------------------ signals
    @signal()
    def DeviceOnline(self, device_id, name) -> "ss":
        return [device_id, name]

    @signal()
    def DeviceOffline(self, device_id) -> "s":
        return device_id

    @signal()
    def TransferProgress(self, transfer_id, device_id, done, total) -> "sstt":
        return [transfer_id, device_id, done, total]

    @signal()
    def IncomingOffer(self, transfer_id, device_id, device_name, count, total, first_name) -> "sssuts":
        return [transfer_id, device_id, device_name, count, total, first_name]

    @signal()
    def IncomingText(self, device_id, device_name, kind, content) -> "ssss":
        return [device_id, device_name, kind, content]

    @signal()
    def TransferDone(self, transfer_id, device_id, ok, detail) -> "ssbs":
        return [transfer_id, device_id, ok, detail]

    @signal()
    def PairingFinished(self, device_id, name, ok) -> "ssb":
        return [device_id, name, ok]

    @signal()
    def Error(self, code, message) -> "ss":
        return [code, message]


async def export(core: Core, bus_name: str = BUS_NAME) -> MessageBus:
    bus = await MessageBus(bus_type=BusType.SESSION).connect()
    bus.export(OBJECT_PATH, FlickInterface(core))
    await bus.request_name(bus_name)
    log.info("D-Bus: %s on the session bus", bus_name)
    return bus
