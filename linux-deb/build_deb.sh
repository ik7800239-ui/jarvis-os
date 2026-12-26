#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
PKG_NAME="jarvis-os"
VERSION="1.2.21"
STAGE="$SCRIPT_DIR/build/deb-root"
DIST_DIR="$SCRIPT_DIR/dist"
OUT_DEB="$DIST_DIR/${PKG_NAME}_${VERSION}_all.deb"

rm -rf "$STAGE"
mkdir -p \
  "$STAGE/DEBIAN" \
  "$STAGE/usr/bin" \
  "$STAGE/usr/lib/jarvis-os" \
  "$STAGE/usr/share/applications" \
  "$STAGE/usr/share/icons/hicolor/scalable/apps" \
  "$DIST_DIR"

# Copy Shared Core & PyQt5 Desktop GUI cleanly (no pycache)
cp -r "$ROOT_DIR/core/jarvis_os_core" "$STAGE/usr/lib/jarvis-os/"
cp -r "$SCRIPT_DIR/jarvis_os_gui" "$STAGE/usr/lib/jarvis-os/"
mkdir -p "$STAGE/usr/lib/jarvis-os/ui"
cp "$ROOT_DIR/android-app/assets/ui/index.html" "$STAGE/usr/lib/jarvis-os/ui/index.html"
find "$STAGE" -type d -name "__pycache__" -exec rm -rf {} +

# Launcher /usr/bin/jarvis-os (defaults to GUI if DISPLAY/WAYLAND_DISPLAY is present and no args given, else CLI)
cat > "$STAGE/usr/bin/jarvis-os" <<'EOF'
#!/usr/bin/env python3
import os
import sys

sys.path.insert(0, "/usr/lib/jarvis-os")
from jarvis_os_core.cli import main

if len(sys.argv) == 1 and (os.environ.get("DISPLAY") or os.environ.get("WAYLAND_DISPLAY")):
    sys.exit(main(["gui"]))
sys.exit(main(sys.argv[1:]))
EOF
chmod 0755 "$STAGE/usr/bin/jarvis-os"

cat > "$STAGE/usr/share/applications/jarvis-os.desktop" <<'EOF'
[Desktop Entry]
Name=JarvisOS
GenericName=AI Agent IDE & Terminal
Comment=AntiGem-parity AI workspace with Zero-Amnesia model switch, PTY Terminal & Pets
Exec=/usr/bin/jarvis-os gui
Icon=jarvis-os
Terminal=false
Type=Application
Categories=Development;Utility;
StartupNotify=true
EOF
chmod 0644 "$STAGE/usr/share/applications/jarvis-os.desktop"

cat > "$STAGE/usr/share/icons/hicolor/scalable/apps/jarvis-os.svg" <<'EOF'
<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 128 128">
  <rect width="128" height="128" rx="28" fill="#040814"/>
  <circle cx="64" cy="64" r="46" fill="none" stroke="#22d3ee" stroke-width="5" stroke-dasharray="14 8"/>
  <circle cx="64" cy="64" r="30" fill="none" stroke="#3b82f6" stroke-width="4"/>
  <circle cx="64" cy="64" r="15" fill="#22d3ee"/>
</svg>
EOF
chmod 0644 "$STAGE/usr/share/icons/hicolor/scalable/apps/jarvis-os.svg"

cat > "$STAGE/DEBIAN/control" <<EOF
Package: ${PKG_NAME}
Version: ${VERSION}
Section: utils
Priority: optional
Architecture: all
Maintainer: Israil <ik7800239@users.noreply.github.com>
Depends: python3 (>= 3.8), python3-pyqt5, git, curl
Recommends: gir1.2-webkit2-4.1 | gir1.2-webkit2-4.0 | python3-pyqt5.qtwebengine, espeak-ng, python3-pip, xdg-utils
Description: JarvisOS (israil-ai) — AI IDE, Terminal & Multi-Provider Agent
 Clean-room AntiGem-parity AI coding workspace optimized for low-RAM Linux PCs
 (Core 2 Duo / 2GB RAM safe using native PyQt5 and PTY shell). Includes Google/GitHub
 OAuth, BYOK multi-key failover, Zero-Amnesia SQLite history, autonomous browser tools,
 built-in MCP registry, Goku/custom pets, and one-click brain sync.
EOF
chmod 0644 "$STAGE/DEBIAN/control"

cat > "$STAGE/DEBIAN/postinst" <<'EOF'
#!/bin/sh
set -e
if command -v update-desktop-database >/dev/null 2>&1; then
  update-desktop-database -q || true
fi
EOF
chmod 0755 "$STAGE/DEBIAN/postinst"
find "$STAGE" -type d -exec chmod 0755 {} +
find "$STAGE/usr/lib/jarvis-os" -type f -exec chmod 0644 {} +

dpkg-deb --build --root-owner-group "$STAGE" "$OUT_DEB"
mkdir -p /sdcard/Download
cp -f "$OUT_DEB" "/sdcard/Download/${PKG_NAME}_${VERSION}_all.deb"

echo "Built: $OUT_DEB"
dpkg-deb --info "$OUT_DEB"
dpkg-deb --contents "$OUT_DEB" | sed -n '1,40p'
