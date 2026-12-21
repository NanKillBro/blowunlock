#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_DIR="$ROOT_DIR/desktop-patch/build"
SRC_DIR="$OUT_DIR/pcbu-src"
ARCH="${ARCH:-x64}"

mkdir -p "$OUT_DIR"
rm -rf "$SRC_DIR"

if [ -d /tmp/pcbu-desktop/.git ]; then
  git clone --depth 1 /tmp/pcbu-desktop "$SRC_DIR"
else
  git clone --depth 1 https://github.com/MeisApps/pcbu-desktop "$SRC_DIR"
fi

git -C "$SRC_DIR" apply "$ROOT_DIR/desktop-patch/custom-cloud-url.patch"
git -C "$SRC_DIR" apply "$ROOT_DIR/desktop-patch/bt-fallback.patch"
git -C "$SRC_DIR" apply "$ROOT_DIR/desktop-patch/unlock-status.patch"

docker build -t blowunlock-pcbu-cli-builder \
  -f "$SRC_DIR/pkg/linux/Dockerfile_cli" \
  --build-arg ARCH="$ARCH" \
  "$SRC_DIR"

CONTAINER_NAME="blowunlock-pcbu-cli-build-$$"
trap 'docker rm -f "$CONTAINER_NAME" >/dev/null 2>&1 || true' EXIT
docker run --name "$CONTAINER_NAME" blowunlock-pcbu-cli-builder
docker cp "$CONTAINER_NAME:/project/pkg/build/PulseUnlock-CLI-${ARCH}.tar.gz" "$OUT_DIR/PulseUnlock-CLI-${ARCH}.tar.gz"
rm -rf "$SRC_DIR"

ls -lh "$OUT_DIR/PulseUnlock-CLI-${ARCH}.tar.gz"
