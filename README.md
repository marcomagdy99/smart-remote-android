# Smart Remote (Android)

Native Android remote control app for **Samsung Smart TV** (Tizen WebSocket + UPnP + Air Mouse) and **G-MScreen / GX-based Satellite Receivers** (TCP port `20000`) over local Wi-Fi.

## Features

- **Samsung Smart TV**
  - WebSocket remote keys, D-Pad wheel with ambient glow, volume slider (UPnP `:9197`), app launcher (`:8001`), text input, Wake-on-LAN
  - Relative **Trackpad Mouse Mode** (`ProcessMouseDevice`) + **Hold to Point (Air Mouse)** using the phone's gyroscope
  - Share YouTube links directly to the TV (`ACTION_SEND`)
  - Opt-in **Shake to Mute**
- **Satellite Receiver (G-MScreen / Port `20000`)**
  - Fast `GCDH` framed socket protocol with local `channels_cache.json` cache
  - Channel browser with satellite filter, favorites filter, search + voice search, auto-scroll to active channel, recent history, and pinned channels
  - **654 offline channel logos** bundled in `app/src/main/assets/logos/`
  - **7-day EPG** with horizontal day tabs and 5-minute pre-show notifications
  - **Live Wi-Fi channel editing** (rename, move, favorite groups, lock/unlock, delete) via a dark glass bottom sheet
  - Live HTTP stream launcher (`Watch on Phone` via VLC / MX Player on port `8085`)
  - Receiver diagnostics, lock settings, and signal readout
- **UI & Extras**
  - `New (Neon)` and `Classic (Old)` theme switcher
  - Persistent notification quick remote bar
  - Auto-Find device IPs on the local network

## Setup

1. Open the project in **Android Studio**, or build from the command line with JDK 17 and Android SDK 34 (platform 34 + build-tools 34.0.0). The Gradle wrapper pins Gradle 8.7, so no global Gradle install is needed.
2. Build the debug APK and run the unit tests:
   ```bash
   ./gradlew assembleDebug
   ./gradlew testDebugUnitTest
   ```
3. On first launch, go to **Settings** and enter your TV IP and Receiver IP (or tap **Auto-Find IPs**). Accept the pairing prompt on your Samsung TV — the pairing token and MAC address are saved locally in `SharedPreferences`.

CI runs `./gradlew assembleDebug` and `./gradlew testDebugUnitTest` on every push and pull request (`.github/workflows/android.yml`).

## Notes

- Personal device pairing tokens and MAC addresses have been removed from this repository.
- Live streaming (`Watch on Phone`) outputs raw HTTP MPEG-TS, so use **VLC** or **MX Player** instead of the default Android video player.
- Only one G-MScreen TCP client can connect to the receiver at a time; close the official mobile app while using Smart Remote.
- `app/src/test/` covers the pure protocol pieces (request framing, the `GCDH` length parse, EPG time stamps); they run on the JVM and need no device.
- Sleep timer and EPG reminders use `AlarmManager`, so they still fire after Android reclaims the app. EPG reminders use exact alarms where the OS allows them, and are re-armed after a reboot.
