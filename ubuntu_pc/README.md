# Semanty PC Agent (Ubuntu)

A separate desktop MCP endpoint for the Ubuntu computer. It does not replace or modify the Samsung phone bridge.

## Features
- Desktop screenshot capture and visual verification
- Mouse clicks, keyboard input, scrolling, and application launching
- Home-directory file listing and text-file reading
- Optional Home-directory text-file writing
- Optional non-root terminal commands
- Optional admin/root commands through Polkit, with a local preview/approval dialog and a separate OS authentication prompt
- OAuth 2.1 authorization-code flow with PKCE and an owner-PIN approval page
- Live auto-scrolling activity/error log panel with a Copy all logs button
- Rotating diagnostic logs with Python tracebacks for unexpected tool, HTTP, GUI, and background-thread errors
- Child-process library-path restoration for PyInstaller, preventing bundled OpenSSL libraries from breaking host utilities
- Separate Cloudflare Tunnel connector and local MCP listener on 127.0.0.1:8766

Remote desktop interaction is Wayland-native first and keeps Xorg as a compatibility fallback. On GNOME Wayland, screenshots use the XDG Screenshot portal; pointer and keyboard input use the XDG RemoteDesktop + ScreenCast portals; text paste uses `wl-copy` from the `wl-clipboard` package and portal keyboard input. The agent imports X11 automation libraries only when an X11 session is detected, so Wayland operation does not depend on XWayland. The first remote desktop action opens a GNOME permission dialog; approve screen, keyboard, and pointer access locally. Permission is scoped to the running agent and must be granted again after it exits. Terminal, filesystem and application-launch tools remain independent of the desktop-control portal. XFCE is optional, not a dependency. Admin commands use the system Polkit prompt; the MCP client never receives or stores the user's system password.

## Install
Download the latest .deb release asset and install it:

~~~bash
sudo apt install ./semanty-pc-agent_0.1.x_amd64.deb
~~~

Launch Semanty PC Agent from the Ubuntu application menu.

## Cloudflare setup
Use a dedicated tunnel for this computer. Do not reuse the phone tunnel connector: the phone and PC have different local origins, and separate tunnels avoid sending a request to a connector that cannot reach the other device's localhost.

1. Use the dedicated Cloudflare tunnel named `ubuntu-pc-mcp` (already created; do not create another one).
2. Add a public hostname such as pc-mcp.semanty.tech.
3. Its service must be `http://127.0.0.1:8766` (already corrected in the tunnel configuration).
4. Rotate the exposed tunnel token in Cloudflare, then copy the new token and paste it into the app. Never reuse the token previously shared in chat.
5. Set the public hostname to the exact hostname configured in Cloudflare.
6. Set an owner PIN of at least six characters, then click Save settings.
7. Click Start MCP + Tunnel.
8. Add https://pc-mcp.semanty.tech/mcp as a remote MCP connection. The first connection opens an approval page; enter the local owner PIN.

The phone MCP remains at https://mcp.semanty.tech/mcp.

## Local permission switches
All remote capabilities are disabled by default. Enable only the features needed:

- Remote mouse, keyboard and screenshots: enables screen capture and GUI interaction.
- Remote terminal: enables non-root shell commands. Privilege-escalation commands are not accepted through the normal shell path.
- Remote admin commands: disabled by default. When enabled, each request first opens a local dialog showing the exact command; approving it then triggers a system Polkit authentication prompt. The command is not run if the local owner denies it, the prompt is cancelled, or the approval times out. `pc_run_command` also accepts explicit `sudo COMMAND` and `su -c 'COMMAND'` forms through this same guarded flow.
- Remote Home-folder listing and reads: enables listing and UTF-8 reads inside Home.
- Remote text-file writes: allows UTF-8 text writes inside the current user's Home directory. Reads and listing are also confined to Home.

The owner PIN is stored as a salted PBKDF2-HMAC-SHA256 hash. OAuth access and refresh tokens are stored as SHA-256 hashes in a private SQLite database. The Cloudflare token and local settings are stored under ~/.config/semanty-pc-agent/ with owner-only permissions.

## Local endpoints
- Health: http://127.0.0.1:8766/health
- MCP: https://pc-mcp.semanty.tech/mcp
- Logs: `~/.config/semanty-pc-agent/agent.log` (rotates at 2 MB; retains four prior files)
- The GUI log panel follows new entries automatically. **Copy all logs** includes the current log and all retained rotated logs.
- Diagnostic logging intentionally omits PINs, tunnel tokens, typed text, and terminal command contents.

The server binds only to loopback. Cloudflare Tunnel is the only intended remote ingress.


## Admin credential and tunnel status

The local admin switch is an explicit owner opt-in. The optional Linux account password is saved in the desktop Secret Service (GNOME Keyring), not in `config.json`. The agent retrieves it only when an admin command is invoked and passes it to `sudo` over standard input; it is not placed in process arguments, MCP output, or logs. The UI includes a Forget saved password action. Disabling the admin switch immediately blocks remote admin commands.

**Security note:** While remote admin is enabled, any authenticated MCP client granted access to this PC can request root commands. Keep OAuth access limited to trusted clients and disable the admin switch whenever it is not needed.

The control panel has a separate Cloudflare Tunnel indicator with DOWN, CONNECTING, and RUNNING states and the number of registered edge connections.

On Ubuntu 26.04 / GNOME 50, log in using **Ubuntu (GNOME Wayland)** from the session selector on the login screen, then launch Semanty PC Agent from the Applications menu in that same session. The app reports the detected desktop and selected backend in its status panel and `/health`/`pc_status` output. On the first screenshot or input action, GNOME displays the sharing dialog; approve the monitor, keyboard, and pointer access. The permission is held only while the agent is running. Sign out and back into the normal Ubuntu session to return to GNOME if you are currently using an XFCE/X11 session. Xorg remains supported as a fallback.
