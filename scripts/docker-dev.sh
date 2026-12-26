#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
IMAGE_ANDROID="blowunlock-android-builder:latest"
IMAGE_GO="golang:1.24-bookworm"

usage() {
  cat <<EOF
Usage: $0 <command>

Commands:
  relay-test          Run Go unit & security tests for relay/ in Docker
  relay-build         Build production Docker image for relay/
  android-image       Build the Android SDK + Gradle builder Docker image
  android-test        Run Kotlin protocol-core JVM unit & crypto tests in Docker
  android-apk         Build debug Android APK in Docker (uses google-services.json if present)
  android-apk-release Build R8-minified signed release APK (uses BLOWUNLOCK_KEYSTORE_DIR or ~/.local/share/blowunlock-keys)
  android-apk-generic Build generic shareable APK without baking in local google-services.json
  crypto-interop      Verify C++ pcbu-desktop CryptUtils <-> Kotlin protocol-core byte compatibility
EOF
}

cmd="${1:-}"
case "$cmd" in
  relay-test)
    docker run --rm \
      -v "$ROOT_DIR/relay:/src" \
      -v blowunlock-go-cache:/go/pkg/mod \
      -w /src \
      "$IMAGE_GO" sh -c 'go mod tidy && go test -race -v ./...'
    ;;
  relay-build)
    docker build -t blowunlock-relay:latest "$ROOT_DIR/relay"
    ;;
  android-image)
    docker build -f "$ROOT_DIR/docker/android-builder.Dockerfile" -t "$IMAGE_ANDROID" "$ROOT_DIR"
    ;;
  android-test)
    docker run --rm \
      -v "$ROOT_DIR:/workspace" \
      -v blowunlock-gradle-cache:/root/.gradle \
      -w /workspace/android \
      "$IMAGE_ANDROID" gradle :protocol-core:test --info
    ;;
  android-apk)
    docker run --rm \
      -v "$ROOT_DIR:/workspace" \
      -v blowunlock-gradle-cache:/root/.gradle \
      -v blowunlock-android-keys:/root/.android \
      -w /workspace/android \
      "$IMAGE_ANDROID" gradle :app:assembleDebug
    ;;
  android-apk-release)
    USER_HOME="$HOME"
    if [ -n "${SUDO_USER:-}" ]; then
      USER_HOME="$(getent passwd "$SUDO_USER" | cut -d: -f6)"
    fi
    KEY_DIR="${BLOWUNLOCK_KEYSTORE_DIR:-$USER_HOME/.local/share/blowunlock-keys}"
    if [ ! -f "$KEY_DIR/keystore.properties" ]; then
      echo "Missing $KEY_DIR/keystore.properties (set BLOWUNLOCK_KEYSTORE_DIR if stored elsewhere)" >&2
      exit 1
    fi
    docker run --rm \
      -v "$ROOT_DIR:/workspace" \
      -v blowunlock-gradle-cache:/root/.gradle \
      -v "$KEY_DIR:/keys:ro" \
      -e BLOWUNLOCK_KEYSTORE_PROPS=/keys/keystore.properties \
      -w /workspace/android \
      "$IMAGE_ANDROID" gradle :app:assembleRelease
    ;;
  android-apk-generic)
    docker run --rm \
      -v "$ROOT_DIR:/workspace" \
      -v blowunlock-gradle-cache:/root/.gradle \
      -v blowunlock-android-keys:/root/.android \
      -w /workspace/android \
      "$IMAGE_ANDROID" gradle :app:clean :app:assembleDebug -PnoGoogleServices=true
    ;;
  crypto-interop)
    docker run --rm \
      -v "$ROOT_DIR:/workspace" \
      -v /tmp/pcbu-desktop:/pcbu-desktop:ro \
      -v blowunlock-gradle-cache:/root/.gradle \
      -w /workspace \
      "$IMAGE_ANDROID" bash /workspace/scripts/verify-crypto-interop.sh
    ;;
  *)
    usage
    exit 1
    ;;
esac
