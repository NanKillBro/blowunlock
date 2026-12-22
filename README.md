# BlowUnlock *(Blow up your authentication)*
idk why i came up with this name lol. 

Open-source, self-hosted Android companion app, Go VPS relay, and `MeisApps/pcbu-desktop` (PulseUnlock) patches for unlocking your Linux (and Windows-compatible) PC with your phone's hardware biometrics—without paid Cloud subscriptions or closed-source mobile apps.

## Features
- **Zero-knowledge self-hosted relay (`relay/`)**: Tiny static Go binary in a hardened non-root Alpine container (`cap_drop: ALL`, read-only rootfs). Never sees your OS password, encryption keys, or username—only forwards end-to-end encrypted (`AES-256-GCM`) frames.
- **Hardware-backed Android app (`android/`)**: Material You (Material 3) Jetpack Compose app with `AndroidKeyStore` / StrongBox `AUTH_BIOMETRIC_STRONG` per-PC keys, pure-FOSS CameraX + ZXing QR pairing, and a persistent **Logs** tab.
- **Low-battery FCM Push Wake (optional, no rebuild needed)**: Import your own free Firebase `google-services.json` directly inside the Android app and mount a least-privilege service account JSON on your VPS. Your private VPS URL is **never** sent through Google FCM.
- **Automatic Offline Bluetooth Fallback (`desktop-patch/bt-fallback.patch`)**: When your laptop has no Wi-Fi (e.g., at school/travel) or your phone is offline, `pulseunlock` automatically falls back to direct Bluetooth RFCOMM on the same paired device (OS-bonded devices only + E2E AES-256-GCM + biometric prompt).
- **Linux keyring unlocking**: Compatible with `unixSetPasswordPAM: true` (`PAM_AUTHTOK`) and multi-level PAM fallback (Phone → local fingerprint `pam_fprintd` → password).

## Repository Layout
- `relay/` — Go 1.24 VPS relay (`Dockerfile`, `docker-compose.yml`, `-race` unit/FCM/security tests)
- `android/` — Kotlin + Jetpack Compose Android app + pure-JVM `:protocol-core` crypto/framing module
- `desktop-patch/`
  - `custom-cloud-url.patch` — Configurable `cloudUrl` (`app_settings.json` / `PCBU_CLOUD_URL`)
  - `bt-fallback.patch` — Smart staggered Cloud → Bluetooth RFCOMM fallback + `devices set-bt` / `clear-bt` CLI
  - `unlock-status.patch` — Detailed PAM/CLI unlock status showing root cloud domain (toggleable via `showCloudDomain`), target device name(s), active transport (`Cloud`/`Bluetooth`), and `devices rename` CLI
- `docker/` & `.devcontainer/` — Containerized Android SDK 35 + OpenJDK 17 + Gradle build environment
- `scripts/`
  - `docker-dev.sh` — Run Go tests, Kotlin tests, C++↔Kotlin crypto interop checks, and Docker APK builds
  - `build-pcbu-cli.sh` — Build patched `PulseUnlock-CLI-x64.tar.gz` in Docker

---

## Quick Start (Self-Hosting Guide)

### 1. Deploy the Go VPS Relay (`relay/`)
On your VPS (behind Nginx/Caddy HTTPS with WebSocket support):
```bash
cd relay
cp .env.example .env
chmod 600 .env
```
Edit `.env`:
- `BLOWUNLOCK_ADMIN_SECRET` — generate with `openssl rand -hex 32`
- `BLOWUNLOCK_PUBLIC_WS_URL` — e.g. `wss://unlock.example.com/relay` (or with a secret path prefix)
- `BLOWUNLOCK_TRUST_PROXY=true`

Start the container:
```bash
docker compose up -d --build
curl -fsS http://127.0.0.1:8080/healthz
```
Configure your reverse proxy (Nginx/Caddy) to:
- Proxy HTTPS + WebSocket upgrades (`Upgrade` / `Connection` headers, `proxy_read_timeout 3600s`) to `127.0.0.1:8080`.
- Block `/healthz` from external access if desired.

### 2. Optional: Enable Low-Battery FCM Push Wake (Free)
Using FCM lets you turn **off** the persistent 4G WebSocket on Android while still waking reliably in Deep Doze.

1. Create a free project at https://console.firebase.google.com (Google Analytics off).
2. Add an Android app with package name **`dev.blowunlock.app`** and download **`google-services.json`**.
3. Create a least-privilege service account in [Google Cloud IAM Service Accounts](https://console.cloud.google.com/iam-admin/serviceaccounts):
   - Assign only the role **`Firebase Cloud Messaging API Admin`**.
   - Create a JSON key under the **Keys** tab and copy it to your VPS as `relay/fcm-service-account.json`.
   - Set permissions for the non-root container user (UID `10001`):
     ```bash
     chown 10001:10001 fcm-service-account.json
     chmod 400 fcm-service-account.json
     ```
4. Uncomment the read-only volume mount in `relay/docker-compose.yml` and set `BLOWUNLOCK_FCM_CREDENTIALS=/etc/blowunlock/fcm-service-account.json` in `.env`, then run `docker compose up -d`.
5. In the BlowUnlock Android app, tap **Import `google-services.json`**, select your downloaded file, and toggle **FCM Push Wake** ON (you can then turn **Persistent WebSocket** OFF).

### 3. Install Patched Desktop Client (Linux x64)
Build from source (or use a prebuilt `PulseUnlock-CLI-x64.tar.gz`):
```bash
./scripts/build-pcbu-cli.sh
```
Install on your Linux machine:
```bash
mkdir -p /tmp/pcbu-install
tar -xzf desktop-patch/build/PulseUnlock-CLI-x64.tar.gz -C /tmp/pcbu-install
sudo /tmp/pcbu-install/PulseUnlock-CLI-4.2.0-x64/install.sh
sudo pulseunlock install   # or `sudo pulseunlock reinstall` when upgrading
rm -rf /tmp/pcbu-install
```
Point `pulseunlock` at your VPS in `/etc/pulse-unlock/app_settings.json` (and enable keyring unlocking if desired):
```json
{
  "cloudUrl": "https://unlock.example.com",
  "unixSetPasswordPAM": true
}
```
*(Or pass `PCBU_CLOUD_URL=https://unlock.example.com` as an environment variable.)*

### 4. Install Android App & Pair
Install `BlowUnlock.apk` (or build cleanly with `./scripts/docker-dev.sh android-apk-generic`):
1. Open BlowUnlock, enter your **VPS URL** and **Relay Admin Secret**, and tap **Save**.
2. Enable **FCM Push Wake** (after importing `google-services.json`) **or** **Persistent WebSocket**.
3. For offline Bluetooth fallback:
   - Pair your phone and laptop in normal OS Bluetooth settings first.
   - Enable **Bluetooth Fallback (Offline)** in BlowUnlock and grant **Nearby devices**.
   - Find your phone's Bluetooth MAC with `bluetoothctl devices Paired`.
4. Pair on your laptop and scan the QR code in BlowUnlock:
   ```bash
   # With Bluetooth fallback attached right away:
   sudo pulseunlock pair --method cloud --bt-address XX:XX:XX:XX:XX:XX

   # Or attach/clear Bluetooth fallback or rename a paired phone later without re-pairing:
   sudo pulseunlock devices list
   sudo pulseunlock devices rename <DEVICE_ID_PREFIX> "My Phone"
   sudo pulseunlock devices set-bt <DEVICE_ID_PREFIX> XX:XX:XX:XX:XX:XX
   sudo pulseunlock devices clear-bt <DEVICE_ID_PREFIX>

   # Optional: hide the root cloud domain in PAM/CLI unlock status:
   sudo pulseunlock config set showCloudDomain off
   ```
5. Test unlock:
   ```bash
   sudo pulseunlock test <DEVICE_ID_PREFIX>
   ```

### Linux Bluetooth Troubleshooting (`Accept connection after smp over br`)
On some Linux BlueZ (e.g., Realtek) + Android 14/15 (e.g., MediaTek/Xiaomi) pairs, laptop-initiated RFCOMM connections can stall with `Code=115` due to an SMP-over-BR/CTKD deadlock. To fix:
1. Back up `/etc/bluetooth/main.conf`.
2. Under `[General]`, set `SecureConnections = off` (standard Bluetooth SSP link encryption stays enabled, and BlowUnlock encrypts all packets E2E with AES-256-GCM).
3. Restart Bluetooth (`sudo systemctl restart bluetooth`), then forget and re-pair your phone once in OS Bluetooth settings so a fresh SSP link key is stored.
4. *(Optional)* If your laptop advertises Bluetooth Audio Sink and auto-connects media audio after an offline unlock, toggle off **Media audio** / **Phone calls** for your laptop in your phone's Bluetooth device settings when not using speaker mode.

---

## Development & Build Commands (Docker)
All builds and tests run in Docker—no host Go or Android SDK installation needed:
```bash
./scripts/docker-dev.sh relay-test           # Go -race unit, FCM, and security tests
./scripts/docker-dev.sh relay-build          # Build blowunlock-relay:latest image
./scripts/docker-dev.sh android-image        # Build Android SDK 35 + Gradle image once
./scripts/docker-dev.sh android-test         # Kotlin :protocol-core JVM tests
./scripts/docker-dev.sh crypto-interop       # C++ pcbu-desktop <-> Kotlin crypto verification
./scripts/docker-dev.sh android-apk          # Build debug APK (uses android/app/google-services.json if present)
./scripts/docker-dev.sh android-apk-generic  # Build clean shareable APK without local google-services.json
./scripts/build-pcbu-cli.sh                  # Build patched PulseUnlock-CLI-x64.tar.gz
```

---

## Clean-Room Note

The BlowUnlock Android app (`android/`) and Go relay (`relay/`) are written from scratch based solely on the open-source [`MeisApps/pcbu-desktop`](https://github.com/MeisApps/pcbu-desktop) desktop application and protocol. The original closed-source PulseUnlock Android app (which offers paid plans) was **not** decompiled or reverse-engineered.

## License

This project is licensed under the **GNU General Public License v3.0 (GPL-3.0)** — see [LICENSE](LICENSE) for the full text.

The patches under `desktop-patch/` modify [`MeisApps/pcbu-desktop`](https://github.com/MeisApps/pcbu-desktop) (also GPL-3.0). If distributing prebuilt patched desktop binaries (such as `PulseUnlock-CLI-x64.tar.gz`), preserve upstream copyright/license notices and provide the corresponding source (upstream commit, patches, and build script).
