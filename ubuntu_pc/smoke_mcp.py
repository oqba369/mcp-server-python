#!/usr/bin/env python3
"""Protocol-level acceptance test for the packaged Ubuntu MCP agent."""
import asyncio
import importlib.util
import json
import time
from pathlib import Path

import httpx

SOURCE = Path(__file__).with_name("pc_agent.py")
spec = importlib.util.spec_from_file_location("semanty_pc_agent_smoke", SOURCE)
agent = importlib.util.module_from_spec(spec)
assert spec and spec.loader
spec.loader.exec_module(agent)

EXPECTED_TOOLS = {
    "pc_status", "pc_screenshot", "pc_click", "pc_type_text", "pc_press_key",
    "pc_hotkey", "pc_scroll", "pc_open_app", "pc_run_command", "pc_list_files",
    "pc_read_text_file", "pc_write_text_file", "pc_run_admin_command",
}
registered = {tool.name for tool in asyncio.run(agent.mcp.list_tools())}
missing = EXPECTED_TOOLS - registered
assert not missing, f"MCP tool registration missing: {sorted(missing)}"

security = agent.mcp.settings.transport_security
assert security is not None and security.enable_dns_rebinding_protection
assert "pc-mcp.semanty.tech" in security.allowed_hosts

token = "ci-smoke-access-token-not-a-real-credential"
client_id = "ci-smoke-client"
with agent.db() as connection:
    connection.execute(
        "INSERT OR REPLACE INTO tokens VALUES(?,?,?,?,?)",
        (agent.token_hash(token), client_id, agent.resource_url(), "access", int(time.time()) + 600),
    )

def jsonrpc_body(response):
    try:
        return response.json()
    except ValueError:
        for line in response.text.splitlines():
            if line.startswith("data:"):
                try:
                    value = json.loads(line[5:].strip())
                    if isinstance(value, dict) and ("result" in value or "error" in value):
                        return value
                except ValueError:
                    continue
    raise AssertionError(f"No JSON-RPC data found in response: {response.status_code} {response.text[:1000]}")

async def exercise():
    outer_app = agent.create_app()
    starlette_app = outer_app.app.app  # request logger -> auth gate -> FastMCP Starlette app
    async with starlette_app.router.lifespan_context(starlette_app):
        transport = httpx.ASGITransport(app=outer_app)
        async with httpx.AsyncClient(transport=transport, base_url="https://pc-mcp.semanty.tech") as client:
            common = {
                "authorization": f"Bearer {token}",
                "accept": "application/json, text/event-stream",
                "content-type": "application/json",
            }
            init = await client.post(
                "/mcp",
                headers=common,
                json={
                    "jsonrpc": "2.0",
                    "id": 1,
                    "method": "initialize",
                    "params": {
                        "protocolVersion": "2025-06-18",
                        "capabilities": {},
                        "clientInfo": {"name": "semanty-ci", "version": "1.0"},
                    },
                },
            )
            assert init.status_code == 200, f"initialize failed: HTTP {init.status_code}: {init.text[:1000]}"
            init_payload = jsonrpc_body(init)
            assert "result" in init_payload, f"initialize returned an error: {init_payload}"
            session_id = init.headers.get("mcp-session-id")
            assert session_id, "MCP initialize did not issue a session ID"
            protocol = init_payload["result"]["protocolVersion"]
            session_headers = {
                **common,
                "mcp-session-id": session_id,
                "mcp-protocol-version": protocol,
            }

            listed = await client.post(
                "/mcp",
                headers=session_headers,
                json={"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}},
            )
            assert listed.status_code == 200, f"tools/list failed: HTTP {listed.status_code}: {listed.text[:1000]}"
            listing_payload = jsonrpc_body(listed)
            tool_names = {tool["name"] for tool in listing_payload["result"]["tools"]}
            missing_tools = EXPECTED_TOOLS - tool_names
            assert not missing_tools, f"tools/list omitted: {sorted(missing_tools)}"

            called = await client.post(
                "/mcp",
                headers=session_headers,
                json={
                    "jsonrpc": "2.0",
                    "id": 3,
                    "method": "tools/call",
                    "params": {"name": "pc_status", "arguments": {}},
                },
            )
            assert called.status_code == 200, f"tools/call failed: HTTP {called.status_code}: {called.text[:1000]}"
            call_payload = jsonrpc_body(called)
            assert "result" in call_payload and not call_payload["result"].get("isError", False), call_payload

            # Exercise all available tools against the running MCP transport.
            original_config = agent.load_config()
            probe_path = Path.home() / ".semanty-pc-agent-read-smoke.txt"
            write_path = Path.home() / ".semanty-pc-agent-write-smoke.txt"
            try:
                agent.save_config({
                    **original_config,
                    "remote_control_enabled": True,
                    "terminal_enabled": True,
                    "admin_terminal_enabled": False,
                    "file_read_enabled": True,
                    "file_write_enabled": True,
                })
                probe_path.write_text("SEMANTY_FILE_READ_MARKER\\n", encoding="utf-8")

                async def call_tool(request_id, name, arguments):
                    response = await client.post(
                        "/mcp",
                        headers=session_headers,
                        json={
                            "jsonrpc": "2.0",
                            "id": request_id,
                            "method": "tools/call",
                            "params": {"name": name, "arguments": arguments},
                        },
                    )
                    assert response.status_code == 200, f"{name} failed HTTP {response.status_code}: {response.text[:600]}"
                    payload = jsonrpc_body(response)
                    assert "result" in payload, f"{name} returned JSON-RPC error: {payload}"
                    return payload["result"]

                list_result = await call_tool(5, "pc_list_files", {"path": "."})
                print("TOOL TEST OK: list", flush=True)
                assert not list_result.get("isError", False), list_result

                read_result = await call_tool(6, "pc_read_text_file", {"path": str(probe_path)})
                print("TOOL TEST OK: read", flush=True)
                assert not read_result.get("isError", False), read_result
                assert "SEMANTY_FILE_READ_MARKER" in json.dumps(read_result), (
                    "pc_read_text_file did not return its text payload: " + json.dumps(read_result)[:1200]
                )

                write_result = await call_tool(
                print("TOOL TEST OK: write", flush=True)
                    7, "pc_write_text_file",
                    {"path": str(write_path), "content": "SEMANTY_FILE_WRITE_MARKER\\n", "overwrite": False},
                )
                assert not write_result.get("isError", False), write_result
                written_read = await call_tool(8, "pc_read_text_file", {"path": str(write_path)})
                print("TOOL TEST OK: verify-written-read", flush=True)
                assert "SEMANTY_FILE_WRITE_MARKER" in json.dumps(written_read), written_read

                terminal_result = await call_tool(
                print("TOOL TEST OK: terminal", flush=True)
                    9, "pc_run_command", {"command": "printf SEMANTY_TERMINAL_MARKER", "timeout_seconds": 10}
                )
                assert not terminal_result.get("isError", False), terminal_result
                assert "SEMANTY_TERMINAL_MARKER" in json.dumps(terminal_result), terminal_result

                screenshot_result = await call_tool(10, "pc_screenshot", {})
                print("TOOL TEST OK: screenshot", flush=True)
                assert not screenshot_result.get("isError", False), screenshot_result

                click_result = await call_tool(11, "pc_click", {"x": 10, "y": 10, "button": "left", "clicks": 1})
                print("TOOL TEST OK: click", flush=True)
                assert not click_result.get("isError", False), click_result
                type_result = await call_tool(12, "pc_type_text", {"text": "semanty CI keyboard smoke"})
                print("TOOL TEST OK: type", flush=True)
                assert not type_result.get("isError", False), type_result
                key_result = await call_tool(13, "pc_press_key", {"key": "esc"})
                print("TOOL TEST OK: key", flush=True)
                assert not key_result.get("isError", False), key_result
                hotkey_result = await call_tool(14, "pc_hotkey", {"keys": ["ctrl", "l"]})
                print("TOOL TEST OK: hotkey", flush=True)
                assert not hotkey_result.get("isError", False), hotkey_result
                scroll_result = await call_tool(15, "pc_scroll", {"amount": 0})
                print("TOOL TEST OK: scroll", flush=True)
                assert not scroll_result.get("isError", False), scroll_result

                app_result = await call_tool(16, "pc_open_app", {"app": "true"})
                print("TOOL TEST OK: open-app", flush=True)
                assert not app_result.get("isError", False), app_result

                admin_result = await call_tool(17, "pc_run_admin_command", {"command": "id -u", "timeout_seconds": 5})
                print("TOOL TEST OK: admin-off", flush=True)
                assert admin_result.get("isError", False), "Admin must be disabled by default."
                assert "disabled" in json.dumps(admin_result).lower(), admin_result
                sudo_result = await call_tool(18, "pc_run_command", {"command": "sudo id -u", "timeout_seconds": 5})
                print("TOOL TEST OK: sudo-route-off", flush=True)
                assert sudo_result.get("isError", False), "sudo route must respect local admin switch."
                print("PASS: all 13 tools registered; file, terminal, virtual-X11 desktop, app-launch, and admin-off tests passed.")
            finally:
                probe_path.unlink(missing_ok=True)
                write_path.unlink(missing_ok=True)
                agent.save_config(original_config)

            rejected = await client.post(
                "/mcp",
                headers={**session_headers, "host": "not-allowed.example"},
                json={"jsonrpc": "2.0", "id": 4, "method": "tools/list", "params": {}},
            )
            assert rejected.status_code == 421, (
                f"DNS-rebinding host check should reject unknown Host; got {rejected.status_code}"
            )
            print(f"PASS: authenticated initialize, tools/list ({len(tool_names)} tools), pc_status tools/call, and unknown-host 421.")
    with agent.db() as connection:
        connection.execute("DELETE FROM tokens WHERE token_hash=?", (agent.token_hash(token),))

asyncio.run(exercise())
