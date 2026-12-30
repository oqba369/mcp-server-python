# Samsung Phone MCP Bridge

The Android phone hosts the MCP server locally and exposes it through the existing Cloudflare Tunnel.

## OAuth connection
- MCP endpoint: `https://mcp.semanty.tech/mcp`
- OAuth 2.1 authorization-code flow with PKCE (S256).
- Protected-resource and authorization-server discovery metadata.
- Dynamic client registration.
- A phone-hosted approval page appears when ChatGPT requests access.
- No manually configured MCP bearer token. OAuth access tokens are issued automatically after approval.
- Authorization codes are short-lived and single-use; access tokens expire after one hour.

## Android setup
1. Paste the Cloudflare Tunnel token into the app.
2. Select the shared folder the MCP tools may read.
3. Save configuration and start the tunnel.
4. Add the MCP URL above in a client that supports remote MCP OAuth.

The tools are read-only: phone status, list shared-folder files, read text files, and read a file as base64 (5 MB maximum). No arbitrary shell, file-write, or silent screenshot capture.

## Build
GitHub Actions builds the ARM64 Cloudflare runtime and debug APK; the artifact is retained for 14 days.
