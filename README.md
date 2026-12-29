# MULTI-BEAT — Upgrade 0.2

Zero-lag local Wi-Fi Hotspot multi-device audio broadcaster for hostel students.
The phone hosting the hotspot becomes **HOST / Admin** and broadcasts whatever media audio is playing (Spotify, YouTube, local player) via Android's `AudioPlaybackCapture` API to all approved **Soundbox** phones/tablets.

## Key Features
- **No Room Code Needed**: Auto-discovers nearby devices on the Hotspot subnet (`255.255.255.255:45678`).
- **Separate Lists & Admin Control**: Available Devices vs Connected Devices with one-tap `CONNECT` and `REMOVE` (with session blocklist).
- **No "Choose Song" Clutter**: Broadcasts live device media audio automatically in the background.
- **Background Foreground Service**: Silent non-dismissible notification with `Stay & Play` and `Stay & Mute` (emergency/call/break mode).
- **Real-Time Clock Sync**: NTP-style RTT offset estimation + 45ms jitter buffer + low-latency `AudioTrack`.
- **Security Hardening**: Per-session AES-256-GCM encryption + HMAC-SHA256 authentication + R8/ProGuard shrinking.
- **GTA 6 Vice City Neon UI**: Dark crimson, violet, and hot pink theme with embedded poster art and slow-motion `MULTI-BEAT` splash animation.

## Important Android Platform Notes
- **Hotspot QR Code**: `app/src/main/assets/ui/app.js` uses a lightweight offline matrix preview for the QR canvas; swap in ZXing (`core:3.5.3`) if you want guaranteed camera-scannable Wi-Fi QR codes on every device.
- **Call & Notification Blocking**: Android blocks silent permissionless interception for security. This project uses legal OS hooks: optional **Do Not Disturb** (`ACCESS_NOTIFICATION_POLICY`) for notifications and `PhoneStateListener` auto-mute during calls without dropping the connection.
- **Android Version**: `AudioPlaybackCapture` requires **Android 10+ (API 29+)** and only captures apps that allow playback capture (e.g., standard media players; DRM-protected apps restrict capture by OS design).

## Build APK Automatically via GitHub Actions (No Android Studio Needed)
1. Unzip `MULTI-BEAT-v0.2.zip`.
2. Create a new GitHub repository and push the entire folder to `main`.
3. Open the **Actions** tab on GitHub.
4. Select **Build MULTI-BEAT v0.2 APK** → click **Run workflow** (it also runs automatically on every push).
5. When the job turns green, download **`MULTI-BEAT-v0.2-debug-apk`** from the **Artifacts** section and install the `.apk` on your Android phones.

## Local Python Sync Test
```bash
python3 tools/sync_simulator.py
```
