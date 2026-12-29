"""Opt-in Android phone bridge for the existing MCP server.

The phone opens an outbound authenticated WebSocket. Files are limited to a
Storage Access Framework folder selected by the device owner.
"""
import asyncio, base64, csv, io, json, os, secrets, time, uuid
from pathlib import Path
from typing import Any
from starlette.applications import Starlette
from starlette.routing import Mount, WebSocketRoute
from starlette.websockets import WebSocket, WebSocketDisconnect
import server_base as _base

DEVICE_TOKEN = os.environ.get("PHONE_BRIDGE_TOKEN", "")
MAX_MESSAGE_BYTES = 12 * 1024 * 1024
PHONE: dict[str, Any] = {"socket": None, "connected_at": None, "last_seen": None, "device": {}}
PENDING: dict[str, asyncio.Future] = {}
LOCK = asyncio.Lock()

async def _phone_ws(ws: WebSocket) -> None:
    supplied = ws.headers.get("x-device-token", "")
    if not DEVICE_TOKEN or not secrets.compare_digest(supplied, DEVICE_TOKEN):
        await ws.close(code=4401); return
    await ws.accept()
    async with LOCK:
        old = PHONE.get("socket")
        PHONE.update(socket=ws, connected_at=time.time(), last_seen=time.time())
    if old and old is not ws:
        try: await old.close(code=4001)
        except Exception: pass
    try:
        await ws.send_json({"type": "hello", "protocol": 1})
        while True:
            raw = await ws.receive_text()
            if len(raw.encode("utf-8")) > MAX_MESSAGE_BYTES:
                await ws.close(code=1009); break
            message = json.loads(raw); PHONE["last_seen"] = time.time()
            if message.get("type") == "status":
                PHONE["device"] = message.get("device", {})
            elif message.get("type") == "response":
                future = PENDING.get(str(message.get("id", "")))
                if future and not future.done(): future.set_result(message.get("result", {}))
    except (WebSocketDisconnect, json.JSONDecodeError):
        pass
    finally:
        async with LOCK:
            if PHONE.get("socket") is ws: PHONE.update(socket=None, connected_at=None)

async def _request_phone(action: str, params: dict | None = None, timeout: float = 35) -> dict:
    ws = PHONE.get("socket")
    if ws is None: raise RuntimeError("Phone is offline. Turn on Samsung Phone Bridge in Android.")
    request_id = uuid.uuid4().hex
    future = asyncio.get_running_loop().create_future()
    PENDING[request_id] = future
    try:
        await ws.send_json({"type": "request", "id": request_id, "action": action, "params": params or {}})
        return await asyncio.wait_for(future, timeout=timeout)
    finally: PENDING.pop(request_id, None)

@_base.mcp.tool()
def phone_status() -> dict:
    """Show whether the paired Android phone is connected and its reported device status."""
    return {"connected": PHONE.get("socket") is not None, "connected_since_unix": PHONE.get("connected_at"),
            "last_seen_unix": PHONE.get("last_seen"), "device": PHONE.get("device", {})}

@_base.mcp.tool()
async def phone_list_files(path: str = "") -> dict:
    """List items inside the Android folder explicitly selected by the user."""
    return await _request_phone("list_files", {"path": path})

@_base.mcp.tool()
async def phone_read_text_file(path: str, max_chars: int = 20000) -> dict:
    """Read a UTF-8 text file within the user-selected Android folder."""
    if not path or path.startswith(("/", "\\")) or ".." in Path(path).parts:
        raise ValueError("Use a relative path inside the selected shared folder.")
    return await _request_phone("read_text", {"path": path, "max_chars": max(100, min(int(max_chars), 20000))})

@_base.mcp.tool()
async def phone_read_spreadsheet(path: str, sheet: str | None = None, max_rows: int = 200) -> dict:
    """Read a selected CSV or XLSX file and return up to 200 rows."""
    if not path or path.startswith(("/", "\\")) or ".." in Path(path).parts:
        raise ValueError("Use a relative path inside the selected shared folder.")
    suffix = Path(path).suffix.lower()
    if suffix not in {".csv", ".xlsx"}: raise ValueError("Only CSV and XLSX are supported.")
    result = await _request_phone("read_file_base64", {"path": path, "max_bytes": 5000000})
    payload = base64.b64decode(result.get("base64", ""), validate=True)
    limit = max(1, min(int(max_rows), 200))
    if suffix == ".csv":
        rows = list(csv.reader(io.StringIO(payload.decode("utf-8-sig"))))
        return {"path": path, "format": "csv", "rows": rows[:limit], "truncated": len(rows) > limit}
    from openpyxl import load_workbook
    workbook = load_workbook(io.BytesIO(payload), read_only=True, data_only=True)
    if sheet and sheet not in workbook.sheetnames:
        raise ValueError("Sheet not found. Available sheets: " + ", ".join(workbook.sheetnames))
    ws = workbook[sheet] if sheet else workbook.active
    rows = [list(row) for row in ws.iter_rows(values_only=True, max_row=limit + 1)]
    return {"path": path, "format": "xlsx", "sheet": ws.title, "available_sheets": workbook.sheetnames,
            "rows": rows[:limit], "truncated": len(rows) > limit}

def install_phone_bridge():
    """Wrap the existing MCP ASGI app with the authenticated phone WebSocket route."""
    return Starlette(routes=[WebSocketRoute("/phone/ws", _phone_ws), Mount("/", app=_base.create_app())])
