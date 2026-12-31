#!/usr/bin/env bash
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
VERSION="$APP_VERSION"
DIST="$ROOT/dist"
PKG="$ROOT/build/deb-root"
rm -rf "$DIST" "$PKG"
mkdir -p "$DIST" "$PKG/DEBIAN" "$PKG/opt/semanty-pc-agent" "$PKG/usr/bin" "$PKG/usr/share/applications"
xvfb-run -a python -m PyInstaller --noconfirm --clean --onefile --name semanty-pc-agent \
  --distpath "$DIST/bin" --workpath "$ROOT/build/pyinstaller" --specpath "$ROOT/build" \
  --collect-all mss --collect-all pyautogui --collect-all pyperclip --collect-all uvicorn \
  --collect-all dbus_next \
  --hidden-import=tkinter --hidden-import=tkinter.ttk --hidden-import=Xlib.display \
  --hidden-import=pyautogui._pyautogui_x11 "$HERE/pc_agent.py"
test -x "$DIST/bin/semanty-pc-agent"
test -x "$HERE/cloudflared"
install -m 0755 "$DIST/bin/semanty-pc-agent" "$PKG/opt/semanty-pc-agent/semanty-pc-agent"
install -m 0755 "$HERE/cloudflared" "$PKG/opt/semanty-pc-agent/cloudflared"
cat > "$PKG/DEBIAN/control" <<EOF
Package: semanty-pc-agent
Version: $VERSION
Section: utils
Priority: optional
Architecture: amd64
Maintainer: Semanty
Depends: libc6, sudo, libsecret-tools, gnome-keyring, wl-clipboard, libx11-6, libxtst6, libxext6, libxinerama1, libxrandr2, libxfixes3, libxcb1, libxkbcommon0, libglib2.0-0, libfontconfig1, libfreetype6, libxrender1, libsm6, libice6, xclip, xsel, policykit-1-gnome
Description: Secure local Ubuntu desktop MCP agent
 A user-controlled desktop agent with authenticated MCP access, screenshot and GUI tools.
EOF
cat > "$PKG/usr/bin/semanty-pc-agent" <<'EOF'
#!/bin/sh
exec /opt/semanty-pc-agent/semanty-pc-agent "$@"
EOF
chmod 0755 "$PKG/usr/bin/semanty-pc-agent"
cat > "$PKG/usr/share/applications/semanty-pc-agent.desktop" <<'EOF'
[Desktop Entry]
Name=Semanty PC Agent
Comment=Secure Ubuntu desktop control bridge
Exec=/usr/bin/semanty-pc-agent
Terminal=false
Type=Application
Categories=Utility;System;
EOF
chmod 0644 "$PKG/usr/share/applications/semanty-pc-agent.desktop"
dpkg-deb --build --root-owner-group "$PKG" "$DIST/semanty-pc-agent_"$VERSION"_amd64.deb"
dpkg-deb --info "$DIST/semanty-pc-agent_"$VERSION"_amd64.deb"
