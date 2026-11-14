"""Open received items on the desktop (config `auto_open`, on by default).

- A single received image opens in the default image viewer.
- Any other file (or several files) is shown selected in the file manager
  (org.freedesktop.FileManager1.ShowItems), which never runs or opens the file itself.
- An http(s) link opens in the default browser (a new tab when it is already running).
- Text is not opened; it shows as a notification from the top-bar extension.

Apps are launched through GLib, which moves each launched app into its own systemd scope, so it
outlives flickd restarts. Nothing here runs a received file.
"""

from __future__ import annotations

import asyncio
import logging
import mimetypes
import os
from pathlib import Path
from typing import Callable

log = logging.getLogger("flickd.open")

IMAGE_EXTENSIONS = {".png", ".jpg", ".jpeg", ".gif", ".webp", ".heic", ".heif", ".avif", ".bmp", ".tif", ".tiff", ".svg"}


def plan_for_files(paths: list[Path]) -> tuple[str, list[str]]:
    """Return ("image", [uri]) for a single image, else ("show", [uris]) for the file manager."""
    uris = [p.absolute().as_uri() for p in paths]
    if len(paths) == 1:
        p = paths[0]
        mime = mimetypes.guess_type(p.name)[0] or ""
        if mime.startswith("image/") or p.suffix.lower() in IMAGE_EXTENSIONS:
            return "image", uris
    return "show", uris


def plan_for_link(url: str) -> str | None:
    u = url.strip()
    if u.lower().startswith(("https://", "http://")) and not any(c in u for c in " \r\n\t"):
        return u
    return None


class Opener:
    """Async front end; `launcher(kind, uris)` does the work and is replaceable in tests."""

    def __init__(self, launcher: Callable[[str, list[str]], None] | None = None, bus=None):
        self._launcher = launcher
        self._bus = bus  # dbus-fast session bus, for FileManager1

    def set_bus(self, bus) -> None:
        self._bus = bus

    async def files(self, paths: list[Path]) -> str:
        kind, uris = plan_for_files(paths)
        await self._run(kind, uris)
        return kind

    async def link(self, url: str) -> bool:
        u = plan_for_link(url)
        if u is None:
            return False
        await self._run("link", [u])
        return True

    async def _run(self, kind: str, uris: list[str]) -> None:
        try:
            if self._launcher is not None:
                self._launcher(kind, uris)
            elif os.environ.get("FLICKD_OPEN") == "0":
                log.info("auto-open disabled by FLICKD_OPEN=0 (%s)", kind)
                return
            elif kind == "show":
                await self._show_items(uris)
            else:
                await asyncio.to_thread(_launch_default, uris[0])
            log.info("opened received %s", {"image": "image in the image viewer", "show": "file(s) in the file manager",
                                            "link": "link in the browser"}[kind])
        except Exception as exc:  # never let opening break a transfer
            log.warning("could not open received %s: %s", kind, type(exc).__name__)

    async def _show_items(self, uris: list[str]) -> None:
        if self._bus is None:
            # No session bus (tests or CLI-less runs): open the containing folder instead.
            from urllib.parse import unquote, urlparse
            folder = Path(unquote(urlparse(uris[0]).path)).parent
            await asyncio.to_thread(_launch_default, folder.as_uri())
            return
        from dbus_fast import Message, MessageType
        reply = await self._bus.call(Message(
            destination="org.freedesktop.FileManager1", path="/org/freedesktop/FileManager1",
            interface="org.freedesktop.FileManager1", member="ShowItems", signature="ass",
            body=[uris, ""]))
        if reply.message_type == MessageType.ERROR:
            raise RuntimeError(reply.error_name)


def _launch_default(uri: str) -> None:
    import gi
    gi.require_version("Gio", "2.0")
    from gi.repository import Gio
    Gio.AppInfo.launch_default_for_uri(uri, None)
