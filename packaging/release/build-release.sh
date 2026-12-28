#!/usr/bin/env bash
# Build verified release assets for Terma:
#   - terma-<version>-linux-x86_64.tar.gz
#   - terma-<version>-x86_64.flatpak
#   - SHA256SUMS.txt
set -euo pipefail

VERSION="${1:-0.1.0}"
ROOT_DIR="$(cd "$(dirname "$0")/../.." && pwd)"
OUT_DIR="$ROOT_DIR/dist/release-v$VERSION"
STAGE_NAME="terma-$VERSION-linux-x86_64"

echo "=== Building release-fast Terma binary ==="
(cd "$ROOT_DIR/native" && zig build -Doptimize=ReleaseFast)
mkdir -p "$ROOT_DIR/build"
(cd "$ROOT_DIR" && scala-cli --power package --native --native-mode release-fast scala -o build/terma --force)

if command -v desktop-file-validate >/dev/null 2>&1; then
  desktop-file-validate "$ROOT_DIR/packaging/release/terma.desktop"
fi

rm -rf "$OUT_DIR"
mkdir -p "$OUT_DIR/$STAGE_NAME/icons/32x32" "$OUT_DIR/$STAGE_NAME/icons/256x256"

install -Dm755 "$ROOT_DIR/build/terma" "$OUT_DIR/$STAGE_NAME/terma"
install -Dm644 "$ROOT_DIR/packaging/release/terma.desktop" "$OUT_DIR/$STAGE_NAME/terma.desktop"
install -Dm755 "$ROOT_DIR/packaging/release/install.sh" "$OUT_DIR/$STAGE_NAME/install.sh"
install -Dm644 "$ROOT_DIR/assets/terma-32.png" "$OUT_DIR/$STAGE_NAME/icons/32x32/terma.png"
install -Dm644 "$ROOT_DIR/assets/terma-icon.png" "$OUT_DIR/$STAGE_NAME/icons/256x256/terma.png"
install -Dm644 "$ROOT_DIR/LICENSE" "$OUT_DIR/$STAGE_NAME/LICENSE"
install -Dm644 "$ROOT_DIR/README.md" "$OUT_DIR/$STAGE_NAME/README.md"

echo "=== Packing $STAGE_NAME.tar.gz ==="
tar -C "$OUT_DIR" -czf "$OUT_DIR/$STAGE_NAME.tar.gz" "$STAGE_NAME"
rm -rf "$OUT_DIR/$STAGE_NAME"

echo "=== Building terma-$VERSION-x86_64.flatpak ==="
TERMA_BIN="$ROOT_DIR/build/terma" bash "$ROOT_DIR/packaging/flatpak/build-flatpak.sh" \
  "$OUT_DIR/terma-$VERSION-x86_64.flatpak"

echo "=== Generating SHA256SUMS.txt ==="
(cd "$OUT_DIR" && sha256sum "$STAGE_NAME.tar.gz" "terma-$VERSION-x86_64.flatpak" > SHA256SUMS.txt && sha256sum -c SHA256SUMS.txt)

ls -lh "$OUT_DIR"
