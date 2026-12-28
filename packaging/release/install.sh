#!/usr/bin/env bash
# Install Terma user-locally into ~/.local/bin, ~/.local/share/applications, and hicolor icons.
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
PREFIX="${PREFIX:-$HOME/.local}"

install -Dm755 "$DIR/terma" "$PREFIX/bin/terma"
install -Dm644 "$DIR/terma.desktop" "$PREFIX/share/applications/terma.desktop"
install -Dm644 "$DIR/icons/32x32/terma.png" "$PREFIX/share/icons/hicolor/32x32/apps/terma.png"
install -Dm644 "$DIR/icons/256x256/terma.png" "$PREFIX/share/icons/hicolor/256x256/apps/terma.png"

if command -v gtk-update-icon-cache >/dev/null 2>&1; then
  gtk-update-icon-cache -f -t "$PREFIX/share/icons/hicolor" 2>/dev/null || true
fi
if command -v update-desktop-database >/dev/null 2>&1; then
  update-desktop-database "$PREFIX/share/applications" 2>/dev/null || true
fi

echo "Installed Terma to $PREFIX/bin/terma"
echo "Run 'terma' (ensure $PREFIX/bin is on your PATH) or launch Terma from your app launcher."
