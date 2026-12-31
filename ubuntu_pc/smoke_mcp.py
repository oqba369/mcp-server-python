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
    "pc_read_text_file", "pc_write_text_file",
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
