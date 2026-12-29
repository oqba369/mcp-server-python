# Samsung Phone MCP Bridge

The Android phone hosts the MCP server locally. No Render service or separately hosted MCP server is required.

## Current build
- Direct local MCP endpoint: `http://127.0.0.1:8765/mcp`.
- Bearer-token authentication.
- User-selected Android Storage Access Framework folder.
- Read-only tools: `phone_status`, `phone_list_files`, `phone_read_text_file`, and `phone_read_file_base64` (5 MB maximum).
- No arbitrary shell, file-write, or silent screenshot capture.

## Reverse tunnel
The reverse tunnel is not yet implemented in this build. It requires a tunnel transport that creates a public endpoint and forwards to the phone's local port. The endpoint must be supplied by a running tunnel provider; do not use a placeholder or claim a public MCP URL before verifying it.

## Build
GitHub Actions builds a debug APK and stores it as a 14-day artifact.
