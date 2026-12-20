# BlowUnlock

Self-hosted, open-source Android app and Go VPS relay compatible with `MeisApps/pcbu-desktop` (PulseUnlock).

## Layout
- `relay/` — Go VPS relay server (`Dockerfile`, `docker-compose.yml`, unit & security tests)
- `android/` — Kotlin + Jetpack Compose (Material You) Android app + pure-JVM `protocol-core`
- `desktop-patch/` — Patch adding configurable `cloudUrl` (`app_settings.json` / `PCBU_CLOUD_URL`) to `pcbu-desktop`
- `docker/` & `.devcontainer/` — Containerized Android SDK 35 + OpenJDK 17 + Gradle build environment
- `scripts/docker-dev.sh` — Helper script for testing and building everything in Docker

## Quick Commands (Docker)
```bash
./scripts/docker-dev.sh relay-test       # Go unit & security tests
./scripts/docker-dev.sh android-image    # Build Android SDK container once
./scripts/docker-dev.sh android-test     # Kotlin protocol-core tests
./scripts/docker-dev.sh crypto-interop   # Verify C++ pcbu-desktop <-> Kotlin byte compatibility
./scripts/docker-dev.sh android-apk      # Build debug APK
```

## Desktop Patch Usage
1. Apply `desktop-patch/custom-cloud-url.patch` to a checkout of `MeisApps/pcbu-desktop`.
2. Build `pcbu-desktop` (e.g. `cd pkg/linux && ARCH=x64 TARGET=cli ./docker-build.sh`).
3. Set `"cloudUrl": "https://your-vps.example.com"` in `/etc/pulse-unlock/app_settings.json` (or `PCBU_CLOUD_URL` env var).
4. Set `"unixSetPasswordPAM": true` in `app_settings.json` to enable Linux keyring unlocking.
