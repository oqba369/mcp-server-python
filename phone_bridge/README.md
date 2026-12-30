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

## Owner password for new OAuth connections

Before approving a new MCP connection, the phone-hosted authorization page asks for the owner's password. Set or change it in the Phone MCP Bridge app under **NEW MCP CONNECTIONS — OWNER PASSWORD**.

- Passwords are stored only as salted PBKDF2-HMAC-SHA256 hashes (210,000 iterations); plaintext passwords are never persisted.
- Three consecutive incorrect attempts from the same source lock that source for one hour. Attempt counters and lockout deadlines are synchronously stored in the app's private preferences and survive app/process restarts. Source identifiers are one-way hashed before storage.
- Approve/Deny controls are shown only after password verification. The server requires a short-lived, single-use approval ticket bound to the exact OAuth request and source; tickets are held in memory and invalidated by a server restart.
- Dynamic client registration does not grant access. Every new authorization request must pass the password gate. OAuth authorization-code, PKCE S256, redirect URI validation, token exchange, and refresh-token rotation remain in place.
- Existing authorized access/refresh tokens are preserved across an in-place app update so an already connected ChatGPT client can continue. This does not retroactively revoke any existing third-party grant.

The password must be configured locally on the phone. If it has not been set, new approvals fail closed.

## Android setup
1. Paste the Cloudflare Tunnel token into the app.
2. Select the shared folder the MCP tools may read.
3. Save configuration and start the tunnel.
4. Add the MCP URL above in a client that supports remote MCP OAuth.

## Phone control tools and permissions

The bridge exposes phone status, shared-folder browsing and reads, screenshots, unrestricted app-user and Magisk shell commands, recent logcat, accessibility UI tree inspection, taps, swipes, focused-field text entry, navigation actions, app launching, and file push into the selected shared folder (2 MB maximum).

Remote capabilities are OFF by default and independently controlled in the app:
- Remote root commands and screenshots require the root-tools switch; Magisk must approve the app's superuser request.
- Remote screen interaction requires the remote-interaction switch and enabling Phone MCP in Android Accessibility settings.
- Remote file writes require a separate switch and are restricted to the folder selected through Android's folder picker.
- Shell tools accept arbitrary commands through /system/bin/sh or Magisk su. Commands run with the privileges granted by Android and Magisk; long-running commands accept a caller-selected timeout.

Remote actions are recorded in the local app log. Keep the phone unlocked for accessibility actions. Android may restrict logcat visibility depending on OS version.

## Build
GitHub Actions builds the ARM64 Cloudflare runtime and debug APK; the artifact is retained for 14 days.
