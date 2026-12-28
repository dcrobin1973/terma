#!/usr/bin/env bash
# Build a standalone distributable Flatpak bundle (dist/terma.flatpak) using
# standard `flatpak` plumbing (no flatpak-builder required).
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/../.." && pwd)"
PKG_DIR="$ROOT_DIR/packaging/flatpak"
APP_ID="io.github.dcrobin1973.Terma"
RUNTIME_VER="${TERMA_FLATPAK_RUNTIME:-26.08}"
ARCH="$(uname -m)"
BIN_PATH="${TERMA_BIN:-$ROOT_DIR/build/terma}"
OUT_BUNDLE="${1:-$ROOT_DIR/dist/terma.flatpak}"

if [[ ! -x "$BIN_PATH" ]]; then
  if [[ -x "$HOME/.local/bin/terma" ]]; then
    BIN_PATH="$HOME/.local/bin/terma"
  else
    echo "Building optimized release-fast Terma binary..."
    (cd "$ROOT_DIR/native" && zig build -Doptimize=ReleaseFast)
    mkdir -p "$ROOT_DIR/build"
    (cd "$ROOT_DIR" && scala-cli --power package --native --native-mode release-fast scala -o build/terma --force)
    BIN_PATH="$ROOT_DIR/build/terma"
  fi
fi

# Validate desktop entry and AppStream metadata when tools are installed.
if command -v desktop-file-validate >/dev/null 2>&1; then
  desktop-file-validate "$PKG_DIR/$APP_ID.desktop"
fi
if command -v appstreamcli >/dev/null 2>&1; then
  appstreamcli validate --no-net "$PKG_DIR/$APP_ID.metainfo.xml"
fi

WORK_DIR="$(mktemp -d "${TMPDIR:-/tmp}/terma-flatpak.XXXXXX")"
trap 'rm -rf "$WORK_DIR"' EXIT

BUILD_DIR="$WORK_DIR/app"
REPO_DIR="$WORK_DIR/repo"

flatpak build-init "$BUILD_DIR" "$APP_ID" \
  "org.freedesktop.Platform" "org.freedesktop.Platform" "$RUNTIME_VER"

install -Dm755 "$BIN_PATH" "$BUILD_DIR/files/bin/terma"
install -Dm755 "$PKG_DIR/terma-flatpak" "$BUILD_DIR/files/bin/terma-flatpak"

# Bundle Arch's libjpeg.so.8 (org.freedesktop.Platform ships libjpeg.so.62).
if [[ -f /usr/lib/libjpeg.so.8 ]]; then
  install -Dm755 /usr/lib/libjpeg.so.8 "$BUILD_DIR/files/lib/libjpeg.so.8"
fi

install -Dm644 "$PKG_DIR/$APP_ID.desktop" \
  "$BUILD_DIR/files/share/applications/$APP_ID.desktop"
install -Dm644 "$PKG_DIR/$APP_ID.metainfo.xml" \
  "$BUILD_DIR/files/share/metainfo/$APP_ID.metainfo.xml"
install -Dm644 "$ROOT_DIR/assets/terma-32.png" \
  "$BUILD_DIR/files/share/icons/hicolor/32x32/apps/$APP_ID.png"
install -Dm644 "$ROOT_DIR/assets/terma-icon.png" \
  "$BUILD_DIR/files/share/icons/hicolor/256x256/apps/$APP_ID.png"

# Verify every dynamic library resolves inside the target Flatpak runtime.
echo "Verifying shared libraries inside org.freedesktop.Platform//$RUNTIME_VER..."
if flatpak build "$BUILD_DIR" sh -c 'LD_LIBRARY_PATH=/app/lib ldd /app/bin/terma' | grep -q "not found"; then
  flatpak build "$BUILD_DIR" sh -c 'LD_LIBRARY_PATH=/app/lib ldd /app/bin/terma' >&2
  echo "ERROR: unresolved shared libraries inside Flatpak runtime!" >&2
  exit 1
fi

flatpak build-finish "$BUILD_DIR" \
  --command=terma-flatpak \
  --share=ipc \
  --socket=wayland \
  --socket=fallback-x11 \
  --device=dri \
  --filesystem=host \
  --talk-name=org.freedesktop.Flatpak

ostree init --mode=archive-z2 --repo="$REPO_DIR"
flatpak build-export --arch="$ARCH" "$REPO_DIR" "$BUILD_DIR"

mkdir -p "$(dirname "$OUT_BUNDLE")"
flatpak build-bundle --arch="$ARCH" "$REPO_DIR" "$OUT_BUNDLE" "$APP_ID"

echo "Built Flatpak bundle: $OUT_BUNDLE ($(du -h "$OUT_BUNDLE" | cut -f1))"
