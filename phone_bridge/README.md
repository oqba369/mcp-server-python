# Samsung Phone Bridge

Android foreground-service agent plus an MCP gateway. The phone makes an outbound WebSocket connection; no inbound phone port is opened.

## Safety
The MCP interface exposes fixed, read-only diagnostics only. It does not provide arbitrary shell, file-write, app-install, SMS, contacts, or account access. Root is not requested or used.

## APK
Pushes to this branch run `.github/workflows/android-apk.yml`. Download the `Samsung-Phone-Bridge-debug-apk` artifact from a successful Actions run. The artifact is a ZIP containing the APK.

## Gateway
See `gateway/README.md`. Configure `MCP_API_TOKEN` and `PHONE_BRIDGE_TOKEN` as secrets. MCP endpoint: `https://YOUR-HOST/mcp`.

## Setup
1. Install on Android 8+.
2. Long-press the power button to enter the HTTPS gateway URL and private phone token.
3. Tap the central button to connect. A persistent foreground-service notification remains visible.
4. Tap again to disconnect.
