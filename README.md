# MULTI-BEAT — Android prototype

**Version:** 0.1.0 (development prototype)  
**Package:** `com.multibeat.app`  
**Primary language:** Kotlin (native Android)

MULTI-BEAT is a local-network group-audio prototype. One phone creates an admin session; nearby phones join the same Wi-Fi/hotspot, request access, and play a locally cached copy of the selected audio.

## What is in this ZIP

- Native Android app source (Kotlin; no WebView).
- Admin and speaker screens in one app.
- One-time display-name setup saved on the device.
- Wi-Fi QR generator for a hotspot/Wi-Fi SSID and password.
- Nearby MULTI-BEAT device/admin discovery over local UDP broadcast.
- Separate available, pending-approval, and connected device lists.
- Admin approval/rejection of each connection.
- A random room code and challenge-response HMAC authentication.
- AES-256-GCM encrypted records for control messages and audio-transfer blocks after pairing.
- Admin-selected audio file copied to each connected device before playback.
- Clock-offset estimation and scheduled playback start.
- Client option to remain connected while local audio is disabled.
- Silent, ongoing foreground-service notification and wake/Wi-Fi locks during a session.
- GitHub Actions workflow to build a debug APK.

## Network setup (important)

This prototype uses **Wi-Fi/hotspot for discovery, audio transfer, and control**. Bluetooth is intentionally not used for the audio path: ordinary Bluetooth speaker profiles do not provide a reliable way to make a group of unrelated Android phones behave as one synchronized multi-speaker system. Sending compressed audio over Wi-Fi gives substantially more bandwidth and room for buffering and clock correction.

1. On the admin phone, turn on Portable Hotspot in Android Settings, or connect all phones to the same trusted Wi-Fi network.
2. Enter that network's SSID and password in MULTI-BEAT and press **SHOW WI-FI QR**. The app displays a standard Wi-Fi QR; users scan it with the phone camera/Wi-Fi settings and join the network.
3. Share the MULTI-BEAT room code separately. The Wi-Fi QR does not contain the app room code.
4. Press **START AS ADMIN** on the host phone.
5. On each speaker phone, press **FIND NEARBY ADMIN DEVICES**, select the admin, enter the room code, and connect.
6. The admin reviews the pending request and taps **ACCEPT**. Only approved devices join the room.
7. The admin selects an audio file, waits for each connected phone to show as ready, then presses **PLAY ON ALL CONNECTED PHONES**.

**Android hotspot limitation:** the app does not silently enable or reconfigure Android's system hotspot. Android versions and manufacturers restrict programmatic hotspot control. The admin turns the hotspot on in Settings; MULTI-BEAT displays the QR from credentials the admin enters. Devices must actually be on the same local network, and some phone hotspot implementations block device-to-device traffic. If discovery does not work, test with all phones connected to the same ordinary Wi-Fi router.

## GitHub Actions: build the APK

1. Create a new GitHub repository, for example `MULTI-BEAT`.
2. Extract this ZIP on your computer.
3. Upload the **contents** of the `MULTI-BEAT-Android` folder to the repository root. The `.github/workflows/android.yml` file must be at that exact repository path.
4. Commit and push to the `main` branch (or `master`).
5. Open the repository's **Actions** tab.
6. Select **Build MULTI-BEAT APK**. A push to `main`/`master` also triggers it automatically.
7. Open the completed workflow run. Under **Artifacts**, download `MULTI-BEAT-debug-apk`.
8. Extract the artifact ZIP; it contains `app-debug.apk`. Install it on Android phones. You may need to allow installation from that source.

The first build downloads Gradle, Android SDK components, and the ZXing QR library, so the GitHub runner needs internet access.

## Build locally in Android Studio

- Open the extracted folder as an Android Studio project.
- Use JDK 17.
- Install Android SDK Platform 35 and Build Tools 35.0.0.
- Sync Gradle, then choose **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
- Output: `app/build/outputs/apk/debug/app-debug.apk`.

## Project structure

```text
MULTI-BEAT-Android/
├── .github/workflows/android.yml
├── app/
│   ├── build.gradle.kts
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── java/com/multibeat/app/
│       │   ├── MainActivity.kt
│       │   ├── MultiBeatService.kt
│       │   └── SecureChannel.kt
│       └── res/values/styles.xml
├── build.gradle.kts
├── gradle.properties
└── settings.gradle.kts
```

## Important limitations — this is not a production release yet

- **No zero-lag guarantee:** audio output latency differs by phone, speaker, Android build, and power state. Clock-offset estimation plus a scheduled start can reduce timing drift, but cannot guarantee phase-perfect playback or identical acoustic arrival time. Test a group of your actual hostel phones and tune the start buffer after measuring them.
- **Hotspot compatibility varies:** some Android hotspot implementations isolate clients or suppress broadcast packets. This prototype uses UDP broadcast for discovery and TCP for the session. Wi-Fi Direct and a Bluetooth Low Energy discovery fallback are not implemented in this first version.
- **Background execution is best-effort:** the app uses a foreground media-playback service and wake/Wi-Fi locks. Android still lets the user or system stop an app, revoke permissions, or apply manufacturer battery restrictions. Android 13+ exposes a system Stop control for foreground apps. No normal app can make its notification impossible to dismiss or make itself impossible to stop/uninstall.
- **Notification behavior:** MULTI-BEAT's own connection notification is silent. The app does not disable the phone's other app notifications or force Do Not Disturb.
- **Playback ownership:** admin commands control group play/pause/stop. Each speaker can locally disable its sound while keeping the session connection. The phone's physical volume keys and emergency/system audio remain under that phone's owner and Android.
- **Audio formats:** playback relies on the Android device's built-in `MediaPlayer` codecs. MP3/AAC/other formats may vary by device. This prototype caps a shared audio file at 150 MB.
- **Device count:** the code has no fixed 10-device limit, but real throughput, hotspot capacity, CPU, memory, and phone thermal limits determine the practical group size. Start testing with 2–4 phones, then increase gradually.
- **Security:** app traffic after pairing uses AES-256-GCM with per-record sequence numbers and fresh IVs; pairing uses a challenge-response HMAC and the admin must approve the request. This is a prototype protocol, not an independently audited security product. Do not use it for sensitive data. Keep the hotspot WPA2/WPA3-protected and share the room code privately.
- **Not tamper-proof:** an APK can be reverse-engineered, modified, repackaged, or run on a rooted/compromised phone. Code signing, Play Integrity checks, release hardening, secure update policy, rate limiting, and independent penetration testing are future release work.
- **Bluetooth:** intentionally excluded from v0.1. Wi-Fi carries the audio and local control traffic; Bluetooth-only multi-phone synchronization would not solve the hostel speaker problem reliably.

## Next engineering milestones

1. Test across different Android brands and hotspot implementations; collect measured start offsets and packet jitter.
2. Replace `MediaPlayer` scheduled start with a lower-level buffered audio pipeline (AudioTrack + MediaCodec/Opus) for finer start/latency control.
3. Add Wi-Fi Direct group creation/join as an alternative to manually enabling a hotspot.
4. Add BLE presence discovery only as an optional pairing aid, not as the audio transport.
5. Add automatic reconnection, admin session recovery, device removal, seek/track changes, audio-focus handling, and bounded retry/backoff.
6. Add release signing, protocol/security review, abuse protections, and real-device QA before distributing beyond a small trusted group.

## License / use

This repository is supplied as a development starting point. Before distributing it publicly, choose a license and review the rights to any music files shared through the app.
