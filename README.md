# SquadMic

Ultra-light Android voice chat app built for gamers.

## Key Features
- **No sign-in required** — pick a gamer tag and go (auto-generated on first launch)
- **Party codes** — anyone can host a 6-character party code (up to **8 players** per party)
- **Automatic host migration** — when the host leaves or disconnects, the oldest remaining peer automatically becomes host (works in **both** Internet and Offline LAN modes!)
- **In-game floating overlay HUD** (`SYSTEM_ALERT_WINDOW`) — control SquadMic without ever exiting your game:
  - Collapsed draggable bubble that snaps to screen edges and glows green when someone talks
  - **Double-tap bubble** to mute/unmute instantly
  - **Single-tap bubble** to expand mini HUD: Copy party code, **Mute / Deafen / Leave**, live **speaking indicators**, **per-player volume sliders (0–200%)**, and **host controls (lock party / kick player)**
- **Dual connection modes**:
  - **Internet (WebRTC)**: full-mesh Opus audio constrained to 24 kbps mono with DTX + hardware AEC/NS via the tiny included Node.js WebSocket signaling server
  - **Offline LAN / Hotspot**: zero-server local mode using UDP discovery (`45891`), embedded TCP control hub (`45890`), and direct peer-to-peer UDP voice (`45892`) with 4:1 IMA-ADPCM compression

## Project Structure
```
SquadMic/
├── app/                     # Native Kotlin Android app (no Compose/Material bloat)
│   └── src/main/java/com/squadmic/app/
│       ├── audio/           # WebRtcVoiceEngine, LanUdpVoiceEngine, ImaAdpcm
│       ├── model/           # PartyModels
│       ├── net/             # InternetSignalingClient, LanSignalingClient
│       ├── service/         # VoiceChatService, OverlayController, PartyStore
│       ├── ui/              # MainActivity
│       └── util/            # AppPrefs
└── signaling-server/        # Lightweight Node.js WebSocket signaling server
    ├── server.js            # Room codes, max 8 peers, host migration, SDP/ICE relay
    ├── test.js              # Integration test suite
    └── Dockerfile           # Single-container deployment
```

## Running the Signaling Server (Internet Mode)
```bash
cd signaling-server
npm install
npm test   # runs 7-step integration suite (8-peer cap, relay, host migration, lock/kick, cleanup)
npm start  # listens on ws://0.0.0.0:8080 (health check: GET /health)
```

In the Android app, enter `ws://<your-server-ip>:8080` (or `wss://your-domain`) under **Signaling Server URL**.
- Android Emulator reaching host machine: `ws://10.0.2.2:8080` (default)
- Real phones over internet: deploy `signaling-server/Dockerfile` to any cloud host and use `wss://...`

## Offline LAN / Hotspot Mode (No Server Needed)
1. Connect all phones to the same Wi-Fi network or one player's mobile hotspot.
2. Switch mode to **Offline LAN / Hotspot**.
3. One player taps **Host New Party**.
4. Others either tap the auto-discovered party under **Nearby LAN Parties** or type the 6-char code.
5. If the host leaves, the next oldest player automatically binds port `45890` and takes over as host while peer-to-peer audio stays live.

## Building the Android App
```bash
# Requires Android SDK (compileSdk 35) & JDK 17+
gradle assembleDebug
# Release (R8 shrunk + resource shrinking):
gradle assembleRelease
```

### Android Permissions
- `RECORD_AUDIO` — microphone voice chat
- `SYSTEM_ALERT_WINDOW` — floating in-game overlay bubble & mini HUD
- `FOREGROUND_SERVICE_MICROPHONE` / `FOREGROUND_SERVICE_MEDIA_PLAYBACK` — keeps voice alive during gameplay
- `POST_NOTIFICATIONS` — quick Mute/Deafen/Overlay/Leave notification controls
- `BLUETOOTH_CONNECT` — gaming headsets
- `CHANGE_WIFI_MULTICAST_STATE` — LAN party auto-discovery

## Cross-Platform Support (Windows, macOS, iOS, Android)
Under `squadmic_flutter/` is a lightweight shared Flutter/Dart core (`dart:io` only — zero bloated dependencies) that speaks the exact same signaling protocol and bit-compatible 4:1 IMA-ADPCM LAN codec as the native Android Kotlin app:
- **Android**: Native Kotlin app (`app/`) with ABI-split APKs (`app-arm64-v8a-debug.apk` ~15 MB, `app-armeabi-v7a-debug.apk` ~11 MB) and `SYSTEM_ALERT_WINDOW` floating bubble HUD.
- **iOS**: `squadmic_flutter/ios/Runner/Info.plist` configures background voice (`UIBackgroundModes: audio`), local network discovery (`NSLocalNetworkUsageDescription`, `NSBonjourServices`), and disables file sharing (`UIFileSharingEnabled: false`).
- **macOS**: `squadmic_flutter/macos/Runner/Release.entitlements` enables sandboxed audio input + network client/server with **no file-write entitlements**, plus compact Mini HUD toggle and `Ctrl/Cmd+Shift+M` (Mute) / `Ctrl/Cmd+Shift+D` (Deafen) shortcuts.
- **Windows**: `squadmic_flutter/windows/runner/squadmic_config.h` configures compact HUD dimensions + `Ctrl+Shift+M`/`D` hotkeys.
- **CI Matrix**: `.github/workflows/build.yml` builds & verifies Android, Windows, macOS, iOS (`--no-codesign`), signaling server tests, Dart core tests, and the zero-audio-file privacy audit.

## Zero Audio File Guarantee
SquadMic **never records or saves audio files** on any platform:
- All voice samples live strictly in ephemeral RAM frame buffers and are explicitly **zero-filled** (`fill(0)` / `EphemeralAudioGuard.wipePcm`) immediately after encoding/playback, mute, deafen, peer leave, and teardown.
- WebRTC internal tracer / event logs / audio dumps remain disabled (`setEnableInternalTracer(false)`).
- The signaling server only relays ephemeral JSON signaling and rejects raw binary payloads.
- Automated privacy audits verify zero file-write or recording APIs exist across `app/src/main`, `squadmic_flutter/lib`, and `signaling-server/server.js`.
