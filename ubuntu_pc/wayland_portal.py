"""GNOME Wayland desktop control through the XDG Desktop Portal.

The portal session is scoped to this agent process. GNOME asks the local user to
approve screen/input sharing; permissions disappear when the session closes.
"""
from __future__ import annotations

import asyncio
import shutil
import secrets
import threading
import time
from pathlib import Path
from urllib.parse import urlsplit
from urllib.request import url2pathname

from dbus_next import BusType, MessageType, Variant
from dbus_next.aio import MessageBus

SERVICE = "org.freedesktop.portal.Desktop"
DESKTOP_PATH = "/org/freedesktop/portal/desktop"
REMOTE = "org.freedesktop.portal.RemoteDesktop"
SCREENCAST = "org.freedesktop.portal.ScreenCast"
SCREENSHOT = "org.freedesktop.portal.Screenshot"
REQUEST = "org.freedesktop.portal.Request"
SESSION = "org.freedesktop.portal.Session"

KEYSYMS = {
    "enter": 0xFF0D, "return": 0xFF0D, "tab": 0xFF09,
    "esc": 0xFF1B, "escape": 0xFF1B, "space": 0x20,
    "backspace": 0xFF08, "delete": 0xFFFF,
    "up": 0xFF52, "down": 0xFF54, "left": 0xFF51, "right": 0xFF53,
    "home": 0xFF50, "end": 0xFF57, "pageup": 0xFF55, "pagedown": 0xFF56,
    "ctrl": 0xFFE3, "control": 0xFFE3, "alt": 0xFFE9,
    "shift": 0xFFE1, "super": 0xFFEB, "win": 0xFFEB,
}
for _i in range(1, 13):
    KEYSYMS[f"f{_i}"] = 0xFFBD + _i


def _plain(value):
    if isinstance(value, Variant):
        return _plain(value.value)
    if isinstance(value, dict):
        return {k: _plain(v) for k, v in value.items()}
    if isinstance(value, (tuple, list)):
        return type(value)(_plain(v) for v in value)
    return value


def _keysym(key: str) -> int:
    name = key.lower()
    if name in KEYSYMS:
        return KEYSYMS[name]
    if len(key) == 1:
        codepoint = ord(key)
        return codepoint if codepoint < 0x100 else (0x01000000 | codepoint)
    raise ValueError(f"Unsupported Wayland key: {key}")


class WaylandPortal:
    def __init__(self):
        self._thread = threading.Thread(target=self._thread_main, name="wayland-portal", daemon=True)
        self._ready = threading.Event()
        self._loop = None
        self._bus = None
        self._remote = None
        self._screencast = None
        self._screenshot = None
        self._session_path = None
        self._session_iface = None
        self._stream_id = None
        self._logical_size = (0, 0)
        self._pixel_size = (0, 0)
        self._devices = 0
        self._lock = threading.RLock()
        self._thread.start()
        if not self._ready.wait(10):
            raise RuntimeError("Could not start the Wayland portal event loop.")

    def _thread_main(self):
        self._loop = asyncio.new_event_loop()
        asyncio.set_event_loop(self._loop)
        self._ready.set()
        self._loop.run_forever()

    def _run(self, coroutine, timeout=150):
        future = asyncio.run_coroutine_threadsafe(coroutine, self._loop)
        try:
            return future.result(timeout=timeout)
        except Exception:
            future.cancel()
            raise

    async def _connect(self):
        if self._bus is not None:
            return
        self._bus = await MessageBus(bus_type=BusType.SESSION).connect()
        intro = await self._bus.introspect(SERVICE, DESKTOP_PATH)
        obj = self._bus.get_proxy_object(SERVICE, DESKTOP_PATH, intro)
        self._remote = obj.get_interface(REMOTE)
        self._screencast = obj.get_interface(SCREENCAST)
        self._screenshot = obj.get_interface(SCREENSHOT)

    async def _portal_request(self, method, *args):
        """Subscribe before calling the portal, avoiding fast-response signal races."""
        if not args or not isinstance(args[-1], dict):
            raise TypeError("Portal request must end with an options dictionary.")
        options = dict(args[-1])
        token = "semanty_" + secrets.token_hex(12)
        options["handle_token"] = Variant("s", token)
        call_args = (*args[:-1], options)

        sender = (self._bus.unique_name or "").lstrip(":").replace(".", "_")
        expected_path = f"/org/freedesktop/portal/desktop/request/{sender}/{token}"
        loop = asyncio.get_running_loop()
        response_future = loop.create_future()

        def on_message(message):
            if (
                message.message_type == MessageType.SIGNAL
                and message.path == expected_path
                and message.interface == REQUEST
                and message.member == "Response"
            ):
                if not response_future.done():
                    response, results = message.body
                    response_future.set_result((int(response), _plain(results)))
                return True
            return False

        self._bus.add_message_handler(on_message)
        try:
            actual_path = await method(*call_args)
            if actual_path != expected_path:
                # Compatibility fallback for older portals that ignore handle_token.
                self._bus.remove_message_handler(on_message)
                return await self._request(actual_path)
            response, results = await asyncio.wait_for(response_future, timeout=150)
        finally:
            self._bus.remove_message_handler(on_message)

        if response != 0:
            if response == 1:
                raise PermissionError("Wayland desktop access was cancelled in the GNOME permission dialog.")
            raise RuntimeError(f"GNOME portal request failed (response {response}).")
        return results

    async def _request(self, request_path: str):
        """Fallback for older portals without predictable request handles."""
        intro = await self._bus.introspect(SERVICE, request_path)
        obj = self._bus.get_proxy_object(SERVICE, request_path, intro)
        iface = obj.get_interface(REQUEST)
        loop = asyncio.get_running_loop()
        response_future = loop.create_future()

        def on_response(response, results):
            if not response_future.done():
                response_future.set_result((int(response), _plain(results)))

        iface.on_response(on_response)
        try:
            response, results = await asyncio.wait_for(response_future, timeout=150)
        finally:
            iface.off_response(on_response)
        if response != 0:
            if response == 1:
                raise PermissionError("Wayland desktop access was cancelled in the GNOME permission dialog.")
            raise RuntimeError(f"GNOME portal request failed (response {response}).")
        return results

    async def _ensure_session(self):
        await self._connect()
        if self._session_path:
            return

        created = await self._portal_request(self._remote.call_create_session, {})
        session_path = created.get("session_handle")
        if not session_path:
            raise RuntimeError("GNOME did not return a remote desktop session.")

        # Request only keyboard + pointer. Permission lasts only while this
        # agent process is alive; it is not persisted across restarts.
        await self._portal_request(
            self._remote.call_select_devices,
            session_path,
            {"types": Variant("u", 3), "persist_mode": Variant("u", 1)},
        )

        # A monitor stream supplies the compositor's logical coordinate space
        # for absolute pointer events. Actual pixels come from Screenshot().
        await self._portal_request(
            self._screencast.call_select_sources,
            session_path,
            {
                "types": Variant("u", 1),  # MONITOR
                "multiple": Variant("b", False),
                "cursor_mode": Variant("u", 2),  # embedded cursor
            },
        )

        started = await self._portal_request(self._remote.call_start, session_path, "", {})
        self._devices = int(started.get("devices", 0))
        if (self._devices & 3) != 3:
            raise PermissionError("GNOME did not grant both keyboard and pointer access.")
        streams = started.get("streams") or []
        if not streams:
            raise RuntimeError("GNOME did not provide a monitor stream for pointer positioning.")
        self._stream_id = int(streams[0][0])
        props = streams[0][1] or {}
        size = props.get("size")
        if size and len(size) == 2:
            self._logical_size = (int(size[0]), int(size[1]))
        if not all(self._logical_size):
            raise RuntimeError("GNOME did not report the monitor's logical dimensions.")

        intro = await self._bus.introspect(SERVICE, session_path)
        session_obj = self._bus.get_proxy_object(SERVICE, session_path, intro)
        self._session_iface = session_obj.get_interface(SESSION)
        self._session_iface.on_closed(self._on_session_closed)
        self._session_path = session_path

    def _on_session_closed(self, details):
        self._session_path = None
        self._session_iface = None
        self._stream_id = None
        self._devices = 0

    def ensure_session(self):
        with self._lock:
            self._run(self._ensure_session())

    async def _screenshot(self, destination: str):
        await self._connect()
        result = await self._portal_request(
            self._screenshot.call_screenshot,
            "",
            {
                "interactive": Variant("b", False),
                "modal": Variant("b", False),
                "target": Variant("u", 1),  # entire screen
            },
        )
        uri = result.get("uri")
        if not uri:
            raise RuntimeError("GNOME screenshot portal did not return an image URI.")
        parts = urlsplit(uri)
        if parts.scheme != "file":
            raise RuntimeError("GNOME returned an unsupported screenshot URI.")
        source = Path(url2pathname(parts.path))
        target = Path(destination)
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, target)
        try:
            from PIL import Image as PILImage
            with PILImage.open(target) as image:
                self._pixel_size = image.size
        except Exception:
            self._pixel_size = self._logical_size
        return str(target)

    def screenshot(self, destination: str):
        with self._lock:
            return self._run(self._screenshot(destination))

    def _scaled_position(self, x: int, y: int):
        lw, lh = self._logical_size
        pw, ph = self._pixel_size if all(self._pixel_size) else self._logical_size
        if x < 0 or y < 0 or x >= pw or y >= ph:
            raise ValueError(f"Coordinates must be within the captured screen ({pw}x{ph}).")
        return (x * lw / pw, y * lh / ph)

    async def _move(self, x: int, y: int):
        await self._ensure_session()
        px, py = self._scaled_position(int(x), int(y))
        await self._remote.call_notify_pointer_motion_absolute(
            self._session_path, {}, self._stream_id, float(px), float(py)
        )

    async def _key(self, key: str, state: int):
        await self._remote.call_notify_keyboard_keysym(
            self._session_path, {}, int(_keysym(key)), int(state)
        )

    def click(self, x: int, y: int, button: str = "left", clicks: int = 1):
        buttons = {"left": 0x110, "right": 0x111, "middle": 0x112}
        if button not in buttons:
            raise ValueError("Use left, right, or middle mouse button.")
        async def action():
            await self._move(x, y)
            for _ in range(int(clicks)):
                await self._remote.call_notify_pointer_button(self._session_path, {}, buttons[button], 1)
                await self._remote.call_notify_pointer_button(self._session_path, {}, buttons[button], 0)
        with self._lock:
            self._run(action())

    def press_key(self, key: str):
        async def action():
            await self._ensure_session()
            await self._key(key, 1)
            await self._key(key, 0)
        with self._lock:
            self._run(action())

    def hotkey(self, keys):
        async def action():
            await self._ensure_session()
            pressed = []
            try:
                for key in keys:
                    await self._key(key, 1)
                    pressed.append(key)
                await asyncio.sleep(0.03)
            finally:
                for key in reversed(pressed):
                    await self._key(key, 0)
        with self._lock:
            self._run(action())

    def scroll(self, amount: int, x=None, y=None):
        async def action():
            await self._ensure_session()
            if x is not None and y is not None:
                await self._move(x, y)
            await self._remote.call_notify_pointer_axis_discrete(
                self._session_path, {}, 0, int(amount)
            )
        with self._lock:
            self._run(action())

    async def _close(self):
        if self._session_iface is not None:
            try:
                await self._session_iface.call_close()
            except Exception:
                pass
        if self._bus is not None:
            self._bus.disconnect()
            self._bus = None

    def close(self):
        if self._loop and self._loop.is_running():
            try:
                self._run(self._close(), timeout=5)
            except Exception:
                pass
            self._loop.call_soon_threadsafe(self._loop.stop)


_portal = None
_portal_lock = threading.Lock()


def get_wayland_portal() -> WaylandPortal:
    global _portal
    with _portal_lock:
        if _portal is None:
            _portal = WaylandPortal()
        return _portal
